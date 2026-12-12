package it.comune.trieste.ouf.semantic.api;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.semantic.application.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Semaphore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/internal/v1/semantic/row-model")
@ConditionalOnProperty(name = {"ouf.semantic.row-model.enabled", "ouf.semantic.row-model.remote-enabled",
    "ouf.iam.enabled"}, havingValue = "true")
public final class RowModelApi {
  static final String READ = "ouf.semantic.row-model.read";
  static final String ASSESS = "ouf.semantic.row-model.assess";
  private final RowModelRemote remote;
  private final RowModelRemoteProperties settings;
  private final boolean v2;
  private final Semaphore assessments = new Semaphore(2);

  public RowModelApi(RowModelRemote remote, RowModelRemoteProperties settings, RowModelNegotiation negotiation) {
    this.v2 = negotiation.v2Enabled();
    this.remote = remote;
    this.settings = settings;
  }

  private RowModelRemote.Authority authorize(HttpServletRequest request, String capability) {
    var owner = OwnerAuthorization.bind(request);
    var actor = owner.principal();
    if (actor.actorType() != PrincipalContext.ActorType.SERVICE
        || !settings.onboardingClient().equals(actor.servicePrincipalId())
        || !settings.tenant().equals(actor.tenantId()) || !actor.scopes().contains(capability))
      throw new SecurityException();
    if (v2 && (!actor.scopes().equals(java.util.Set.of(capability)) || !request.isSecure()
        || !(request.getAttribute("jakarta.servlet.request.X509Certificate")
            instanceof java.security.cert.X509Certificate[] chain) || chain.length == 0 || chain[0] == null))
      throw new SecurityException();
    var pinned = TableDiscoveryDelegation.pinned(request);
    return new RowModelRemote.Authority() {
      @Override public String policyPin() { return pinned.sha256(); }

      @Override public void require(String sourceRef) {
        if (!pinned.equals(TableDiscoveryDelegation.active(request))) throw new SecurityException();
        var resource = new ResourceContext("semantic.row-model", sourceRef, actor.tenantId(), null,
            sourceRef == null ? Map.of("module", "SEMANTIC") : Map.of("module", "SEMANTIC", "sourceRef", sourceRef));
        owner.require(capability, resource);
        if (ASSESS.equals(capability)) requireSourceGrant(request, actor, resource);
      }
    };
  }

  // As for table adoption, a generic grant cannot replace a source decision. Preserve all DENYs.
  private static void requireSourceGrant(HttpServletRequest request, PrincipalContext actor, ResourceContext source) {
    var bundle = ServletAuthorization.resolve(request).snapshot().bundle();
    var grants = bundle.grants().stream().filter(g -> ASSESS.equals(g.capabilityId()))
        .filter(g -> g.constraints() != null && ("DENY".equals(g.constraints().effect())
            || source.resourceId().equals(g.constraints().resourceId())
            || source.resourceId().equals(g.constraints().resourceAttributes().get("sourceRef")))).toList();
    var scoped = new AuthorizationPolicy.PolicyBundle(bundle.bundleId(), bundle.version(), bundle.publishedAt(),
        bundle.capabilities(), grants);
    String operation = bundle.capabilities().stream().filter(c -> ASSESS.equals(c.capabilityId()))
        .findFirst().orElseThrow(SecurityException::new).operation();
    if (!AuthorizationPolicy.evaluate(scoped, actor, source, ASSESS, operation, Instant.now()).allowed())
      throw new SecurityException();
  }

  @PostMapping("/catalog")
  @SemanticCapability(READ)
  public RowModelCatalog.View catalog(HttpServletRequest request) throws IOException {
    var authority = authorize(request, READ);
    if (request.getInputStream().read() != -1) throw new IllegalArgumentException();
    return remote.catalog(authority);
  }

  @PostMapping(value = "/assess", consumes = "application/json")
  @SemanticCapability(ASSESS)
  public ObjectNode assess(HttpServletRequest request) throws IOException {
    return evaluate(request, false);
  }

  @PostMapping(value = "/codelist", consumes = "application/json")
  @SemanticCapability(ASSESS)
  public ObjectNode codelist(HttpServletRequest request) throws IOException {
    return evaluate(request, true);
  }

  private ObjectNode evaluate(HttpServletRequest request, boolean codelist) throws IOException {
    var authority = authorize(request, ASSESS);
    if (!assessments.tryAcquire()) throw new Busy();
    try {
      byte[] body = request.getInputStream().readNBytes(RowModelRemote.LIMIT + 1);
      if (codelist) return remote.codelist(body, settings.tenant(), authority);
      return remote.assess(body, settings.tenant(), authority);
    } finally {
      assessments.release();
    }
  }

  private static final class Busy extends RuntimeException {}
  @ExceptionHandler(Busy.class)
  ResponseEntity<Void> busy() { return ResponseEntity.status(429).build(); }
  @ExceptionHandler(SecurityException.class)
  ResponseEntity<Void> denied() { return ResponseEntity.status(403).build(); }
  @ExceptionHandler({IllegalArgumentException.class, IOException.class})
  ResponseEntity<Void> invalid() { return ResponseEntity.badRequest().build(); }
  @ExceptionHandler(RowModelRemote.TooLarge.class)
  ResponseEntity<Void> tooLarge() { return ResponseEntity.status(413).build(); }
  @ExceptionHandler(RowModelRemote.Stale.class)
  ResponseEntity<Void> stale() { return ResponseEntity.status(409).build(); }
  @ExceptionHandler(RowModelGateway.Rejected.class)
  ResponseEntity<Void> rejected() { return ResponseEntity.status(409).build(); }
  @ExceptionHandler(RowModelGateway.Unavailable.class)
  ResponseEntity<Void> paused(RowModelGateway.Unavailable failure) {
    long seconds = failure.retryAfter.getSeconds();
    if (failure.retryAfter.getNano() > 0 && seconds < Long.MAX_VALUE) seconds++;
    return ResponseEntity.status(503).header("Retry-After", Long.toString(seconds)).build();
  }
  @ExceptionHandler(RowModelCatalog.Unavailable.class)
  ResponseEntity<Void> unavailable() { return ResponseEntity.status(503).build(); }
}

package it.comune.trieste.ouf.semantic.api;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.semantic.application.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/internal/v1/semantic/row-model")
@ConditionalOnProperty(name = {"ouf.semantic.row-model.enabled", "ouf.semantic.row-model.remote-enabled",
    "ouf.iam.enabled"}, havingValue = "true")
public final class RowModelApi implements RowModelDatabaseErrors {
  static final String SOURCE = RowModelApi.class.getName() + ".source";
  static final String ARTIFACT = "ouf.semantic.codelist.artifact.read";
  static final String PROBE = "ouf.semantic.row-model.assess.probe";
  static final String READ = "ouf.semantic.row-model.read";
  static final String ASSESS = "ouf.semantic.row-model.assess";
  // Onboarding CsvDraftRule.compile publishes one member per capability.
  private static final AuthorizationPolicy.GrantConstraints STABLE = new AuthorizationPolicy.GrantConstraints(
      "ALLOW", null, "semantic.row-model", null, Map.of("module", "SEMANTIC"), null, null, null, null, null);
  private static final AuthorizationPolicy.GrantConstraints DRAFT = new AuthorizationPolicy.GrantConstraints(
      "ALLOW", null, "semantic.row-model", null, Map.of("sourceMode", "CSV", "sourceState", "DRAFT"),
      null, null, null, null, null);
  private final RowModelRemote remote;
  private final SemanticReadService reads;
  private final RowModelRemoteProperties settings;
  private final boolean v2, codes;
  @org.springframework.beans.factory.annotation.Value("${ouf.semantic.row-model.index-readers:}")
  private String indexReaders = "";
  @org.springframework.beans.factory.annotation.Value("${ouf.semantic.row-model.families-enabled:false}")
  private boolean familiesEnabled;
  private final Semaphore assessments = new Semaphore(2);

  public RowModelApi(RowModelRemote remote, RowModelRemoteProperties settings, RowModelNegotiation negotiation,
      SemanticReadService reads) {
    this.reads = reads;
    this.codes = negotiation.codelistV1Enabled();
    this.v2 = negotiation.v2Enabled();
    this.remote = remote;
    this.settings = settings;
  }

  RowModelRemote.Authority probeAuthority(HttpServletRequest request, boolean assessment) {
    var authority = authorize(request, READ);
    if (assessment && assessments.availablePermits() == 0) throw new Busy();
    return authority;
  }

  private PrincipalContext principal(HttpServletRequest request) {
    try {
      return OwnerAuthorization.bind(request).principal();
    } catch (SecurityException failure) {
      if (codes && CodelistExchangeFilter.exchangeRoute(request)
          && RowModelFailure.policyMissing(failure)) throw new RowModelRemote.PolicyUnavailable();
      throw failure;
    }
  }

  private RowModelRemote.Authority authorize(HttpServletRequest request, String capability) {
    if (v2 && request.getHeader("Idempotency-Key") != null) throw new IllegalArgumentException();
    var actor = principal(request);
    if (actor.actorType() != PrincipalContext.ActorType.SERVICE
        || !settings.onboardingClient().equals(actor.servicePrincipalId())
        || !settings.tenant().equals(actor.tenantId()) || !actor.scopes().contains(capability))
      throw new SecurityException();
    if (v2) {
      if (!actor.scopes().equals(java.util.Set.of(capability))) throw new SecurityException();
      requirePeer(request);
    }
    return new RowModelRemote.Authority() {
      @Override public DiscoveryAssessmentService.AuthorityGeneration generation() {
        return TableDiscoveryDelegation.active(request);
      }
      @Override public PrincipalContext actor() { return actor; }

      @Override public void requireDraft(String sourceRef) {
        if (!v2 || !ASSESS.equals(capability) || request.getAttribute(SOURCE) != null)
          throw new SecurityException();
        requirePeer(request);
        requireSourceGrant(live(request), actor, draftResource(actor, sourceRef), true);
      }

      @Override public void require(String sourceRef) {
        if (v2 && ASSESS.equals(capability) && (sourceRef == null || !sourceRef.equals(request.getAttribute(SOURCE))))
          throw new SecurityException();
        var resource = new ResourceContext("semantic.row-model", sourceRef, actor.tenantId(), null,
            sourceRef == null ? Map.of("module", "SEMANTIC") : Map.of("module", "SEMANTIC", "sourceRef", sourceRef));
        if (ASSESS.equals(capability)) requireSourceGrant(live(request), actor, resource, false);
        else requireGrant(live(request), actor, resource, capability);
      }
    };
  }

  // Always the policy in force, not the one of the request: an unrelated change must not matter, a missing grant must.
  private AuthorizationPolicy.PolicyBundle live(HttpServletRequest request) {
    if (!(request.getServletContext().getAttribute(ServletAuthorization.RUNTIME) instanceof LocalAuthorization runtime)) {
      if (codes && CodelistExchangeFilter.exchangeRoute(request)) throw new RowModelRemote.PolicyUnavailable();
      throw new SecurityException();
    }
    return live(runtime);
  }

  static AuthorizationPolicy.PolicyBundle live(LocalAuthorization runtime) {
    try {
      return runtime.currentSnapshot().bundle();
    } catch (SecurityException stale) { // Nobody denied anything: the bundle is late.
      throw new RowModelRemote.PolicyUnavailable();
    }
  }

  // Gateway binds the workload to its client certificate. This peer is the TLS hop to Semantic.
  static void requirePeer(HttpServletRequest request) {
    if (!request.isSecure() || !(request.getAttribute("jakarta.servlet.request.X509Certificate")
        instanceof java.security.cert.X509Certificate[] chain) || chain.length == 0 || chain[0] == null)
      throw new SecurityException();
    try {
      chain[0].checkValidity();
    } catch (java.security.cert.CertificateException expired) {
      throw new RowModelRemote.NotPermitted();
    }
  }

  private static ResourceContext draftResource(PrincipalContext actor, String sourceRef) {
    if (sourceRef == null || sourceRef.isBlank()) throw new SecurityException();
    return new ResourceContext("semantic.row-model", sourceRef, actor.tenantId(), null,
        Map.of("module", "SEMANTIC", "sourceRef", sourceRef, "sourceMode", "CSV", "sourceState", "DRAFT"));
  }

  // Only for the encrypted, already admitted callback. Never authorize a new assessment here.
  public static RowModelRemote.Authority deliveryAuthority(LocalAuthorization runtime,
      RowModelRemoteProperties settings, PrincipalContext actor) {
    if (actor == null || actor.actorType() != PrincipalContext.ActorType.SERVICE
        || !settings.onboardingClient().equals(actor.servicePrincipalId())
        || !settings.tenant().equals(actor.tenantId()) || !actor.scopes().equals(java.util.Set.of(ASSESS)))
      throw new SecurityException();
    return new RowModelRemote.Authority() {
      @Override public DiscoveryAssessmentService.AuthorityGeneration generation() {
        var policy = runtime.currentSnapshot();
        return new DiscoveryAssessmentService.AuthorityGeneration(policy.bundle().bundleId(),
            policy.bundle().version(), policy.sha256());
      }
      @Override public void requireDraft(String sourceRef) {
        requireSourceGrant(live(runtime), actor, draftResource(actor, sourceRef), true);
      }
      @Override public void require(String sourceRef) {
        requireSourceGrant(live(runtime), actor, new ResourceContext("semantic.row-model", sourceRef,
            actor.tenantId(), null, Map.of("module", "SEMANTIC", "sourceRef", sourceRef)), false);
      }
    };
  }

  // Keep all DENYs. Only the resolved draft path may use the workload-wide THS rule.
  private static void requireSourceGrant(AuthorizationPolicy.PolicyBundle bundle, PrincipalContext actor,
      ResourceContext source, boolean draft) {
    String draftId = draft ? "csv-draft-v2:" + java.util.UUID.nameUUIDFromBytes(
        actor.tenantId().getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ":assess" : null;
    var grants = bundle.grants().stream().filter(g -> ASSESS.equals(g.capabilityId())).filter(g -> {
      var constraint = g.constraints();
      if (constraint == null) return false;
      if ("DENY".equals(constraint.effect())) return true;
      if (draft) return draftId.equals(g.grantId()) && actor.servicePrincipalId().equals(g.servicePrincipalId())
          && g.subjectId() == null && g.organizationId() == null && DRAFT.equals(constraint);
      return source.resourceId().equals(constraint.resourceId())
          || source.resourceId().equals(constraint.resourceAttributes().get("sourceRef"));
    }).toList();
    var scoped = new AuthorizationPolicy.PolicyBundle(bundle.bundleId(), bundle.version(), bundle.publishedAt(),
        bundle.capabilities(), grants);
    requireGrant(scoped, actor, source, ASSESS);
  }

  // A DENY is the explicit refusal of a person. Everything else is a permission that is not there yet, or any more.
  static void requireGrant(AuthorizationPolicy.PolicyBundle bundle, PrincipalContext actor,
      ResourceContext resource, String capability) {
    String operation = bundle.capabilities().stream().filter(c -> capability.equals(c.capabilityId()))
        .findFirst().orElseThrow(RowModelRemote.NotPermitted::new).operation();
    var decision = AuthorizationPolicy.evaluate(bundle, actor, resource, capability, operation, Instant.now());
    if ("EXPLICIT_DENY".equals(decision.decisionCode())) throw new SecurityException();
    if (!decision.allowed()) throw new RowModelRemote.NotPermitted();
  }

  @PostMapping("/catalog")
  @SemanticCapability(READ)
  public Object catalog(HttpServletRequest request) throws IOException {
    var authority = authorize(request, READ);
    var body = request.getInputStream().readNBytes(RowModelRemote.LIMIT + 1);
    if (body.length > RowModelRemote.LIMIT) throw new RowModelRemote.TooLarge();
    if (body.length != 0) {
      RowModelRemote.catalogProfile(body);
      return remote.catalogResponse(authority,body);
    }
    return codes ? remote.catalogResponse(authority) : remote.catalog(authority);
  }

  @PostMapping(value = "/terms", consumes = "application/json")
  @SemanticCapability(READ)
  public ObjectNode terms(HttpServletRequest request) throws IOException {
    var authority = readAuthority(request);
    return remote.terms(request.getInputStream().readNBytes(RowModelRemote.LIMIT + 1), authority, reads);
  }

  RowModelRemote.Authority readAuthority(HttpServletRequest request) {
    if (!v2) throw new SecurityException();
    return authorize(request, READ);
  }

  @PostMapping(value = "/families", consumes = "application/json")
  @SemanticCapability(READ)
  public ResponseEntity<ObjectNode> families(HttpServletRequest request) throws IOException {
    if (!familiesEnabled) return ResponseEntity.notFound().build();
    if (!v2) throw new SecurityException();
    var authority = authorize(request, READ);
    return ResponseEntity.ok(remote.families(request.getInputStream().readNBytes(RowModelRemote.LIMIT + 1),
        authority, reads));
  }

  @ExceptionHandler(RowModelRemote.InvalidRoots.class)
  ResponseEntity<Map<String, String>> invalidRoots() {
    return ResponseEntity.badRequest().body(Map.of("code", "ROW_ROOTS"));
  }

  @ExceptionHandler(RowModelRemote.TermNotInRelease.class)
  ResponseEntity<Map<String, String>> missingTerm() {
    return ResponseEntity.status(422).body(Map.of("code", "SEM_TERM_NOT_IN_RELEASE"));
  }

  @PostMapping(value = "/assess", consumes = "application/json")
  @SemanticCapability(ASSESS)
  public ObjectNode assess(HttpServletRequest request) throws IOException {
    return evaluate(request, false);
  }

  @PostMapping(value = "/codelist/index", consumes = "application/json")
  @SemanticCapability(READ)
  public ObjectNode index(HttpServletRequest request) throws IOException {
    return reader(request, false);
  }

  ObjectNode reader(HttpServletRequest request, boolean artifact) throws IOException {
    if (codes && request.getHeader("Idempotency-Key") != null) throw new IllegalArgumentException();
    var capability = artifact ? ARTIFACT : READ;
    var actor = principal(request);
    if (!v2 || actor.actorType() != PrincipalContext.ActorType.SERVICE
        || !settings.tenant().equals(actor.tenantId()) || !actor.scopes().equals(java.util.Set.of(capability))
        || codes && settings.onboardingClient().equals(actor.servicePrincipalId())
        || actor.servicePrincipalId() == null || actor.servicePrincipalId().isBlank()
        || java.util.Arrays.stream(indexReaders.split(",")).map(String::strip).noneMatch(actor.servicePrincipalId()::equals))
      throw new SecurityException();
    requirePeer(request);
    byte[] body = request.getInputStream().readNBytes(RowModelRemote.LIMIT + 1);
    var reader = new RowModelRemote.Authority() {
      @Override public void require(String ref) { check(ref, Map.of("module", "SEMANTIC", "indexRef", ref)); }

      @Override public void requireArtifact(String ref, String source) {
        check(ref, Map.of("module", "SEMANTIC", "digest", ref, "sourceRef", source));
      }

      private void check(String ref, Map<String, String> attributes) {
        requirePeer(request);
        var bundle = live(request);
        if (codes) bundle = readerGrants(bundle, actor, artifact ? "digest" : "indexRef", ref);
        requireGrant(bundle, actor, new ResourceContext("semantic.row-model", ref, actor.tenantId(), null, attributes),
            capability);
      }
    };
    return artifact ? remote.artifact(body, settings.tenant(), reader) : remote.indexPage(body, settings.tenant(), reader);
  }

  // A reader holds a permission for one document, or the stable one of its service that THS confirms once.
  // Naming each new document would need an administrator at every load.
  static AuthorizationPolicy.PolicyBundle readerGrants(AuthorizationPolicy.PolicyBundle bundle,
      PrincipalContext actor, String key, String ref) {
    var scoped = bundle.grants().stream().filter(g -> {
      var rule = g.constraints();
      return rule != null && ("DENY".equals(rule.effect()) || ref.equals(rule.resourceId())
          || ref.equals(rule.resourceAttributes().get(key))
          || STABLE.equals(rule) && g.subjectId() == null && g.organizationId() == null
              && actor.servicePrincipalId().equals(g.servicePrincipalId()));
    }).toList();
    return new AuthorizationPolicy.PolicyBundle(bundle.bundleId(),bundle.version(),bundle.publishedAt(),
        bundle.capabilities(),scoped);
  }

  long ready(HttpServletRequest request, String scope, String cause) {
    var authority = authorize(request, PROBE);
    authority.require(scope);
    if (assessments.availablePermits() == 0) return 0;
    long epoch = remote.verificationEpoch(settings.tenant(), scope, cause);
    requirePeer(request);
    authority.require(scope);
    return epoch;
  }

  @PostMapping(value = "/codelist", consumes = "application/json")
  @SemanticCapability(ASSESS)
  public ObjectNode codelist(HttpServletRequest request) throws IOException {
    return evaluate(request, true);
  }

  private ObjectNode evaluate(HttpServletRequest request, boolean codelist) throws IOException {
    var authority = authorize(request, ASSESS);
    // Register the authorized source even when the first verification encounters pressure.
    var prepared = codes && codelist ? remote.prepareCodelist(
        request.getInputStream().readNBytes(RowModelRemote.LIMIT + 1), settings.tenant(), authority) : null;
    if (!assessments.tryAcquire()) {
      if (codes && codelist) throw new RowModelGateway.Unavailable(java.time.Duration.ofSeconds(5), "HTTP_429");
      throw new Busy();
    }
    try {
      if (prepared != null) return prepared.get();
      byte[] body = request.getInputStream().readNBytes(RowModelRemote.LIMIT + 1);
      if (codelist) return remote.codelist(body, settings.tenant(), authority);
      return remote.assess(body, settings.tenant(), authority);
    } finally {
      assessments.release();
    }
  }

  private static final class Busy extends RuntimeException {}
  @ExceptionHandler(RowModelRemote.UnsupportedProfile.class)
  ResponseEntity<Map<String,String>> unsupported() {
    return ResponseEntity.badRequest().body(Map.of("code","CODELIST_VERSION_UNSUPPORTED"));
  }
  @ExceptionHandler(Busy.class)
  ResponseEntity<Void> busy() { return ResponseEntity.status(429).build(); }
  @ExceptionHandler(SecurityException.class)
  ResponseEntity<Void> denied() { return ResponseEntity.status(403).build(); }
  @ExceptionHandler(RowModelRemote.PolicyUnavailable.class)
  ResponseEntity<Void> policy(HttpServletRequest request, RowModelRemote.PolicyUnavailable failure) {
    return codes && CodelistExchangeFilter.exchangeRoute(request)
        ? ResponseEntity.status(503).header("Retry-After","5").build() : waiting(failure);
  }
  @ExceptionHandler(RowModelRemote.NotPermitted.class)
  ResponseEntity<Void> waiting(RowModelRemote.NotPermitted missing) {
    var response = ResponseEntity.status(403);
    if (missing.retryAfter != null) response.header("Retry-After", Long.toString(seconds(missing.retryAfter)));
    return response.build();
  }
  /** Only the reason crosses the boundary: no detail, value or column name. */
  @ExceptionHandler(ProposalRefusal.class)
  ResponseEntity<Map<String,Object>> wrong(ProposalRefusal refusal) {
    invalid(refusal);
    return code(400, refusal.reason.name());
  }
  private static ResponseEntity<Map<String,Object>> code(int status, String code) {
    return ResponseEntity.status(status).contentType(org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON)
        .body(Map.of("code", code, "status", status));
  }
  @ExceptionHandler({IllegalArgumentException.class, IOException.class})
  ResponseEntity<Void> invalid(Exception refused) {
    // Without a code the caller knows that the proposal is not the cause.
    // The operator needs the failed check: fixed codes and positions, never content.
    String code = refused.getMessage();
    var where = java.util.Arrays.stream(refused.getStackTrace())
        .filter(f -> f.getClassName().startsWith("it.comune.trieste.ouf.")
            && !Set.of("require", "proposal", "bounded").contains(f.getMethodName()))
        .findFirst().map(f -> f.getFileName() + ":" + f.getLineNumber()).orElse("UNKNOWN");
    org.slf4j.LoggerFactory.getLogger(RowModelApi.class).warn("ROW_MODEL_REQUEST_REJECTED code={} at={}",
        code != null && code.matches("[A-Z][A-Z0-9_]{2,63}") ? code : refused.getClass().getSimpleName(), where);
    return ResponseEntity.badRequest().build();
  }
  @ExceptionHandler(RowModelRemote.TooLarge.class)
  ResponseEntity<Void> tooLarge() { return ResponseEntity.status(413).build(); }
  /** Waiting cannot renew the proof and the proposal is not wrong: the caller has the column verified again. */
  @ExceptionHandler(RowModelRemote.StaleProof.class)
  ResponseEntity<Map<String,Object>> stale(RowModelRemote.StaleProof failure) {
    ProblemHandler.rowConflict(failure);
    return code(409, RowModelRemote.StaleProof.CODE);
  }
  @ExceptionHandler(RowModelRemote.PagesExpired.class)
  ResponseEntity<Map<String,String>> expired(RowModelRemote.PagesExpired failure) {
    ProblemHandler.rowConflict(failure);
    return ResponseEntity.status(409).body(Map.of("code", RowModelRemote.PagesExpired.CODE));
  }
  @ExceptionHandler(RowModelRemote.Stale.class)
  ResponseEntity<Void> stale(RowModelRemote.Stale failure) { return ProblemHandler.rowConflict(failure); }
  @ExceptionHandler(RowModelGateway.Rejected.class)
  ResponseEntity<Void> rejected(RowModelGateway.Rejected failure) { return ProblemHandler.rowConflict(failure); }
  @ExceptionHandler(RowModelGateway.Unavailable.class)
  ResponseEntity<Void> paused(RowModelGateway.Unavailable failure) {
    if (codes && "HTTP_429".equals(failure.getMessage()))
      return ResponseEntity.status(429).header("Retry-After", Long.toString(Math.max(1,seconds(failure.retryAfter)))).build();
    return ResponseEntity.status(503).header("Retry-After", Long.toString(seconds(failure.retryAfter))).build();
  }
  private static long seconds(java.time.Duration wait) {
    return wait.getNano() > 0 && wait.getSeconds() < Long.MAX_VALUE ? wait.getSeconds() + 1 : wait.getSeconds();
  }
  @ExceptionHandler(RowModelCatalog.Updating.class)
  ResponseEntity<java.util.Map<String,String>> updating() { return ProblemHandler.updating(); }
  @ExceptionHandler(RowModelCatalog.Unavailable.class)
  ResponseEntity<Void> unavailable(RowModelCatalog.Unavailable failure) {
    var response = ResponseEntity.status(503);
    if (failure instanceof RowModelCatalog.Temporary paused)
      response.header("Retry-After", Long.toString(paused.retrySeconds()));
    return response.build();
  }
}

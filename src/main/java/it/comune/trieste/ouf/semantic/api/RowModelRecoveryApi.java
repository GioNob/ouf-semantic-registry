package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.semantic.application.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name = {"ouf.semantic.row-model.enabled", "ouf.semantic.row-model.remote-enabled",
    "ouf.semantic.row-model.v2-enabled", "ouf.iam.enabled"}, havingValue = "true")
public final class RowModelRecoveryApi implements RowModelDatabaseErrors {
  static final String PATH = "/trusted-human/v1/semantic/row-model/catalog-changed/retry";
  static final String RETRY = "ouf.semantic.row-model.retry";
  private final RowModelOutbox outbox;
  private final RowModelRemoteProperties settings;

  public RowModelRecoveryApi(RowModelOutbox outbox, RowModelRemoteProperties settings) {
    this.outbox = outbox;
    this.settings = settings;
  }

  // Resource-server bearer requests may bypass the framework CSRF matcher.
  static void requireToken(HttpServletRequest request) {
    var headers = java.util.Collections.list(request.getHeaders("X-XSRF-TOKEN"));
    if (headers.size() != 1 || request.getHeader("X-CSRF-TOKEN") != null || request.getCookies() == null)
      throw new SecurityException();
    var cookies = java.util.Arrays.stream(request.getCookies())
        .filter(c -> "__Host-OUF-SEM-XSRF".equals(c.getName())).toList();
    String token = headers.getFirst();
    if (cookies.size() != 1 || !token.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        || !token.equals(cookies.getFirst().getValue())) throw new SecurityException();
  }

  @PostMapping(value = PATH, consumes = "application/json")
  @SemanticCapability(RETRY)
  public ResponseEntity<Void> retry(HttpServletRequest request) throws IOException {
    try {
      if (!request.getRequestURI().equals(request.getContextPath() + PATH)) throw new SecurityException();
      if (!(request.getAttribute(ServletAuthorization.TRUSTED_PRINCIPAL) instanceof TrustedPrincipal))
        throw new SecurityException();
      requireToken(request);
      var owner = OwnerAuthorization.bind(request);
      var actor = owner.principal();
      if (actor.actorType() != PrincipalContext.ActorType.HUMAN || !settings.tenant().equals(actor.tenantId())
          || !actor.scopes().contains(RETRY)) throw new SecurityException();
      var pinned = TableDiscoveryDelegation.pinned(request);
      var command = RowModelOutbox.retryCommand(request.getInputStream().readNBytes(8193));
      var resource = new ResourceContext("semantic.row-model", command.eventId().toString(),
          actor.tenantId(), null, Map.of("module", "SEMANTIC"));
      TrustedActorResolver.requireOn(request, owner, RETRY, resource);
      outbox.renew(command.eventId(), command.reason(), actor.subjectId(), () -> {
        if (!DiscoveryAssessmentService.currentAuthority(pinned, () -> TableDiscoveryDelegation.active(request)))
          throw new TrustedActorResolver.AuthorityChanged();
        return owner.require(RETRY, resource).decisionRef();
      });
      return ResponseEntity.noContent().build();
    } catch (IllegalArgumentException invalid) {
      return ResponseEntity.badRequest().build();
    } catch (SecurityException denied) {
      return ResponseEntity.status(403).build();
    } catch (RowModelRemote.Stale conflict) {
      return ResponseEntity.status(409).build();
    }
  }
}

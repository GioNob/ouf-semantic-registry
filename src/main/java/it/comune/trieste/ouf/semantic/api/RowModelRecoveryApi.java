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
public final class RowModelRecoveryApi {
  static final String PATH = "/trusted-human/v1/semantic/row-model/catalog-changed/retry";
  static final String RETRY = "ouf.semantic.row-model.retry";
  private final RowModelOutbox outbox;
  private final RowModelRemoteProperties settings;

  public RowModelRecoveryApi(RowModelOutbox outbox, RowModelRemoteProperties settings) {
    this.outbox = outbox;
    this.settings = settings;
  }

  @PostMapping(value = PATH, consumes = "application/json")
  @SemanticCapability(RETRY)
  public ResponseEntity<Void> retry(HttpServletRequest request) throws IOException {
    try {
      if (!request.getRequestURI().equals(request.getContextPath() + PATH)) throw new SecurityException();
      var owner = OwnerAuthorization.bind(request);
      var actor = owner.principal();
      if (actor.actorType() != PrincipalContext.ActorType.HUMAN || !settings.tenant().equals(actor.tenantId())
          || !actor.scopes().contains(RETRY)) throw new SecurityException();
      var pinned = TableDiscoveryDelegation.pinned(request);
      var command = RowModelOutbox.retryCommand(request.getInputStream().readNBytes(8193));
      var resource = new ResourceContext("semantic.row-model", command.eventId().toString(),
          actor.tenantId(), null, Map.of("module", "SEMANTIC"));
      owner.require(RETRY, resource);
      outbox.renew(command.eventId(), command.reason(), actor.subjectId(), () -> {
        if (!pinned.equals(TableDiscoveryDelegation.active(request))) throw new SecurityException();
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

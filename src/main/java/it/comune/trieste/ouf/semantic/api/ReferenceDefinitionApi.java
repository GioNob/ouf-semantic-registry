package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.semantic.application.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name={"ouf.semantic.reference-definitions.enabled","ouf.iam.enabled"},havingValue="true")
final class ReferenceDefinitionApi {
  static final String PATH="/api/internal/v1/semantic/reference-definitions/read";
  static final String READ="ouf.semantic.reference-definition.read";
  private final ReferenceRevisions revisions;
  private final String tenant;
  private final Set<String> clients;
  private final String onboarding;

  ReferenceDefinitionApi(ReferenceRevisions revisions,
      @Value("${ouf.semantic.row-model.remote.tenant:}") String tenant,
      @Value("${ouf.semantic.row-model.remote.onboarding-client:}") String onboarding,
      @Value("${ouf.semantic.reference-definitions.udp-client:}") String udp) {
    this.revisions=revisions;
    this.tenant=tenant;
    this.onboarding=onboarding;
    this.clients=onboarding.isBlank() || udp.isBlank() || onboarding.equals(udp)
        ? Set.of() : Set.of(onboarding,udp);
  }

  private void authorize(HttpServletRequest request, PrincipalContext actor, String id) {
    RowModelApi.requirePeer(request);
    if (actor.actorType()!=PrincipalContext.ActorType.SERVICE || actor.servicePrincipalId()==null
        || !clients.contains(actor.servicePrincipalId()) || !actor.scopes().contains(READ)
        || tenant.isBlank() || !tenant.equals(actor.tenantId()) || tenant.codePointCount(0,tenant.length())>256
        || tenant.codePoints().anyMatch(Character::isISOControl)) throw new SecurityException();
    if (!(request.getServletContext().getAttribute(ServletAuthorization.RUNTIME) instanceof LocalAuthorization runtime))
      throw new RowModelRemote.PolicyUnavailable();
    RowModelApi.requireGrant(RowModelApi.live(runtime),actor,new ResourceContext(
        "semantic.reference-definition",id,tenant,null,Map.of("module","SEMANTIC")),READ);
  }

  @PostMapping(path=PATH, produces=MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<?> read(HttpServletRequest request) {
    PrincipalContext actor;
    try { actor=ServletAuthorization.principal(request).context(); }
    catch (SecurityException absent) { return reject(401,"REFERENCE_AUTHORITY"); }
    try {
      if (request.getQueryString()!=null || request.getContentType()==null) throw ReferenceDefinitionV1.arguments();
      MediaType type=MediaType.parseMediaType(request.getContentType());
      if (!"application".equalsIgnoreCase(type.getType()) || !"json".equalsIgnoreCase(type.getSubtype())
          || type.getCharset()!=null && !StandardCharsets.UTF_8.equals(type.getCharset()))
        throw ReferenceDefinitionV1.arguments();
      byte[] bytes=request.getInputStream().readNBytes(ReferenceCandidates.LIMIT+1);
      if (bytes.length>ReferenceCandidates.LIMIT) throw ReferenceDefinitionV1.arguments();
      var body=ReferenceDefinitionV1.read(bytes);
      if (body.has("contract")) {
        if (!onboarding.equals(actor.servicePrincipalId())) throw new SecurityException();
        var query=ReferenceCandidates.parse(body);
        authorize(request,actor,"candidates");
        var admitted=new LinkedHashSet<UUID>();
        var page=revisions.candidates(query,tenant+"|"+onboarding,(artifact,revision)->{
          try {
            authorize(request,actor,artifact.toString());
            authorize(request,actor,revision.toString());
            admitted.add(artifact);
            admitted.add(revision);
            return true;
          } catch (RowModelRemote.PolicyUnavailable stale) { throw stale; }
          catch (SecurityException denied) { return false; }
        });
        authorize(request,actor,"candidates");
        for (var id:admitted) authorize(request,actor,id.toString());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
      }
      var selector=ReferenceDefinitionV1.Selector.parse(bytes);
      authorize(request,actor,selector.definitionId().toString());
      var result=revisions.active(selector);
      authorize(request,actor,selector.definitionId().toString());
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    } catch (ReferenceDefinitionV1.Invalid invalid) {
      return reject(invalid.status(),invalid.getMessage());
    } catch (InvalidMediaTypeException invalid) {
      return reject(400,"REFERENCE_ARGUMENTS");
    } catch (RowModelRemote.PolicyUnavailable stale) {
      return waiting("REFERENCE_POLICY_WAIT");
    } catch (SecurityException denied) {
      return reject(403,"REFERENCE_AUTHORITY");
    } catch (DataAccessException | TransactionException database) {
      if (!RowModelFailure.transientDatabase(database)
          && !(database instanceof org.springframework.jdbc.CannotGetJdbcConnectionException && database.getCause()==null))
        return reject(422,"REFERENCE_DEFINITION_INVALID");
      return waiting("REFERENCE_INSTALL_WAIT");
    } catch (IOException unavailable) {
      return waiting("REFERENCE_INSTALL_WAIT");
    }
  }

  private static ResponseEntity<?> reject(int status,String code) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("status","REJECTED","code",code));
  }

  private static ResponseEntity<?> waiting(String code) {
    return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).header("Retry-After","5")
        .body(Map.of("status","WAITING","code",code,"retryAfterSeconds",5));
  }
}

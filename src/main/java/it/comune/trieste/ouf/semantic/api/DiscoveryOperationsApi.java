package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.semantic.application.DiscoveryOperations;
import it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/semantic/v1/operations/discovery")
public class DiscoveryOperationsApi {
  private static final String RESUME="ouf.semantic.discovery.operations.resume";
  private final DiscoveryOperations operations;
  private final String operationsTenant;
  private final String operatorRole;
  private final int maxRows;

  public DiscoveryOperationsApi(DiscoveryOperations operations,
      @Value("${ouf.semantic.discovery-recovery.operations-tenant:}") String operationsTenant,
      @Value("${ouf.semantic.discovery-recovery.operator-role:}") String operatorRole,
      @Value("${ouf.semantic.discovery-recovery.operations-max-rows:100}") int maxRows) {
    if(maxRows<1 || maxRows==Integer.MAX_VALUE)throw new IllegalArgumentException("SEM_DISCOVERY_OPERATIONS_LIMIT_INVALID");
    this.operations=operations;
    this.operationsTenant=operationsTenant;
    this.operatorRole=operatorRole;
    this.maxRows=maxRows;
  }

  public record Resume(@NotNull @PositiveOrZero Long expectedGeneration, @NotBlank @Size(max=512) String reason) {}

  @GetMapping("/drain")
  @SemanticCapability("ouf.semantic.discovery.operations.read")
  org.springframework.http.ResponseEntity<DiscoveryOperations.Drain> drain(HttpServletRequest request) {
    operationsContext(request);
    return org.springframework.http.ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
        .body(operations.drain());
  }

  @GetMapping
  @SemanticCapability("ouf.semantic.discovery.operations.read")
  DiscoveryOperations.Snapshot snapshot(@RequestParam(required=false) Integer limit,HttpServletRequest request) {
    operationsContext(request);
    if(limit!=null && (limit<1 || limit>maxRows))throw new IllegalArgumentException("SEM_DISCOVERY_OPERATIONS_LIMIT_INVALID");
    return operations.snapshot(limit==null?maxRows:limit);
  }

  @PostMapping("/incidents/{id}:resume")
  @SemanticCapability(RESUME)
  DiscoveryOperations.Receipt resume(@PathVariable UUID id,@Valid @RequestBody Resume body,HttpServletRequest request) {
    var context=operationsContext(request);
    var actor=context.principal();
    if(actor.actorType()!=PrincipalContext.ActorType.HUMAN)throw new Forbidden("HUMAN_IDENTITY_REQUIRED");
    if(operatorRole.isBlank() || actor.claims()==null || !actor.claims().externalRoleRefs().contains(operatorRole))
      throw new Forbidden("SEM_DISCOVERY_OPERATOR_ROLE_REQUIRED");
    var decision=context.decisions().get(RESUME);
    if(decision==null || !decision.allowed())throw new Forbidden("SEM_CAPABILITY_REQUIRED:"+RESUME);
    return operations.resume(id,body.expectedGeneration(),actor.subjectId(),actor.tenantId(),actor.issuer(),
        decision.decisionRef(),body.reason().strip());
  }

  private ServletAuthorization.Context operationsContext(HttpServletRequest request) {
    try {
      var context=ServletAuthorization.resolve(request);
      if(operationsTenant.isBlank() || !operationsTenant.equals(context.principal().tenantId()))
        throw new Forbidden("SEM_DISCOVERY_OPERATIONS_SCOPE_DENIED");
      return context;
    }catch(SecurityException denied){
      throw new Forbidden("SEM_DISCOVERY_OPERATIONS_SCOPE_DENIED");
    }
  }
}

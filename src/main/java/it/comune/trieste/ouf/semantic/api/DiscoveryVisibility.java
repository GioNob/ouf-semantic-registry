package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.authorization.OwnerAuthorization;
import it.comune.trieste.ouf.authorization.ResourceContext;
import it.comune.trieste.ouf.semantic.application.DiscoveryLocalCatalog;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Component
final class DiscoveryVisibility implements DiscoveryLocalCatalog.Visibility {
  @Override public boolean test(UUID artifact){
    if(!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes))return false;
    return forRequest(attributes.getRequest()).test(artifact);
  }

  static DiscoveryLocalCatalog.Visibility forRequest(jakarta.servlet.http.HttpServletRequest request) {
    var owner=OwnerAuthorization.bind(request);
    return artifact -> {
      var resource=new ResourceContext("semantic.artifact",artifact.toString(),owner.principal().tenantId(),null,Map.of("module","SEMANTIC"));
      return owner.decide(SemanticReadDelegation.SEARCH,resource).allowed();
    };
  }
}

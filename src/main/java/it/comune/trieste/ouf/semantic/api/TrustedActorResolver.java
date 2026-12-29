package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.TrustedPrincipal;
import it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class TrustedActorResolver implements TransactionExecutionListener {
  // Boot attaches this listener to the same manager for @Transactional and TransactionTemplate.
  // Request-less workers have their own durable authority and generation checks.
  @Override public void beforeBegin(TransactionExecution tx) {
    checkHumanWrite(tx);
  }

  @Override public void beforeCommit(TransactionExecution tx) {
    checkHumanWrite(tx);
  }

  private void checkHumanWrite(TransactionExecution tx) {
    if(tx.isReadOnly() || !(RequestContextHolder.getRequestAttributes()
        instanceof ServletRequestAttributes current)) return;
    var request=current.getRequest();
    if(!(request.getAttribute(ServletAuthorization.TRUSTED_PRINCIPAL) instanceof TrustedPrincipal)
        && !(request.getUserPrincipal() instanceof TrustedPrincipal)) return;
    if(ServletAuthorization.principal(request).context().actorType()!=PrincipalContext.ActorType.HUMAN)
      return;
    try {
      if(DiscoveryAssessmentService.currentAuthority(
          TableDiscoveryDelegation.pinned(request), () -> TableDiscoveryDelegation.active(request))) return;
    } catch(SecurityException unavailable) { /* missing or expired pinned bundle */ }
    throw new AuthorityChanged();
  }

  /** The command rolled back. Any new policy bundle causes this, so only a repeat can tell a revocation. */
  public static final class AuthorityChanged extends Forbidden {
    AuthorityChanged() { super("SEM_AUTHORITY_CHANGED"); }
  }

  public static final String ACTOR_TYPE="ouf.actorType",CAPABILITIES="ouf.authorizedCapabilities",DECISION_REF="ouf.authorizationDecisionRef",LEGACY_CONTEXT_REF="ouf.authorizationContextRef";
  public record Actor(String subject,String type,Set<String> capabilities){}
  public Actor actor(HttpServletRequest request){var c=context(request);return new Actor(c.principal().subjectId(),c.principal().actorType().name(),c.capabilities());}
  public Actor human(HttpServletRequest request) {
    var actor=actor(request);
    if(!"HUMAN".equals(actor.type()))throw new Forbidden("HUMAN_IDENTITY_REQUIRED");
    return actor;
  }
  public void requireReviewer(HttpServletRequest request) {
    require(human(request),"ouf.semantic.review");
  }
  private ServletAuthorization.Context context(HttpServletRequest request){try{return ServletAuthorization.resolve(request);}catch(SecurityException e){throw new Forbidden(request.getUserPrincipal()==null?"SEM_AUTHENTICATION_REQUIRED":e.getMessage());}}
  public String authorizationDecisionRef(HttpServletRequest request){return context(request).decisionRef();}
  public void require(Actor actor,String capability){if(!actor.capabilities().contains(capability))throw new Forbidden("SEM_CAPABILITY_REQUIRED:"+capability);}
}

package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden;
import it.comune.trieste.ouf.authorization.*;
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
  private static final String REQUIRED = TrustedActorResolver.class.getName()+".required";
  private record Permission(String capability, ResourceContext resource) {}
  private record Command(PrincipalContext principal, Set<Permission> permissions) {}

  private static Command command(HttpServletRequest request, PrincipalContext principal) {
    if(request.getAttribute(REQUIRED) instanceof Command existing) {
      if(!existing.principal().equals(principal)) throw new Forbidden("HUMAN_IDENTITY_REQUIRED");
      return existing;
    }
    var command=new Command(principal,new LinkedHashSet<>());
    request.setAttribute(REQUIRED,command);
    return command;
  }

  static AuthorizationPolicy.AuthorizationDecision requireOn(HttpServletRequest request,OwnerAuthorization owner,
      String capability,ResourceContext resource) {
    var decision=owner.require(capability,resource);
    if(owner.principal().actorType()==PrincipalContext.ActorType.HUMAN)
      command(request,owner.principal()).permissions().add(new Permission(capability,resource));
    return decision;
  }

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
    var command=(Command)request.getAttribute(REQUIRED);
    if(command==null) {
      if(!(request.getAttribute(ServletAuthorization.TRUSTED_PRINCIPAL) instanceof TrustedPrincipal)
          && !(request.getUserPrincipal() instanceof TrustedPrincipal)) return;
      if(ServletAuthorization.principal(request).context().actorType()!=PrincipalContext.ActorType.HUMAN) return;
    }
    try {
      var pinned=TableDiscoveryDelegation.pinned(request);
      String denied=null;
      boolean identityChanged=false;
      if(command!=null) {
        var owner=OwnerAuthorization.bind(request);
        identityChanged=!command.principal().equals(owner.principal());
        for(var required:command.permissions()) {
          if(!owner.decide(required.capability(),required.resource()).allowed()) {
            denied=required.capability();
            break;
          }
        }
      }
      // A replacement bundle takes precedence over any decision on the old snapshot.
      if(!DiscoveryAssessmentService.currentAuthority(pinned,()->TableDiscoveryDelegation.active(request)))
        throw new AuthorityChanged();
      if(identityChanged) throw new Forbidden("HUMAN_IDENTITY_REQUIRED");
      if(denied!=null) throw new Forbidden("SEM_CAPABILITY_REQUIRED:"+denied);
    } catch(SecurityException unavailable) { throw new AuthorityChanged(); }
  }

  /** The command rolled back. Any new policy bundle causes this, so only a repeat can tell a revocation. */
  public static final class AuthorityChanged extends Forbidden {
    AuthorityChanged() { super("SEM_AUTHORITY_CHANGED"); }
  }

  public static final String ACTOR_TYPE="ouf.actorType",CAPABILITIES="ouf.authorizedCapabilities",DECISION_REF="ouf.authorizationDecisionRef",LEGACY_CONTEXT_REF="ouf.authorizationContextRef";
  public record Actor(String subject,String type,Set<String> capabilities,
      @com.fasterxml.jackson.annotation.JsonIgnore java.util.function.Consumer<String> onRequired) {
    public Actor(String subject,String type,Set<String> capabilities) {
      this(subject,type,capabilities,ignored -> {});
    }
  }

  public Actor actor(HttpServletRequest request) {
    var context=context(request);
    var principal=context.principal();
    if(principal.actorType()!=PrincipalContext.ActorType.HUMAN)
      return new Actor(principal.subjectId(),principal.actorType().name(),context.capabilities());
    var command=command(request,principal);
    var resource=request.getAttribute(ServletAuthorization.RESOURCE) instanceof ResourceContext supplied
        ? supplied : new ResourceContext("capability",null,principal.tenantId(),null,Map.of());
    return new Actor(principal.subjectId(),principal.actorType().name(),context.capabilities(),
        capability -> command.permissions().add(new Permission(capability,resource)));
  }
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
  public void require(Actor actor,String capability) {
    if(!actor.capabilities().contains(capability)) throw new Forbidden("SEM_CAPABILITY_REQUIRED:"+capability);
    actor.onRequired().accept(capability);
  }
}

package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.api.SignedProposalFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden;
import it.comune.trieste.ouf.semantic.application.ProposalCommandService;
import it.comune.trieste.ouf.semantic.application.ProposalObservation;
import java.time.*;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

class DiscoveryAdoptionAuthorizationTest {
  private static final String TYPE="semantic.proposalcommand", ANALYSIS="school-table";
  private static final Map<String,String> MODULE=Map.of("module","SEMANTIC");
  private final Instant now=Instant.now();
  private final LocalAuthorization runtime=new LocalAuthorization(Clock.systemUTC(),Duration.ofHours(1));
  private final ProposalCommandService commands=mock(ProposalCommandService.class);
  private final ProposalObservation observations=mock(ProposalObservation.class);
  private final ProposalCommandApi api=new ProposalCommandApi(commands,new TrustedActorResolver(),observations,null);
  private final UUID assessment=UUID.randomUUID(), revision=UUID.randomUUID();
  private long version;

  private Grant grant(String effect,String type,String id,Map<String,String> attributes,String tenant,Instant until) {
    return new Grant(effect,ADOPT,tenant,null,null,null,now.minusSeconds(600),until,
        new GrantConstraints(effect,"titolare",type,id,attributes,Set.of(),Set.of(),null,Set.of(),null));
  }

  private void install(Grant... grants) throws Exception {
    var descriptor=new CapabilityDescriptor(ADOPT,"COMMAND",DISCOVERY_SCOPE,Set.of(PrincipalContext.ActorType.HUMAN));
    TestAuthorization.install(runtime,new PolicyBundle("fixture",++version,now,List.of(descriptor),List.of(grants)));
  }

  private MockHttpServletRequest request(boolean assessed,boolean hasRole) {
    var request=new MockHttpServletRequest();
    var principal=new TrustedPrincipal(new PrincipalContext("agent","tenant-a",PrincipalContext.ActorType.HUMAN,
        "workload","1","issuer","gateway",Set.of(DISCOVERY_SCOPE),
        new PrincipalContext.IdentityClaims(hasRole?Set.of("titolare"):Set.of(),"1",Set.of(),null)));
    request.setUserPrincipal(principal);
    request.getServletContext().setAttribute(ServletAuthorization.RUNTIME,runtime);
    request.setAttribute(ServletAuthorization.RESOURCE,new ResourceContext(TYPE,null,"tenant-a",null,MODULE));
    request.setAttribute(SemanticProposalReceiptFilter.VERIFIED,new SemanticProposalReceiptVerifier.Verified(
        principal,"key",new byte[0],assessed?ANALYSIS:null,null));
    return request;
  }

  private void check(boolean assessed,boolean hasRole,boolean allowed) {
    var body=assessed?new ProposalCommandApi.Adopt(null,null,assessment,ANALYSIS)
        :new ProposalCommandApi.Adopt(UUID.randomUUID(),UUID.randomUUID(),null,null);
    when(commands.receiptIdentity("tenant-a","agent","key")).thenReturn(
        new ProposalCommandService.ReceiptIdentity("ADOPT",revision,null,body.assessRef()));
    when(commands.receiptAnalysis(any(),eq(assessment))).thenReturn(ANALYSIS);
    when(observations.current(revision)).thenReturn(Map.of("version","v"));
    var read=new ProposalCommandApi.Read("key","v",null,null,null,null);
    org.junit.jupiter.api.Assertions.assertAll(
        ()->expect(allowed,()->api.adopt(body,"key",request(assessed,hasRole))),
        ()->expect(allowed,()->api.read(read,request(assessed,hasRole))));
  }

  private void expect(boolean allowed,org.assertj.core.api.ThrowableAssert.ThrowingCallable operation) {
    if(allowed) assertThatCode(operation).doesNotThrowAnyException();
    else assertThatThrownBy(operation).isInstanceOf(Forbidden.class).hasMessage("SEM_CAPABILITY_REQUIRED:"+ADOPT);
  }

  @ParameterizedTest @ValueSource(booleans={true,false})
  void currentRoleAndRevocationBetweenAssessmentAndAdoption(boolean assessed) throws Exception {
    var role=grant("ALLOW",TYPE,null,MODULE,"tenant-a",now.plusSeconds(600));
    install(role);
    var pending=request(assessed,true);
    TableDiscoveryDelegation.pinned(pending);
    check(assessed,false,false);
    check(assessed,true,true);
    install(new Grant("generic",ADOPT,"tenant-a","agent",null,null,now.minusSeconds(60),now.plusSeconds(600)));
    check(assessed,true,false);
    expect(false,()->api.adopt(assessed?new ProposalCommandApi.Adopt(null,null,assessment,ANALYSIS)
        :new ProposalCommandApi.Adopt(UUID.randomUUID(),UUID.randomUUID(),null,null),"key",pending));
  }

  @ParameterizedTest @ValueSource(booleans={true,false})
  void explicitScopeTenantValidityAndDenials(boolean assessed) throws Exception {
    var until=now.plusSeconds(600);
    var role=grant("ALLOW",TYPE,null,MODULE,"tenant-a",until);
    for(var invalid:List.of(
        grant("ALLOW",null,null,MODULE,"tenant-a",until),
        grant("ALLOW","semantic.other",null,MODULE,"tenant-a",until),
        grant("ALLOW",TYPE,null,Map.of(),"tenant-a",until),
        grant("ALLOW",TYPE,null,MODULE,"tenant-b",until),
        grant("ALLOW",TYPE,"other",MODULE,"tenant-a",until),
        grant("ALLOW",TYPE,null,MODULE,"tenant-a",now.minusSeconds(1)))) {
      install(invalid);
      check(assessed,true,false);
    }
    install(role,grant("DENY",null,null,Map.of(),"tenant-a",until));
    check(assessed,true,false);
    install(role,grant("DENY",TYPE,ANALYSIS,Map.of(),"tenant-a",until));
    check(assessed,true,!assessed);
    install(grant("ALLOW",TYPE,ANALYSIS,Map.of(),"tenant-a",until));
    check(assessed,true,assessed);
  }
}

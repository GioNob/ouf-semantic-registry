package it.comune.trieste.ouf.semantic;
import static org.assertj.core.api.Assertions.*;
import it.comune.trieste.ouf.semantic.api.TrustedActorResolver;
import java.util.Set;
import java.time.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
class TrustedActorResolverTest {
 private final TrustedActorResolver resolver=new TrustedActorResolver();
 @Test void canonicalActorsComeOnlyFromAuthenticatedCommonPrincipal(){for(String type:Set.of("HUMAN","SERVICE","AI_AGENT")){var r=new MockHttpServletRequest();TestAuthorization.bind(r,"subject",type,Set.of("read"));assertThat(resolver.actor(r).type()).isEqualTo(type);}}
 @Test void decisionAndCapabilitiesComeFromLocalPinnedBundle(){var r=new MockHttpServletRequest();TestAuthorization.bind(r,"human","HUMAN",Set.of("ouf.semantic.review"));r.setAttribute("ouf.authorizedCapabilities",Set.of("ouf.semantic.publish"));r.setAttribute("ouf.authorizationContextRef","forged");assertThat(resolver.actor(r).capabilities()).containsExactly("ouf.semantic.review");assertThat(resolver.authorizationDecisionRef(r)).isEqualTo("fixture:1");assertThatThrownBy(()->resolver.require(resolver.actor(r),"ouf.semantic.publish")).hasMessageContaining("SEM_CAPABILITY_REQUIRED");}
 @Test void aPolicyChangeDuringACommandAsksToRepeatAndNeverClaimsADenial() throws Exception {
   var http=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new Changing())
       .setControllerAdvice(new it.comune.trieste.ouf.semantic.api.ProblemHandler()).build();
   var response=http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/changing"))
       .andReturn().getResponse();
   assertThat(response.getStatus()).isEqualTo(503);
   assertThat(response.getHeader("Retry-After")).isEqualTo("1");
   assertThat(response.getContentAsString()).contains("SEM_AUTHORITY_CHANGED");
 }

 @org.springframework.web.bind.annotation.RestController static class Changing {
   @org.springframework.web.bind.annotation.PostMapping("/changing") void change() {
     var request=new MockHttpServletRequest();
     TestAuthorization.bind(request,"human","HUMAN",Set.of("ouf.semantic.publish"));
     var resolver=new TrustedActorResolver();
     resolver.human(request);
     TestAuthorization.bind(request,"human","HUMAN",Set.of("ouf.semantic.publish"));
     var before=org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
     org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
         new org.springframework.web.context.request.ServletRequestAttributes(request));
     try { resolver.beforeCommit(org.mockito.Mockito.mock(org.springframework.transaction.TransactionExecution.class)); }
     finally { org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(before); }
   }
 }

 @Test void twoHumanRequestsShareOnePolicyUntilItIsReplaced() {
   var first=new MockHttpServletRequest();
   var second=new MockHttpServletRequest(first.getServletContext());
   var caps=Set.of("ouf.semantic.discovery.operations.resume");
   TestAuthorization.bind(first,"operator","HUMAN",caps);
   second.setUserPrincipal(TestAuthorization.principal("operator","HUMAN",caps));
   resolver.human(first);
   resolver.human(second);
   var tx=org.mockito.Mockito.mock(org.springframework.transaction.TransactionExecution.class);
   var attributes=new org.springframework.web.context.request.ServletRequestAttributes(first);
   org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(attributes);
   try {
     resolver.beforeBegin(tx);
     resolver.beforeCommit(tx);
     // A second bind installs a newly timestamped bundle even for identical grants.
     TestAuthorization.bind(second,"operator","HUMAN",caps);
     assertThatThrownBy(()->resolver.beforeCommit(tx)).hasMessage("SEM_AUTHORITY_CHANGED");
   } finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
 }
 static Runnable expiringPublish(MockHttpServletRequest request,String subject) throws Exception {
   var now=Instant.parse("2026-01-01T10:00:00Z");
   var clock=org.mockito.Mockito.mock(Clock.class);
   org.mockito.Mockito.when(clock.instant()).thenReturn(now);
   var runtime=new LocalAuthorization(clock,Duration.ofHours(1));
   var caps=Set.of("ouf.semantic.approve","ouf.semantic.publish");
   TestAuthorization.install(runtime,new PolicyBundle("fixture",1,now,
       caps.stream().map(c->new CapabilityDescriptor(c,"EXECUTE",c,Set.of(PrincipalContext.ActorType.HUMAN))).toList(),
       caps.stream().map(c->new Grant("grant:"+c,c,"tenant-a",subject,null,null,now.minusSeconds(1),
           now.plusSeconds(c.endsWith("publish")?2:300))).toList()));
   request.setUserPrincipal(TestAuthorization.principal(subject,"HUMAN",caps));
   request.getServletContext().setAttribute(ServletAuthorization.RUNTIME,runtime);
   return ()->org.mockito.Mockito.when(clock.instant()).thenReturn(now.plusSeconds(3));
 }

 @org.junit.jupiter.params.ParameterizedTest
 @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
 void onlyTheRequiredGrantsMustStillBeValidAtCommit(boolean publish) throws Exception {
   var request=new MockHttpServletRequest();
   var expire=expiringPublish(request,"human");
   var actor=resolver.human(request);
   resolver.require(actor,"ouf.semantic.approve");
   if(publish)resolver.require(actor,"ouf.semantic.publish");
   var tx=org.mockito.Mockito.mock(org.springframework.transaction.TransactionExecution.class);
   org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
       new org.springframework.web.context.request.ServletRequestAttributes(request));
   try {
     resolver.beforeBegin(tx);
     expire.run();
     if(publish)assertThatThrownBy(()->resolver.beforeCommit(tx))
         .hasMessage("SEM_CAPABILITY_REQUIRED:ouf.semantic.publish");
     else resolver.beforeCommit(tx);
   } finally {org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();}
 }

 @Test void aTimedDenialAppliesToTheOriginalResourceEvenIfTheRequestMovesOn() throws Exception {
   var request=new MockHttpServletRequest();
   var now=Instant.parse("2026-01-01T10:00:00Z");
   var clock=org.mockito.Mockito.mock(Clock.class);
   org.mockito.Mockito.when(clock.instant()).thenReturn(now);
   var runtime=new LocalAuthorization(clock,Duration.ofHours(1));
   String cap="ouf.semantic.publish";
   var base=TestAuthorization.runtime("human","HUMAN",Set.of(cap)).currentSnapshot().bundle();
   var allow=new Grant("allow",cap,"tenant-a","human",null,null,now,now.plusSeconds(600));
   var deny=new Grant("deny",cap,"tenant-a","human",null,null,now.plusSeconds(2),now.plusSeconds(600),
       new GrantConstraints("DENY",null,"batch","original",null,null,null,null,null,null));
   TestAuthorization.install(runtime,new PolicyBundle("fixture",1,now,base.capabilities(),java.util.List.of(allow,deny)));
   request.setUserPrincipal(TestAuthorization.principal("human","HUMAN",Set.of(cap)));
   request.getServletContext().setAttribute(ServletAuthorization.RUNTIME,runtime);
   request.setAttribute(ServletAuthorization.RESOURCE,new ResourceContext("batch","original","tenant-a",null,null));
   resolver.require(resolver.human(request),cap);
   request.setAttribute(ServletAuthorization.RESOURCE,new ResourceContext("batch","other","tenant-a",null,null));
   org.mockito.Mockito.when(clock.instant()).thenReturn(now.plusSeconds(3));
   assertThat(ServletAuthorization.resolve(request).capabilities()).contains(cap);
   var tx=org.mockito.Mockito.mock(org.springframework.transaction.TransactionExecution.class);
   org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
       new org.springframework.web.context.request.ServletRequestAttributes(request));
   try {
     assertThatThrownBy(()->resolver.beforeCommit(tx)).hasMessage("SEM_CAPABILITY_REQUIRED:"+cap);
   } finally {org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();}
 }

 @Test void revocationAfterAdmissionRollsBackHumanWrites() throws Exception {
   var request=new MockHttpServletRequest();
   TestAuthorization.bind(request,"human","HUMAN",Set.of("ouf.semantic.publish"));
   resolver.require(resolver.human(request),"ouf.semantic.publish");
   var data=org.mockito.Mockito.mock(javax.sql.DataSource.class);
   var connection=org.mockito.Mockito.mock(java.sql.Connection.class);
   org.mockito.Mockito.when(data.getConnection()).thenReturn(connection);
   var manager=new org.springframework.jdbc.datasource.DataSourceTransactionManager(data);
   try(var boot=new org.springframework.context.annotation.AnnotationConfigApplicationContext(
       TrustedActorResolver.class,
       org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizationAutoConfiguration.class)) {
     boot.getBean(org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizers.class)
         .customize(manager);
   }
   var tx=new org.springframework.transaction.support.TransactionTemplate(manager);
   var attributes=new org.springframework.web.context.request.ServletRequestAttributes(request);
   org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(attributes);
   try {
     assertThatThrownBy(()->tx.executeWithoutResult(status ->
         TestAuthorization.bind(request,"human","HUMAN",Set.of("ouf.semantic.review"))))
         .hasMessage("SEM_AUTHORITY_CHANGED");
     org.mockito.Mockito.verify(connection).rollback();
     org.mockito.Mockito.verify(connection,org.mockito.Mockito.never()).commit();
   } finally { org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes(); }
 }
 @Test void rolesAndLegacyContextAloneAreInsufficient(){var r=new MockHttpServletRequest();r.setUserPrincipal(()->"human");r.addUserRole("OUF_HUMAN_USER");r.setAttribute("ouf.authorizationContextRef","legacy");assertThatThrownBy(()->resolver.actor(r)).hasMessage("TRUSTED_PRINCIPAL_REQUIRED");}
}

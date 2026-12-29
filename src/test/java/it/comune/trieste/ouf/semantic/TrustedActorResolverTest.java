package it.comune.trieste.ouf.semantic;
import static org.assertj.core.api.Assertions.*;
import it.comune.trieste.ouf.semantic.api.TrustedActorResolver;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
class TrustedActorResolverTest {
 private final TrustedActorResolver resolver=new TrustedActorResolver();
 @Test void canonicalActorsComeOnlyFromAuthenticatedCommonPrincipal(){for(String type:Set.of("HUMAN","SERVICE","AI_AGENT")){var r=new MockHttpServletRequest();TestAuthorization.bind(r,"subject",type,Set.of("read"));assertThat(resolver.actor(r).type()).isEqualTo(type);}}
 @Test void decisionAndCapabilitiesComeFromLocalPinnedBundle(){var r=new MockHttpServletRequest();TestAuthorization.bind(r,"human","HUMAN",Set.of("ouf.semantic.review"));r.setAttribute("ouf.authorizedCapabilities",Set.of("ouf.semantic.publish"));r.setAttribute("ouf.authorizationContextRef","forged");assertThat(resolver.actor(r).capabilities()).containsExactly("ouf.semantic.review");assertThat(resolver.authorizationDecisionRef(r)).isEqualTo("fixture:1");assertThatThrownBy(()->resolver.require(resolver.actor(r),"ouf.semantic.publish")).hasMessageContaining("SEM_CAPABILITY_REQUIRED");}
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

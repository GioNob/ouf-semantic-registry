package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.api.RowModelApi.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.semantic.application.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;

class RowModelApiTest {
  private final String client = UUID.randomUUID().toString();
  private final String profile = UUID.randomUUID().toString();
  private final RowModelRemote remote = mock(RowModelRemote.class);
  private final RowModelRemoteProperties settings = mock(RowModelRemoteProperties.class);
  private final RowModelApi api = new RowModelApi(remote, settings);

  private MockHttpServletRequest request(String subject, String actor, Set<String> scopes) {
    var request = new MockHttpServletRequest();
    TestAuthorization.bind(request, subject, actor, scopes);
    when(settings.onboardingClient()).thenReturn(client);
    when(settings.tenant()).thenReturn(ServletAuthorization.principal(request).context().tenantId());
    return request;
  }

  @Test void catalogRequiresServiceTenantClientScopeAndFreshPolicy() throws Exception {
    when(remote.catalog(any())).thenAnswer(call -> {
      call.getArgument(0, RowModelRemote.Authority.class).require(null);
      return null;
    });
    api.catalog(request(client, "SERVICE", Set.of(READ)));
    assertThatThrownBy(() -> api.catalog(request(client, "HUMAN", Set.of(READ)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.catalog(request("other", "SERVICE", Set.of(READ)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.catalog(request(client, "SERVICE", Set.of(ASSESS)))).isInstanceOf(SecurityException.class);
    var wrong = request(client, "SERVICE", Set.of(READ));
    when(settings.tenant()).thenReturn(UUID.randomUUID().toString());
    assertThatThrownBy(() -> api.catalog(wrong)).isInstanceOf(SecurityException.class);
    var revoked = request(client, "SERVICE", Set.of(READ));
    revoked.getServletContext().setAttribute(ServletAuthorization.RUNTIME, TestAuthorization.runtime(client, "SERVICE", Set.of()));
    assertThatThrownBy(() -> api.catalog(revoked)).isInstanceOf(SecurityException.class);
  }

  @Test void genericGrantIsInsufficientAndExplicitDenyPrevails() throws Exception {
    when(remote.assess(any(), anyString(), any())).thenAnswer(call -> {
      call.getArgument(2, RowModelRemote.Authority.class).require(profile);
      return new ObjectMapper().createObjectNode();
    });
    assertThatThrownBy(() -> api.assess(request(client, "SERVICE", Set.of(ASSESS)))).isInstanceOf(SecurityException.class);
    api.assess(scoped(profile, false));
    assertThatThrownBy(() -> api.assess(scoped("other", false))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(scoped(profile, true))).isInstanceOf(SecurityException.class);
  }

  @Test void codelistRequiresOwnerScopeAndSpecificSource() throws Exception {
    when(remote.codelist(any(), anyString(), any())).thenAnswer(call -> {
      call.getArgument(2, RowModelRemote.Authority.class).require(profile);
      return new ObjectMapper().createObjectNode();
    });
    api.codelist(scoped(profile, false));
    assertThatThrownBy(() -> api.codelist(request("other", "SERVICE", Set.of(ASSESS)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.codelist(request(client, "SERVICE", Set.of(READ)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.codelist(scoped("other", false))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.codelist(scoped(profile, true))).isInstanceOf(SecurityException.class);
  }

  @Test void recoveryRouteRequiresCsrfEvenForAHuman() throws Exception {
    var repository = SemanticIamSecurityConfiguration.recoveryCsrfTokens();
    var csrf = new org.springframework.security.web.csrf.CsrfFilter(repository);
    csrf.setRequestHandler(new org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler());
    csrf.setRequireCsrfProtectionMatcher(SemanticIamSecurityConfiguration::requiresRecoveryCsrf);
    var request = new MockHttpServletRequest("POST", RowModelRecoveryApi.PATH);
    var response = new org.springframework.mock.web.MockHttpServletResponse();
    csrf.doFilter(request, response, (req, res) -> fail("missing CSRF token"));
    assertThat(response.getStatus()).isEqualTo(403);
    var valid = new MockHttpServletRequest("POST", RowModelRecoveryApi.PATH);
    var token = repository.generateToken(valid);
    valid.setCookies(new jakarta.servlet.http.Cookie("__Host-OUF-SEM-XSRF", token.getToken()));
    valid.addHeader(token.getHeaderName(), token.getToken());
    var chain = new org.springframework.mock.web.MockFilterChain();
    csrf.doFilter(valid, new org.springframework.mock.web.MockHttpServletResponse(), chain);
    assertThat(chain.getRequest()).isSameAs(valid);
  }

  @Test void onlyHumanCanRearmAnEventWithTheExactBody() throws Exception {
    var queue = mock(RowModelOutbox.class);
    var recovery = new RowModelRecoveryApi(queue, settings);
    var event = UUID.randomUUID();
    var payload = new ObjectMapper().createObjectNode().put("eventId", event.toString()).put("reason", "review");
    for (String actor : List.of("SERVICE", "HUMAN")) {
      var req = request(client, actor, Set.of(RowModelRecoveryApi.RETRY));
      req.setRequestURI(RowModelRecoveryApi.PATH);
      req.setContent(payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      assertThat(recovery.retry(req).getStatusCode().value()).isEqualTo(actor.equals("SERVICE") ? 403 : 204);
    }
    verify(queue).renew(eq(event), eq("review"), anyString(), any());
    assertThatIllegalArgumentException().isThrownBy(() -> RowModelOutbox.retryCommand(
        payload.put("attempts", 128).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }

  private MockHttpServletRequest scoped(String resource, boolean deny) throws Exception {
    var request = request(client, "SERVICE", Set.of(ASSESS));
    var runtime = (LocalAuthorization) request.getServletContext().getAttribute(ServletAuthorization.RUNTIME);
    var base = runtime.currentSnapshot().bundle();
    var grant = base.grants().getFirst();
    var grants = new ArrayList<>(base.grants());
    for (String effect : deny ? List.of("ALLOW", "DENY") : List.of("ALLOW")) {
      var constraint = new GrantConstraints(effect, null, "semantic.row-model", resource,
          Map.of(), Set.of(), Set.of(), null, Set.of(), null);
      grants.add(new Grant(effect, ASSESS, grant.tenantId(), client, client, null,
          grant.validFrom(), grant.validUntil(), constraint));
    }
    TestAuthorization.install(runtime, new PolicyBundle(base.bundleId(), base.version() + 1,
        base.publishedAt(), base.capabilities(), grants));
    return request;
  }
}

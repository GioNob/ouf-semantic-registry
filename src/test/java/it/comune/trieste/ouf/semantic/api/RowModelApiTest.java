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
  private final String sourceId = "prisma-gestione";
  private final RowModelRemote remote = mock(RowModelRemote.class);
  private final RowModelRemoteProperties settings = mock(RowModelRemoteProperties.class);
  private final RowModelApi api = new RowModelApi(remote, settings, new RowModelNegotiation(true, List.of()));

  private MockHttpServletRequest request(String subject, String actor, Set<String> scopes) {
    var request = new MockHttpServletRequest();
    TestAuthorization.bind(request, subject, actor, scopes);
    request.setSecure(true);
    request.setAttribute("jakarta.servlet.request.X509Certificate",
        new java.security.cert.X509Certificate[]{mock(java.security.cert.X509Certificate.class)});
    when(settings.onboardingClient()).thenReturn(client);
    when(settings.tenant()).thenReturn(ServletAuthorization.principal(request).context().tenantId());
    return request;
  }

  @Test void catalogRequiresServiceTenantClientScopeAndFreshPolicy() throws Exception {
    var body = request(client, "SERVICE", Set.of(READ));
    body.setMethod("POST");
    body.setContent(new byte[]{' ', ' '});
    assertThatIllegalArgumentException().isThrownBy(() -> api.catalog(body));
    verifyNoInteractions(remote);
    when(remote.catalog(any())).thenAnswer(call -> {
      call.getArgument(0, RowModelRemote.Authority.class).require(null);
      return null;
    });
    var empty = request(client, "SERVICE", Set.of(READ));
    empty.setMethod("POST");
    api.catalog(empty);
    assertThatThrownBy(() -> api.catalog(request(client, "HUMAN", Set.of(READ)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.catalog(request("other", "SERVICE", Set.of(READ)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.catalog(request(client, "SERVICE", Set.of(ASSESS)))).isInstanceOf(SecurityException.class);
    var clear = request(client, "SERVICE", Set.of(READ));
    clear.removeAttribute("jakarta.servlet.request.X509Certificate");
    assertThatThrownBy(() -> api.catalog(clear)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.catalog(request(client, "SERVICE", Set.of(READ, ASSESS))))
        .isInstanceOf(SecurityException.class);
    var wrong = request(client, "SERVICE", Set.of(READ));
    when(settings.tenant()).thenReturn(UUID.randomUUID().toString());
    assertThatThrownBy(() -> api.catalog(wrong)).isInstanceOf(SecurityException.class);
    var revoked = request(client, "SERVICE", Set.of(READ));
    revoked.getServletContext().setAttribute(ServletAuthorization.RUNTIME, TestAuthorization.runtime(client, "SERVICE", Set.of()));
    assertThatThrownBy(() -> api.catalog(revoked)).isInstanceOf(SecurityException.class);
  }

  @Test void genericGrantIsInsufficientAndExplicitDenyPrevails() throws Exception {
    when(remote.assess(any(), anyString(), any())).thenAnswer(call -> {
      call.getArgument(2, RowModelRemote.Authority.class).require(sourceId);
      return new ObjectMapper().createObjectNode();
    });
    assertThatThrownBy(() -> api.assess(request(client, "SERVICE", Set.of(ASSESS)))).isInstanceOf(SecurityException.class);
    api.assess(scoped(sourceId, false));
    assertThatThrownBy(() -> api.assess(request("other", "SERVICE", Set.of(ASSESS)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(request(client, "SERVICE", Set.of(READ)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(scoped("other", false))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(scoped(sourceId, true))).isInstanceOf(SecurityException.class);
  }

  @Test void codelistRequiresOwnerScopeAndSpecificSource() throws Exception {
    when(remote.codelist(any(), anyString(), any())).thenAnswer(call -> {
      call.getArgument(2, RowModelRemote.Authority.class).require(sourceId);
      return new ObjectMapper().createObjectNode();
    });
    api.codelist(scoped(sourceId, false, true));
    assertThatThrownBy(() -> api.codelist(scoped("other", false, true))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.codelist(request("other", "SERVICE", Set.of(ASSESS)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.codelist(request(client, "SERVICE", Set.of(READ)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.codelist(scoped("other", false))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.codelist(scoped(sourceId, true))).isInstanceOf(SecurityException.class);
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
    RowModelRecoveryApi.requireToken(valid);
    valid.addHeader("X-CSRF-TOKEN", token.getToken());
    assertThatThrownBy(() -> RowModelRecoveryApi.requireToken(valid)).isInstanceOf(SecurityException.class);
    valid.removeHeader("X-CSRF-TOKEN");
    valid.addHeader(token.getHeaderName(), token.getToken());
    assertThatThrownBy(() -> RowModelRecoveryApi.requireToken(valid)).isInstanceOf(SecurityException.class);
    valid.removeHeader(token.getHeaderName());
    valid.addHeader(token.getHeaderName(), UUID.randomUUID().toString());
    assertThatThrownBy(() -> RowModelRecoveryApi.requireToken(valid)).isInstanceOf(SecurityException.class);
  }

  @Test void trustedHumanGetIssuesSecureCookieBeforeTheCommand() throws Exception {
    var context = org.springframework.security.core.context.SecurityContextHolder.getContext();
    var principal = TestAuthorization.principal(client, "HUMAN", Set.of(RowModelRecoveryApi.RETRY));
    context.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
        principal, "", List.of()));
    try {
      var req = request(client, "HUMAN", Set.of(RowModelRecoveryApi.RETRY));
      req.setMethod("GET");
      req.setRequestURI("/api/trusted-human/v1/semantic-published-terms");
      var response = new org.springframework.mock.web.MockHttpServletResponse();
      var csrf = new org.springframework.security.web.csrf.CsrfFilter(SemanticIamSecurityConfiguration.recoveryCsrfTokens());
      csrf.setRequestHandler(new org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler());
      var bridge = new SemanticIamSecurityConfiguration.TrustedBearerPrincipalBridgeFilter(true);
      csrf.doFilter(req, response, (r, s) -> bridge.doFilter(r, s, new org.springframework.mock.web.MockFilterChain()));
      // Servlet 6: SameSite is a cookie attribute, serialized by the container (not by the mock header).
      var cookie = response.getCookie("__Host-OUF-SEM-XSRF");
      assertThat(cookie).isNotNull();
      assertThat(cookie.getSecure()).isTrue();
      assertThat(cookie.getPath()).isEqualTo("/");
      assertThat(cookie.getDomain()).isNull();
      assertThat(cookie.getAttribute("SameSite")).isEqualTo("Strict");
      assertThat(req.getSession(false)).isNull();
    } finally {
      org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
  }

  @Test void onlyHumanCanRearmAnEventWithTheExactBody() throws Exception {
    var queue = mock(RowModelOutbox.class);
    var recovery = new RowModelRecoveryApi(queue, settings);
    var event = UUID.randomUUID();
    var payload = new ObjectMapper().createObjectNode().put("eventId", event.toString()).put("reason", "review");
    for (String actor : List.of("SERVICE", "HUMAN")) {
      var req = request(client, actor, Set.of(RowModelRecoveryApi.RETRY));
      req.setRequestURI(RowModelRecoveryApi.PATH);
      req.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL, req.getUserPrincipal());
      assertThat(recovery.retry(req).getStatusCode().value()).isEqualTo(403);
      String token = UUID.randomUUID().toString();
      req.addHeader("X-XSRF-TOKEN", token);
      req.setCookies(new jakarta.servlet.http.Cookie("__Host-OUF-SEM-XSRF", token));
      req.setContent(payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      assertThat(recovery.retry(req).getStatusCode().value()).isEqualTo(actor.equals("SERVICE") ? 403 : 204);
    }
    verify(queue).renew(eq(event), eq("review"), anyString(), any());
    assertThatIllegalArgumentException().isThrownBy(() -> RowModelOutbox.retryCommand(
        payload.put("attempts", 128).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }

  private MockHttpServletRequest scoped(String resource, boolean deny) throws Exception {
    return scoped(resource, deny, false);
  }

  private MockHttpServletRequest scoped(String resource, boolean deny, boolean attribute) throws Exception {
    var request = request(client, "SERVICE", Set.of(ASSESS));
    var runtime = (LocalAuthorization) request.getServletContext().getAttribute(ServletAuthorization.RUNTIME);
    var base = runtime.currentSnapshot().bundle();
    var grant = base.grants().getFirst();
    var grants = new ArrayList<>(base.grants());
    for (String effect : deny ? List.of("ALLOW", "DENY") : List.of("ALLOW")) {
      var constraint = new GrantConstraints(effect, null, "semantic.row-model", attribute ? null : resource,
          attribute ? Map.of("sourceRef", resource) : Map.of(), Set.of(), Set.of(), null, Set.of(), null);
      grants.add(new Grant(effect, ASSESS, grant.tenantId(), client, client, null,
          grant.validFrom(), grant.validUntil(), constraint));
    }
    TestAuthorization.install(runtime, new PolicyBundle(base.bundleId(), base.version() + 1,
        base.publishedAt(), base.capabilities(), grants));
    return request;
  }
}

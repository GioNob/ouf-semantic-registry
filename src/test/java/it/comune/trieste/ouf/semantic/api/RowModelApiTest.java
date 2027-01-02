package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.api.RowModelApi.*;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.semantic.application.*;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;

class RowModelApiTest {
  private final String client = UUID.randomUUID().toString();
  private final String sourceId = UUID.randomUUID().toString();
  private final RowModelRemote remote = mock(RowModelRemote.class);
  private final RowModelRemoteProperties settings = mock(RowModelRemoteProperties.class);
  private final SemanticReadService reads = mock(SemanticReadService.class);
  private final RowModelApi api = new RowModelApi(remote, settings, new RowModelNegotiation(true, List.of()), reads);

  @Test void ownerProofExistsOnlyWithV2AndUsesTheOnboardingReadGrant() throws Exception {
    var service=mock(DiscoveryAssessmentService.class);
    var context=new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withPropertyValues("ouf.iam.enabled=true","ouf.semantic.row-model.enabled=true",
            "ouf.semantic.row-model.remote-enabled=true","ouf.semantic.row-model.v2-enabled=true")
        .withBean(RowModelApi.class,()->api).withBean(DiscoveryAssessmentService.class,()->service)
        .withBean(DiscoveryService.class,()->mock(DiscoveryService.class))
        .withBean(org.springframework.transaction.PlatformTransactionManager.class,
            ()->mock(org.springframework.transaction.PlatformTransactionManager.class))
        .withUserConfiguration(CsvDiscoveryProofApi.class);
    context.run(c->assertThat(c).doesNotHaveBean(CsvDiscoveryProofApi.class));
    context.withPropertyValues("ouf.semantic.csv-external-discovery-v2-enabled=true")
        .run(c->assertThat(c).hasSingleBean(CsvDiscoveryProofApi.class));
    var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders
        .standaloneSetup(new CsvDiscoveryProofApi(api,service)).build();
    var post=org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post("/api/internal/v2/semantic/csv-discovery/proof").contentType("application/json").content("{}");
    for(int variant:List.of(1,2,3,4,5,6)){
      assertThat(mvc.perform(post.with(r->{
        bind(r,variant==2?"other":client,variant==1?"HUMAN":"SERVICE",
            variant==3?Set.of(ASSESS):variant==4?Set.of(READ,ASSESS):Set.of(READ));
        if(variant==5)r.setSecure(false);
        if(variant==6)r.removeAttribute("jakarta.servlet.request.X509Certificate");
        return r;
      })).andReturn().getResponse().getStatus()).isEqualTo(403);
    }
    verify(service,never()).csvProof(any(),any());
    when(service.csvProof(any(),any())).thenReturn("{}".getBytes()).thenThrow(new CsvDiscoveryProof.Wait(108000))
        .thenThrow(new SecurityException())
        .thenThrow(new GovernanceService.Conflict("SEM_ASSESS_BINDING_STALE","ASSESS_AUTHORITY_CHANGED"));
    for(int status:List.of(200,503,403,403)){
      var res=mvc.perform(post.with(r->bind(r,client,"SERVICE",Set.of(READ)))).andReturn().getResponse();
      assertThat(res.getStatus()).isEqualTo(status);
      if(status==503)assertThat(res.getHeader("Retry-After")).isEqualTo("108000");
      if(status==200)assertThat(res.getHeader("Cache-Control")).contains("no-store");
    }
  }

  static Stream<Arguments> proofConflicts(){
    return Stream.of(
        arguments(new RowModelRemote.Stale(),"DISCOVERY_RELEASE_CHANGED"),
        arguments(new GovernanceService.Conflict("SEM_ASSESS_BINDING_STALE"),"DISCOVERY_RELEASE_CHANGED"),
        arguments(new GovernanceService.Conflict("SEM_ASSESS_BINDING_STALE","ASSESS_RECEIPT_EXPIRED"),"ASSESS_RECEIPT_EXPIRED"));
  }

  @ParameterizedTest
  @MethodSource("proofConflicts")
  void proofConflictReturnsOnlyTheActionableCode(RuntimeException failure,String code) throws Exception {
    var service=mock(DiscoveryAssessmentService.class);
    when(service.csvProof(any(),any())).thenThrow(failure);
    var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders
        .standaloneSetup(new CsvDiscoveryProofApi(api,service)).build();
    var post=org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post("/api/internal/v2/semantic/csv-discovery/proof").contentType("application/json").content("{}");
    var response=mvc.perform(post.with(r->bind(r,client,"SERVICE",Set.of(READ)))).andReturn().getResponse();
    assertThat(response.getStatus()).isEqualTo(409);
    var mapper=new ObjectMapper();
    assertThat(mapper.readTree(response.getContentAsByteArray())).isEqualTo(mapper.createObjectNode().put("code",code));
    assertThat(response.getContentType()).startsWith("application/json");
    assertThat(response.getHeader("Cache-Control")).contains("no-store");
    assertThat(response.getHeader("Retry-After")).isNull();
  }

  private MockHttpServletRequest request(String subject, String actor, Set<String> scopes) {
    return bind(new MockHttpServletRequest(), subject, actor, scopes);
  }

  private MockHttpServletRequest bind(MockHttpServletRequest request, String subject, String actor, Set<String> scopes) {
    TestAuthorization.bind(request, subject, actor, scopes);
    if (scopes.contains(ASSESS)) request.setAttribute(RowModelApi.SOURCE, sourceId);
    request.setSecure(true);
    request.setAttribute("jakarta.servlet.request.X509Certificate",
        new java.security.cert.X509Certificate[]{mock(java.security.cert.X509Certificate.class)});
    when(settings.onboardingClient()).thenReturn(client);
    when(settings.tenant()).thenReturn(ServletAuthorization.principal(request).context().tenantId());
    return request;
  }

  static Stream<Arguments> databaseFailures() {
    var timeout = new TransactionTimedOutException("internal");
    var socket = new java.sql.SQLException("internal", "08006", new java.net.SocketTimeoutException());
    var pool = new CannotCreateTransactionException("internal", new java.sql.SQLTransientConnectionException());
    var denied = new java.sql.SQLException("internal", "42501");
    return Stream.of(
        arguments(timeout, 503),
        arguments(new RuntimeException(timeout), 503),
        arguments(new DataAccessResourceFailureException("internal", socket), 503),
        arguments(pool, 503),
        arguments(new RuntimeException(denied), 503),
        arguments(new TransactionTimedOutException("internal", denied), 503),
        arguments(new DataAccessResourceFailureException("internal", new javax.net.ssl.SSLHandshakeException("internal")), 503),
        arguments(new CannotCreateTransactionException("internal", new SecurityException()), 503),
        arguments(new org.springframework.dao.DataIntegrityViolationException("internal"), 500),
        arguments(new TransactionTimedOutException("internal", new java.sql.SQLException("internal", "23505")), 500));
  }

  @ParameterizedTest
  @MethodSource("databaseFailures")
  void databaseFailureBeforeReservationHasNoResponseDetails(RuntimeException failure, int status) throws Exception {
    when(remote.assess(any(), anyString(), any())).thenThrow(failure);
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(api).build();
    var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post("/api/internal/v1/semantic/row-model/assess").contentType("application/json").content("{}")
        .with(req -> bind(req, client, "SERVICE", Set.of(ASSESS)))).andReturn().getResponse();
    verify(remote).assess(any(), anyString(), any());
    assertThat(response.getStatus()).isEqualTo(status);
    assertThat(response.getHeader("Retry-After")).isEqualTo(status == 503 ? "5" : null);
    assertThat(response.getContentAsByteArray()).isEmpty();
  }

  private org.springframework.mock.web.MockHttpServletResponse post(String route) throws Exception {
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(api).build();
    return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post("/api/internal/v1/semantic/row-model/" + route).contentType("application/json").content("{}")
        .accept("application/json")
        .with(req -> bind(req, client, "SERVICE", Set.of(ASSESS)))).andReturn().getResponse();
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(ProposalRefusal.Reason.class)
  void aWrongProposalCarriesOnlyItsCode(ProposalRefusal.Reason reason) throws Exception {
    // The detail never leaves the module, even when it quotes the request.
    var refusal = ProposalRefusalTest.refusal("$.plan.leaves.Codice fiscale", reason);
    when(remote.assess(any(), anyString(), any())).thenThrow(refusal);
    when(remote.codelist(any(), anyString(), any())).thenThrow(refusal);
    for (String route : List.of("assess", "codelist")) {
      var response = post(route);
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(response.getContentType()).isEqualTo("application/problem+json");
      assertThat(new ObjectMapper().readTree(response.getContentAsByteArray()))
          .isEqualTo(new ObjectMapper().createObjectNode().put("code", reason.name()).put("status", 400));
    }
  }

  @Test void aDefectBetweenTheModulesHasNoCode() throws Exception {
    when(remote.assess(any(), anyString(), any())).thenThrow(new IllegalArgumentException("LEAF_COVERAGE"));
    when(remote.codelist(any(), anyString(), any())).thenThrow(new IllegalArgumentException("CODELIST_PAGE"));
    for (String route : List.of("assess", "codelist")) {
      var response = post(route);
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(response.getContentAsByteArray()).isEmpty();
    }
  }

  @Test void aProofVerifiedUnderAnotherPolicyAsksForANewOne() throws Exception {
    when(remote.assess(any(), anyString(), any())).thenThrow(new RowModelRemote.StaleProof());
    when(remote.codelist(any(), anyString(), any())).thenThrow(new RowModelRemote.Stale());
    var response = post("assess");
    assertThat(response.getStatus()).isEqualTo(409);
    assertThat(response.getContentType()).isEqualTo("application/problem+json");
    assertThat(new ObjectMapper().readTree(response.getContentAsByteArray())).isEqualTo(
        new ObjectMapper().createObjectNode().put("code", "SEM_ASSESS_BINDING_STALE").put("status", 409));
    // Any other change starts again from the current base, as before.
    var other = post("codelist");
    assertThat(other.getStatus()).isEqualTo(409);
    assertThat(other.getContentAsByteArray()).isEmpty();
  }

  @Test void anIndexUnderConstructionWaits() throws Exception {
    var building = mock(RowModelCatalog.Temporary.class);
    when(building.retrySeconds()).thenReturn(5L);
    when(remote.codelist(any(), anyString(), any())).thenThrow(building);
    var response = post("codelist");
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader("Retry-After")).isEqualTo("5");
    assertThat(response.getContentAsByteArray()).isEmpty();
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
    var otherToken = scoped(sourceId, false);
    otherToken.setAttribute(RowModelApi.SOURCE, "other");
    assertThatThrownBy(() -> api.assess(otherToken)).isInstanceOf(SecurityException.class);
    otherToken.removeAttribute(RowModelApi.SOURCE);
    assertThatThrownBy(() -> api.assess(otherToken)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(request("other", "SERVICE", Set.of(ASSESS)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(request(client, "SERVICE", Set.of(READ)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(scoped("other", false))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(scoped(sourceId, true))).isInstanceOf(SecurityException.class);
  }

  private MockHttpServletRequest draft(String denied, Map<String,String> attrs) throws Exception {
    var req = request(client, "SERVICE", Set.of(ASSESS));
    req.removeAttribute(SOURCE);
    var runtime = (LocalAuthorization) req.getServletContext().getAttribute(ServletAuthorization.RUNTIME);
    var base = runtime.currentSnapshot().bundle();
    var grant = base.grants().getFirst();
    var grants = new ArrayList<Grant>();
    String id = "csv-draft-v2:" + UUID.nameUUIDFromBytes(grant.tenantId().getBytes(java.nio.charset.StandardCharsets.UTF_8))
        + ":assess";
    grants.add(new Grant(id, ASSESS, grant.tenantId(), null, client, null, grant.validFrom(), grant.validUntil(),
        new GrantConstraints("ALLOW", null, "semantic.row-model", null, attrs, Set.of(), Set.of(), null, Set.of(), null)));
    if (denied != null) grants.add(new Grant("deny", ASSESS, grant.tenantId(), null, client, null,
        grant.validFrom(), grant.validUntil(), new GrantConstraints("DENY", null, "semantic.row-model",
            null, Map.of("sourceRef", denied), Set.of(), Set.of(), null, Set.of(), null)));
    TestAuthorization.install(runtime, new PolicyBundle(base.bundleId(), base.version() + 1,
        base.publishedAt(), base.capabilities(), grants));
    return req;
  }

  private static final Map<String,String> DRAFT = Map.of("sourceMode", "CSV", "sourceState", "DRAFT");

  @Test void busyFirstCsvVerificationRegistersOnlyAuthorizedScopeForHead() throws Exception {
    var config = new RowModelNegotiation(true,List.of(),false,true,List.of(),true);
    var scopes = new HashSet<String>();
    var service = CodelistExchangeTest.pressureFixture(config,scopes);
    var controller = new RowModelApi(service,settings,config,reads);
    var slots = (java.util.concurrent.Semaphore)org.springframework.test.util.ReflectionTestUtils
        .getField(controller,"assessments");
    slots.acquire(2);
    var body = CodelistExchangeTest.V.at("/VERIFY_MIXED/request/body").deepCopy();
    ((com.fasterxml.jackson.databind.node.ObjectNode)body.get("evidence")).put("tenant","tenant-a");
    var scope = CodelistExchangeTest.probeScope(body);
    var denied = draft(body.get("sourceId").asText(),DRAFT);
    denied.setContent(new ObjectMapper().writeValueAsBytes(body));
    assertThatThrownBy(() -> controller.codelist(denied)).isInstanceOf(SecurityException.class);
    assertThat(scopes).isEmpty();
    var allowed = draft(null,DRAFT);
    allowed.setContent(new ObjectMapper().writeValueAsBytes(body));
    assertThatThrownBy(() -> controller.codelist(allowed)).hasMessage("HTTP_429");
    assertThat(slots.availablePermits()).isZero();
    var head = request(client,"SERVICE",Set.of(PROBE));
    assertThat(controller.ready(head,scope,"SOURCE_RATE_LIMITED")).isZero();
    slots.release(2);
    assertThat(controller.ready(head,scope,"SOURCE_RATE_LIMITED")).isEqualTo(7L);
    assertThatThrownBy(() -> controller.ready(request("other","SERVICE",Set.of(PROBE)),scope,
        "SOURCE_RATE_LIMITED")).isInstanceOf(SecurityException.class);
  }

  @Test void singleDraftRuleAllowsTwoSourcesButHonoursDenialAndRevocation() throws Exception {
    var other = UUID.randomUUID().toString();
    var captured = new java.util.concurrent.atomic.AtomicReference<RowModelRemote.Authority>();
    when(remote.assess(any(), anyString(), any())).thenAnswer(call -> {
      var authority = call.getArgument(2, RowModelRemote.Authority.class);
      authority.requireDraft(sourceId);
      captured.set(authority);
      return null;
    });
    when(remote.codelist(any(), anyString(), any())).thenAnswer(call -> {
      call.getArgument(2, RowModelRemote.Authority.class).requireDraft(other);
      return null;
    });
    var req = draft(null, DRAFT);
    api.assess(req);
    var current = captured.get();
    current.requireDraft(other);
    assertThatThrownBy(() -> current.require(sourceId)).isInstanceOf(SecurityException.class);
    var runtime = (LocalAuthorization) req.getServletContext().getAttribute(ServletAuthorization.RUNTIME);
    var worker = deliveryAuthority(runtime, settings, current.actor());
    worker.requireDraft(sourceId);
    var base = runtime.currentSnapshot().bundle();
    TestAuthorization.install(runtime, new PolicyBundle(base.bundleId(), base.version() + 1,
        base.publishedAt(), base.capabilities(), List.of()));
    assertThatThrownBy(() -> current.requireDraft(sourceId)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> worker.requireDraft(sourceId)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(req)).isInstanceOf(SecurityException.class);
    var generic = request(client, "SERVICE", Set.of(ASSESS));
    generic.removeAttribute(SOURCE);
    assertThatThrownBy(() -> api.assess(generic)).isInstanceOf(SecurityException.class);
    var noPolicy = draft(null, DRAFT);
    noPolicy.getServletContext().removeAttribute(ServletAuthorization.RUNTIME);
    assertThatThrownBy(() -> api.assess(noPolicy)).isInstanceOf(SecurityException.class);
    api.codelist(draft(sourceId, DRAFT));
    assertThatThrownBy(() -> api.assess(draft(sourceId, DRAFT))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.codelist(draft(other, DRAFT))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(draft(null, Map.of("sourceMode", "CSV")))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(draft(null, Map.of("sourceState", "DRAFT")))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.assess(scoped(sourceId, false))).isInstanceOf(SecurityException.class);
    var scopedOnly = scoped(sourceId, false);
    scopedOnly.removeAttribute(SOURCE);
    assertThatThrownBy(() -> api.assess(scopedOnly)).isInstanceOf(SecurityException.class);
    var wrong = draft(null, DRAFT);
    wrong.setAttribute(SOURCE, other);
    assertThatThrownBy(() -> api.assess(wrong)).isInstanceOf(SecurityException.class);
  }

  @Test void identicalAttributesOutsideTheThsRuleCannotEnableDrafts() throws Exception {
    var req = draft(null, DRAFT);
    var runtime = (LocalAuthorization) req.getServletContext().getAttribute(ServletAuthorization.RUNTIME);
    var base = runtime.currentSnapshot().bundle();
    var grant = base.grants().getFirst();
    var unrelated = new Grant(UUID.randomUUID().toString(), ASSESS, grant.tenantId(), null, client, null,
        grant.validFrom(), grant.validUntil(), grant.constraints());
    TestAuthorization.install(runtime, new PolicyBundle(base.bundleId(), base.version() + 1,
        base.publishedAt(), base.capabilities(), List.of(unrelated)));
    var worker = deliveryAuthority(runtime, settings, ServletAuthorization.principal(req).context());
    assertThatThrownBy(() -> worker.requireDraft(sourceId)).isInstanceOf(SecurityException.class);
  }

  @Test void invalidPeerOrScopeCannotStartDraftResolution() throws Exception {
    var req = draft(null, DRAFT);
    var chain = (java.security.cert.X509Certificate[]) req.getAttribute("jakarta.servlet.request.X509Certificate");
    doThrow(new java.security.cert.CertificateExpiredException()).when(chain[0]).checkValidity();
    assertThatThrownBy(() -> api.assess(req)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.codelist(request(client, "SERVICE", Set.of(READ, ASSESS)))).isInstanceOf(SecurityException.class);
    verifyNoInteractions(remote);
  }

  @Test void autonomousDeliveryRechecksCurrentServiceAndSourceGrantIncludingDenials() throws Exception {
    for (boolean deny : List.of(false, true)) {
      var req = scoped(sourceId, deny);
      var actor = ServletAuthorization.principal(req).context();
      var runtime = (LocalAuthorization) req.getServletContext().getAttribute(ServletAuthorization.RUNTIME);
      var authority = deliveryAuthority(runtime, settings, actor);
      if (deny) assertThatThrownBy(() -> authority.require(sourceId)).isExactlyInstanceOf(SecurityException.class);
      else authority.require(sourceId);
      assertThatThrownBy(() -> authority.require("other")).isInstanceOf(RowModelRemote.NotPermitted.class);
      when(settings.onboardingClient()).thenReturn("different");
      assertThatThrownBy(() -> deliveryAuthority(runtime, settings, actor)).isInstanceOf(SecurityException.class);
    }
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
  @Test void termsRequiresTheCatalogScopeAndV2() throws Exception {
    var http = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(api).build();
    http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post("/api/internal/v1/semantic/row-model/terms").contentType("application/json").content("{}"))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
    var off = new RowModelApi(remote, settings, new RowModelNegotiation(false, List.of()), reads);
    assertThatThrownBy(() -> off.terms(request(client, "SERVICE", Set.of(READ)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.terms(request(client, "SERVICE", Set.of(ASSESS)))).isInstanceOf(SecurityException.class);
    verifyNoInteractions(remote);
    when(remote.terms(any(), any(), eq(reads))).thenAnswer(call -> {
      call.getArgument(1, RowModelRemote.Authority.class).require(null);
      throw new RowModelRemote.TermNotInRelease();
    });
    var req = request(client, "SERVICE", Set.of(READ));
    assertThatThrownBy(() -> api.terms(req)).isInstanceOf(RowModelRemote.TermNotInRelease.class);
    assertThat(api.missingTerm().getStatusCode().value()).isEqualTo(422);
    assertThat(api.missingTerm().getBody()).containsExactly(entry("code", "SEM_TERM_NOT_IN_RELEASE"));
  }

  @Test void familiesDefaultsTo404AndUsesTermsAuthorityAndMissingTermCode() throws Exception {
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(api).build();
    var post = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post("/api/internal/v1/semantic/row-model/families").contentType("application/json").content("{}");
    assertThat(mvc.perform(post).andReturn().getResponse().getStatus()).isEqualTo(404);
    org.springframework.test.util.ReflectionTestUtils.setField(api, "familiesEnabled", true);
    assertThatThrownBy(() -> api.families(request(client, "HUMAN", Set.of(READ)))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.families(request(UUID.randomUUID().toString(), "SERVICE", Set.of(READ))))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> api.families(request(client, "SERVICE", Set.of(ASSESS)))).isInstanceOf(SecurityException.class);
    verifyNoInteractions(remote);
    when(remote.families(any(), any(), eq(reads))).thenAnswer(call -> {
      call.getArgument(1, RowModelRemote.Authority.class).require(null);
      throw new RowModelRemote.TermNotInRelease();
    });
    var response = mvc.perform(post.with(req -> bind(req, client, "SERVICE", Set.of(READ))))
        .andReturn().getResponse();
    assertThat(response.getStatus()).isEqualTo(422);
    assertThat(response.getContentAsString()).isEqualTo("{\"code\":\"SEM_TERM_NOT_IN_RELEASE\"}");
  }

  @Test void emptyFamilyRootsHaveASpecificBadRequestCode() throws Exception {
    org.springframework.test.util.ReflectionTestUtils.setField(api, "familiesEnabled", true);
    when(remote.families(any(), any(), eq(reads))).thenThrow(new RowModelRemote.InvalidRoots());
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(api).build();
    var post = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post("/api/internal/v1/semantic/row-model/families").contentType("application/json").content("{}");
    var response = mvc.perform(post.with(req -> bind(req, client, "SERVICE", Set.of(READ))))
        .andReturn().getResponse();
    assertThat(response.getStatus()).isEqualTo(400);
    assertThat(response.getContentAsString()).isEqualTo("{\"code\":\"ROW_ROOTS\"}");
  }

  @Test void catalogRejectsIdempotencyHeaderInV2() throws Exception {
    var req = request(client, "SERVICE", Set.of(READ));
    req.addHeader("Idempotency-Key", UUID.randomUUID().toString());
    assertThatIllegalArgumentException().isThrownBy(() -> api.catalog(req));
    verifyNoInteractions(remote);
  }
  @Test void remoteV2ContextWiresTheTermsReader() {
    new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withPropertyValues("ouf.semantic.row-model.enabled=true", "ouf.semantic.row-model.remote-enabled=true",
            "ouf.iam.enabled=true", "ouf.semantic.row-model.v2-enabled=true")
        .withBean(RowModelRemote.class, () -> remote)
        .withBean(RowModelRemoteProperties.class, () -> settings)
        .withBean(RowModelNegotiation.class, () -> new RowModelNegotiation(true, List.of()))
        .withBean(SemanticReadService.class, () -> reads)
        .withUserConfiguration(RowModelApi.class)
        .run(ctx -> assertThat(ctx).hasSingleBean(RowModelApi.class));
  }
}

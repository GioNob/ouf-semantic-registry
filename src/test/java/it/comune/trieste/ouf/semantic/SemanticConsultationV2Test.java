package it.comune.trieste.ouf.semantic;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.semantic.api.*;
import it.comune.trieste.ouf.semantic.application.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

class SemanticConsultationV2Test {
  private static final String ORDINARY = "semantic-read-owner", CSV = "semantic-row-model-read-owner";
  private static final String GET = "ouf.semantic.consultation.read", READ = "ouf.semantic.read";
  private static final String PATH = "/api/internal/v1/semantic/consultation/get";
  private final SemanticConsultationTest fixture = new SemanticConsultationTest();
  private final SemanticReadService reads = mock(SemanticReadService.class);
  private final RowModelPins pins = mock(RowModelPins.class);
  private final UUID set = UUID.randomUUID(), revision = UUID.randomUUID();
  private final String id = "urn:fixture:term";
  private final RowModelCatalog.View release = new RowModelCatalog.View(
      new RowModelCatalog.Catalog("1", set, "hash"), "generation");
  private final Map<String,Object> detail = Map.of("semantic_id", id, "revision_id", revision,
      "publication_set_id", set, "description", Map.of("it", "descrizione"),
      "definition", Map.of("domainRefs", List.of("urn:domain")), "rdf_snapshot", Map.of("partial", false));
  private SemanticReadDelegation receipts;
  private SemanticConsultationApi api;
  private boolean deny, noGrant;
  private MockHttpServletRequest req;
  private final PolicyClock clock = new PolicyClock();

  /** The policy becomes stale right after the given number of freshness checks. */
  private static final class PolicyClock extends Clock {
    int reads, limit = Integer.MAX_VALUE;
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() {
      return Instant.now().plusSeconds(++reads > limit ? 7200 : 0);
    }
  }

  @BeforeEach void setup(@TempDir java.nio.file.Path tmp) throws Exception {
    fixture.tmp = tmp;
    receipts = fixture.verifier();
    ReflectionTestUtils.setField(receipts, "pins", pins);
    api = new SemanticConsultationApi(receipts, reads, fixture.json);
    when(pins.current("tenant-a")).thenReturn(release);
    when(reads.resolve(id, revision, set)).thenReturn(detail);
    when(reads.resolve(id, null, set)).thenReturn(Map.of("artifact_type", "DATATYPE", "definitionSha256", "digest"));
    when(reads.exact(id, revision, set)).thenReturn(
        new SemanticReadService.ExactPublication(id, "1.0", revision, set, "PROPERTY", "ACTIVE"));
  }

  private byte[] getBody(UUID rev) throws Exception {
    var args = new LinkedHashMap<String,Object>();
    args.put("semanticId", id);
    args.put("publicationSetId", set);
    if (rev != null) args.put("revisionId", rev);
    return fixture.json.writeValueAsBytes(Map.of("CapabilityID", GET, "GatewayBindingRef", "capability://"+GET,
        "Owner", "semantic", "OperationClass", "READ", "Arguments", args, "MaxResultBytes", 262144));
  }

  private byte[] get(String purpose, String scope, String policyScope, boolean secure, UUID rev) throws Exception {
    byte[] body = getBody(rev);
    var claims = fixture.receipt(body);
    claims.put("purpose", purpose);
    claims.put("path", PATH);
    claims.put("capability", GET);
    claims.put("scope", scope);
    req = new MockHttpServletRequest("POST", PATH);
    req.setScheme(secure ? "https" : "http");
    req.setSecure(secure);
    if (secure) req.setAttribute("jakarta.servlet.request.cipher_suite", "TLS_AES_128_GCM_SHA256");
    req.addHeader("X-Forwarded-Proto", secure ? "http" : "https");
    req.addHeader("X-OUF-Semantic-Read-Receipt", fixture.sign(claims));
    var runtime = new LocalAuthorization(clock, Duration.ofHours(1));
    int limit = clock.limit;
    clock.limit = Integer.MAX_VALUE;
    var now = Instant.now();
    var descriptor = new CapabilityDescriptor(GET, "READ", policyScope, Set.of(PrincipalContext.ActorType.HUMAN));
    var grant = new Grant("read", GET, "tenant-a", "reader", null, null, now.minusSeconds(60), now.plusSeconds(600));
    var grants = new ArrayList<>(List.of(grant));
    if (noGrant) grants.clear();
    if (deny) grants.add(new Grant("deny", GET, "tenant-a", "reader", null, null, grant.validFrom(), grant.validUntil(),
        new GrantConstraints("DENY", null, "semantic.validation", null, Map.of(), null, null, null, null, null)));
    TestAuthorization.install(runtime, new PolicyBundle("fixture", 1, now, List.of(descriptor), grants));
    req.getServletContext().setAttribute(ServletAuthorization.RUNTIME, runtime);
    clock.reads = 0;
    clock.limit = limit;
    Object result = api.get(body, req);
    assertThat(ServletAuthorization.principal(req).context().scopes()).containsExactlyInAnyOrder(scope.split(" "));
    return fixture.json.writeValueAsBytes(result);
  }

  @ParameterizedTest
  @ValueSource(strings = {ORDINARY, CSV})
  void policyExpiredAfterResolutionIsDenied(String purpose) throws Exception {
    for (String scope : List.of(GET, READ+" "+GET)) {
      get(purpose, scope, READ, false, revision);
      var runtime = (LocalAuthorization) req.getServletContext().getAttribute(ServletAuthorization.RUNTIME);
      var other = new MockHttpServletRequest("POST", PATH);
      other.getServletContext().setAttribute(ServletAuthorization.RUNTIME, runtime);
      other.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL, ServletAuthorization.principal(req));
      clock.reads = 0;
      ServletAuthorization.resolve(other);
      clock.limit = clock.reads;
      assertThatThrownBy(() -> get(purpose, scope, READ, false, revision)).isInstanceOf(SecurityException.class);
      clock.limit = Integer.MAX_VALUE;
    }
  }

  static List<Arguments> cases() {
    var cases = new ArrayList<Arguments>();
    var flags = List.of(false, true);
    for (String purpose : List.of(ORDINARY, CSV, "unknown"))
      for (boolean v2 : flags)
        for (String scope : List.of(READ, GET, READ+" "+GET, "ouf.semantic.search"))
          for (boolean revision : flags)
            for (boolean current : flags)
              for (boolean https : flags)
                cases.add(Arguments.of(purpose, v2, scope, revision, current, https));
    return cases;
  }

  @ParameterizedTest(name = "{0}, v2={1}, scope={2}, revision={3}, current={4}, https={5}")
  @MethodSource("cases")
  void getMatrix(String purpose, boolean v2, String scope, boolean hasRevision, boolean current, boolean https)
      throws Exception {
    if (!v2) ReflectionTestUtils.setField(receipts, "pins", null);
    if (!current) when(pins.current("tenant-a")).thenReturn(new RowModelCatalog.View(
        new RowModelCatalog.Catalog("2", UUID.randomUUID(), "other"), "generation"));
    UUID rev = hasRevision ? revision : null;
    var scopes = List.of(scope.split(" "));
    if (ORDINARY.equals(purpose) && (scopes.contains(READ) || v2 && scopes.contains(GET))) {
      var expected = hasRevision ? detail : Map.of("artifact_type", "DATATYPE", "definitionSha256", "digest");
      assertThat(get(purpose, scope, READ, https, rev)).isEqualTo(fixture.json.writeValueAsBytes(expected));
      verify(reads).resolve(id, rev, set);
      verifyNoInteractions(pins);
    } else if (CSV.equals(purpose) && v2 && scopes.contains(GET)) {
      if (!current) {
        assertThatThrownBy(() -> get(purpose, scope, READ, https, rev)).isInstanceOf(NoSuchElementException.class);
        verify(pins).current("tenant-a");
      } else if (!hasRevision) {
        assertThatThrownBy(() -> get(purpose, scope, READ, https, rev)).isInstanceOf(IllegalArgumentException.class);
        verify(pins).current("tenant-a");
      } else {
        var expected = Map.of("semanticId", id, "semanticVersion", "1.0", "revisionId", revision,
            "publicationSetId", set, "artifactType", "PROPERTY", "status", "ACTIVE");
        assertThat(fixture.json.readTree(get(purpose, scope, READ, https, rev))).isEqualTo(fixture.json.valueToTree(expected));
        var order = inOrder(pins, reads);
        order.verify(pins).current("tenant-a");
        order.verify(reads).exact(id, revision, set);
        order.verify(pins).current("tenant-a");
      }
    } else {
      assertThatThrownBy(() -> get(purpose, scope, READ, https, rev)).isInstanceOf(SecurityException.class);
    }
    verifyNoMoreInteractions(reads, pins);
  }

  @Test void generationChangeOrInactiveMemberCannotReturnCsvEvidence() {
    when(pins.current("tenant-a")).thenReturn(release, new RowModelCatalog.View(release.catalog(), "changed"));
    assertThatThrownBy(() -> get(CSV, GET, GET, true, revision)).isInstanceOf(NoSuchElementException.class);
    verify(pins, times(2)).current("tenant-a");
    when(pins.current("tenant-a")).thenReturn(release);
    when(reads.exact(id, revision, set)).thenThrow(new NoSuchElementException());
    assertThatThrownBy(() -> get(CSV, GET, GET, false, revision)).isInstanceOf(NoSuchElementException.class);
    verify(reads, never()).resolve(any(), any(), any());
  }

  @ParameterizedTest
  @CsvSource({ORDINARY+","+READ+","+GET, ORDINARY+","+GET+","+READ, CSV+","+GET+","+READ})
  void decisionUsesTheSignedPrincipalEvenForAnAlias(String purpose, String scope, String required) throws Exception {
    try (var policy = mockStatic(AuthorizationPolicy.class, CALLS_REAL_METHODS)) {
      get(purpose, scope+" "+fixture.cap, required, false, revision);
      var signed = ServletAuthorization.principal(req).context();
      policy.verify(() -> AuthorizationPolicy.evaluate(any(), same(signed),
          argThat(r -> "semantic.validation".equals(r.resourceType())), eq(GET), eq("READ"), any()));
      assertThat(ServletAuthorization.resolve(req).snapshot().bundle().capabilities().getFirst().requiredScope())
          .isEqualTo(required);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {ORDINARY, CSV})
  void scopeCompatibilityRequiresAGrantAndRejectsOtherDescriptors(String purpose) {
    assertThatThrownBy(() -> get(purpose, GET+" "+fixture.cap, fixture.cap, true, revision))
        .isInstanceOf(SecurityException.class);
    noGrant = true;
    assertThatThrownBy(() -> get(purpose, GET, READ, true, revision)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(pins, reads);
  }

  @Test void scopeCompatibilityPreservesExplicitDenials() {
    deny = true;
    assertThatThrownBy(() -> get(ORDINARY, READ, GET, false, revision)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> get(ORDINARY, GET, READ, true, revision)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> get(CSV, GET, READ, true, revision)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(pins, reads);
  }

  @ParameterizedTest
  @ValueSource(strings = {ORDINARY, CSV})
  void changingPurposeRequiresANewSignature(String purpose) throws Exception {
    byte[] body = getBody(revision);
    var claims = fixture.receipt(body);
    claims.put("capability", GET);
    claims.put("path", PATH);
    claims.put("scope", READ+" "+GET);
    claims.put("purpose", purpose);
    String proof = fixture.sign(claims);
    assertThat(receipts.verify(proof, PATH, GET, body).subjectId()).isEqualTo("reader");
    claims.put("purpose", ORDINARY.equals(purpose) ? CSV : ORDINARY);
    String payload = fixture.sign(claims).split("\\.")[0];
    String tampered = payload + proof.substring(proof.indexOf('.'));
    assertThatThrownBy(() -> receipts.verify(tampered, PATH, GET, body)).isInstanceOf(SecurityException.class);
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void searchRoutesOnlyAcceptOrdinarySearchReceipts(boolean v2, boolean https) throws Exception {
    if (!v2) ReflectionTestUtils.setField(receipts, "pins", null);
    var batch = fixture.new Batch();
    batch.setup();
    var batchApi = new PublishedBatchApi(receipts, batch.service, fixture.json, 64, 8, 65536, 262144);
    for (boolean many : List.of(false, true)) {
      String path = many ? batch.batchPath : fixture.path, cap = many ? batch.batchCap : fixture.cap;
      byte[] raw = many ? fixture.json.writeValueAsBytes(batch.envelope()) : fixture.body(Map.of("q", "term"));
      var claims = fixture.receipt(raw);
      claims.put("path", path);
      claims.put("capability", cap);
      for (String purpose : List.of(CSV, "unknown", ORDINARY)) {
        claims.put("purpose", purpose);
        for (String scope : List.of(GET+" "+READ, GET+" "+READ+" "+fixture.cap)) {
          claims.put("scope", scope);
          var request = new MockHttpServletRequest("POST", path);
          request.setSecure(https);
          request.setScheme(https ? "https" : "http");
          request.addHeader("X-OUF-Semantic-Read-Receipt", fixture.sign(claims));
          request.getServletContext().setAttribute(ServletAuthorization.RUNTIME, batch.owner);
          boolean allowed = ORDINARY.equals(purpose) && List.of(scope.split(" ")).contains(fixture.cap);
          if (many) {
            request.setContent(raw);
            assertThat(batchApi.search(request).getStatusCode().value()).isEqualTo(allowed ? 200 : 403);
          } else if (allowed) api.search(raw, request);
          else assertThatThrownBy(() -> api.search(raw, request)).isInstanceOf(SecurityException.class);
        }
      }
      for (String purpose : List.of(ORDINARY, CSV)) {
        claims.put("purpose", purpose);
        claims.put("capability", GET);
        assertThatThrownBy(() -> receipts.verify(fixture.sign(claims), path, GET, raw)).isInstanceOf(SecurityException.class);
        claims.put("capability", cap);
        claims.put("path", PATH);
        assertThatThrownBy(() -> receipts.verify(fixture.sign(claims), PATH, cap, raw)).isInstanceOf(SecurityException.class);
        claims.put("path", path);
      }
    }
    // The search always carries the reader's permissions on each artifact.
    verify(reads).search(eq("term"), eq("ACTIVE"), eq(20), isNull(), isNull(), isNull(), isNull(), notNull());
    verify(batch.service).search(anyList(), eq(1), any());
    verifyNoInteractions(pins);
  }
}

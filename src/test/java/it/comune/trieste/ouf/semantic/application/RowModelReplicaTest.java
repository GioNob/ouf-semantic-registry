package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.schema-gov.enabled=false"})
class RowModelReplicaTest {
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  private static final Instant START = Instant.parse("2026-12-01T10:00:00Z");
  private final List<Long> offsets = new ArrayList<>();
  final List<Integer> limits = new ArrayList<>();
  private final RowModelGateway owner = mock(RowModelGateway.class);

  @BeforeEach void checkBeforeDispatch() {
    doCallRealMethod().when(owner).pin(any(), anyInt(), any(), anyBoolean());
    doCallRealMethod().when(owner).csvEvidence(any(), any());
    doCallRealMethod().when(owner).attest(any(), any());
  }
  private SecretKey key;
  private RowModelNegotiation negotiation;
  private RowModelNegotiation.Source source;
  private String tenant, scope;
  private byte[] command;
  private boolean interruptEvidence = true;

  @BeforeAll static void inventory() throws Exception {
    RowModelV2Test.verifyInventoryBeforeBuildingIndex();
  }

  private SecretKey generate() throws Exception {
    var generator = KeyGenerator.getInstance("AES");
    generator.init(256);
    return generator.generateKey();
  }

  @BeforeEach void setup() throws Exception {
    key = generate();
    var vector = RowModelV2Test.vector("casi-riferimento/esclusione");
    var basis = (ObjectNode) vector.get("model");
    basis.remove("result");
    tenant = basis.get("tenant").asText();
    var ref = basis.at("/source/unitProfileRef");
    source = new RowModelNegotiation.Source(basis.at("/source/sourceId").asText(),
        UUID.fromString(ref.get("profileId").asText()), ref.get("profileVersion").asInt(),
        ref.get("unitRef").asText(), ref.get("schemaHash").asText(), hash(basis.get("source")),
        List.of(V2, "ouf.mapping-bundle.v1", "ouf.lot-outcome.v1"), List.of(), List.of(), List.of());
    negotiation = new RowModelNegotiation(true, List.of(source));
    var request = JSON.createObjectNode().put("practiceRef", UUID.randomUUID().toString()).put("expectedVersion", 3);
    request.set("analysisId", basis.get("analysisId"));
    scope = hash(request.deepCopy().put("tenant", tenant));
    request.set("basis", basis);
    command = canonical(request).getBytes(UTF_8);
    var rows = RowModelV2Test.evidenceRows(vector.at("/input/csv").asText(), basis.get("source"));
    when(owner.csvEvidence(any())).thenAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      var page = read(call.getArgument(0, byte[].class));
      assertThat(page.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
          "practiceRef", "analysisId", "expectedVersion", "profileHash", "offset", "limit");
      assertThat(page.path("profileHash").asText()).isEqualTo(source.profileHash());
      limits.add(page.path("limit").asInt());
      int i = page.get("offset").asInt();
      offsets.add((long) i);
      if (interruptEvidence && offsets.size() == 2) throw new RowModelGateway.Unavailable(Duration.ofHours(5));
      var reply = RowModelV2Test.evidencePage(basis, rows, page);
      var raw = canonical(reply).getBytes(UTF_8);
      // Exercise exactly 2 MiB of valid transport, with JSON whitespace.
      if (i == 1) {
        var padded = Arrays.copyOf(raw, RowModelRemote.LIMIT);
        Arrays.fill(padded, raw.length, padded.length, (byte) ' ');
        return padded;
      }
      return raw;
    });
    when(owner.attest(any())).thenAnswer(call -> {
      var posted = read(call.getArgument(0, byte[].class));
      assertThat(posted.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
          "practiceRef", "analysisId", "expectedVersion", "model", "manifest", "generation");
      assertThat(posted.at("/model/result/status").asText()).isEqualTo("PASS");
      assertThat(posted.at("/model/result/rules").findValuesAsText("code")).contains("EXCLUSION_REASON");
      assertThat(count()).isZero();
      var ack = JSON.createObjectNode().put("version", 4).put("state", "PASS").put("receiptRef", UUID.randomUUID().toString());
      ack.putObject("next").put("contract", "ouf.next-step.v1").put("action", "DONE")
          .put("reasonCode", "ROW_MODEL_RECORDED").put("outcome", "SUCCEEDED").put("userMessage", "Registrata");
      return canonical(ack).getBytes(UTF_8);
    });
  }

  @AfterEach void cleanup() {
    var practice = hash(JSON.createArrayNode().add(tenant).add(read(command).get("practiceRef")));
    for (long version : List.of(3L, 5L, 6L, 7L, 8L)) db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?",
        hash(JSON.createArrayNode().add(practice).add(version)));
    db.update("delete from ouf_sem.row_model_csv_review where practice_hash=?", practice);
    db.update("delete from ouf_sem.row_model_pin_locator where tenant_id=? and profile_id=?", tenant, source.profileId());
    db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?", scope);
  }

  private int count() {
    return db.queryForObject("select count(*) from ouf_sem.row_model_csv_checkpoint where scope_hash=?", Integer.class, scope);
  }

  private RowModelRemote replica(SecretKey secret, long seconds) {
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(RowModelV2Test.release);
    var store = new RowModelCsvStore(db, tx, secret, Clock.fixed(START.plusSeconds(seconds), ZoneOffset.UTC));
    return new RowModelRemote(catalog, owner, negotiation, new RowModelProofs(db), store);
  }

  private ObjectNode pin() {
    var basis = read(command).path("basis");
    var pin = JSON.createObjectNode().put("tenant", tenant).put("sourceId", source.sourceId())
        .put("practiceRef", read(command).path("practiceRef").asText()).put("assetId", UUID.randomUUID().toString())
        .put("profileHash", source.profileHash()).put("fileHash", basis.at("/source/observed/fileHash").asText())
        .put("generation", RowModelV2Test.release.view().generation()).put("version", 1)
        .put("state", "ACTIVE").put("eligibleFrom", START.toString());
    pin.set("contracts", JSON.valueToTree(source.contracts()));
    pin.set("unitProfileRef", basis.at("/source/unitProfileRef"));
    pin.set("catalog", basis.get("catalog"));
    for (String name : List.of("classifications", "sharedLists", "points")) pin.putArray(name);
    return pin;
  }

  private RowModelRemote dynamic(long elapsed) {
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(RowModelV2Test.release);
    return dynamic(elapsed, catalog);
  }

  private RowModelRemote dynamic(long elapsed, RowModelCatalog catalog) {
    return dynamic(elapsed, catalog, RowModelLimits.CONTRACT);
  }

  private RowModelRemote dynamic(long elapsed, RowModelCatalog catalog, RowModelLimits allowed) {
    var clock = Clock.fixed(START.plusSeconds(elapsed), ZoneOffset.UTC);
    return new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of()), new RowModelProofs(db),
        new RowModelCsvStore(db, tx, key, clock), new RowModelPins(tenant, catalog, owner, db, clock, allowed));
  }

  /** A new version, or another setting, must find the verification again and read only what is missing. */
  @Test void theLengthOfAPageDoesNotRestartAnOpenVerification() {
    doReturn(canonical(pin()).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(RowModelV2Test.release);
    assertThatThrownBy(() -> dynamic(0, catalog, new RowModelLimits(10_000, 512, 2_000_000, 512))
        .assess(command, tenant, this::grant)).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(dynamic(18_001, catalog).assess(command, tenant, this::grant).path("state").asText()).isEqualTo("PASS");
    assertThat(offsets).containsExactly(0L, 1L, 1L);
    assertThat(limits).containsExactly(512, 512, 8192);
    verify(owner).attest(any());
  }

  static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> deliveryOrders() {
    long seed = Long.getLong("csv.seed", 10804L);
    System.out.println("CSV checkpoint seed=" + seed);
    var orders = new ArrayList<org.junit.jupiter.params.provider.Arguments>();
    for (boolean advance : List.of(false, true))
      for (boolean revoke : List.of(false, true))
        orders.add(org.junit.jupiter.params.provider.Arguments.of(advance, revoke));
    Collections.shuffle(orders, new Random(seed));
    return orders.stream();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.MethodSource("deliveryOrders")
  void lostBlockedReceiptAndSuccessorAcrossReplicas(boolean advanceFirst, boolean revoke) {
    interruptEvidence = false;
    var current = pin();
    doReturn(canonical(current).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    doReturn(new byte[0]).when(owner).csvEvidence(any());
    var practice = hash(JSON.createArrayNode().add(tenant).add(read(command).get("practiceRef")));
    var actor = new it.comune.trieste.ouf.authorization.PrincipalContext("subject", tenant,
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE, "owner", "acr", "issuer", "audience",
        Set.of("ouf.semantic.row-model.assess"));
    var authority = new RowModelRemote.Authority() {
      public void require(String id) { grant(id); }
      public it.comune.trieste.ouf.authorization.PrincipalContext actor() { return actor; }
    };
    var received = new HashMap<Integer, byte[]>();
    var receipts = new HashMap<Integer, UUID>();
    doAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      var bytes = call.getArgument(0, byte[].class);
      var posted = read(bytes);
      int version = posted.get("expectedVersion").intValue();
      assertThat(posted.at("/model/result/status").asText()).isEqualTo("BLOCKED");
      var prior = received.putIfAbsent(version, bytes);
      var receipt = receipts.computeIfAbsent(version, ignored -> UUID.randomUUID());
      if (prior != null) assertThat(bytes).isEqualTo(prior);
      if (version == 3 && prior == null) throw new RowModelGateway.Unavailable(Duration.ofHours(5));
      var ack = JSON.createObjectNode().put("version", version+1).put("state", "BLOCKED").put("receiptRef", receipt.toString());
      ack.putObject("next").put("contract", "ouf.next-step.v1").put("action", "DONE")
          .put("reasonCode", "ROW_MODEL_RECORDED").put("outcome", "SUCCEEDED").put("userMessage", "Registrata");
      return canonical(ack).getBytes(UTF_8);
    }).when(owner).attest(any());
    assertThatThrownBy(() -> dynamic(0).assess(command, tenant, authority)).isInstanceOf(RowModelGateway.Unavailable.class);
    var next = read(command).put("expectedVersion", 5);
    ((ObjectNode) next.path("basis")).put("revision", 3);
    var replica = dynamic(18001);
    var sibling = dynamic(18001);
    Runnable admit = () -> assertThat(replica.assess(canonical(next).getBytes(UTF_8), tenant, authority)
        .path("version").asInt()).isEqualTo(6);
    Runnable recover = () -> sibling.deliverPending(saved -> {
      assertThat(saved).isEqualTo(actor);
      return id -> {
        grant(id);
        if (revoke) throw new SecurityException();
      };
    });
    dynamic(17999).deliverPending(saved -> { throw new AssertionError("early"); });
    if (advanceFirst) {
      admit.run();
      // A stale HTTP replay cannot consume the historical worker's attempt.
      assertThatThrownBy(() -> replica.assess(command, tenant, authority)).isInstanceOf(RowModelRemote.Stale.class);
      assertThat(db.queryForObject("""
          select attempt from ouf_sem.row_model_csv_status where practice_hash=? and expected_version=3
          """, Integer.class, practice)).isOne();
    }
    if (revoke) assertThatThrownBy(recover::run).isInstanceOf(SecurityException.class);
    else recover.run();
    if (!advanceFirst) admit.run();
    replica.deliverPending(saved -> { throw new AssertionError("duplicate"); });
    assertThat(db.queryForList("""
        select phase from ouf_sem.row_model_csv_status where practice_hash=? order by expected_version
        """, String.class, practice)).containsExactly(revoke ? "RECONCILE" : "ACKED", "ACKED");
    for (int version : revoke ? List.of(5) : List.of(3, 5))
      assertThat(db.queryForObject("""
          select receipt->>'receiptRef' from ouf_sem.row_model_csv_review where practice_hash=? and expected_version=?
          """, String.class, practice, version)).isEqualTo(receipts.get(version).toString());
    verify(owner, times(2)).csvEvidence(any());
    verify(owner, times(revoke ? 2 : 3)).attest(any());
  }

  private String dynamicScope() {
    var practice = hash(JSON.createArrayNode().add(tenant).add(read(command).get("practiceRef")));
    return hash(JSON.createArrayNode().add(practice).add(3));
  }

  @Test void authorizedReceiptIsAccessibleAtCapacityAndAfterCrashDuringReplay() {
    interruptEvidence = false;
    var current = pin();
    doReturn(canonical(current).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    var receipt = dynamic(0).assess(command, tenant, this::grant);
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(RowModelV2Test.release, RowModelV2Test.release)
        .thenThrow(new AssertionError("replica stopped"));
    assertThatThrownBy(() -> dynamic(1, catalog).assess(command, tenant, this::grant))
        .isInstanceOf(AssertionError.class).hasMessage("replica stopped");
    assertThat(db.queryForObject("""
        select count(*) from ouf_sem.row_model_csv_status
        where scope_hash=? and phase='ACKED' and checkpoint is null
        """, Integer.class, dynamicScope())).isOne();
    var slots = new RowModelCsvStore(db, tx, key, Clock.fixed(START.plusSeconds(86401), ZoneOffset.UTC));
    slots.expire();
    try {
      for (int i = 0; i < 32; i++) slots.open(scope + i, "other");
      assertThat(db.queryForObject("""
          select count(*) from ouf_sem.row_model_csv_status where scope_hash like ? and checkpoint='READING'
          """, Integer.class, scope + "%")).isEqualTo(32);
      assertThat(dynamic(86402).assess(command, tenant, this::grant)).isEqualTo(receipt);
      assertThatThrownBy(() -> dynamic(86403).assess(command, tenant, id -> { throw new SecurityException(); }))
          .isInstanceOf(SecurityException.class);
      doReturn(canonical(current.put("version", 2)).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
      assertThatThrownBy(() -> dynamic(86404).assess(command, tenant, this::grant)).isInstanceOf(RowModelRemote.Stale.class);
      verify(owner).attest(any());
      verify(owner, times(2)).csvEvidence(any());
    } finally {
      for (int i = 0; i < 32; i++)
        db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?", scope + i);
    }
  }

  @Test void firstCatalogCheckAfterAdmissionPausesAVisibleReviewBeforePageZero() {
    doReturn(canonical(pin()).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenAnswer(call -> {
      if (db.queryForObject("select count(*) from ouf_sem.row_model_csv_checkpoint where scope_hash=?",
          Integer.class, dynamicScope()) > 0) throw new RowModelCatalog.Temporary();
      return RowModelV2Test.release;
    });
    assertThatThrownBy(() -> dynamic(0, catalog).assess(command, tenant, this::grant))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(db.queryForObject("""
        select s.phase || '/' || s.attempt || '/' || r.pin_version || '/' || c.page_count
        from ouf_sem.row_model_csv_status s join ouf_sem.row_model_csv_review r using(scope_hash)
        join ouf_sem.row_model_csv_checkpoint c using(scope_hash) where scope_hash=?
        """, String.class, dynamicScope())).isEqualTo("PAUSED/1/1/0");
    verify(owner, never()).csvEvidence(any());
    interruptEvidence = false;
    assertThat(dynamic(18000).assess(command, tenant, this::grant).path("state").asText()).isEqualTo("PASS");
  }

  @Test void competingPinAdvanceBetweenValidationAndAdmissionLeavesNeitherHeadNorLease() throws Exception {
    var current = pin();
    doReturn(canonical(current).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    var clock = Clock.fixed(START, ZoneOffset.UTC);
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(RowModelV2Test.release);
    var pins = spy(new RowModelPins(tenant, catalog, owner, db, clock));
    var sibling = new RowModelPins(tenant, catalog, owner, db, clock);
    var remote = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of()), new RowModelProofs(db),
        new RowModelCsvStore(db, tx, key, clock), pins);
    try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
      doAnswer(call -> {
        call.callRealMethod();
        doReturn(canonical(current.put("version", 2)).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
        pool.submit(() -> sibling.model(read(command), RowModelV2Test.release, this::grant))
            .get(10, java.util.concurrent.TimeUnit.SECONDS);
        return null;
      }).when(pins).requireHead(hash(current));
      assertThatThrownBy(() -> remote.assess(command, tenant, this::grant)).isInstanceOf(RowModelRemote.Stale.class);
    }
    for (String table : List.of("row_model_csv_checkpoint", "row_model_csv_review"))
      assertThat(db.queryForObject("select count(*) from ouf_sem." + table + " where scope_hash=?",
          Integer.class, dynamicScope())).isZero();
    verify(owner, never()).csvEvidence(any());
    interruptEvidence = false;
    dynamic(1).assess(command, tenant, this::grant);
    assertThat(db.queryForObject("select pin_version from ouf_sem.row_model_csv_review where scope_hash=?",
        Long.class, dynamicScope())).isEqualTo(2L);
  }

  @Test void httpPinRenewalLossAfterPauseLeavesOriginalPrefixAndBudgetUntilResume() throws Exception {
    var http = new RowModelV2Test.AssessmentHttp(tenant);
    var current = canonical(pin()).getBytes(UTF_8);
    doReturn(current).when(owner).pin(source.profileId(), 1);
    Map<String,Object> paused = null;
    for (long elapsed : List.of(0L, 18000L, 18010L)) {
      if (elapsed == 18000) {
        doAnswer(call -> {
          if (call.getArgument(3, Boolean.class)) throw new RowModelGateway.Unavailable(Duration.ofSeconds(10));
          throw new RowModelGateway.Rejected();
        }).when(owner).pin(any(), anyInt(), any(), anyBoolean());
      } else if (elapsed == 18010) doCallRealMethod().when(owner).pin(any(), anyInt(), any(), anyBoolean());
      var response = http.post(dynamic(elapsed), command);
      if (elapsed == 18010) {
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(read(response.getContentAsByteArray()).path("state").asText()).isEqualTo("PASS");
      } else {
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo(elapsed == 0 ? "18000" : "10");
        var checkpoint = db.queryForMap("""
            select session_id,attempt,next_at,deadline,next_offset from ouf_sem.row_model_csv_checkpoint
            where scope_hash=? and state='PAUSED' and page_count=1 and next_offset=1
            """, dynamicScope());
        if (elapsed == 0) paused = checkpoint;
        else assertThat(checkpoint).isEqualTo(paused);
      }
    }
    assertThat(offsets).containsExactly(0L, 1L, 1L);
    verify(owner).attest(any());
  }

  @Test void newCsvReconcilesLostResponseAcrossReplicasThenAcceptsCorrection() throws Exception {
    var pin = pin();
    when(owner.pin(source.profileId(), 1)).thenAnswer(call -> canonical(pin).getBytes(UTF_8));
    var ledger = new HashMap<Long, byte[]>();
    var receipts = new HashMap<Long, UUID>();
    interruptEvidence = false;
    doAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      var raw = call.getArgument(0, byte[].class);
      var posted = read(raw);
      assertThat(posted.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
          "practiceRef","analysisId","expectedVersion","manifest","model","generation");
      assertThat(posted.get("practiceRef")).isEqualTo(pin.get("practiceRef"));
      assertThat(posted.get("generation")).isEqualTo(pin.get("generation"));
      assertThat(posted.get("analysisId")).isEqualTo(posted.at("/model/analysisId"));
      assertThat(hash(posted.get("manifest"))).isEqualTo(pin.at("/catalog/hash").asText());
      validate((ObjectNode) posted.get("model"));
      assertThat(posted.at("/model/result/status").asText()).isEqualTo("PASS");
      long version = posted.get("expectedVersion").asLong();
      var prior = ledger.putIfAbsent(version, raw);
      if (prior != null) assertThat(raw).isEqualTo(prior);
      var receipt = receipts.computeIfAbsent(version, ignored -> UUID.randomUUID());
      if (version == 3 && prior == null) throw new RowModelGateway.Unavailable(Duration.ofHours(5));
      var ack = JSON.createObjectNode().put("version", version + 1).put("state", "PASS").put("receiptRef", receipt.toString());
      ack.putObject("next").put("contract", "ouf.next-step.v1").put("action", "DONE")
          .put("reasonCode", "ROW_MODEL_RECORDED").put("outcome", "SUCCEEDED").put("userMessage", "Registrata");
      return canonical(ack).getBytes(UTF_8);
    }).when(owner).attest(any());
    var service = new it.comune.trieste.ouf.authorization.PrincipalContext("subject", tenant,
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE, "owner", "acr", "issuer", "audience",
        Set.of("ouf.semantic.row-model.assess"));
    var authority = new RowModelRemote.Authority() {
      @Override public void require(String id) { grant(id); }
      @Override public it.comune.trieste.ouf.authorization.PrincipalContext actor() { return service; }
    };
    assertThatThrownBy(() -> dynamic(0).assess(command, tenant, authority)).isInstanceOf(RowModelGateway.Unavailable.class);
    // The owner has committed and will never call assess again to drive delivery.
    dynamic(17999).deliverPending(actor -> this::grant);
    verify(owner).attest(any());
    dynamic(18001).deliverPending(actor -> {
      assertThat(actor).isEqualTo(service);
      return authority;
    });
    verify(owner, times(2)).attest(any());
    var result = read(db.queryForObject("""
        select receipt::text from ouf_sem.row_model_csv_review where practice_hash=? and state='ACKED' and sealed is null
        """, String.class, hash(JSON.createArrayNode().add(tenant).add(read(command).get("practiceRef")))).getBytes(UTF_8));
    assertThat(result.get("receiptRef").asText()).isEqualTo(receipts.get(3L).toString());
    assertThat(dynamic(18002).assess(command, tenant, this::grant)).isEqualTo(result);
    verify(owner, times(2)).csvEvidence(any());
    var correction = read(command);
    ((ObjectNode) correction.at("/basis/plan/leaves/0")).put("reason", "Revised");
    assertThatThrownBy(() -> dynamic(18003).assess(canonical(correction).getBytes(UTF_8), tenant, this::grant))
        .isInstanceOf(RowModelRemote.Stale.class);
    var change = (ObjectNode) RowModelV2Test.vector("casi-riferimento/rettifica").at("/model/plan/change");
    change.put("previousBasisHash", hash(read(command).get("basis"))).put("previousRevision", 2);
    String field = correction.at("/basis/plan/leaves/0/field").asText();
    change.putArray("fields").add(field);
    change.putArray("recheck").add(field);
    ((ObjectNode) correction.at("/basis/plan")).set("change", change);
    correction.put("expectedVersion", 6);
    ((ObjectNode) correction.get("basis")).put("revision", 3);
    assertThat(dynamic(18004).assess(canonical(correction).getBytes(UTF_8), tenant, this::grant)
        .get("version").asInt()).isEqualTo(7);
    assertThatThrownBy(() -> dynamic(18005).assess(command, tenant, this::grant)).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(ledger).hasSize(2);
  }

  @Test void deniedMissingOrForeignPinNeverAttests() {
    var current = pin();
    var pins = new RowModelPins(tenant, null, owner, db, Clock.fixed(START, ZoneOffset.UTC));
    for (String field : List.of("tenant", "sourceId", "practiceRef", "generation", "fileHash", "profileHash",
        "state", "unknown", "catalog", "contracts", "version", "eligibleFrom", "unitProfileRef")) {
      var invalid = current.deepCopy().put(field, switch (field) {
        case "fileHash", "profileHash" -> "sha256:" + "f".repeat(64);
        case "practiceRef", "tenant" -> UUID.randomUUID().toString();
        default -> "different";
      });
      doReturn(canonical(invalid).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
      assertThatThrownBy(() -> pins.model(read(command), RowModelV2Test.release, this::grant)).as(field)
          .isInstanceOfAny(SecurityException.class, IllegalArgumentException.class, RowModelRemote.Stale.class);
    }
    doThrow(new RowModelGateway.Unavailable(Duration.ofMinutes(1))).when(owner).pin(source.profileId(), 1);
    assertThatThrownBy(() -> dynamic(0).assess(command, tenant, this::grant)).isInstanceOf(RowModelGateway.Unavailable.class);
    verify(owner, never()).csvEvidence(any());
    verify(owner, never()).attest(any());
  }

  @Test void pinMayDeclareOnlyTheGovernedColumnAccessPolicy() {
    var pins = new RowModelPins(tenant, null, owner, db, Clock.fixed(START, ZoneOffset.UTC));
    var governed = pin().put("accessPolicyRef", RowModelLocalKey.POLICY);
    doReturn(canonical(governed).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    var accepted = pins.model(read(command), RowModelV2Test.release, this::grant);
    assertThat(accepted.source().sourceId()).isEqualTo(source.sourceId());
    assertThat(accepted.digest()).isEqualTo(hash(governed));

    var foreign = governed.deepCopy().put("accessPolicyRef", "urn:ouf:csv:access:v2");
    var nullable = governed.deepCopy().putNull("accessPolicyRef");
    var numeric = governed.deepCopy().put("accessPolicyRef", 1);
    var extra = governed.deepCopy().put("unknown", "different");
    var missing = governed.deepCopy();
    missing.remove("assetId");
    var replaced = pin().put("accessPolicyRef", RowModelLocalKey.POLICY);
    replaced.remove("catalog");
    for (var invalid : List.of(foreign, nullable, numeric, extra, missing, replaced)) {
      doReturn(canonical(invalid).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
      assertThatThrownBy(() -> pins.model(read(command), RowModelV2Test.release, this::grant)).as(canonical(invalid))
          .isInstanceOf(IllegalArgumentException.class).hasMessage("ROW_MODEL_PIN");
    }
  }

  @Test void discoveryAloneMakesTheInitialSelectorAvailableToAnotherReplica() {
    var current = pin();
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(RowModelV2Test.release);
    var clock = Clock.fixed(START, ZoneOffset.UTC);
    var first = new RowModelPins(tenant, catalog, owner, db, clock);
    var second = new RowModelPins(tenant, catalog, owner, db, clock);
    var profile = new TableDiscovery.Profile(source.profileId().toString(), source.profileVersion(), source.unitRef(),
        source.schemaHash().substring(7), source.profileHash().substring(7));
    assertThatThrownBy(() -> second.codelist(tenant, source.sourceId(), source.profileHash(),
        RowModelV2Test.release, this::grant)).isInstanceOf(SecurityException.class);
    doReturn(canonical(current).getBytes(UTF_8)).when(owner).pin(source.profileId(), source.profileVersion());
    var selected = first.discovery(tenant, profile, RowModelV2Test.release.view().catalog().hash().substring(7));
    assertThat(second.codelist(tenant, source.sourceId(), source.profileHash(), RowModelV2Test.release,
        this::grant).digest()).isEqualTo(selected.pinHash());
    assertThatThrownBy(() -> second.codelist(tenant, UUID.randomUUID().toString(), source.profileHash(),
        RowModelV2Test.release, this::grant)).isInstanceOf(SecurityException.class);
    verify(owner, times(2)).pin(source.profileId(), source.profileVersion());
    verify(owner, never()).csvEvidence(any());
    verify(owner, never()).attest(any());
  }

  @Test void revocationFencesEvenALateActiveResponseAndUnclassifiedValues() {
    var pin = pin();
    var pins = new RowModelPins(tenant, null, owner, db, Clock.fixed(START, ZoneOffset.UTC));
    var active = canonical(pin).getBytes(UTF_8);
    doReturn(active).when(owner).pin(source.profileId(), 1);
    var selected = pins.model(read(command), RowModelV2Test.release, this::grant);
    assertThat(pins.codelist(tenant, source.sourceId(), source.profileHash(), RowModelV2Test.release, this::grant)).isEqualTo(selected);
    var request = JSON.createObjectNode().put("analysisId", read(command).path("analysisId").asText())
        .put("sourceId", source.sourceId()).put("profileHash", source.profileHash())
        .put("generation", pin.get("generation").asText()).put("field", read(command).at("/basis/plan/leaves/0/field").asText())
        .put("propertyIri", "urn:fixture:property").put("criterion", "NOTATION").put("period", "2026");
    request.set("catalog", pin.get("catalog"));
    request.putArray("values").addObject().put("code", "a").put("count", 1);
    assertThatThrownBy(() -> dynamic(0).codelist(canonical(request).getBytes(UTF_8), tenant, this::grant))
        .isInstanceOf(SecurityException.class);
    doReturn(canonical(pin.put("version", 2).put("state", "REVOKED")).getBytes(UTF_8), active)
        .when(owner).pin(source.profileId(), 1);
    assertThatThrownBy(() -> pins.model(read(command), RowModelV2Test.release, this::grant)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> pins.model(read(command), RowModelV2Test.release, this::grant)).isInstanceOf(RowModelRemote.Stale.class);
    verify(owner, never()).attest(any());
  }

  @Test void configuredLimitsCanOnlyNarrowTheContract() {
    var basis = read(command).path("basis");
    var profile = new RowModelProfile(basis, Map.of());
    assertThatThrownBy(() -> new RowModelLimits(1, 512, 2000000, 512).check(profile.rowCount, profile.columns.size()))
        .isInstanceOf(RowModelRemote.TooLarge.class);
    assertThatIllegalArgumentException().isThrownBy(() -> new RowModelLimits(10000, 512, 2000000, 32769));
  }

  @Test void catalogChangeDuringEvidenceCannotAttest() {
    var current = pin();
    doReturn(canonical(current).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenAnswer(call -> offsets.isEmpty() ? RowModelV2Test.release : mock(RowModelCatalog.Release.class));
    var clock = Clock.fixed(START, ZoneOffset.UTC);
    var remote = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of()), new RowModelProofs(db),
        new RowModelCsvStore(db, tx, key, clock), new RowModelPins(tenant, catalog, owner, db, clock));
    assertThatThrownBy(() -> remote.assess(command, tenant, this::grant)).isInstanceOf(RowModelRemote.Stale.class);
    verify(owner, never()).attest(any());
  }

  @Test void sameCatalogAfterFiveHoursResumesOnlyTheRemainingPageAcrossRestart() {
    interruptEvidence = false;
    doReturn(canonical(pin()).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    var catalog = mock(RowModelCatalog.class);
    var practice = hash(JSON.createArrayNode().add(tenant).add(read(command).get("practiceRef")));
    var checkpoint = hash(JSON.createArrayNode().add(practice).add(3));
    when(catalog.snapshot()).thenAnswer(call -> {
      if (!offsets.isEmpty() && db.queryForObject("""
          select page_count from ouf_sem.row_model_csv_checkpoint where scope_hash=?
          """, Integer.class, checkpoint) == 1) throw new RowModelCatalog.Temporary();
      return RowModelV2Test.release;
    });
    assertThatThrownBy(() -> dynamic(0, catalog).assess(command, tenant, this::grant))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(db.queryForObject("""
        select state || '/' || attempt || '/' || next_offset from ouf_sem.row_model_csv_checkpoint where scope_hash=?
        """, String.class, checkpoint)).isEqualTo("PAUSED/1/1");
    assertThatThrownBy(() -> dynamic(1).assess(command, tenant, this::grant)).isInstanceOf(RowModelGateway.Unavailable.class);
    verify(owner, never()).attest(any());
    assertThat(dynamic(18000).assess(command, tenant, this::grant).path("state").asText()).isEqualTo("PASS");
    assertThat(offsets).containsExactly(0L, 1L);
    verify(owner).attest(any());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"BLOCKED", "STALE", "STALE_BEFORE_ADMISSION"})
  void ownerCanReproposeWithoutThsChange(String previous) throws Exception {
    boolean gap = previous.equals("STALE_BEFORE_ADMISSION");
    boolean blocked = gap || previous.equals("BLOCKED");
    var current = pin();
    interruptEvidence = false;
    when(owner.pin(source.profileId(), 1)).thenAnswer(call -> canonical(current).getBytes(UTF_8));
    doAnswer(call -> {
      var posted = read(call.getArgument(0, byte[].class));
      assertThat(posted.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
          "practiceRef","analysisId","expectedVersion","manifest","model","generation");
      long version = posted.get("expectedVersion").asLong();
      var outcome = posted.at("/model/result/status").asText();
      assertThat(outcome).isEqualTo(version == 3 && blocked ? "BLOCKED" : "PASS");
      var ack = JSON.createObjectNode().put("version", version + 1).put("state", outcome)
          .put("receiptRef", UUID.randomUUID().toString());
      ack.putObject("next").put("contract", "ouf.next-step.v1").put("action", "DONE")
          .put("reasonCode", "ROW_MODEL_RECORDED").put("outcome", "SUCCEEDED").put("userMessage", "Registrata");
      return canonical(ack).getBytes(UTF_8);
    }).when(owner).attest(any());
    if (blocked) {
      var rows = RowModelV2Test.vector("casi-riferimento/esclusione");
      var basis = read(command).path("basis");
      var records = RowModelV2Test.evidenceRows(rows.at("/input/csv").asText(), basis.get("source"));
      doReturn(new byte[0]).doAnswer(call -> canonical(RowModelV2Test.evidencePage(basis, records,
          read(call.getArgument(0, byte[].class)))).getBytes(UTF_8)).when(owner).csvEvidence(any());
    }

    if (gap) {
      var initial = read(command);
      ((ObjectNode) initial.get("basis")).put("revision", 1);
      command = canonical(initial).getBytes(UTF_8);
    }
    dynamic(0).assess(command, tenant, this::grant);
    if (gap) {
      var middle = read(command).put("expectedVersion", 5);
      ((ObjectNode) middle.get("basis")).put("revision", 2);
      var slots = new RowModelCsvStore(db, tx, key, Clock.fixed(START, ZoneOffset.UTC));
      try {
        for (int i = 0; i < 32; i++) slots.open(scope + i, "other");
        assertThatThrownBy(() -> dynamic(1).assess(canonical(middle).getBytes(UTF_8), tenant, this::grant))
            .isInstanceOf(RowModelGateway.Unavailable.class);
      } finally {
        for (int i = 0; i < 32; i++)
          db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?", scope + i);
      }
    }
    var catalog = mock(RowModelCatalog.class);
    var release = RowModelV2Test.release;
    if (previous.equals("STALE") || gap) {
      var generation = SemanticReadService.definitionSha256("replacement");
      current.put("version", 2).put("generation", generation);
      var mirror = it.comune.trieste.ouf.semantic.adapters.discovery.RowModelMirror.synthetic(
          read(release.manifest()).get("turtle").asText(), generation);
      var view = new RowModelCatalog.View(release.view().catalog(), generation);
      release = new RowModelCatalog.Release(null, view, release.manifest(),
          new RowModelAssessmentService(mirror, view.catalog().hash()));
    }
    when(catalog.snapshot()).thenReturn(release);
    int version = gap ? 7 : 6;
    var next = read(command).put("expectedVersion", version);
    ((ObjectNode) next.path("basis")).put("revision", 3);
    assertThat(next.at("/basis/plan/change").isMissingNode()).isTrue();
    assertThat(dynamic(1, catalog).assess(canonical(next).getBytes(UTF_8), tenant, this::grant).path("version").asInt())
        .isEqualTo(version + 1);
    if (gap) assertThat(db.queryForList("""
        select revision from ouf_sem.row_model_csv_review where practice_hash=? order by expected_version
        """, Integer.class, hash(JSON.createArrayNode().add(tenant).add(read(command).get("practiceRef")))))
        .containsExactly(1, 3);
    assertThatThrownBy(() -> dynamic(2, catalog).assess(command, tenant, this::grant)).isInstanceOf(RowModelRemote.Stale.class);
  }

  private void grant(String id) { assertThat(id).isEqualTo(source.sourceId()); }

  private void interrupt() {
    assertThatThrownBy(() -> replica(key, 0).assess(command, tenant, this::grant))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    verify(owner, never()).attest(any());
    assertPaused();
  }

  private void assertPaused() {
    assertThat(db.queryForObject("""
        select count(*) from ouf_sem.row_model_csv_checkpoint c join ouf_sem.row_model_csv_page p using(scope_hash)
        where scope_hash=? and state='PAUSED' and attempt=1 and next_offset=1 and page_count=1 and page_index=0
        and octet_length(sealed)=byte_count+28 and position(convert_to('Luce','UTF8') in sealed)=0
        """, Integer.class, scope)).isOne();
  }

  @Test void rotationCannotStealTheCheckpointAndReturningWithTheOriginalKeyDrainsIt() throws Exception {
    interrupt();
    var wrong = generate();
    for (var invalid : Arrays.asList(null, new SecretKeySpec(new byte[16], "AES"), wrong))
      assertThatThrownBy(() -> replica(invalid, 18000).assess(command, tenant, this::grant))
          .isInstanceOf(SecurityException.class);
    assertPaused();
    assertThat(offsets).containsExactly(0L, 1L);
    var grants = new ArrayList<String>();
    var ack = replica(new SecretKeySpec(key.getEncoded(), "AES"), 18001).assess(command, tenant, grants::add);
    assertThat(grants).isNotEmpty().containsOnly(source.sourceId());
    assertThat(ack.has("next")).isFalse();
    assertThat(offsets).containsExactly(0L, 1L, 1L);
    verify(owner).attest(any());
    assertThat(count()).isZero();
    var rotated = new RowModelCsvStore(db, tx, wrong, Clock.fixed(START.plusSeconds(18002), ZoneOffset.UTC));
    var fresh = rotated.open(scope, "new-intent");
    rotated.append(fresh, fresh.cursor(), 1, command);
    assertThat(rotated.load(fresh, 0)).isEqualTo(command);
    rotated.complete(fresh);
  }

  @Test void revocationAfterDecryptionStopsBeforeTheNextOwnerRead() {
    interrupt();
    var grants = new java.util.concurrent.atomic.AtomicInteger();
    assertThatThrownBy(() -> replica(key, 18000).assess(command, tenant, id -> {
      grant(id);
      if (grants.incrementAndGet() == 4) throw new SecurityException();
    })).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> replica(key, 19000).assess(command, tenant, this::grant))
        .isInstanceOf(RowModelRemote.Stale.class);
    assertThat(offsets).containsExactly(0L, 1L);
    verify(owner, never()).attest(any());
  }

  @Test void tamperedPrefixCannotFetchOrAttestTheRemainder() {
    interrupt();
    db.update("update ouf_sem.row_model_csv_page set sealed=set_byte(sealed,0,get_byte(sealed,0) # 1) where scope_hash=?", scope);
    assertThatThrownBy(() -> replica(key, 18000).assess(command, tenant, this::grant))
        .isInstanceOf(SecurityException.class);
    assertThat(offsets).containsExactly(0L, 1L);
    verify(owner, never()).attest(any());
  }

  @Test void failedCommitRollsBackBothCursorAndPage() {
    var store = new RowModelCsvStore(db, tx, key, Clock.fixed(START, ZoneOffset.UTC));
    var claim = store.open(scope, "pin");
    tx.executeWithoutResult(status -> {
      store.append(claim, claim.cursor(), 1, command);
      status.setRollbackOnly();
    });
    var restarted = new RowModelCsvStore(db, tx, key, Clock.fixed(START.plusSeconds(31), ZoneOffset.UTC));
    var next = restarted.open(scope, "pin");
    assertThat(next.cursor()).isEqualTo(claim.cursor());
    restarted.append(next, next.cursor(), 1, command);
    assertThatThrownBy(() -> store.complete(claim)).isInstanceOf(RowModelRemote.Stale.class);
    restarted.complete(next);
  }

  @Test void mountedKeyAndExternalIssuerAreIndependentOfServiceLocations(
      @org.junit.jupiter.api.io.TempDir Path temp) throws Exception {
    var file = temp.resolve("synthetic-key");
    var config = new RowModelRemoteConfiguration();
    var manager = tx.getTransactionManager();
    var gateway = java.net.URI.create("https://gateway.invalid:1443/private/api/internal/v2/onboarding/row-model/");
    var issuer = java.net.URI.create("https://issuer.invalid:2443/realms/synthetic/token");
    var props = new RowModelRemoteProperties(tenant, "producer", temp.resolve("release"), temp.resolve("catalog"),
        gateway.resolve("attest"), gateway.resolve("catalog-changed"), issuer, "consumer", temp.resolve("client"));
    assertThatIllegalArgumentException().isThrownBy(() ->
        config.rowModelCsvStore(db, manager, negotiation, file.toString(), props, 64 << 20)).withMessage("CSV_KEY_FILE");
    for (int length : new int[]{0, 31, 33}) {
      Files.write(file, new byte[length]);
      assertThatIllegalArgumentException().isThrownBy(() ->
          config.rowModelCsvStore(db, manager, negotiation, file.toString(), props, 64 << 20)).withMessage("CSV_KEY_SIZE");
    }
    Files.write(file, key.getEncoded());
    var first = config.rowModelCsvStore(db, manager, negotiation, file.toString(), props, 64 << 20);
    var claim = first.open(scope, "file");
    first.append(claim, claim.cursor(), 1, command);
    var sibling = config.rowModelCsvStore(db, manager, negotiation, file.toString(), props, 64 << 20);
    assertThat(sibling.load(claim, 0)).isEqualTo(command);
    sibling.complete(claim);
    assertThat(props.tokenEndpoint().getHost()).isNotEqualTo(props.attestUri().getHost());
    assertThat(props.attestUri().resolve("csv-evidence")).isEqualTo(gateway.resolve("csv-evidence"));
  }

  private String phase() {
    return db.queryForObject("select phase from ouf_sem.row_model_csv_status where scope_hash=?", String.class, dynamicScope());
  }

  private void lostReceipt(RowModelV2Test.AssessmentHttp http, java.util.concurrent.atomic.AtomicBoolean down) {
    interruptEvidence = false;
    doReturn(canonical(pin()).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    doReturn(new byte[0]).when(owner).csvEvidence(any());
    doAnswer(call -> {
      if (down.get()) throw new RowModelGateway.Unavailable(Duration.ZERO);
      var ack = JSON.createObjectNode().put("version", 4).put("state", "BLOCKED")
          .put("receiptRef", UUID.randomUUID().toString());
      ack.putObject("next").put("contract", "ouf.next-step.v1").put("action", "DONE")
          .put("reasonCode", "ROW_MODEL_RECORDED").put("outcome", "SUCCEEDED").put("userMessage", "Registrata");
      return canonical(ack).getBytes(UTF_8);
    }).when(owner).attest(any());
    assertThatThrownBy(() -> dynamic(0).assess(command, tenant, http.worker(http.actor())))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(phase()).isEqualTo("RETRY");
  }

  // Every step is a new process. The sealed verification must neither close nor be computed again.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"permission", "recipient"})
  void sealedVerificationOutlivesThreeDaysWithoutPermissionOrRecipient(String missing) throws Exception {
    var http = new RowModelV2Test.AssessmentHttp(tenant);
    var down = new java.util.concurrent.atomic.AtomicBoolean(true);
    lostReceipt(http, down);
    if (missing.equals("permission")) {
      http.policy(false, false);
      down.set(false);
    }
    long now = 1081;
    int failures = 0;
    for (; now < 3 * 86400; now += 1081) {
      try { dynamic(now).deliverPending(http::worker); } catch (RuntimeException waiting) { failures++; }
      new RowModelCsvStore(db, tx, key, Clock.fixed(START.plusSeconds(now), ZoneOffset.UTC)).expire();
      assertThat(phase()).isEqualTo("RETRY");
    }
    assertThat(failures).isGreaterThan(200);
    http.policy(true, false);
    down.set(false);
    dynamic(now).deliverPending(http::worker);
    assertThat(phase()).isEqualTo("ACKED");
    verify(owner).csvEvidence(any());
  }

  @Test void permissionRemovedWhileReadingAnswers403WithTheNextAttempt() throws Exception {
    var http = new RowModelV2Test.AssessmentHttp(tenant);
    doReturn(canonical(pin()).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    doAnswer(call -> {
      http.policy(false, false);
      return new byte[0];
    }).when(owner).csvEvidence(any());
    var response = http.post(dynamic(0), command);
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(Integer.parseInt(response.getHeader("Retry-After"))).isBetween(5, 6);
    assertThat(phase()).isEqualTo("PAUSED");
  }

  @Test void explicitDenialClosesTheVerificationForGood() throws Exception {
    var http = new RowModelV2Test.AssessmentHttp(tenant);
    var down = new java.util.concurrent.atomic.AtomicBoolean(true);
    lostReceipt(http, down);
    down.set(false);
    http.policy(true, true);
    assertThatThrownBy(() -> dynamic(1081).deliverPending(http::worker)).isInstanceOf(SecurityException.class);
    assertThat(phase()).isEqualTo("RECONCILE");
    http.policy(true, false);
    dynamic(3000).deliverPending(http::worker);
    assertThat(phase()).isEqualTo("RECONCILE");
    verify(owner).attest(any());
  }

  @Test void catalogChangedWhileWaitingIsStillDetected() throws Exception {
    var http = new RowModelV2Test.AssessmentHttp(tenant);
    var down = new java.util.concurrent.atomic.AtomicBoolean(true);
    lostReceipt(http, down);
    down.set(false);
    http.policy(true, false);
    var release = RowModelV2Test.release;
    var view = new RowModelCatalog.View(release.view().catalog(), SemanticReadService.definitionSha256("replacement"));
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(null, view, release.manifest(), release.evaluator()));
    assertThatThrownBy(() -> dynamic(1081, catalog).deliverPending(http::worker)).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(phase()).isEqualTo("RECONCILE");
    verify(owner).attest(any());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void readingSurvivesAPolicyOfSomebodyElseAndAPermissionThatReturns(boolean granted) throws Exception {
    var http = new RowModelV2Test.AssessmentHttp(tenant);
    doReturn(canonical(pin()).getBytes(UTF_8)).when(owner).pin(source.profileId(), 1);
    doAnswer(call -> {
      http.policy(granted, false);
      throw new RowModelGateway.Unavailable(Duration.ZERO);
    }).when(owner).csvEvidence(any());
    assertThatThrownBy(() -> dynamic(0).assess(command, tenant, http.worker(http.actor())))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    if (!granted) {
      assertThatThrownBy(() -> dynamic(1081).assess(command, tenant, http.worker(http.actor())))
          .isInstanceOf(SecurityException.class);
      http.policy(true, false);
    }
    var session = db.queryForObject("select session_id from ouf_sem.row_model_csv_checkpoint where scope_hash=?",
        UUID.class, dynamicScope());
    doThrow(new RowModelGateway.Unavailable(Duration.ZERO)).when(owner).csvEvidence(any());
    assertThatThrownBy(() -> dynamic(2162).assess(command, tenant, http.worker(http.actor())))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(db.queryForObject("""
        select session_id::text||'/'||state||'/'||attempt from ouf_sem.row_model_csv_checkpoint where scope_hash=?
        """, String.class, dynamicScope())).isEqualTo(session + "/PAUSED/2");
  }

  @Test void twoReplicasFindOneDurableCodelistProofAndRejectPolicyDrift() throws Exception {
    var basis = (ObjectNode) RowModelV2Test.vector("casi-riferimento/prima").get("model");
    basis.remove("result");
    var release = RowModelV2Test.release;
    var leaf = (ObjectNode) basis.at("/plan/leaves/1");
    var list = (ObjectNode) leaf.get("codelist");
    var request = JSON.createObjectNode().put("sourceId", basis.at("/source/sourceId").asText())
        .put("profileHash", hash(basis.get("source"))).put("generation", release.view().generation())
        .put("field", leaf.get("field").asText());
    for (var field : List.of("propertyIri", "criterion", "period")) request.set(field, list.get(field));
    for (var field : List.of("analysisId", "catalog")) request.set(field, basis.get(field));
    var values = request.putArray("values");
    for (var item : basis.at("/source/projection/document/properties/tono/enum"))
      values.addObject().set("code", item);
    var profile = (ObjectNode) basis.at("/source/unitProfileRef").deepCopy();
    profile.set("sourceId", request.get("sourceId"));
    profile.set("profileHash", request.get("profileHash"));
    profile.set("contracts", JSON.valueToTree(source.contracts()));
    var policy = profile.putArray("classifications").addObject()
        .put("catalogHash", release.view().catalog().hash()).put("generation", release.view().generation());
    for (var field : List.of("propertyIri", "rangeIri", "branch", "level", "edition", "period", "evidenceRef", "sentinels"))
      policy.set(field, list.get(field));
    policy.set("field", leaf.get("field"));
    policy.set("valueMapRef", leaf.get("valueMapRef"));
    var configured = JSON.treeToValue(profile, RowModelNegotiation.Source.class);
    var rules = new RowModelNegotiation(true, List.of(configured));
    assertThat(rules.check(basis)).isEqualTo(configured);
    var proofTenant = UUID.randomUUID().toString();
    basis.put("tenant", proofTenant);
    try {
      var first = new RowModelCodelist(release, configured, proofTenant, new RowModelProofs(db));
      var candidate = first.evaluate(request, true);
      var sibling = new RowModelCodelist(release, configured, proofTenant, new RowModelProofs(db));
      assertThat(sibling.evaluate(request, true)).isEqualTo(candidate);
      String ref = candidate.get("assessmentRef").asText();
      UUID.fromString(ref);
      // Only the synthetic receipt identifier is rebound, after validating inventory and profile.
      list.put("assessmentRef", ref);
      assertThat(canonical(list)).isEqualTo(canonical(candidate.at("/candidate/codelist")));
      var receipt = release.evaluator().assess(canonical(basis).getBytes(UTF_8), release.manifest(), Map.of(), sibling);
      assertThat(receipt.result().status()).isEqualTo(RowModelAssessmentService.Status.VERIFICATO_SU_SCHEMA);
      policy.put("edition", "changed");
      var divergent = new RowModelCodelist(release, JSON.treeToValue(profile, RowModelNegotiation.Source.class),
          proofTenant, new RowModelProofs(db));
      assertThatThrownBy(() -> divergent.evaluate(request, false)).isInstanceOf(RowModelRemote.Stale.class);
      assertThat(db.queryForObject("""
          select count(*) from ouf_sem.row_model_codelist_proof where tenant_id=?
          and not jsonb_exists(proof,'values') and assessment_ref=?
          """, Integer.class, proofTenant, ref)).isOne();
      verifyNoInteractions(owner);
    } finally {
      db.update("delete from ouf_sem.row_model_codelist_proof where tenant_id=?", proofTenant);
    }
  }
}

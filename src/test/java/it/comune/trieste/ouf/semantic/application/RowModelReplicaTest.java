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
  private final RowModelGateway owner = mock(RowModelGateway.class);
  private SecretKey key;
  private RowModelNegotiation negotiation;
  private RowModelNegotiation.Source source;
  private String tenant, scope;
  private byte[] command;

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
    var rows = vector.at("/input/csv").asText().lines().skip(1).toList();
    when(owner.csvEvidence(any())).thenAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      var page = read(call.getArgument(0, byte[].class));
      assertThat(page.path("profileHash").asText()).isEqualTo(source.profileHash());
      assertThat(page.path("limit").asInt()).isEqualTo(512);
      int i = page.get("offset").asInt();
      offsets.add((long) i);
      if (offsets.size() == 2) throw new RowModelGateway.Unavailable(Duration.ofHours(5));
      var data = rows.get(i).split(";");
      var reply = JSON.createObjectNode().put("offset", i).put("profileHash", source.profileHash());
      var cols = reply.putObject("columns");
      cols.putArray("sigla").add(data[0]);
      cols.putArray("titolo").add(data[1]);
      if (i == 0) reply.put("nextOffset", 1);
      else reply.putNull("nextOffset");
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
      assertThat(posted.at("/model/result/status").asText()).isEqualTo("PASS");
      assertThat(posted.at("/model/result/rules").findValuesAsText("code")).contains("EXCLUSION_REASON");
      assertThat(count()).isZero();
      var ack = JSON.createObjectNode().put("version", 4).put("state", "PASS").put("receiptRef", "fixture");
      ack.putObject("next").put("contract", "ouf.next-step.v1").put("action", "DONE")
          .put("reasonCode", "ROW_MODEL_RECORDED").put("outcome", "SUCCEEDED").put("userMessage", "Registrata");
      return canonical(ack).getBytes(UTF_8);
    });
  }

  @AfterEach void cleanup() {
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
    assertThatIllegalArgumentException().isThrownBy(() ->
        config.rowModelCsvStore(db, manager, negotiation, file.toString())).withMessage("CSV_KEY_FILE");
    for (int length : new int[]{0, 31, 33}) {
      Files.write(file, new byte[length]);
      assertThatIllegalArgumentException().isThrownBy(() ->
          config.rowModelCsvStore(db, manager, negotiation, file.toString())).withMessage("CSV_KEY_SIZE");
    }
    Files.write(file, key.getEncoded());
    var first = config.rowModelCsvStore(db, manager, negotiation, file.toString());
    var claim = first.open(scope, "file");
    first.append(claim, claim.cursor(), 1, command);
    var sibling = config.rowModelCsvStore(db, manager, negotiation, file.toString());
    assertThat(sibling.load(claim, 0)).isEqualTo(command);
    sibling.complete(claim);
    var gateway = java.net.URI.create("https://gateway.invalid:1443/private/api/internal/v2/onboarding/row-model/");
    var issuer = java.net.URI.create("https://issuer.invalid:2443/realms/synthetic/token");
    var props = new RowModelRemoteProperties(tenant, "producer", temp.resolve("release"), temp.resolve("catalog"),
        gateway.resolve("attest"), gateway.resolve("catalog-changed"), issuer, "consumer", temp.resolve("client"));
    assertThat(props.tokenEndpoint().getHost()).isNotEqualTo(props.attestUri().getHost());
    assertThat(props.attestUri().resolve("csv-evidence")).isEqualTo(gateway.resolve("csv-evidence"));
  }

  @Test void policySnapshotDriftWhilePausedBlocksBothReplicas() {
    interrupt();
    var changed = new RowModelRemote.Authority() {
      public void require(String id) { grant(id); }
      public String policyPin() { return "other-generation"; }
    };
    assertThatThrownBy(() -> replica(key, 18000).assess(command, tenant, changed)).isInstanceOf(RowModelRemote.Stale.class);
    assertThatThrownBy(() -> replica(key, 18001).assess(command, tenant, this::grant)).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(offsets).containsExactly(0L, 1L);
    verify(owner, never()).attest(any());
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

package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.*;
import java.util.UUID;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.catalogs="})
class RowModelCsvStoreRuntimeTest {
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  private final String scope = UUID.randomUUID().toString();
  private final Instant start = Instant.parse("2026-12-01T10:00:00Z");
  private final byte[] page = "synthetic-page".getBytes(UTF_8);
  private SecretKey key;

  @BeforeEach void setup() throws Exception {
    var generator = KeyGenerator.getInstance("AES");
    generator.init(256);
    key = generator.generateKey();
    for (String pin : java.util.List.of("pin", "live"))
      db.update("""
          insert into ouf_sem.row_model_pin_locator
          (tenant_id,source_id,profile_hash,profile_id,profile_version,practice_ref,pin_version,pin_hash)
          values (?,?,?,gen_random_uuid(),1,gen_random_uuid(),1,?)
          """, scope, pin, pin, pin);
  }

  @AfterEach void cleanup() {
    db.update("delete from ouf_sem.csv_reader_window where scope_hash=?", scope);
    db.update("delete from ouf_sem.row_model_pin_locator where tenant_id=?", scope);
    db.update("delete from ouf_sem.row_model_csv_review where practice_hash=?", scope);
    db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?", scope);
  }

  private RowModelCsvStore restart(long seconds) {
    return new RowModelCsvStore(db, tx, key, Clock.fixed(start.plusSeconds(seconds), ZoneOffset.UTC));
  }

  private String state() {
    return db.queryForObject("""
        select coalesce(reader_state,state) || '/' || attempt || '/' || (select count(*) from ouf_sem.row_model_csv_page p
        where p.scope_hash=c.scope_hash) from ouf_sem.row_model_csv_checkpoint c where scope_hash=?
        """, String.class, scope);
  }

  // Frozen from 0d1cdbf, RowModelCsvStore.poll and expire, including their lock clauses.
  private static final String OLD_POLL = """
      select c.* from ouf_sem.row_model_csv_checkpoint c
      join ouf_sem.row_model_csv_review r using(scope_hash)
      where r.state='SENDING' and r.destination_hash=? and c.next_at<=? and (c.state<>'BLOCKED' or c.%s)
        and (? or not c.requires_codelist)
      order by c.next_at,c.scope_hash limit 1 for update of c skip locked
      """.formatted("snapshot_hash like 'sha256:%'");
  private static final String OLD_EXPIRE = """
      select scope_hash from ouf_sem.row_model_csv_checkpoint c
      where %s and deadline<=? and next_at<=? and not exists (select 1 from ouf_sem.row_model_csv_review r
        where r.scope_hash=c.scope_hash and r.state='SENDING' and r.destination_hash=?) for update skip locked
      """.formatted("state in ('READING','PAUSED')");

  @Test @org.springframework.transaction.annotation.Transactional
  void predecessorCanDrainAndExpireOrdinaryWorkOnV43() {
    var time = java.sql.Timestamp.from(start.plusSeconds(90000));
    for (boolean typed : new boolean[]{true, false}) {
      var store = new RowModelCsvStore(db,tx,key,Clock.fixed(start.plusSeconds(typed ? 0 : 1), ZoneOffset.UTC),scope);
      var intent = typed ? CsvReaderRecovery.PREFIX + "intent" : "v2:intent";
      var id = scope + typed;
      var review = new RowModelCsvStore.Review(id, 2, 1, "basis", id, "pin", "identity");
      var claim = store.admit(scope,review,intent,RowModelJson.JSON.missingNode()).claim();
      store.sending(claim,review,"{}".getBytes(UTF_8));
      var reading = store.open(id+"-reading",intent);
      store.append(reading,reading.cursor(),1,page);
    }
    tx.executeWithoutResult(status -> {
      var selected = db.query(OLD_POLL, (rs,i) -> rs.getString("scope_hash"),scope,time,true);
      assertThat(selected).containsExactly(scope+"false");
      db.update("update ouf_sem.row_model_csv_checkpoint set next_at=? where scope_hash=?",
          java.sql.Timestamp.from(time.toInstant().plusSeconds(30)), selected.getFirst());
      assertThat(db.queryForList(OLD_POLL,scope,time,true)).isEmpty();
      var expired = db.queryForList(OLD_EXPIRE,String.class,time,time,scope);
      assertThat(expired).contains(scope+"false-reading").doesNotContain(scope+"true-reading",scope+"true");
      for (String id : expired) db.update("""
          update ouf_sem.row_model_csv_checkpoint set state=? where scope_hash=? and state in ('READING','PAUSED')
          """, "EXHAUSTED",id);
    });
    assertThat(db.queryForObject("select state from ouf_sem.row_model_csv_checkpoint where scope_hash=?",
        String.class,scope+"false-reading")).isEqualTo("EXHAUSTED");
    var current = new RowModelCsvStore(db,tx,key,Clock.fixed(start.plusSeconds(60),ZoneOffset.UTC),scope);
    assertThat(current.due(true,false)).isNull();
    assertThat(current.due(true,true).claim().scope()).isEqualTo(scope+"true");
    assertThat(current.load(current.open(scope+"true-reading",CsvReaderRecovery.PREFIX+"intent"),0)).isEqualTo(page);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"READING","PAUSED","EXHAUSTED","READY","SENDING"})
  void newRevisionSupersedesTypedWorkWithoutOldReplay(String phase) {
    var previous = new RowModelCsvStore.Review(scope,2,1,"first",scope,"pin","identity");
    var next = new RowModelCsvStore.Review(scope,4,2,"second",scope+"-new","live","identity");
    var change = RowModelJson.JSON.missingNode();
    var first = restart(0);
    var old = first.admit(scope,previous,CsvReaderRecovery.PREFIX+"old",change).claim();
    first.append(old,old.cursor(),1,page);
    if (phase.equals("SENDING")) first.sending(old,previous,page);
    boolean exhausted = phase.equals("EXHAUSTED") || phase.equals("READY");
    if (phase.equals("PAUSED") || exhausted) {
      assertThatThrownBy(() -> first.attempt(old, () -> {
        throw new RowModelGateway.Unavailable(Duration.ofHours(exhausted ? 25 : 2),"PROVIDER_HTTP_503","PIN");
      })).isInstanceOf(RowModelGateway.Unavailable.class);
    }
    if (phase.equals("READY")) {
      var gateway = org.mockito.Mockito.mock(RowModelGateway.class);
      org.mockito.Mockito.when(gateway.readerProbe(scope,"PIN")).thenReturn(true);
      restart(90000).readers.poll(gateway,null);
    }
    assertThat(state()).isEqualTo((phase.equals("SENDING") ? "READING" : phase)+"/1/1");
    var current = restart(phase.equals("READY") ? 90001 : 1);
    try {
      var claim = current.admit(scope,next,CsvReaderRecovery.PREFIX+"new",change).claim();
      current.check(claim);
      assertThat(state()).isEqualTo("SUPERSEDED/1/1");
      assertThat(db.queryForObject("select phase from ouf_sem.row_model_csv_status where scope_hash=?",
          String.class,scope)).isEqualTo("SUPERSEDED");
      assertThatThrownBy(() -> first.check(old)).isInstanceOf(RowModelRemote.Stale.class);
      assertThatThrownBy(() -> first.beforeSend(old,previous)).isInstanceOf(RowModelRemote.Stale.class);
      assertThatThrownBy(() -> current.admit(scope,previous,CsvReaderRecovery.PREFIX+"old",change))
          .isInstanceOf(RowModelRemote.Stale.class);
      var gateway = org.mockito.Mockito.mock(RowModelGateway.class);
      restart(exhausted ? 90001 : 7300).readers.poll(gateway,null);
      org.mockito.Mockito.verifyNoInteractions(gateway);
      if (exhausted) assertThat(db.queryForObject("""
          select attempts from ouf_sem.csv_reader_window where scope_hash=? and (superseded_at is not null or recovered_at is not null)
          """,Integer.class,scope)).isOne();
    } finally {
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?",next.scope());
    }
  }

  @Test void latePositiveProbeCannotReopenSupersededWork() {
    var old = new RowModelCsvStore.Review(scope,2,1,"first",scope,"pin","identity");
    var next = new RowModelCsvStore.Review(scope,4,2,"second",scope+"-new","live","identity");
    var change = RowModelJson.JSON.missingNode();
    var first = restart(0);
    var claim = first.admit(scope,old,CsvReaderRecovery.PREFIX+"old",change).claim();
    first.readers.pause(claim,"ATTEST",Duration.ofHours(25));
    var current = restart(90000);
    var gateway = org.mockito.Mockito.mock(RowModelGateway.class);
    org.mockito.Mockito.when(gateway.readerProbe(scope,"ATTEST")).thenAnswer(call -> {
      assertThat(org.springframework.transaction.support.TransactionSynchronizationManager
          .isActualTransactionActive()).isFalse();
      current.admit(scope,next,CsvReaderRecovery.PREFIX+"new",change);
      return true;
    });
    try {
      assertThatThrownBy(() -> current.readers.poll(gateway,null)).isInstanceOf(RowModelRemote.Stale.class);
      assertThat(state()).isEqualTo("SUPERSEDED/1/0");
      assertThat(db.queryForObject("""
          select count(*) from ouf_sem.csv_reader_window
          where scope_hash=? and superseded_at is not null and recovered_at is null
          """,Integer.class,scope)).isOne();
    } finally {
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?",next.scope());
    }
  }

  @Test void slowReaderHonoursIssuerHoldAcrossRestarts() {
    var gateway = org.mockito.Mockito.mock(RowModelGateway.class);
    org.mockito.Mockito.when(gateway.readerProbe(scope,"ATTEST"))
        .thenThrow(new RowModelGateway.Unavailable(Duration.ofHours(6),"PROVIDER_HTTP_429","ATTEST"))
        .thenReturn(true);
    String intent = CsvReaderRecovery.PREFIX+"snapshot";
    var store = restart(0);
    store.readers.pause(store.open(scope,intent),"ATTEST",Duration.ofHours(25));
    restart(90000).readers.poll(gateway,null);
    for(long second : new long[]{90900,111599}) restart(second).readers.poll(gateway,null);
    org.mockito.Mockito.verify(gateway).readerProbe(scope,"ATTEST");
    restart(111600).readers.poll(gateway,null);
    org.mockito.Mockito.verify(gateway,org.mockito.Mockito.times(2)).readerProbe(scope,"ATTEST");
    assertThat(restart(111600).open(scope,intent).attempt()).isOne();
  }

  @Test void typedWindowRequiresSameCauseAndKeepsTheEncryptedPrefix() {
    var gateway = org.mockito.Mockito.mock(RowModelGateway.class);
    String intent = CsvReaderRecovery.PREFIX+"snapshot";
    var store = restart(0);
    var first = store.open(scope,intent);
    store.append(first,first.cursor(),1,page);
    assertThatThrownBy(() -> store.attempt(first, () -> {
      throw new RowModelGateway.Unavailable(Duration.ofHours(25),"HTTP_503","EVIDENCE");
    })).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(state()).isEqualTo("EXHAUSTED/1/1");
    restart(86401).readers.poll(gateway,null);
    org.mockito.Mockito.verifyNoInteractions(gateway);
    var due = restart(90000);
    due.readers.poll(gateway,null);
    org.mockito.Mockito.verify(gateway).readerProbe(scope,"EVIDENCE");
    assertThatThrownBy(() -> due.open(scope,intent)).isInstanceOf(RowModelGateway.Unavailable.class);
    org.mockito.Mockito.when(gateway.readerProbe(scope,"EVIDENCE")).thenReturn(true);
    restart(90899).readers.poll(gateway,null);
    org.mockito.Mockito.verify(gateway).readerProbe(scope,"EVIDENCE");
    var recovered = restart(90900);
    recovered.readers.poll(gateway,null);
    var next = recovered.open(scope,intent);
    assertThat(next.attempt()).isOne();
    assertThat(next.deadline()).isAfter(first.deadline());
    assertThat(recovered.load(next,0)).isEqualTo(page);
    assertThatThrownBy(() -> recovered.open(scope,intent)).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThatThrownBy(() -> recovered.check(first)).isInstanceOf(RuntimeException.class);
    assertThat(db.queryForObject("select sum(attempts) from ouf_sem.csv_reader_window where scope_hash=? and recovered_at is not null",
        Integer.class,scope)).isOne();
    recovered.block(next);
    assertThat(state()).isEqualTo("BLOCKED/1/1");
    assertThatThrownBy(() -> restart(200000).open(scope,intent)).isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void unknownIncidentSurvivesPositiveProbesRestartsAndSlowFailuresUntilSuccess() {
    var gateway = org.mockito.Mockito.mock(RowModelGateway.class);
    org.mockito.Mockito.when(gateway.readerProbe(org.mockito.Mockito.anyString(),org.mockito.Mockito.anyString()))
        .thenReturn(true);
    String intent = CsvReaderRecovery.PREFIX+"snapshot";
    restart(0).open(scope,intent);
    db.update("update ouf_sem.row_model_csv_checkpoint set attempt=126 where scope_hash=?",scope);
    long interval = 900;
    for (long time : new long[]{61, 1200, 1200+interval, 1200+48*3600}) {
      var current = restart(time);
      current.readers.poll(gateway,null);
      var claim = current.open(scope,intent);
      assertThatThrownBy(() -> current.attempt(claim, () -> { throw new RuntimeException("private"); }))
          .isInstanceOf(RowModelGateway.Unavailable.class);
      if (time == 61) {
        assertThat(state()).isEqualTo("PAUSED/127/0");
        continue;
      }
      for (long offset : new long[]{30,interval-1}) {
        var early = restart(time+offset);
        early.readers.poll(gateway,null);
        assertThatThrownBy(() -> early.open(scope,intent)).isInstanceOf(RowModelGateway.Unavailable.class);
      }
      assertThat(db.queryForObject("""
          select count(*) from ouf_sem.csv_reader_window where scope_hash=? and dependency='UNKNOWN_INTERNAL'
            and attempts=128 and recovered_at is null and superseded_at is null
          """,Integer.class,scope)).isOne();
    }
    org.mockito.Mockito.verifyNoInteractions(gateway);
    var recovered = restart(1200+48*3600+interval);
    var success = recovered.open(scope,intent);
    recovered.attempt(success, () -> { recovered.complete(success); return true; });
    assertThat(db.queryForObject("select recovered_at from ouf_sem.csv_reader_window where scope_hash=?",
        java.sql.Timestamp.class,scope).toInstant()).isEqualTo(start.plusSeconds(1200+48*3600+interval));
  }

  @Test void typedAttemptLimitCannotBeResetByRestart() {
    String intent = CsvReaderRecovery.PREFIX+"snapshot";
    restart(0).open(scope,intent);
    assertThatThrownBy(() -> db.update("update ouf_sem.row_model_csv_checkpoint set state='READING' where scope_hash=?",scope))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    db.update("update ouf_sem.row_model_csv_checkpoint set attempt=127 where scope_hash=?",scope);
    var last = restart(61);
    var claim = last.open(scope,intent);
    assertThat(claim.attempt()).isEqualTo(128);
    assertThatThrownBy(() -> last.attempt(claim, () -> {
      throw new RowModelGateway.Unavailable(Duration.ZERO,"HTTP_503","ATTEST");
    })).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThatThrownBy(() -> restart(3000).open(scope,intent)).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(state()).isEqualTo("EXHAUSTED/128/0");
  }

  @Test void tlsRotationResumesReservedPagesWithoutResettingTheBudget() throws Exception {
    var intent = CsvReaderRecovery.PREFIX + TlsIdentityTest.identity(TlsIdentityTest.verified("primo"));
    var store = restart(0);
    var first = store.open(scope, intent);
    store.append(first, first.cursor(), 1, page);
    assertThatThrownBy(() -> store.attempt(first, () -> {
      throw new RowModelGateway.Unavailable(Duration.ZERO, "PROVIDER_TLS_UNPROVEN", "PIN");
    })).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(state()).isEqualTo("PAUSED/1/1");
    assertThatThrownBy(() -> restart(1).open(scope, intent)).isInstanceOf(RowModelGateway.Unavailable.class);
    var resumed = restart(7200);
    for (String other : java.util.List.of("altro-ruolo", "altra-installazione")) {
      var different = CsvReaderRecovery.PREFIX + TlsIdentityTest.identity(TlsIdentityTest.verified(other));
      assertThatThrownBy(() -> resumed.open(scope, different)).isInstanceOf(RowModelRemote.Stale.class);
    }
    var next = resumed.open(scope, CsvReaderRecovery.PREFIX + TlsIdentityTest.identity(TlsIdentityTest.verified("rinnovato")));
    assertThat(next.session()).isEqualTo(first.session());
    assertThat(next.deadline()).isEqualTo(first.deadline());
    assertThat(next.attempt()).isEqualTo(2);
    assertThat(resumed.load(next, 0)).isEqualTo(page);
  }

  @Test void postgresStatementTimeoutResumesTheSameSessionAfterRollback() {
    var store = restart(0);
    var first = store.open(scope, "intent");
    store.append(first, first.cursor(), 100, page);
    assertThatThrownBy(() -> store.attempt(first, () -> tx.execute(status -> {
      db.execute("set local statement_timeout = '50ms'");
      db.execute("select pg_sleep(1)");
      return null;
    }))).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(state()).isEqualTo("PAUSED/1/1");
    var restarted = restart(7);
    var resumed = restarted.open(scope, "intent");
    assertThat(resumed.session()).isEqualTo(first.session());
    assertThat(resumed.deadline()).isEqualTo(first.deadline());
    assertThat(resumed.attempt()).isEqualTo(2);
    assertThat(restarted.load(resumed, 0)).isEqualTo(page);
  }

  /** Two million cells fit the contract: their text must fit too, and the installation decides how much. */
  @Test void aFileWithLongTextsIsReadWithinTheLimitOfTheInstallation() throws Exception {
    var basis = (com.fasterxml.jackson.databind.node.ObjectNode) RowModelJson.read(java.nio.file.Files.readAllBytes(
        java.nio.file.Path.of("contracts/ouf.row-model.v1/casi-riferimento/csv.json"))).get("model");
    int rows = 20;
    ((com.fasterxml.jackson.databind.node.ObjectNode) basis.at("/source/observed")).put("rowCount", rows);
    var draft = new RowModelProfile(basis, java.util.Map.of());
    String profile = RowModelJson.hash(basis.get("source")), text = "x".repeat(1_900_000);
    var gateway = org.mockito.Mockito.mock(RowModelGateway.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    org.mockito.Mockito.doAnswer(call -> {
      int offset = RowModelJson.read(call.<byte[]>getArgument(0)).get("offset").intValue();
      var answer = RowModelJson.JSON.createObjectNode().put("profileHash", profile).put("offset", offset);
      answer.putArray("notRecords");
      if (offset + 1 < rows) answer.put("nextOffset", offset + 1);
      else answer.putNull("nextOffset");
      var columns = answer.putObject("columns");
      for (String field : draft.included) columns.putArray(field).add(field.equals("titolo") ? text : "M" + offset);
      return RowModelJson.canonical(answer).getBytes(UTF_8);
    }).when(gateway).csvEvidence(org.mockito.Mockito.any());
    var command = RowModelJson.JSON.createObjectNode();
    var small = new RowModelCsvStore(db, tx, key, Clock.fixed(start, ZoneOffset.UTC), "", 32 << 20);
    var refused = small.open(scope, "intent");
    assertThatThrownBy(() -> RowModelCsv.evidence(gateway, command, profile, draft, () -> {}, small, refused, 512))
        .isInstanceOf(RowModelRemote.TooLarge.class);
    // With the ordinary limit the same pages go on.
    var store = restart(60);
    var claim = store.open(scope, "intent");
    assertThat(claim.cursor().pages()).isPositive();
    var columns = RowModelCsv.evidence(gateway, command, profile, draft, () -> {}, store, claim, 512);
    assertThat(columns.columns().get("titolo")).hasSize(rows);
    assertThat(db.queryForObject("select byte_count from ouf_sem.row_model_csv_checkpoint where scope_hash=?",
        Integer.class, scope)).isGreaterThan(32 << 20);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void localCompositeKeyIsRecheckedAcrossEncryptedPagesAfterRestart(boolean excludeFirst) throws Exception {
    var vector = RowModelLocalKeyTest.vector("V2");
    var basis = RowModelLocalKeyTest.basis(vector.get("revision2"));
    var command = RowModelJson.read(RowModelLocalKeyTest.command(basis, 3));
    var binding = RowModelAssessmentService.binding(basis);
    var draft = new RowModelProfile(basis, java.util.Map.of());
    var gateway = org.mockito.Mockito.mock(RowModelGateway.class, org.mockito.Mockito.CALLS_REAL_METHODS);
    var offsets = new java.util.ArrayList<Integer>();
    org.mockito.Mockito.when(gateway.csvEvidence(org.mockito.Mockito.any())).thenAnswer(call -> {
      byte[] request = call.getArgument(0);
      offsets.add(RowModelJson.read(request).get("offset").intValue());
      if (offsets.size() == 2) throw new RowModelGateway.Unavailable(Duration.ofHours(2));
      var raw = RowModelLocalKeyTest.page(vector.get("rawRows"), request);
      if (!excludeFirst || offsets.getLast() != 0) return raw;
      var response = RowModelJson.read(raw);
      response.putArray("notRecords").add(0);
      return RowModelJson.canonical(response).getBytes(UTF_8);
    });
    var first = restart(0);
    var review = new RowModelCsvStore.Review(scope, 3, 2, binding.basisHash(), scope, "pin", binding.profileHash());
    var change = basis.at("/plan/change");
    var claim = first.admit(scope, review, binding.basisHash(), change).claim();
    assertThatThrownBy(() -> first.attempt(claim, () -> RowModelCsv.evidence(gateway, command,
        binding.profileHash(), draft, () -> {}, first, claim, 1))).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(state()).isEqualTo("PAUSED/1/1");
    var resumed = restart(7500);
    var next = resumed.admit(scope, review, binding.basisHash(), change).claim();
    assertThat(next.session()).isEqualTo(claim.session());
    assertThat(next.attempt()).isEqualTo(2);
    var columns = RowModelCsv.evidence(gateway, command, binding.profileHash(), draft, () -> {}, resumed, next, 1);
    assertThat(offsets).containsExactly(0, 1, 1, 2);
    assertThat(columns.columns().get("numero")).containsExactly(" 01 ", "02", "01");
    var profile = new RowModelProfile(basis, columns);
    assertThat(profile.notRecords.stream().toArray()).isEqualTo(excludeFirst ? new int[]{0} : new int[0]);
    if (excludeFirst) {
      assertThatThrownBy(() -> new RowModelV2Checks(profile).groups())
          .isInstanceOfSatisfying(it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Violation.class,
              failure -> assertThat(failure.code).isEqualTo("KEY_NOT_MINIMAL"));
      return;
    }
    new RowModelV2Checks(profile).groups();
    profile.values.get("numero").set(2, "03");
    assertThatThrownBy(() -> new RowModelV2Checks(profile).groups())
        .isInstanceOfSatisfying(it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Violation.class,
            failure -> assertThat(failure.code).isEqualTo("KEY_NOT_MINIMAL"));
  }

  @Test void accessRevisionWithoutChangeKeepsBothSealedAssessments() throws Exception {
    var vector = RowModelLocalKeyTest.vector("V1");
    var second = scope + "-access";
    try {
      for (int revision = 1; revision <= 2; revision++) {
        var scenario = vector.get("revision" + revision);
        var basis = RowModelLocalKeyTest.basis(scenario);
        var change = basis.at("/plan/change");
        assertThat(change.isMissingNode()).isTrue();
        var binding = RowModelAssessmentService.binding(basis);
        var review = new RowModelCsvStore.Review(scope, 2L * revision, revision, binding.basisHash(),
            revision == 1 ? scope : second, "pin", binding.profileHash());
        var store = restart(revision);
        var claim = store.admit(scope, review, binding.basisHash(), change).claim();
        var model = (com.fasterxml.jackson.databind.node.ObjectNode) scenario.at("/reviewInput/model");
        RowModelJson.validate(model, true);
        var body = RowModelJson.canonical(model).getBytes(UTF_8);
        store.sending(claim, review, body);
        store.beforeSend(claim, review);
        store.acknowledge(claim, review, "{}");
        assertThat(store.admit(scope, review, binding.basisHash(), change).phase()).isEqualTo(RowModelCsvStore.Phase.ACKED);
      }
      assertThat(db.queryForList("""
          select basis_hash from ouf_sem.row_model_csv_review where practice_hash=? and state='ACKED' order by revision
          """, String.class, scope)).containsExactly(vector.at("/revision1/hashes/basisHash").asText(),
              vector.at("/revision2/hashes/basisHash").asText());
    } finally {
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?", second);
    }
  }

  @Test void missingPostgresPermissionPausesTheSameReviewAcrossRestart() {
    var store = restart(0);
    var review = new RowModelCsvStore.Review(scope, 2, 1, "basis", scope, "pin", "identity");
    var change = RowModelJson.JSON.missingNode();
    var claim = store.admit(scope, review, "intent", change).claim();
    assertThatThrownBy(() -> store.attempt(claim, () -> {
      db.execute("do $$ begin raise insufficient_privilege using message = 'internal'; end $$");
      return null;
    })).isInstanceOf(it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable.class);
    assertThat(state()).isEqualTo("PAUSED/1/0");
    assertThat(restart(60).admit(scope, review, "intent", change).claim().attempt()).isEqualTo(2);
  }

  @Test void failedReviewInsertRollsBackItsCheckpoint() {
    var invalid = new RowModelCsvStore.Review(scope, 2, 1, "basis", scope, "pin", null);
    assertThatThrownBy(() -> restart(0).admit(scope, invalid, "intent", RowModelJson.JSON.missingNode()))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_csv_checkpoint where scope_hash=?",
        Integer.class, scope)).isZero();
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_csv_review where practice_hash=?",
        Integer.class, scope)).isZero();
  }

  @Test void successorFencesAnUnsealedReaderEvenWithAnUnexpiredLease() {
    var first = restart(0);
    var sibling = restart(1);
    var previous = new RowModelCsvStore.Review(scope, 2, 1, "first", scope, "pin", "identity");
    var claim = first.admit(scope, previous, "intent", RowModelJson.JSON.missingNode()).claim();
    String next = scope + "-next";
    try {
      var updated = new RowModelCsvStore.Review(scope, 4, 2, "second", next, "live", "identity");
      var second = sibling.admit(scope, updated, "intent-2", RowModelJson.JSON.missingNode()).claim();
      assertThatThrownBy(() -> first.sending(claim, previous, page)).isInstanceOf(RowModelRemote.Stale.class);
      assertThatThrownBy(() -> first.beforeSend(claim, previous)).isInstanceOf(RowModelRemote.Stale.class);
      sibling.check(second);
      assertThat(db.queryForObject("""
          select count(*) from ouf_sem.row_model_csv_review where practice_hash=? and sealed is not null
          """, Integer.class, scope)).isZero();
    } finally {
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?", next);
    }
  }

  @Test void skippedRevisionNeedsTwoOwnerTransitionsAndNoNewCatalog() {
    var store = restart(0);
    var previous = new RowModelCsvStore.Review(scope, 2, 1, "first", scope, "pin", "identity");
    store.admit(scope, previous, "intent", RowModelJson.JSON.missingNode());
    String next = scope + "-next";
    try {
      // Revision 2 went out of date for its permissions before it got here: the catalog is the same.
      var early = new RowModelCsvStore.Review(scope, 5, 3, "third", next, "pin", "identity");
      assertThatThrownBy(() -> store.admit(scope, early, "intent-3", RowModelJson.JSON.missingNode()))
          .isInstanceOf(RowModelRemote.Stale.class);
      var third = new RowModelCsvStore.Review(scope, 6, 3, "third", next, "pin", "identity");
      var claim = store.admit(scope, third, "intent-3", RowModelJson.JSON.missingNode()).claim();
      store.check(claim);
      assertThatThrownBy(() -> store.sending(claim, previous, page)).isInstanceOf(RowModelRemote.Stale.class);
    } finally {
      db.update("delete from ouf_sem.row_model_csv_review where practice_hash=?", scope);
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?", next);
    }
  }

  @Test void lateCallbackCanCloseOnlyItsOwnSealedRevision() {
    var store = restart(0);
    var previous = new RowModelCsvStore.Review(scope, 2, 1, "first", scope, "pin", "identity");
    var change = RowModelJson.JSON.createObjectNode().put("previousRevision", 1).put("previousBasisHash", "first");
    var first = store.admit(scope, previous, "intent", change).claim();
    store.sending(first, previous, page);
    store.beforeSend(first, previous);
    String next = scope + "-next";
    try {
      var updated = new RowModelCsvStore.Review(scope, 5, 2, "second", next, "pin", "identity");
      var second = store.admit(scope, updated, "intent-2", change).claim();
      assertThatThrownBy(() -> store.acknowledge(first, updated, "{}")).isInstanceOf(RowModelRemote.Stale.class);
      assertThatThrownBy(() -> store.beforeSend(second, updated)).isInstanceOf(RowModelRemote.Stale.class);
      var forged = new RowModelCsvStore.Review(scope, 2, 1, "other", scope, "pin", "identity");
      assertThatThrownBy(() -> store.beforeSend(first, forged)).isInstanceOf(RowModelRemote.Stale.class);
      store.beforeSend(first, previous);
      store.acknowledge(first, previous, "{}");
      assertThat(db.queryForList("""
          select phase from ouf_sem.row_model_csv_status where practice_hash=? order by expected_version
          """, String.class, scope)).containsExactly("ACKED", "READING");
      store.check(second);
    } finally {
      db.update("delete from ouf_sem.row_model_csv_review where practice_hash=?", scope);
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?", next);
    }
  }

  @Test void disabledCodelistsLeaveSealedCallbackAndBudgetUntouched() {
    var store = restart(0);
    var review = new RowModelCsvStore.Review(scope, 2, 1, "first", scope, "pin", "identity");
    var claim = store.admit(scope, review, "intent", RowModelJson.JSON.missingNode()).claim();
    byte[] body = """
        {"model":{"plan":{"leaves":[{"codelist":{"rule":"test"}}]}}}
        """.getBytes(UTF_8);
    store.sending(claim, review, body);
    String snapshot = "select (to_jsonb(c)-'requires_codelist')::text from ouf_sem.row_model_csv_checkpoint c where scope_hash=?";
    var before = db.queryForObject(snapshot, String.class, scope);
    var remote = new RowModelRemote(null, null, new RowModelNegotiation(true, java.util.List.of()),
        null, restart(61), org.mockito.Mockito.mock(RowModelPins.class));
    remote.deliverPending(actor -> { throw new AssertionError("disabled callback claimed"); });
    assertThat(db.queryForObject(snapshot, String.class, scope)).isEqualTo(before);
    assertThat(restart(62).due(false)).isNull();
    String next = scope + "-next";
    try {
      var ordinary = new RowModelCsvStore.Review(scope, 5, 2, "second", next, "pin", "identity");
      var change = RowModelJson.JSON.createObjectNode().put("previousRevision", 1).put("previousBasisHash", "first");
      var second = store.admit(scope, ordinary, "intent-2", change).claim();
      store.sending(second, ordinary, "{\"model\":{}}".getBytes(UTF_8));
      var delivery = restart(63).due(false);
      assertThat(delivery.review()).isEqualTo(ordinary);
      restart(63).acknowledge(delivery.claim(), ordinary, "{}");
    } finally {
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?", next);
    }
    var resumed = restart(64).due(true);
    assertThat(resumed.body()).isEqualTo(body);
    assertThat(resumed.claim().attempt()).isEqualTo(2);
  }

  @Test void concurrentSendersShareTheLeaseAndCrashBudgetAndFenceTheLateReceipt() throws Exception {
    var store = restart(0);
    var review = new RowModelCsvStore.Review(scope, 2, 1, "first", scope, "pin", "identity");
    var claim = store.admit(scope, review, "intent", RowModelJson.JSON.missingNode()).claim();
    var actor = new it.comune.trieste.ouf.authorization.PrincipalContext("subject", "tenant",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE, "owner", "acr", "issuer", "audience",
        java.util.Set.of("ouf.semantic.row-model.assess"));
    store.sending(claim, review, page, actor);
    store.beforeSend(claim, review);
    assertThat(restart(40).due()).isNull();
    assertThat(restart(59).due()).isNull();
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var barrier = new java.util.concurrent.CyclicBarrier(2);
      java.util.concurrent.Callable<RowModelCsvStore.Delivery> work = () -> {
        barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
        return restart(61).due();
      };
      var first = pool.submit(work);
      var second = pool.submit(work);
      var winners = java.util.stream.Stream.of(first.get(), second.get()).filter(java.util.Objects::nonNull).toList();
      assertThat(winners).hasSize(1);
      var delivery = winners.getFirst();
      assertThat(delivery.actor()).isEqualTo(actor);
      assertThat(delivery.body()).isEqualTo(page);
      assertThat(delivery.claim().attempt()).isEqualTo(2);
      assertThat(delivery.claim().session()).isEqualTo(claim.session());
      assertThat(delivery.claim().deadline()).isEqualTo(claim.deadline());
      assertThatThrownBy(() -> store.acknowledge(claim, review, "{}")).isInstanceOf(RowModelRemote.Stale.class);
      restart(62).acknowledge(delivery.claim(), review, "{}");
      assertThat(restart(120).due()).isNull();
      assertThat(db.queryForObject("select phase from ouf_sem.row_model_csv_status where scope_hash=?",
          String.class, scope)).isEqualTo("ACKED");
    }
  }

  @Test void expiredDeliveryRetainsEvidenceWithoutConsumingAnyOfThe32Slots() {
    var store = restart(0);
    var review = new RowModelCsvStore.Review(scope, 2, 1, "first", scope, "pin", "identity");
    var claim = store.admit(scope, review, "intent", RowModelJson.JSON.missingNode()).claim();
    store.append(claim, claim.cursor(), 1, page);
    store.sending(claim, review, page);
    store.pause(claim, Duration.ofHours(5));
    var restarted = restart(86401);
    var elsewhere = new RowModelCsvStore(db, tx, key, Clock.fixed(start.plusSeconds(86401), ZoneOffset.UTC), "elsewhere");
    restarted.expire();
    assertThat(state()).isEqualTo("PAUSED/1/1");
    // After a change of recipient nobody delivers it: it frees its place and waits for its own recipient.
    elsewhere.expire();
    assertThat(state()).isEqualTo("EXHAUSTED/1/1");
    assertThat(db.queryForObject("select phase from ouf_sem.row_model_csv_status where scope_hash=?",
        String.class, scope)).isEqualTo("RECONCILE");
    assertThat(elsewhere.due()).isNull();
    assertThat(db.queryForObject("select sealed from ouf_sem.row_model_csv_review where scope_hash=?",
        byte[].class, scope)).hasSize(page.length + 28);
    var resumed = restarted.admit(scope, review, "intent", RowModelJson.JSON.missingNode());
    assertThat(resumed.body()).isEqualTo(page);
    assertThat(resumed.claim().session()).isEqualTo(claim.session());
    restarted.block(resumed.claim());
    try {
      for (int i = 0; i < 32; i++) restarted.open(scope + i, "other");
      assertThatThrownBy(() -> restarted.open(scope + 32, "other")).isInstanceOf(RowModelGateway.Unavailable.class);
    } finally {
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash like ?", scope + "%");
    }
  }

  @Test void sealedPrefixSurvivesRestartWithNoRetryBeforeTheHold() {
    var store = restart(0);
    var first = store.open(scope, "a");
    store.append(first, first.cursor(), 100, page);
    assertThatThrownBy(() -> store.append(first, first.cursor(), 200, page)).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(db.queryForObject("select sealed from ouf_sem.row_model_csv_page where scope_hash=?",
        byte[].class, scope)).hasSize(page.length + 28);
    assertThat(store.pause(first, Duration.ofHours(5))).isEqualTo(Duration.ofHours(5));
    assertThatThrownBy(() -> restart(17999).open(scope, "a")).isInstanceOf(RowModelGateway.Unavailable.class);
    var resumed = restart(18000);
    var second = resumed.open(scope, "a");
    assertThat(second.cursor()).isEqualTo(new RowModelCsvStore.Cursor(1, 100, page.length));
    assertThat(second.deadline()).isEqualTo(first.deadline());
    assertThat(resumed.load(second, 0)).isEqualTo(page);
    assertThatThrownBy(() -> resumed.complete(first)).isInstanceOf(RowModelRemote.Stale.class);
    resumed.complete(second);
    var fresh = resumed.open(scope, "a");
    assertThat(fresh.attempt()).isEqualTo(first.attempt());
    assertThatThrownBy(() -> resumed.complete(first)).isInstanceOf(RowModelRemote.Stale.class);
    resumed.complete(fresh);
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_csv_page where scope_hash=?",
        Integer.class, scope)).isZero();
  }

  @Test void expiredWorkerCannotPublishOrEraseAndDriftInvalidatesThePrefix() {
    var first = restart(0).open(scope, "a");
    assertThatThrownBy(() -> restart(1).open(scope, "a")).isInstanceOf(RowModelGateway.Unavailable.class);
    var next = restart(61);
    var second = next.open(scope, "a");
    next.append(second, second.cursor(), 1, page);
    assertThatThrownBy(() -> next.block(first)).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(next.pause(second, Duration.ZERO)).isBetween(Duration.ofSeconds(15), Duration.ofSeconds(18));
    assertThatThrownBy(() -> restart(80).open(scope, "b")).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(state()).isEqualTo("BLOCKED/2/0");
    assertThatThrownBy(() -> restart(90).open(scope, "a")).isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void tamperingAndRevocationBlockUse() {
    var store = restart(0);
    var first = store.open(scope, "a");
    store.append(first, first.cursor(), 1, page);
    db.update("update ouf_sem.row_model_csv_page set sealed=gen_random_bytes(48) where scope_hash=?", scope);
    assertThatThrownBy(() -> store.load(first, 0)).isInstanceOf(SecurityException.class);
    store.block(first);
    assertThat(state()).isEqualTo("BLOCKED/1/0");
  }

  @Test void abandonedReadingFreesItsPlaceAndTheNextCommandStartsAgain() {
    var store = restart(0);
    var claim = store.open(scope, "a");
    store.append(claim, claim.cursor(), 1, page);
    restart(86400).expire();
    assertThat(state()).isEqualTo("EXHAUSTED/1/0");
    assertThatThrownBy(() -> restart(86401).check(claim)).isInstanceOf(RowModelRemote.Stale.class);
    var fresh = restart(86401).open(scope, "a");
    assertThat(fresh.cursor()).isEqualTo(new RowModelCsvStore.Cursor(0, 0, 0));
    assertThat(fresh.session()).isNotEqualTo(claim.session());
  }

  @Test void reviewsWaitingForAPersonDoNotTakeThePlaceOfTheOthers() {
    try {
      for (int i = 0; i < 32; i++) restart(0).open(scope + i, "other");
      assertThatThrownBy(() -> restart(0).open(scope, "a")).isInstanceOf(RowModelGateway.Unavailable.class);
      db.update("update ouf_sem.row_model_csv_checkpoint set state='PAUSED',attempt=5 where scope_hash like ?", scope + "%");
      restart(1).open(scope, "a");
    } finally {
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash like ?", scope + "%");
    }
  }

  @Test void longRecipientWaitKeepsThePrefixBeyondTheWindow() {
    var first = restart(0).open(scope, "a");
    restart(0).append(first, first.cursor(), 1, page);
    assertThat(restart(20).pause(first, Duration.ofHours(48))).isEqualTo(Duration.ofHours(48));
    restart(86401).expire();
    assertThatThrownBy(() -> restart(86401).open(scope, "a")).isInstanceOf(RowModelGateway.Unavailable.class);
    restart(172820).expire();
    var resumed = restart(172820).open(scope, "a");
    assertThat(resumed.session()).isEqualTo(first.session());
    assertThat(restart(172820).load(resumed, 0)).isEqualTo(page);
  }

  @Test void longHoldsOfTheRecipientDoNotTakeThePlaceOfTheOthers() {
    try {
      for (int i = 0; i < 32; i++) {
        var store = restart(0);
        store.pause(store.open(scope + i, "other"), i == 0 ? Duration.ofMinutes(15) : Duration.ofHours(5));
      }
      for (int i = 32; i < 63; i++) restart(1).open(scope + i, "other");
      assertThatThrownBy(() -> restart(1).open(scope, "a")).isInstanceOf(RowModelGateway.Unavailable.class);
    } finally {
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash like ?", scope + "%");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"PAUSED", "BLOCKED", "EXHAUSTED"})
  void verificationStoppedByThePreviousVersionGetsOneMoreCheck(String stopped) {
    String old = "sha256:" + "a".repeat(64);
    var actor = new it.comune.trieste.ouf.authorization.PrincipalContext("subject", "tenant",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE, "owner", "acr", "issuer", "audience",
        java.util.Set.of("ouf.semantic.row-model.assess"));
    var review = new RowModelCsvStore.Review(scope, 2, 1, "first", scope, "pin", "identity");
    var claim = restart(0).admit(scope, review, old, RowModelJson.JSON.missingNode()).claim();
    restart(0).append(claim, claim.cursor(), 1, page);
    restart(0).sending(claim, review, page, actor);
    db.update("update ouf_sem.row_model_csv_checkpoint set state=?,attempt=128 where scope_hash=?", stopped, scope);
    restart(3 * 86400).expire();
    var delivery = restart(3 * 86400).due();
    assertThat(delivery.body()).isEqualTo(page);
    assertThat(delivery.actor()).isEqualTo(actor);
    assertThat(delivery.claim().inherited()).isTrue();
    // A true stop is found again by the same checks, and stays.
    restart(3 * 86400).block(delivery.claim());
    assertThat(restart(4 * 86400).due()).isNull();
    assertThatThrownBy(() -> restart(4 * 86400).admit(scope, review, "v2:new", RowModelJson.JSON.missingNode()))
        .isInstanceOf(RowModelRemote.Stale.class);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"PAUSED", "BLOCKED", "EXHAUSTED"})
  void readingOfThePreviousVersionStartsAgainUnderTheNewIntent(String stopped) {
    var old = restart(0).open(scope, "sha256:" + "a".repeat(64));
    restart(0).append(old, old.cursor(), 1, page);
    db.update("update ouf_sem.row_model_csv_checkpoint set state=? where scope_hash=?", stopped, scope);
    var fresh = restart(60).open(scope, "v2:new");
    assertThat(fresh.cursor()).isEqualTo(new RowModelCsvStore.Cursor(0, 0, 0));
    assertThat(state()).isEqualTo("READING/2/0");
    restart(60).block(fresh);
    assertThatThrownBy(() -> restart(120).open(scope, "v2:new")).isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void attemptsOpenANewWindowAtTheSlowestPaceAndKeepThePrefix() {
    var first = restart(0).open(scope, "a");
    restart(0).append(first, first.cursor(), 1, page);
    db.update("update ouf_sem.row_model_csv_checkpoint set attempt=127 where scope_hash=?", scope);
    var last = restart(61);
    var claim = last.open(scope, "a");
    assertThat(last.pause(claim, Duration.ZERO)).isGreaterThanOrEqualTo(Duration.ofMinutes(15));
    assertThat(state()).isEqualTo("PAUSED/128/1");
    var renewed = restart(1200).open(scope, "a");
    assertThat(state()).isEqualTo("READING/6/1");
    assertThat(renewed.deadline()).isEqualTo(start.plusSeconds(1200 + 86400));
    assertThat(restart(1200).load(renewed, 0)).isEqualTo(page);
  }
}

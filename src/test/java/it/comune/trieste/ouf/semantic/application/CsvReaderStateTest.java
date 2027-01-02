package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.*;
import java.util.List;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class CsvReaderStateTest {
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final RowModelCsvStore store = new RowModelCsvStore(db,
      new TransactionTemplate(mock(PlatformTransactionManager.class)),
      new SecretKeySpec(new byte[32], "AES"), Clock.systemUTC());

  CsvReaderStateTest() {
    when(db.update(anyString(), any(Object[].class))).thenReturn(1);
    when(db.queryForObject(contains("count(*)"), eq(Integer.class), any())).thenReturn(0);
  }

  @Test void typedReservationIsInvisibleToBothLegacySelectors() {
    var claim = store.open("scope", CsvReaderRecovery.PREFIX + "intent");
    // Both the legacy state and the reader state must be set by the initial insert.
    verify(db).update(contains("insert into ouf_sem.row_model_csv_checkpoint"),
        eq(claim.scope()), eq(claim.pin()), eq(claim.session()), eq("BLOCKED"), eq("READING"),
        any(), any(), any());
    assertThat(claim.bare()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"PROVIDER_HTTP_503", "PROVIDER_HTTP_429", "PROVIDER_INTERRUPTED",
      "CLIENT_CERTIFICATE_INVALID", "PROVIDER_TLS_UNPROVEN", "PROVIDER_UNKNOWN", "NEW_TRANSPORT_FAILURE"})
  void providerFailurePausesOnTheAffectedRoute(String code) {
    var claim = store.open("scope", CsvReaderRecovery.PREFIX + "intent");
    var wait = Duration.ofHours(2);
    var failure = new RowModelGateway.Unavailable(wait, code, "ATTEST");
    assertThat(RowModelFailure.readerRetry(failure)).isEqualTo(new RowModelFailure.Retry("ATTEST",wait));
    assertThatThrownBy(() -> store.attempt(claim, () -> { throw failure; }))
        .isInstanceOfSatisfying(RowModelGateway.Unavailable.class, e -> assertThat(e.retryAfter).isEqualTo(wait));
    verify(db).update(contains("reader_dependency"), eq("PAUSED"), any(), eq("ATTEST"),
        any(), eq(false), any(), any(), any(), any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"PROVIDER_CERTIFICATE_REVOKED", "GATEWAY_AUTH_CONFIGURATION_INVALID"})
  void identityAndConfigurationFailuresStop(String code) {
    assertThat(RowModelFailure.readerRetry(new RowModelGateway.Unavailable(Duration.ZERO, code))).isNull();
  }

  @Test void unknownFailureKeepsOneIncident() {
    var first = store.open("scope", CsvReaderRecovery.PREFIX + "intent");
    var last = new RowModelCsvStore.Claim(first.scope(), first.pin(), first.session(), 128,
        first.deadline(), first.cursor());
    assertThatThrownBy(() -> store.attempt(last, () -> { throw new RuntimeException("unknown"); }))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    verify(db).update(contains("reader_dependency"), eq("EXHAUSTED"), any(), eq("UNKNOWN_INTERNAL"),
        any(), eq(true), any(), any(), any(), any(), any(), any());
    verify(db).update(contains("insert into ouf_sem.csv_reader_window"), any(Object[].class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"UNKNOWN_INTERNAL", "SEM_CODELIST_MEMORY_BUSY", "SEM_CODELIST_MEMORY_LIMIT"})
  void unprobeablePauseRetriesTheReadInsteadOfConsultingAnUnrelatedRoute(String cause) throws Exception {
    var gateway = mock(RowModelGateway.class);
    when(gateway.readerProbe(anyString(),anyString())).thenReturn(true);
    var row = mock(java.sql.ResultSet.class);
    when(row.getString(1)).thenReturn("scope");
    when(row.getString(2)).thenReturn(cause);
    when(db.query(contains("skip locked"), any(RowMapper.class), any(Object[].class)))
        .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row,0)));
    var now = Instant.parse("2026-12-22T00:00:00Z");
    restart(now).readers.poll(gateway,null);
    verifyNoInteractions(gateway);
    verify(db).update(contains("reader_daily=true"), eq(java.sql.Timestamp.from(now.plus(Duration.ofMinutes(15)))), eq("scope"));
    verify(db, never()).update(contains("recovered_at"), any(Object[].class));
    assertThat(store.open("other",CsvReaderRecovery.PREFIX+"other").attempt()).isOne();
  }

  @Test void issuerHoldStartsAtTheResponseEvenIfItMatchesTheProbeLease() throws Exception {
    var gateway = mock(RowModelGateway.class);
    when(gateway.readerProbe("scope","ATTEST"))
        .thenThrow(new RowModelGateway.Unavailable(Duration.ofMinutes(15),"PROVIDER_HTTP_429","ATTEST"));
    var row = mock(java.sql.ResultSet.class);
    when(row.getString(1)).thenReturn("scope");
    when(row.getString(2)).thenReturn("ATTEST");
    when(db.query(contains("skip locked"),any(RowMapper.class),any(Object[].class)))
        .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row,0)));
    restart(Instant.EPOCH).readers.poll(gateway,null);
    verify(db).update(contains("next_at=greatest"), any(Object[].class));
    verify(db, never()).update(contains("recovered_at"), any(Object[].class));
  }

  private RowModelCsvStore restart(Instant time) {
    return new RowModelCsvStore(db, new TransactionTemplate(mock(PlatformTransactionManager.class)),
        new SecretKeySpec(new byte[32], "AES"), Clock.fixed(time, ZoneOffset.UTC));
  }

  @Test void slowAttemptSurvivesLeaseLossAndOnlyCompletionClosesTheIncident() throws Exception {
    var due = Instant.parse("2026-12-22T00:00:00Z");
    var interval = Duration.ofMinutes(15);
    var row = mock(java.sql.ResultSet.class);
    var pin = CsvReaderRecovery.PREFIX+"snapshot";
    var session = java.util.UUID.randomUUID();
    when(row.getString("scope_hash")).thenReturn("scope");
    when(row.getString("snapshot_hash")).thenReturn(pin);
    when(row.getObject("session_id", java.util.UUID.class)).thenReturn(session);
    when(row.getInt("attempt")).thenReturn(128);
    when(row.getBoolean("reader_daily")).thenReturn(true);
    when(row.getString("reader_state")).thenReturn("EXHAUSTED");
    when(row.getTimestamp("next_at")).thenReturn(java.sql.Timestamp.from(due));
    when(row.getTimestamp("deadline")).thenReturn(java.sql.Timestamp.from(due.minus(Duration.ofHours(48))));
    when(db.query(contains("where scope_hash=? for update"), any(RowMapper.class), eq("scope")))
        .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row,0)));
    assertThatThrownBy(() -> restart(due.minusSeconds(1)).open("scope",pin))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    var lost = restart(due).open("scope",pin);
    assertThat(lost.deadline()).isEqualTo(due.plus(interval));
    when(row.getString("reader_state")).thenReturn("READING");
    when(row.getTimestamp("deadline")).thenReturn(java.sql.Timestamp.from(lost.deadline()));
    when(row.getTimestamp("next_at")).thenReturn(java.sql.Timestamp.from(due.plusSeconds(30)));
    assertThatThrownBy(() -> restart(due.plus(interval).minusSeconds(1)).open("scope",pin))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    var retry = restart(due.plus(interval));
    var claim = retry.open("scope",pin);
    assertThat(claim.attempt()).isEqualTo(128);
    assertThatThrownBy(() -> retry.attempt(claim, () -> { throw new RuntimeException(); }))
        .isInstanceOfSatisfying(RowModelGateway.Unavailable.class, e -> assertThat(e.retryAfter).isEqualTo(interval));
    verify(db, never()).update(contains("csv_reader_window"), any(Object[].class));
    when(row.getString("reader_state")).thenReturn("EXHAUSTED");
    when(row.getTimestamp("next_at")).thenReturn(java.sql.Timestamp.from(due.plus(Duration.ofDays(2))));
    var success = restart(due.plus(Duration.ofDays(2)));
    success.complete(success.open("scope",pin));
    verify(db).update(contains("set recovered_at"), any(), eq("scope"), eq(session));
  }

  @ParameterizedTest
  @ValueSource(strings = {"READING", "PAUSED", "EXHAUSTED", "READY", "BLOCKED"})
  void successorRetiresSuspendedHeadBeforeReservingCapacity(String state) {
    var previous = new RowModelCsvStore.Review("practice", 3, 1, "basis1", "old", "pin1", "identity");
    var next = new RowModelCsvStore.Review("practice", 5, 2, "basis2", "new", "pin2", "identity");
    when(db.query(contains("order by expected_version"), org.mockito.ArgumentMatchers
        .<RowMapper<RowModelCsvStore.Review>>any(), eq("practice"))).thenReturn(List.of(previous));
    when(db.queryForList(contains("for share"), eq(Long.class), eq("tenant"), eq("pin2"))).thenReturn(List.of(2L));
    when(db.queryForList(contains("select reader_state"), eq(String.class), eq("old"))).thenReturn(List.of(state));
    var admitted = store.admit("tenant", next, CsvReaderRecovery.PREFIX + "new", RowModelJson.JSON.missingNode());
    assertThat(admitted.claim().scope()).isEqualTo("new");
    var order = inOrder(db);
    order.verify(db).update(contains("SUPERSEDED"), eq("old"), eq(state));
    if ("EXHAUSTED".equals(state)) order.verify(db).update(contains("superseded_at"), any(), eq("old"));
    order.verify(db).update(contains("insert into ouf_sem.row_model_csv_checkpoint"), any(Object[].class));
  }
}

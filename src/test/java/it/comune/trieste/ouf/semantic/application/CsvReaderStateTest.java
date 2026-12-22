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
      "PROVIDER_UNKNOWN", "NEW_TRANSPORT_FAILURE"})
  void providerFailurePausesOnTheAffectedRoute(String code) {
    var claim = store.open("scope", CsvReaderRecovery.PREFIX + "intent");
    var wait = Duration.ofHours(2);
    var failure = new RowModelGateway.Unavailable(wait, code, "ATTEST");
    assertThat(RowModelFailure.readerRetry(failure)).isEqualTo(new RowModelFailure.Retry("ATTEST",wait));
    assertThatThrownBy(() -> store.attempt(claim, () -> { throw failure; }))
        .isInstanceOfSatisfying(RowModelGateway.Unavailable.class, e -> assertThat(e.retryAfter).isEqualTo(wait));
    verify(db).update(contains("reader_dependency"), eq("PAUSED"), any(), eq("ATTEST"),
        any(), any(), any(), any(), any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"CLIENT_CERTIFICATE_INVALID", "PROVIDER_TLS_UNPROVEN", "GATEWAY_AUTH_CONFIGURATION_INVALID"})
  void identityAndConfigurationFailuresStop(String code) {
    assertThat(RowModelFailure.readerRetry(new RowModelGateway.Unavailable(Duration.ZERO, code))).isNull();
  }

  @Test void unknownFailureExhaustsTheSameBudget() {
    var first = store.open("scope", CsvReaderRecovery.PREFIX + "intent");
    var last = new RowModelCsvStore.Claim(first.scope(), first.pin(), first.session(), 128,
        first.deadline(), first.cursor());
    assertThatThrownBy(() -> store.attempt(last, () -> { throw new RuntimeException("unknown"); }))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    verify(db).update(contains("reader_dependency"), eq("EXHAUSTED"), any(), eq("EVIDENCE"),
        any(), any(), any(), any(), any(), any(), any());
    verify(db).update(contains("insert into ouf_sem.csv_reader_window"), any(Object[].class));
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

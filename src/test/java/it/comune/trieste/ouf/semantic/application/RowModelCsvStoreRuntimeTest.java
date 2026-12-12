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

@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.schema-gov.enabled=false"})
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
  }

  @AfterEach void cleanup() {
    db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash=?", scope);
  }

  private RowModelCsvStore restart(long seconds) {
    return new RowModelCsvStore(db, tx, key, Clock.fixed(start.plusSeconds(seconds), ZoneOffset.UTC));
  }

  private String state() {
    return db.queryForObject("""
        select state || '/' || attempt || '/' || (select count(*) from ouf_sem.row_model_csv_page p
        where p.scope_hash=c.scope_hash) from ouf_sem.row_model_csv_checkpoint c where scope_hash=?
        """, String.class, scope);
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
    var next = restart(31);
    var second = next.open(scope, "a");
    next.append(second, second.cursor(), 1, page);
    assertThatThrownBy(() -> next.discard(first, "BLOCKED")).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(next.pause(second, Duration.ZERO)).isBetween(Duration.ofSeconds(15), Duration.ofSeconds(18));
    assertThatThrownBy(() -> restart(60).open(scope, "b")).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(state()).isEqualTo("BLOCKED/2/0");
    assertThatThrownBy(() -> restart(90).open(scope, "a")).isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void tamperingAndRevocationBlockUse() {
    var store = restart(0);
    var first = store.open(scope, "a");
    store.append(first, first.cursor(), 1, page);
    db.update("update ouf_sem.row_model_csv_page set sealed=gen_random_bytes(48) where scope_hash=?", scope);
    assertThatThrownBy(() -> store.load(first, 0)).isInstanceOf(SecurityException.class);
    store.discard(first, "BLOCKED");
    assertThat(state()).isEqualTo("BLOCKED/1/0");
  }

  @Test void deadlineRemovesAccessAndRestartCannotResetTheBudget() {
    var store = restart(0);
    var claim = store.open(scope, "a");
    store.append(claim, claim.cursor(), 1, page);
    restart(86400).expire();
    assertThat(state()).isEqualTo("EXHAUSTED/1/0");
    assertThatThrownBy(() -> restart(86401).open(scope, "a")).isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void lastAttemptIsFiniteEvenAcrossCrashes() {
    restart(0).open(scope, "a");
    db.update("update ouf_sem.row_model_csv_checkpoint set attempt=127 where scope_hash=?", scope);
    var last = restart(31);
    var claim = last.open(scope, "a");
    assertThatThrownBy(() -> last.pause(claim, Duration.ZERO)).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(state()).isEqualTo("EXHAUSTED/128/0");
    assertThatThrownBy(() -> restart(600).open(scope, "a")).isInstanceOf(RowModelRemote.Stale.class);
  }
}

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
    for (String pin : java.util.List.of("pin", "live"))
      db.update("""
          insert into ouf_sem.row_model_pin_locator
          (tenant_id,source_id,profile_hash,profile_id,profile_version,practice_ref,pin_version,pin_hash)
          values (?,?,?,gen_random_uuid(),1,gen_random_uuid(),1,?)
          """, scope, pin, pin, pin);
  }

  @AfterEach void cleanup() {
    db.update("delete from ouf_sem.row_model_pin_locator where tenant_id=?", scope);
    db.update("delete from ouf_sem.row_model_csv_review where practice_hash=?", scope);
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

  @Test void permanentPostgresFailureBlocksTheSameReviewAcrossRestart() {
    var store = restart(0);
    var review = new RowModelCsvStore.Review(scope, 2, 1, "basis", scope, "pin", "identity");
    var change = RowModelJson.JSON.missingNode();
    var claim = store.admit(scope, review, "intent", change).claim();
    assertThatThrownBy(() -> store.attempt(claim, () -> {
      db.execute("do $$ begin raise insufficient_privilege using message = 'internal'; end $$");
      return null;
    })).isInstanceOf(org.springframework.dao.DataAccessException.class);
    assertThatThrownBy(() -> restart(60).admit(scope, review, "intent", change))
        .isInstanceOf(org.springframework.dao.NonTransientDataAccessException.class).hasNoCause();
    assertThatThrownBy(() -> restart(60).admit(scope, review, "other", change))
        .isInstanceOf(RowModelRemote.Stale.class);
    assertThat(state()).isEqualTo("BLOCKED/1/0");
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

  @Test void concurrentSendersShareTheLeaseAndCrashBudgetAndFenceTheLateReceipt() throws Exception {
    var store = restart(0);
    var review = new RowModelCsvStore.Review(scope, 2, 1, "first", scope, "pin", "identity");
    var claim = store.admit(scope, review, "intent", RowModelJson.JSON.missingNode()).claim();
    var actor = new it.comune.trieste.ouf.authorization.PrincipalContext("subject", "tenant",
        it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.SERVICE, "owner", "acr", "issuer", "audience",
        java.util.Set.of("ouf.semantic.row-model.assess"));
    store.sending(claim, review, page, actor);
    store.beforeSend(claim, review);
    assertThat(restart(29).due()).isNull();
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var barrier = new java.util.concurrent.CyclicBarrier(2);
      java.util.concurrent.Callable<RowModelCsvStore.Delivery> work = () -> {
        barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
        return restart(31).due();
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
      restart(32).acknowledge(delivery.claim(), review, "{}");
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
    restarted.expire();
    assertThat(state()).isEqualTo("EXHAUSTED/1/1");
    assertThat(db.queryForObject("select phase from ouf_sem.row_model_csv_status where scope_hash=?",
        String.class, scope)).isEqualTo("RECONCILE");
    assertThat(restarted.due()).isNull();
    assertThat(db.queryForObject("select sealed from ouf_sem.row_model_csv_review where scope_hash=?",
        byte[].class, scope)).hasSize(page.length + 28);
    assertThatThrownBy(() -> restarted.admit(scope, review, "intent", RowModelJson.JSON.missingNode())).isInstanceOf(RowModelRemote.Stale.class);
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
    var next = restart(31);
    var second = next.open(scope, "a");
    next.append(second, second.cursor(), 1, page);
    assertThatThrownBy(() -> next.block(first)).isInstanceOf(RowModelRemote.Stale.class);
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
    store.block(first);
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

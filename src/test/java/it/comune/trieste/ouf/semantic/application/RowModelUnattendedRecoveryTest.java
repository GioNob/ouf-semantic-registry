package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelCatalog.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.read;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelGatewayClient;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** D-155: what can pass passes without a person, across restarts and beyond every former limit. */
@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.catalogs="})
class RowModelUnattendedRecoveryTest {
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  private final String tenant = UUID.randomUUID().toString();
  private final Instant start = Instant.parse("2026-12-01T10:00:00Z");
  private final List<String> sent = new ArrayList<>();
  private final RowModelGateway owner = mock(RowModelGateway.class);
  private RuntimeException fault;

  private Clock at(long seconds) { return Clock.fixed(start.plusSeconds(seconds), ZoneOffset.UTC); }

  // Every call is a new process: nothing may depend on memory.
  private RowModelOutbox queue(long seconds) { return new RowModelOutbox(db, tx, tenant, "a".repeat(64), at(seconds)); }

  private RowModelCatalogAttempts loads(long seconds) { return new RowModelCatalogAttempts(db, tx, tenant, at(seconds)); }

  private static Release release(int epoch) {
    String digest = "sha256:" + "%064x".formatted(epoch);
    return new Release(new Pins(epoch, digest, "c".repeat(64)),
        new View(new Catalog("v" + epoch, new UUID(0, epoch), digest), "d".repeat(64)), null, null);
  }

  private String state(int epoch) {
    return db.queryForObject("select state from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=?",
        String.class, tenant, epoch);
  }

  private String event(int epoch) {
    return db.queryForObject("select event_id::text from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=?",
        String.class, tenant, epoch);
  }

  @BeforeEach void announce() {
    doAnswer(call -> {
      sent.add(read(call.getArgument(0, byte[].class)).get("eventId").asText());
      if (fault != null) throw fault;
      return null;
    }).when(owner).catalogChanged(any());
    queue(0).observe(release(1));
    queue(0).observe(release(2));
  }

  static List<RuntimeException> temporary() {
    var token = mock(RowModelGatewayClient.CredentialFailure.class);
    when(token.getMessage()).thenReturn("GATEWAY_TOKEN_INVALID");
    return List.of(new RowModelGateway.Unavailable(Duration.ZERO), token,
        new org.springframework.jdbc.BadSqlGrammarException("fixture", "select 1", new java.sql.SQLException("denied", "42501")));
  }

  @ParameterizedTest @MethodSource("temporary")
  void announcementOutlivesMoreThanADayOfFaults(RuntimeException cause) {
    fault = cause;
    long now = 0;
    for (; now < 3 * 86400; now += 900) queue(now).deliver(owner, release(2).revision());
    assertThat(sent).hasSizeGreaterThan(200).containsOnly(event(2));
    assertThat(state(2)).isEqualTo("READY");
    assertThat(db.queryForObject("select previous_attempts+attempts from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=2",
        Integer.class, tenant)).isEqualTo(sent.size());
    assertThat(db.queryForObject("""
        select last_error is not null and failing_since=? and next_at>? from ouf_sem.row_model_catalog_outbox
        where tenant_id=? and epoch=2
        """, Boolean.class, java.sql.Timestamp.from(start), java.sql.Timestamp.from(start.plusSeconds(now - 900)), tenant)).isTrue();
    fault = null;
    queue(now).deliver(owner, release(2).revision());
    int total = sent.size();
    queue(now + 2000).deliver(owner, release(2).revision());
    assertThat(sent).hasSize(total).containsOnly(event(2));
    assertThat(state(2)).isEqualTo("ACKED");
  }

  @Test void waitsGrowToAQuarterOfAnHourAndHonourTheRecipient() {
    fault = new RowModelGateway.Unavailable(Duration.ZERO);
    long now = 0;
    for (int wait : new int[]{5, 15, 60, 300, 900, 900}) {
      queue(now).deliver(owner, release(2).revision());
      int calls = sent.size();
      queue(now + wait - 1).deliver(owner, release(2).revision());
      assertThat(sent).hasSize(calls);
      now += wait + wait / 5 + 1;
    }
    fault = new RowModelGateway.Unavailable(Duration.ofHours(5));
    queue(now).deliver(owner, release(2).revision());
    int calls = sent.size();
    queue(now + 17999).deliver(owner, release(2).revision());
    assertThat(sent).hasSize(calls);
    fault = new RowModelGateway.Unavailable(Duration.ofHours(48));
    queue(now + 18000).deliver(owner, release(2).revision());
    fault = null;
    queue(now + 18000 + 172799).deliver(owner, release(2).revision());
    assertThat(state(2)).isEqualTo("READY");
    queue(now + 18000 + 172800).deliver(owner, release(2).revision());
    assertThat(state(2)).isEqualTo("ACKED");
  }

  @Test void refusedAnnouncementNeitherBlocksTheNextReleaseNorStopsForGood() {
    fault = new RowModelGateway.Rejected();
    queue(0).deliver(owner, release(2).revision());
    assertThat(state(2)).isEqualTo("BLOCKED");
    assertThat(queue(0).stopped()).isOne();
    fault = null;
    queue(1).observe(release(3));
    queue(1).deliver(owner, release(3).revision());
    assertThat(sent).containsExactly(event(2), event(3));
    assertThat(state(3)).isEqualTo("ACKED");
    assertThat(queue(1).pending()).isZero();

    queue(2).observe(release(4));
    fault = new RowModelGateway.Rejected();
    queue(2).deliver(owner, release(4).revision());
    fault = null;
    queue(3).deliver(owner, release(4).revision());
    assertThat(state(4)).isEqualTo("BLOCKED");
    queue(2 + 1080).deliver(owner, release(4).revision());
    assertThat(state(4)).isEqualTo("ACKED");
  }

  // Onboarding acknowledges only the release it reads back from /catalog, and answers 409 to any other.
  @Test void onlyTheCurrentReleaseCanBeAcknowledgedSoItAloneIsSent() {
    doAnswer(call -> {
      var body = read(call.getArgument(0, byte[].class));
      sent.add(body.get("eventId").asText());
      if (!"v3".equals(body.at("/catalog/version").asText())) throw new RowModelGateway.Unavailable(Duration.ZERO);
      return null;
    }).when(owner).catalogChanged(any());
    queue(0).observe(release(3));
    for (int now = 0; now < 10; now += 5) queue(now).deliver(owner, release(3).revision());
    assertThat(sent).containsExactly(event(3));
    assertThat(queue(10).pending()).isZero();
  }

  @ParameterizedTest @ValueSource(strings = {"BLOCKED", "EXHAUSTED", "CLAIMED"})
  void rowsStoppedByThePreviousVersionResumeAfterTheUpgrade(String stopped) {
    // As the previous version left them: the stopped head and a release queued behind it.
    queue(0).observe(release(3));
    db.update("""
        update ouf_sem.row_model_catalog_outbox set attempts=128,state=case epoch when 2 then ? else 'READY' end
        where tenant_id=? and epoch in (2,3)
        """, stopped, tenant);
    queue(30 * 86400).deliver(owner, release(3).revision());
    assertThat(sent).containsExactly(event(3));
    assertThat(List.of(state(2), state(3))).containsOnly("ACKED");
    db.update("update ouf_sem.row_model_catalog_outbox set attempts=128,state=? where tenant_id=? and epoch=3", stopped, tenant);
    queue(30 * 86400).deliver(owner, release(3).revision());
    assertThat(sent).containsExactly(event(3), event(3));
    assertThat(state(3)).isEqualTo("ACKED");
  }

  @Test void anotherDestinationLeavesTheAnnouncementForTheRightOne() {
    new RowModelOutbox(db, tx, tenant, "b".repeat(64), at(0)).deliver(owner, release(2).revision());
    assertThat(sent).isEmpty();
    queue(1).deliver(owner, release(2).revision());
    assertThat(state(2)).isEqualTo("ACKED");
  }

  @Test void newRecipientGetsWhatIsStillUnconfirmedWithTheSameIdentity() {
    fault = new RowModelGateway.Unavailable(Duration.ofHours(20));
    queue(1).deliver(owner, release(2).revision());
    fault = null;
    var moved = new RowModelOutbox(db, tx, tenant, "b".repeat(64), at(2));
    assertThatThrownBy(moved::currentRevision).isInstanceOf(Unavailable.class);
    moved.observe(release(2));
    moved.deliver(owner, moved.currentRevision());
    assertThat(sent).containsExactly(event(2), event(2));
    assertThat(state(2)).isEqualTo("ACKED");
    moved.observe(release(3));
    moved.deliver(owner, release(3).revision());
    assertThat(state(3)).isEqualTo("ACKED");
  }

  @Test void newRecipientGetsAlsoAnAnnouncementWaitingUnderABaseline() {
    var same = new Release(new Pins(3, release(2).pins().catalogHash(), "c".repeat(64)), release(2).view(), null, null);
    queue(1).observe(same);
    assertThat(state(3)).isEqualTo("BASELINE");
    var moved = new RowModelOutbox(db, tx, tenant, "b".repeat(64), at(2));
    moved.observe(same);
    moved.deliver(owner, moved.currentRevision());
    assertThat(sent).containsExactly(event(2));
    assertThat(state(2)).isEqualTo("ACKED");
  }

  @Test void newRecipientDoesNotGetAgainWhatWasConfirmed() {
    queue(1).deliver(owner, release(2).revision());
    var moved = new RowModelOutbox(db, tx, tenant, "b".repeat(64), at(2));
    moved.observe(release(2));
    moved.deliver(owner, moved.currentRevision());
    assertThat(sent).hasSize(1);
  }

  @Test void catalogLoadOutlivesMoreThanADayOfFaults() {
    long now = 0;
    int builds = 0;
    for (; now < 3 * 86400; now += 900, builds++) {
      var attempt = loads(now).begin("pins");
      loads(now).failed(attempt, null);
    }
    assertThat(builds).isGreaterThan(200);
    var recovered = loads(now).begin("pins");
    loads(now).publish(recovered, () -> {});
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_catalog_load where tenant_id=?",
        Integer.class, tenant)).isZero();
  }

  @Test void refusedFilesAreCheckedAgainWhenRestoredAndAtOnceWhenReplaced() {
    loads(0).failed(loads(0).begin("pins"), "pins");
    assertThatThrownBy(() -> loads(1).begin("pins")).isExactlyInstanceOf(Unavailable.class);
    var replaced = loads(1).begin("other");
    loads(1).failed(replaced, "other");
    var restored = loads(1 + 18).begin("other");
    assertThat(restored.number()).isEqualTo(3);
  }

  @Test void reviewStoppedByADatabaseFailureResumesAndAnyOtherStopStays() {
    String before = "sha256:" + "e".repeat(64);
    var key = new javax.crypto.spec.SecretKeySpec(new byte[32], "AES");
    String stopped = "db-" + tenant, refused = "refused-" + tenant;
    try {
      new RowModelCsvStore(db, tx, key, at(0)).open(stopped, before);
      new RowModelCsvStore(db, tx, key, at(0)).open(refused, "pin");
      // The previous version deleted the pages of the stopped reading and left its cursor.
      db.update("""
          update ouf_sem.row_model_csv_checkpoint set state='BLOCKED',database_failure=scope_hash=?,
            page_count=1,next_offset=10,byte_count=100 where scope_hash in (?,?)
          """, stopped, stopped, refused);
      var later = new RowModelCsvStore(db, tx, key, at(3600));
      later.expire();
      assertThat(later.open(stopped, "v2:pin").cursor()).isEqualTo(new RowModelCsvStore.Cursor(0, 0, 0));
      assertThatThrownBy(() -> later.open(refused, "pin")).isInstanceOf(RowModelRemote.Stale.class);
    } finally {
      db.update("delete from ouf_sem.row_model_csv_checkpoint where scope_hash in (?,?)", stopped, refused);
    }
  }

  @ParameterizedTest @ValueSource(strings = {"BLOCKED", "EXHAUSTED", "BUILDING", "PAUSED"})
  void loadStoppedByThePreviousVersionResumesAfterTheUpgrade(String stopped) {
    loads(0).begin("pins");
    db.update("update ouf_sem.row_model_catalog_load set state=?,attempts=128,next_at=?,rejected_pin=? where tenant_id=?",
        stopped, java.sql.Timestamp.from(start), "BLOCKED".equals(stopped) ? "pins" : null, tenant);
    assertThat(loads(30 * 86400).begin("pins").state()).isEqualTo("BUILDING");
  }
}

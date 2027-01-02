package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelCatalog.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.catalogs="})
class RowModelOutboxRuntimeTest {
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  private final String tenant = UUID.randomUUID().toString();
  private final UUID publication = UUID.randomUUID();
  private final Instant start = Instant.parse("2026-12-01T10:00:00Z");
  private final RowModelGateway gateway = mock(RowModelGateway.class);

  private RowModelOutbox restart(long seconds) {
    return new RowModelOutbox(db, tx, tenant, "a".repeat(64), Clock.fixed(start.plusSeconds(seconds), ZoneOffset.UTC));
  }

  private Release release(int epoch) {
    String digest = "sha256:" + "b".repeat(64);
    return new Release(new Pins(epoch, digest, "c".repeat(64)),
        new View(new Catalog("v1", publication, digest), "%064x".formatted(epoch)), null, null);
  }

  @BeforeEach void change() {
    var queue = restart(0);
    queue.observe(release(1));
    queue.observe(release(1));
    assertThat(queue.pending()).isZero();
    queue.observe(release(2));
    restart(0).observe(release(2));
    assertThat(queue.pending()).isOne();
    assertThatThrownBy(() -> queue.observe(release(1))).isInstanceOf(Unavailable.class);
  }

  @Test void catalogLoadReservationSurvivesRestartAndFencesLatePublication() {
    var first = new RowModelCatalogAttempts(db, tx, tenant, Clock.fixed(start, ZoneOffset.UTC));
    var ticket = first.begin("pins");
    var afterCrash = new RowModelCatalogAttempts(db, tx, tenant, Clock.fixed(start.plusSeconds(301), ZoneOffset.UTC));
    assertThatThrownBy(() -> first.begin("pins")).isInstanceOf(Temporary.class);
    var next = afterCrash.begin("pins");
    assertThat(next.number()).isEqualTo(2);
    assertThat(next.deadline()).isEqualTo(ticket.deadline());
    assertThatThrownBy(() -> first.publish(ticket, () -> fail("expired builder"))).isInstanceOf(Temporary.class);
    var retry = afterCrash.failed(next, null);
    assertThatThrownBy(() -> afterCrash.begin("pins")).isInstanceOf(Temporary.class);
    var recovered = new RowModelCatalogAttempts(db, tx, tenant, Clock.fixed(retry.plusSeconds(1), ZoneOffset.UTC));
    var last = recovered.begin("pins");
    assertThat(last.number()).isEqualTo(3);
    var queue = restart(400);
    recovered.publish(last, () -> queue.observe(release(3)));
    queue.requireCurrent(release(3));
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_catalog_load where tenant_id=?",
        Integer.class, tenant)).isZero();
  }

  @Test void supersededInstallationLeavesOtherIncidentsUntouched() {
    var queue = restart(0);
    var admitted = release(2).pins();
    assertThat(queue.supersedes(admitted)).isFalse();
    assertThat(queue.supersedes(release(3).pins())).isFalse();
    assertThat(queue.supersedes(release(1).pins())).isTrue();
    // Live mode may admit a derived manifest at the very epoch of its base.
    assertThat(queue.supersedes(new Pins(2, "sha256:" + "d".repeat(64), admitted.mirrorManifestSha256()))).isTrue();

    var first = new RowModelCatalogAttempts(db, tx, tenant, Clock.fixed(start, ZoneOffset.UTC));
    first.withdraw(first.begin("old"));
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_catalog_load where tenant_id=?",
        Integer.class, tenant)).isZero();
    var ticket = first.begin("pins");
    var retry = first.failed(ticket, null);
    var later = new RowModelCatalogAttempts(db, tx, tenant, Clock.fixed(retry.plusSeconds(1), ZoneOffset.UTC));
    later.withdraw(later.begin("old"));
    var next = later.begin("pins");
    assertThat(next.number()).isEqualTo(2);
    assertThat(next.deadline()).isEqualTo(ticket.deadline());
  }

  private String state() {
    return db.queryForObject("""
        select state || '/' || attempts from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=2
        """, String.class, tenant);
  }

  @Test void matchingEpochAloneCannotAuthorizeADifferentCatalogOrGeneration() {
    var queue = restart(0);
    var current = release(2);
    var catalog = current.view().catalog();
    var otherCatalog = new Catalog(catalog.version(), UUID.randomUUID(), catalog.hash());
    queue.deliver(gateway, new Revision(2, new View(otherCatalog, current.view().generation())));
    queue.deliver(gateway, new Revision(2, new View(catalog, release(1).view().generation())));
    queue.deliver(gateway, new Revision(1, current.view()));
    verifyNoInteractions(gateway);
    assertThat(state()).isEqualTo("READY/0");
    queue.deliver(gateway, current.revision());
    verify(gateway).catalogChanged(any());
    assertThat(state()).isEqualTo("ACKED/1");
  }

  @Test void theNoticeNamesTheGenerationAsTheCatalogExchangeDoes() {
    var current = release(2);
    for (boolean codelists : new boolean[] {false, true}) {
      var owner = mock(RowModelGateway.class);
      db.update("update ouf_sem.row_model_catalog_outbox set state='READY',attempts=0,next_at=? where tenant_id=? and epoch=2",
          java.sql.Timestamp.from(start), tenant);
      new RowModelOutbox(db, tx, tenant, "a".repeat(64), Clock.fixed(start, ZoneOffset.UTC), codelists)
          .deliver(owner, current.revision());
      var body = org.mockito.ArgumentCaptor.forClass(byte[].class);
      verify(owner).catalogChanged(body.capture());
      assertThat(read(body.getValue()).path("generation").asText()).isEqualTo(
          codelists ? RowModelCatalog.exchangeView(current.view()).generation() : current.view().generation());
    }
  }

  @Test void wrappedDatabaseTimeoutRetainsTheSameOutboxEvent() {
    doThrow(new org.springframework.jdbc.CannotGetJdbcConnectionException("acquire",
        new java.sql.SQLTransientConnectionException())).doNothing().when(gateway).catalogChanged(any());
    restart(0).deliver(gateway, release(2).revision());
    assertThat(state()).isEqualTo("READY/1");
    restart(6).deliver(gateway, release(2).revision());
    assertThat(state()).isEqualTo("ACKED/2");
    var bodies = org.mockito.ArgumentCaptor.forClass(byte[].class);
    verify(gateway, times(2)).catalogChanged(bodies.capture());
    assertThat(bodies.getAllValues().getFirst()).isEqualTo(bodies.getAllValues().getLast());
  }

  @Test void ownerDeduplicatesAfterLongOutageAndRestart() {
    var sent = new ArrayList<String>();
    var committed = new HashMap<String, String>();
    doAnswer(call -> {
      assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      var payload = read(call.getArgument(0, byte[].class));
      assertThat(payload.size()).isEqualTo(3);
      UUID.fromString(payload.get("eventId").asText());
      assertThat(payload.get("catalog")).isEqualTo(JSON.<com.fasterxml.jackson.databind.JsonNode>valueToTree(release(2).view().catalog()));
      assertThat(payload.path("generation").asText()).isEqualTo(release(2).view().generation());
      sent.add(canonical(payload));
      var prior = committed.putIfAbsent(payload.get("eventId").asText(), hash(payload));
      if (prior != null) assertThat(prior).isEqualTo(hash(payload));
      if (sent.size() == 1) throw new RowModelGateway.Unavailable(Duration.ofHours(5));
      return null;
    }).when(gateway).catalogChanged(any());
    restart(0).deliver(gateway, release(2).revision());
    restart(17999).deliver(gateway, release(2).revision());
    assertThat(sent).hasSize(1);
    restart(18000).deliver(gateway, release(2).revision());
    restart(18001).deliver(gateway, release(2).revision());
    assertThat(sent).hasSize(2).containsOnly(sent.getFirst());
    assertThat(committed).hasSize(1);
    assertThat(state()).isEqualTo("ACKED/2");
  }

  @Test void aLongRefusalNeverDelaysTheConfirmationByMoreThanAMinute() {
    doThrow(new RowModelGateway.Rejected()).when(gateway).catalogChanged(any());
    for (int i = 0; i < 9; i++) restart(i * 61).deliver(gateway, release(2).revision());
    verify(gateway, times(9)).catalogChanged(any());
    assertThat(state()).isEqualTo("BLOCKED/9");
    // The permissions are open: the next notice closes the wait within the same minute.
    doNothing().when(gateway).catalogChanged(any());
    restart(8 * 61 + 59).deliver(gateway, release(2).revision());
    assertThat(state()).isEqualTo("BLOCKED/9");
    restart(9 * 61).deliver(gateway, release(2).revision());
    assertThat(state()).isEqualTo("ACKED/10");
  }

  @Test void expiredWorkerCannotCompleteAnotherClaim() {
    var denied = mock(RowModelGateway.class);
    doThrow(new RowModelGateway.Rejected()).when(denied).catalogChanged(any());
    var late = restart(0);
    doAnswer(call -> {
      restart(59).deliver(denied, release(2).revision());
      verifyNoInteractions(denied);
      restart(61).deliver(denied, release(2).revision());
      return null;
    }).when(gateway).catalogChanged(any());
    late.deliver(gateway, release(2).revision());
    verify(denied).catalogChanged(any());
    assertThat(state()).isEqualTo("BLOCKED/2");
  }

  @Test void renewalKeepsIdentityHistoryAndFencesConcurrentOperators() throws Exception {
    db.update("update ouf_sem.row_model_catalog_outbox set attempts=128,state='EXHAUSTED' where tenant_id=? and epoch=2", tenant);
    UUID id = db.queryForObject("select event_id from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=2",
        UUID.class, tenant);
    for (String invalid : List.of("   ", "a".repeat(513)))
      assertThatIllegalArgumentException().isThrownBy(() -> restart(2).renew(id, invalid, "operator", () -> "decision"));
    assertThatThrownBy(() -> restart(2).renew(id, "review", "operator", () -> { throw new SecurityException(); }))
        .isInstanceOf(SecurityException.class);
    assertThat(state()).isEqualTo("EXHAUSTED/128");
    java.util.concurrent.Callable<Boolean> task = () -> {
      try {
        restart(3).renew(id, "review", "operator", () -> UUID.randomUUID().toString());
        return true;
      } catch (RowModelRemote.Stale conflict) { return false; }
    };
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var results = pool.invokeAll(List.of(task, task));
      assertThat(List.of(results.getFirst().get(), results.getLast().get())).containsExactlyInAnyOrder(true, false);
    }
    assertThat(state()).isEqualTo("READY/0");
    assertThat(db.queryForObject("""
        select cumulative_attempts from ouf_sem.row_model_catalog_recovery where event_id=? and recovery_session=1
        """, Long.class, id)).isEqualTo(128L);
    restart(4).deliver(gateway, release(2).revision());
    verify(gateway).catalogChanged(argThat(body -> id.toString().equals(read(body).path("eventId").asText())));
    assertThat(state()).isEqualTo("ACKED/1");
  }

  @Test void proofDeduplicationSurvivesRestartAndIsTenantBound() {
    var proof = JSON.createObjectNode().put("generation", "a".repeat(64));
    String ref = new RowModelProofs(db).save(tenant, proof);
    assertThat(new RowModelProofs(db).save(tenant, proof)).isEqualTo(ref);
    assertThatThrownBy(() -> new RowModelProofs(db).find(UUID.randomUUID().toString(), proof))
        .isInstanceOf(RowModelRemote.Stale.class);
    assertThatThrownBy(() -> new RowModelProofs(db).find(tenant, proof.put("generation", "b".repeat(64))))
        .isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void renewalNeverShortensRetryAfterAndBlockedIsNotRenewable() {
    db.update("""
        update ouf_sem.row_model_catalog_outbox set attempts=128,state='EXHAUSTED',next_at=? where tenant_id=? and epoch=2
        """, java.sql.Timestamp.from(start.plusSeconds(18000)), tenant);
    var event = db.queryForObject("select event_id from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=2",
        UUID.class, tenant);
    doThrow(new RowModelGateway.Rejected()).when(gateway).catalogChanged(any());
    restart(1).renew(event, "restore", "operator", () -> "decision");
    restart(17999).deliver(gateway, release(2).revision());
    verifyNoInteractions(gateway);
    restart(18000).deliver(gateway, release(2).revision());
    assertThat(state()).isEqualTo("BLOCKED/1");
    assertThatThrownBy(() -> restart(18001).renew(event, "retry", "operator", () -> "decision"))
        .isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void deadlineOpensANewWindowForTheSameEvent() {
    restart(86400 - 10).deliver(gateway, release(2).revision());
    verify(gateway).catalogChanged(any());
    assertThat(state()).isEqualTo("ACKED/1");
    assertThat(db.queryForObject("""
        select recovery_session from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=2
        """, Integer.class, tenant)).isOne();
  }

  @Test void newReleaseTakesThePlaceOfAnyBacklog() {
    var queue = restart(0);
    db.update("""
        insert into ouf_sem.row_model_catalog_outbox
        (tenant_id,epoch,event_id,catalog_version,publication_set_id,catalog_hash,generation,
         destination_hash,state,deadline,next_at)
        select tenant_id,n,gen_random_uuid(),catalog_version,publication_set_id,catalog_hash,generation,
               destination_hash,state,deadline,next_at
        from ouf_sem.row_model_catalog_outbox cross join generate_series(3,257) s(n)
        where tenant_id=? and epoch=2
        """, tenant);
    assertThat(queue.pending()).isEqualTo(256);
    queue.observe(release(258));
    assertThat(queue.pending()).isOne();
    // A replica that validated another generation of the same epoch cannot announce it.
    queue.deliver(gateway, new Revision(258, release(259).view()));
    verifyNoInteractions(gateway);
    queue.deliver(gateway, release(258).revision());
    verify(gateway).catalogChanged(any());
    assertThat(queue.pending()).isZero();
  }


  @Test void largeRevocationSurvivesRestartPastNextDelivery(){
    var calls=new java.util.concurrent.atomic.AtomicInteger();
    var recipient=it.comune.trieste.ouf.semantic.adapters.discovery.RowModelGatewayClientTest.revokedRecipient(calls);
    restart(1).deliver(recipient,release(2).revision());
    restart(90000).deliver(recipient,release(2).revision());
    assertThat(calls).hasValue(1);
    assertThat(state()).isEqualTo("BLOCKED/1");
    assertThat(db.queryForObject("""
        select last_error from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=2
        """,String.class,tenant)).isEqualTo("HELD_REVOKED");
  }
  @Test void shortProviderDelayWinsAcrossRestart(){
    doThrow(new RowModelGateway.Unavailable(Duration.ofSeconds(2),"HTTP_503")).doNothing()
        .when(gateway).catalogChanged(any());
    restart(0).deliver(gateway,release(2).revision());
    restart(1).deliver(gateway,release(2).revision());
    assertThat(state()).isEqualTo("READY/1");
    restart(2).deliver(gateway,release(2).revision());
    assertThat(state()).isEqualTo("ACKED/2");
  }
}

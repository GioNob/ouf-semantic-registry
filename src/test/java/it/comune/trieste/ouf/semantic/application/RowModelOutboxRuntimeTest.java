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

@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.schema-gov.enabled=false"})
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

  private String state() {
    return db.queryForObject("""
        select state || '/' || attempts from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=2
        """, String.class, tenant);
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
    restart(0).deliver(gateway);
    restart(17999).deliver(gateway);
    assertThat(sent).hasSize(1);
    restart(18000).deliver(gateway);
    restart(18001).deliver(gateway);
    assertThat(sent).hasSize(2).containsOnly(sent.getFirst());
    assertThat(committed).hasSize(1);
    assertThat(state()).isEqualTo("ACKED/2");
  }

  @Test void expiredWorkerCannotCompleteAnotherClaimOrBypassRevocation() {
    var denied = mock(RowModelGateway.class);
    doThrow(new RowModelGateway.Rejected()).when(denied).catalogChanged(any());
    var late = restart(0);
    doAnswer(call -> {
      restart(1).deliver(denied);
      verifyNoInteractions(denied);
      restart(31).deliver(denied);
      return null;
    }).when(gateway).catalogChanged(any());
    late.deliver(gateway);
    restart(3600).deliver(denied);
    verify(denied).catalogChanged(any());
    assertThat(state()).isEqualTo("BLOCKED/2");
  }

  @Test void finiteBudgetsAndBlockedHeadSurviveNewReleases() {
    db.update("update ouf_sem.row_model_catalog_outbox set attempts=127 where tenant_id=? and epoch=2", tenant);
    doThrow(new RowModelGateway.Unavailable(Duration.ZERO)).when(gateway).catalogChanged(any());
    restart(1).deliver(gateway);
    restart(2).observe(release(3));
    restart(36000).deliver(gateway);
    verify(gateway).catalogChanged(any());
    assertThat(state()).isEqualTo("EXHAUSTED/128");
    assertThat(restart(36000).pending()).isEqualTo(2);
  }

  @Test void renewalKeepsIdentityHistoryAndFencesConcurrentOperators() throws Exception {
    db.update("update ouf_sem.row_model_catalog_outbox set attempts=128 where tenant_id=? and epoch=2", tenant);
    restart(1).deliver(gateway);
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
    restart(4).deliver(gateway);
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
    db.update("update ouf_sem.row_model_catalog_outbox set attempts=127 where tenant_id=? and epoch=2", tenant);
    var event = db.queryForObject("select event_id from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=2",
        UUID.class, tenant);
    doThrow(new RowModelGateway.Unavailable(Duration.ofHours(5))).doThrow(new RowModelGateway.Rejected())
        .when(gateway).catalogChanged(any());
    restart(0).deliver(gateway);
    restart(1).renew(event, "restore", "operator", () -> "decision");
    restart(17999).deliver(gateway);
    verify(gateway).catalogChanged(any());
    restart(18000).deliver(gateway);
    assertThat(state()).isEqualTo("BLOCKED/1");
    assertThatThrownBy(() -> restart(18001).renew(event, "retry", "operator", () -> "decision"))
        .isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void deadlineIncludesAttemptAndCannotRestart() {
    restart(86400 - 10).deliver(gateway);
    restart(86401).deliver(gateway);
    verifyNoInteractions(gateway);
    assertThat(state()).isEqualTo("EXHAUSTED/0");
  }

  @Test void admissionStopsBeforeOverflowAndResumesAfterDelivery() {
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
    assertThatThrownBy(() -> queue.observe(release(258))).isInstanceOf(Unavailable.class);
    queue.deliver(gateway);
    assertThat(queue.pending()).isEqualTo(255);
    queue.observe(release(258));
    assertThat(queue.pending()).isEqualTo(256);
  }
}

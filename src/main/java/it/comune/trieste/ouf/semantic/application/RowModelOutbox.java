package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelCatalog.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** An ordered stream per tenant. A failed head keeps its budget even when later releases arrive. */
public final class RowModelOutbox {
  private static final String PENDING = """
      from ouf_sem.row_model_catalog_outbox
      where tenant_id=? and state not in ('BASELINE','ACKED')
      """;
  private static final int[] DELAYS = {5, 15, 60, 300, 900};
  private static final int CAPACITY = 256;
  private static final int LEASE = 30;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final String tenant, destination;
  private final Clock clock;

  record Event(UUID eventId, Catalog catalog, String generation) {}
  private record Entry(long epoch, Event event, String destination, String state,
                       int attempts, Instant deadline, Instant next, long session) {}

  public RowModelOutbox(JdbcTemplate db, TransactionTemplate tx, String tenant, String destination, Clock clock) {
    this.db = db;
    this.tx = tx;
    this.tenant = tenant;
    this.destination = destination;
    this.clock = clock;
  }

  private Entry first(String query) {
    var entries = db.query("select * " + query, (rs, i) -> new Entry(rs.getLong("epoch"),
        new Event(rs.getObject("event_id", UUID.class),
            new Catalog(rs.getString("catalog_version"), rs.getObject("publication_set_id", UUID.class),
                rs.getString("catalog_hash")), rs.getString("generation")),
        rs.getString("destination_hash"), rs.getString("state"), rs.getInt("attempts"),
        rs.getTimestamp("deadline").toInstant(), rs.getTimestamp("next_at").toInstant(), rs.getLong("recovery_session")), tenant);
    return entries.isEmpty() ? null : entries.getFirst();
  }

  private Entry latest() {
    return first("from ouf_sem.row_model_catalog_outbox where tenant_id=? order by epoch desc limit 1");
  }

  private boolean matches(Entry entry, Release release) {
    return entry.event.catalog.equals(release.view().catalog())
        && entry.event.generation.equals(release.view().generation());
  }

  Revision currentRevision() {
    var entry = latest();
    if (entry == null || !destination.equals(entry.destination)) throw new Unavailable();
    return new Revision(entry.epoch, new View(entry.event.catalog, entry.event.generation));
  }

  /** An installation read from its file cannot produce the admitted release any more. */
  boolean supersedes(Pins installed) {
    var entry = latest();
    return entry != null && (entry.epoch > installed.epoch()
        || entry.epoch == installed.epoch() && !entry.event.catalog.hash().equals(installed.catalogHash()));
  }

  void requireCurrent(Release release) {
    if (!currentRevision().equals(release.revision())) throw new Unavailable();
  }

  private void lockStream() {
    // Serialize admission and claim even when the stream is initially empty.
    db.query("select pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { }, "row-model:" + tenant);
  }

  void observe(Release release) { observe(release, false); }

  // First D-180 publication must invalidate Onboarding's installed base too.
  void observePublication(Release release) { observe(release, true); }

  private void observe(Release release, boolean notifyFirst) {
    tx.executeWithoutResult(ignored -> {
      lockStream();
      var prior = latest();
      long epoch = release.pins().epoch();
      if (prior != null) {
        if (epoch <= prior.epoch) {
          requireCurrent(release);
          return;
        }
        if (!destination.equals(prior.destination)) throw new Unavailable();
        if (pending() >= CAPACITY) throw new AdmissionFull(release.revision());
      }
      var catalog = release.view().catalog();
      Instant now = clock.instant();
      db.update("""
          insert into ouf_sem.row_model_catalog_outbox
          (tenant_id,epoch,event_id,catalog_version,publication_set_id,catalog_hash,generation,
           destination_hash,state,deadline,next_at) values (?,?,?,?,?,?,?,?,?,?,?)
          """, tenant, epoch, UUID.randomUUID(), catalog.version(), catalog.publicationSetId(), catalog.hash(),
          release.view().generation(), destination,
          (prior == null ? !notifyFirst : matches(prior, release)) ? "BASELINE" : "READY",
          Timestamp.from(now.plus(Duration.ofHours(24))), Timestamp.from(now));
    });
  }

  int pending() { return db.queryForObject("select count(*) " + PENDING, Integer.class, tenant); }

  int stopped() {
    return db.queryForObject("select count(*) " + PENDING + " and state in ('BLOCKED','EXHAUSTED')",
        Integer.class, tenant);
  }

  public record RetryCommand(UUID eventId, String reason) {}

  public static RetryCommand retryCommand(byte[] bytes) {
    require(bytes.length <= 8192, "RETRY_SIZE");
    var command = read(bytes);
    require(command.size() == 2 && command.path("reason").isTextual(), "RETRY_COMMAND");
    return new RetryCommand(UUID.fromString(RowModelRemote.uuid(command.path("eventId"))), command.get("reason").textValue());
  }

  public void renew(UUID eventId, String reason, String actor, java.util.function.Supplier<String> authorize) {
    require(reason != null && !reason.isBlank() && reason.codePointCount(0, reason.length()) <= 512, "RETRY_REASON");
    var expected = first(PENDING + " order by epoch limit 1");
    if (expected == null || !expected.event.eventId.equals(eventId) || !"EXHAUSTED".equals(expected.state))
      throw new RowModelRemote.Stale();
    tx.executeWithoutResult(ignored -> {
      var head = first(PENDING + " order by epoch limit 1 for update");
      if (head == null || head.session != expected.session || !head.event.eventId.equals(eventId) || !"EXHAUSTED".equals(head.state)
          || !destination.equals(head.destination)) throw new RowModelRemote.Stale();
      String decision = authorize.get();
      if (decision == null || decision.isBlank()) throw new SecurityException();
      var now = clock.instant();
      var deadline = now.plus(Duration.ofHours(24));
      if (head.next.isAfter(deadline.minusSeconds(LEASE))) throw new RowModelRemote.Stale();
      int inserted = db.update("""
          insert into ouf_sem.row_model_catalog_recovery
          (event_id,recovery_session,actor,decision_ref,reason,exhausted_attempts,exhausted_deadline,
           cumulative_attempts,granted_at,attempt_limit,deadline)
          select event_id,recovery_session+1,?,?,?,attempts,deadline,previous_attempts+attempts,?,128,?
          from ouf_sem.row_model_catalog_outbox where event_id=? and tenant_id=? and recovery_session=?
          on conflict do nothing
          """, actor, decision, reason, Timestamp.from(now), Timestamp.from(deadline), eventId, tenant, head.session);
      if (inserted != 1 || db.update("""
          update ouf_sem.row_model_catalog_outbox
          set state='READY', recovery_session=recovery_session+1, previous_attempts=previous_attempts+attempts,
              attempts=0, deadline=?, next_at=greatest(next_at,?)
          where event_id=? and tenant_id=? and state='EXHAUSTED' and recovery_session=?
          """, Timestamp.from(deadline), Timestamp.from(now), eventId, tenant, head.session) != 1)
        throw new RowModelRemote.Stale();
    });
  }

  private Entry claim(Revision validated) {
    return tx.execute(ignored -> {
      lockStream();
      var head = first(PENDING + " order by epoch limit 1 for update");
      if (head == null || !Set.of("READY", "CLAIMED").contains(head.state)) return null;
      // Check the stream's latest revision, not the historical event at the FIFO head.
      // A newer validated release can drain a full stream while awaiting admission.
      var current = currentRevision();
      if (!current.equals(validated) && (current.epoch() >= validated.epoch() || pending() < CAPACITY))
        return null;
      var now = clock.instant();
      if (now.isBefore(head.next)) return null;
      if (!destination.equals(head.destination) || head.attempts >= 128 || now.plusSeconds(LEASE).isAfter(head.deadline)) {
        db.update("update ouf_sem.row_model_catalog_outbox set state=? where event_id=?",
            destination.equals(head.destination) ? "EXHAUSTED" : "BLOCKED", head.event.eventId);
        return null;
      }
      // A crashed sender consumes an attempt. Reconciliation uses the original eventId at the owner.
      var lease = now.plusSeconds(LEASE);
      db.update("""
          update ouf_sem.row_model_catalog_outbox set state='CLAIMED', attempts=attempts+1, next_at=?
          where event_id=?
          """, Timestamp.from(lease), head.event.eventId);
      return new Entry(head.epoch, head.event, destination, "CLAIMED", head.attempts + 1, head.deadline, lease, head.session);
    });
  }

  private void finish(Entry claim, String state, Instant next) {
    db.update("""
        update ouf_sem.row_model_catalog_outbox set state=?, next_at=?
        where event_id=? and state='CLAIMED' and attempts=? and recovery_session=? and next_at>?
        """, state, Timestamp.from(next), claim.event.eventId, claim.attempts, claim.session, Timestamp.from(clock.instant()));
  }

  void deliver(RowModelGateway gateway, Revision validated) {
    var claim = claim(validated);
    if (claim == null) return;
    try {
      gateway.catalogChanged(canonical(JSON.valueToTree(claim.event)).getBytes(UTF_8));
    } catch (RuntimeException failure) {
      var requested = RowModelFailure.retryAfter(failure);
      if (requested == null) {
        finish(claim, "BLOCKED", clock.instant());
        return;
      }
      long base = DELAYS[Math.min(claim.attempts, DELAYS.length) - 1] * 1000L;
      Duration delay = Duration.ofMillis(base + ThreadLocalRandom.current().nextLong(base / 5 + 1));
      if (requested.compareTo(delay) > 0) delay = requested;
      var now = clock.instant();
      if (claim.attempts >= 128 || delay.compareTo(Duration.between(now, claim.deadline.minusSeconds(LEASE))) > 0) {
        // An unrepresentable hold must never be shortened into a renewable budget.
        if (delay.compareTo(Duration.ofDays(365000)) > 0) finish(claim, "BLOCKED", now);
        else finish(claim, "EXHAUSTED", now.plus(delay));
      } else finish(claim, "READY", now.plus(delay));
      return;
    }
    finish(claim, "ACKED", clock.instant());
  }
}

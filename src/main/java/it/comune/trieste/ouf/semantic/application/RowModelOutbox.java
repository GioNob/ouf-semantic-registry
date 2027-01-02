package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelCatalog.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One announcement per tenant: the current release. Onboarding acknowledges an event only while it equals
 * the catalog served by Semantic, and then invalidates every practice bound to any other release. An older
 * event therefore can never be acknowledged, and the newer one has its whole effect: it takes its place.
 *
 * READY -> CLAIMED -> ACKED. A failure that can pass returns to READY. A rejected event is BLOCKED: it holds
 * neither the catalog nor the next release, and is checked again at the same pace. No state waits for a person.
 * EXHAUSTED is only read, from the previous version.
 */
public final class RowModelOutbox {
  private static final String PENDING = """
      from ouf_sem.row_model_catalog_outbox
      where tenant_id=? and state not in ('BASELINE','ACKED')
      """;
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RowModelOutbox.class);
  private static final int LEASE = OwnerDeadline.CALLBACK_LEASE_SECONDS;
  private static final Duration WINDOW = Duration.ofHours(24);
  // One small notice per tenant. A longer pause only delays who waits for the confirmation.
  private static final Duration PACE = Duration.ofMinutes(1);
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final String tenant, destination;
  private final Clock clock;
  private final boolean codelists;

  record Event(UUID eventId, Catalog catalog, String generation) {}
  private record Entry(long epoch, Event event, String destination, String state,
                       int attempts, Instant deadline, Instant next, long session) {}

  public RowModelOutbox(JdbcTemplate db, TransactionTemplate tx, String tenant, String destination, Clock clock) {
    this(db, tx, tenant, destination, clock, false);
  }

  public RowModelOutbox(JdbcTemplate db, TransactionTemplate tx, String tenant, String destination, Clock clock,
      boolean codelists) {
    this.db = db;
    this.tx = tx;
    this.tenant = tenant;
    this.destination = destination;
    this.clock = clock;
    this.codelists = codelists;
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

  // The configuration of the replica that loads the catalog decides the recipient. What is still unconfirmed
  // goes to the new one with the same eventId, at once: the old waits belonged to the old recipient.
  void redirect() {
    tx.executeWithoutResult(ignored -> {
      lockStream();
      var prior = latest();
      if (prior == null || destination.equals(prior.destination)) return;
      // The head may be a BASELINE with the announcement still waiting below it.
      db.update("""
          update ouf_sem.row_model_catalog_outbox set destination_hash=?,next_at=?,
            state=case when starts_with(last_error,'HELD_') then 'BLOCKED' when state in ('BASELINE','ACKED') then state else 'READY' end
          where tenant_id=? and (epoch=? or state not in ('BASELINE','ACKED'))
          """, destination, Timestamp.from(clock.instant()), tenant, prior.epoch);
      log.warn("row-model notifications have a new recipient epoch={}", prior.epoch);
    });
  }

  void observe(Release release) { observe(release, false); }

  // First D-180 publication must invalidate Onboarding's installed base too.
  void observePublication(Release release) { observe(release, true); }

  private void observe(Release release, boolean notifyFirst) {
    tx.executeWithoutResult(ignored -> {
      lockStream();
      redirect();
      var prior = latest();
      long epoch = release.pins().epoch();
      if (prior != null) {
        if (epoch <= prior.epoch) {
          requireCurrent(release);
          return;
        }
      }
      boolean unchanged = prior == null ? !notifyFirst : matches(prior, release);
      var catalog = release.view().catalog();
      Instant now = clock.instant();
      db.update("""
          insert into ouf_sem.row_model_catalog_outbox
          (tenant_id,epoch,event_id,catalog_version,publication_set_id,catalog_hash,generation,
           destination_hash,state,deadline,next_at) values (?,?,?,?,?,?,?,?,?,?,?)
          """, tenant, epoch, UUID.randomUUID(), catalog.version(), catalog.publicationSetId(), catalog.hash(),
          release.view().generation(), destination, unchanged ? "BASELINE" : "READY",
          Timestamp.from(now.plus(WINDOW)), Timestamp.from(now));
      if (!unchanged) supersede(epoch);
    });
  }

  // The predecessor reads ACKED as delivered, so a return does not send an event nobody can accept.
  private void supersede(long epoch) {
    db.update("""
        update ouf_sem.row_model_catalog_outbox set state='ACKED'
        where tenant_id=? and epoch<? and state not in ('BASELINE','ACKED')
          and not starts_with(coalesce(last_error,''),'HELD_')
        """, tenant, epoch);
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
      var event = first(PENDING + " order by epoch desc limit 1 for update");
      // Onboarding reads back /catalog: announce only what this replica validated as current.
      // After a change of destination, wait for redirect.
      if (event == null || !destination.equals(event.destination) || !currentRevision().equals(validated)) return null;
      var now = clock.instant();
      if (now.isBefore(event.next)) return null;
      if ("BLOCKED".equals(event.state) && Boolean.TRUE.equals(db.queryForObject(
          "select starts_with(last_error,'HELD_') from ouf_sem.row_model_catalog_outbox where event_id=?",
          Boolean.class, event.event.eventId))) return null;
      int attempts = event.attempts;
      long session = event.session;
      var deadline = event.deadline;
      if (attempts >= 128 || now.plusSeconds(LEASE).isAfter(deadline)) {
        // The window bounds the counter, not the delivery. The new one keeps the slowest pace reached.
        attempts = Math.min(attempts, RowModelFailure.DELAYS.length);
        session++;
        deadline = now.plus(WINDOW);
        log.warn("row-model notification still pending event={} epoch={} window={}", event.event.eventId, event.epoch, session);
      }
      // A crashed sender consumes an attempt. Reconciliation uses the original eventId at the owner.
      var lease = now.plusSeconds(LEASE);
      db.update("""
          update ouf_sem.row_model_catalog_outbox set state='CLAIMED', previous_attempts=previous_attempts+attempts-?,
            attempts=?+1, recovery_session=?, deadline=?, next_at=? where event_id=?
          """, attempts, attempts, session, Timestamp.from(deadline), Timestamp.from(lease), event.event.eventId);
      return new Entry(event.epoch, event.event, destination, "CLAIMED", attempts + 1, deadline, lease, session);
    });
  }

  private boolean finish(Entry claim, String state, Instant next) {
    return db.update("""
        update ouf_sem.row_model_catalog_outbox set state=?, next_at=?
        where event_id=? and state='CLAIMED' and attempts=? and recovery_session=? and next_at>?
        """, state, Timestamp.from(next), claim.event.eventId, claim.attempts, claim.session,
        Timestamp.from(clock.instant())) == 1;
  }

  // The recipient compares the notice with the catalog it reads: both must name the generation the same way.
  private Event notice(Event event) {
    return codelists ? new Event(event.eventId, event.catalog,
        CodelistEvidenceReader.generation(new View(event.catalog, event.generation))) : event;
  }

  void deliver(RowModelGateway gateway, Revision validated) {
    var claim = claim(validated);
    if (claim == null) return;
    try (var window = OwnerDeadline.until(clock, claim.next)) {
      gateway.catalogChanged(canonical(JSON.valueToTree(notice(claim.event))).getBytes(UTF_8));
    } catch (RuntimeException failure) {
      var requested = RowModelFailure.retryAfter(failure);
      boolean supplied = failure instanceof RowModelGateway.Unavailable response && response.retryAfterSupplied;
      var delay = requested != null && (supplied || requested.isPositive())
          ? requested : Collections.min(List.of(RowModelFailure.backoff(claim.attempts), PACE));
      var next = clock.instant().plus(delay);
      var denial = failure instanceof RowModelGateway.Rejected rejected ? rejected.denial : null;
      String cause = denial != null ? "HELD_" + denial : RowModelFailure.code(failure);
      tx.executeWithoutResult(ignored -> {
        if (finish(claim, requested == null ? "BLOCKED" : "READY", next)) db.update("""
            update ouf_sem.row_model_catalog_outbox set last_error=?, failing_since=coalesce(failing_since,?) where event_id=?
            """, cause, Timestamp.from(clock.instant()), claim.event.eventId);
      });
      if (denial != null) {
        log.warn("row-model notification HELD event={} cause={} action=REQUEST_NEW_THS_CONFIRMATION",
            claim.event.eventId, cause);
        return;
      }
      log.warn("row-model notification waiting event={} cause={} attempts={} next={}", claim.event.eventId,
          cause, claim.attempts, next);
      return;
    }
    tx.executeWithoutResult(ignored -> {
      // Rows left behind by the predecessor share the fate of the release that replaced them.
      if (!finish(claim, "ACKED", clock.instant())) return;
      db.update("""
          update ouf_sem.row_model_catalog_outbox set last_error=null, failing_since=null where event_id=?
          """, claim.event.eventId);
      supersede(claim.epoch);
    });
  }
}

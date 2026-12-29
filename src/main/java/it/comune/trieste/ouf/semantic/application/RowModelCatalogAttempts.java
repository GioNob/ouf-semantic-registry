package it.comune.trieste.ouf.semantic.application;

import java.sql.Timestamp;
import java.time.*;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** One open incident per load or publication key. A crashed loader consumes its reservation. */
final class RowModelCatalogAttempts {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final String key;
  private final Long generation;
  private final Clock clock;

  RowModelCatalogAttempts(JdbcTemplate db, TransactionTemplate tx, String tenant, Clock clock) {
    this(db, tx, tenant, clock, null);
  }

  private RowModelCatalogAttempts(JdbcTemplate db, TransactionTemplate tx, String key, Clock clock, Long generation) {
    this.generation = generation;
    this.db = db;
    this.tx = tx;
    this.key = key;
    this.clock = clock;
  }

  RowModelCatalogAttempts publication(String identity, long frameGeneration) {
    return new RowModelCatalogAttempts(db, tx, operation(key, identity), clock, frameGeneration);
  }

  static String operation(String tenant, String identity) {
    return SemanticReadService.definitionSha256(tenant + "\n" + identity);
  }

  // Only fixed identifiers and the numeric generation of the reservation enter the predicate.
  private String sql(String template) {
    return generation == null ? template.formatted("ouf_sem.row_model_catalog_load", "tenant_id")
        : template.formatted("ouf_sem.ontopia_publication_attempt", "frame_generation=" + generation + " and operation_id");
  }

  record Attempt(UUID token, int number, Instant deadline, Instant next, String state, String rejected) {
    boolean expired(Instant now) { return number >= 128 || !now.isBefore(deadline); }
  }

  static Instant retryAt(Instant now, int number) {
    return now.plus(RowModelFailure.backoff(number));
  }

  Attempt begin(String pins) {
    Attempt reserved = tx.execute(status -> {
      var now = clock.instant();
      var deadline = Timestamp.from(now.plus(Duration.ofHours(24)));
      var start = Timestamp.from(now);
      if (generation == null) {
        db.update("""
            insert into ouf_sem.row_model_catalog_load(tenant_id,deadline,next_at,failing_since)
            values (?,?,?,?) on conflict do nothing
            """, key, deadline, start, start);
      } else {
        db.execute("set local lock_timeout='3s'");
        db.update("""
            insert into ouf_sem.ontopia_publication_attempt(operation_id,frame_generation,deadline,next_at,failing_since)
            values (?,?,?,?,?) on conflict do nothing
            """, key, generation, deadline, start, start);
      }
      Attempt prior;
      try {
        prior = db.queryForObject(sql("""
          select * from %s where %s=? for update
          """), (rs, i) -> new Attempt(rs.getObject("token", UUID.class), rs.getInt("attempts"),
          rs.getTimestamp("deadline").toInstant(), rs.getTimestamp("next_at").toInstant(),
          rs.getString("state"), rs.getString("rejected_pin")), key);
      } catch (org.springframework.dao.EmptyResultDataAccessException committed) {
        // A concurrent commit can remove the reservation between INSERT and SELECT.
        throw new RowModelCatalog.Temporary();
      }
      now = clock.instant();
      if (generation != null) {
        // A poll after next_at is not permission to reopen a rejected or spent publication.
        if ("BLOCKED".equals(prior.state))
          throw new RowModelCatalog.Rejected(retryAt(now, RowModelFailure.DELAYS.length));
        if ("EXHAUSTED".equals(prior.state)) throw new RowModelCatalog.Exhausted();
        boolean leased = "BUILDING".equals(prior.state) && now.isBefore(prior.next);
        if (!now.isBefore(prior.deadline) || (!leased && prior.number >= 128)) {
          db.update(sql("update %s set state='EXHAUSTED' where %s=?"), key);
          return null;
        }
      }
      if (now.isBefore(prior.next)) {
        switch (prior.state) {
          case "BUILDING" -> throw new RowModelCatalog.Temporary();
          case "BLOCKED" -> {
            if (pins.equals(prior.rejected)) throw new RowModelCatalog.Unavailable();
          }
          case "EXHAUSTED" -> throw new RowModelCatalog.Exhausted(prior.next);
          default -> throw new RowModelCatalog.Temporary(prior.next);
        }
      }
      var token = UUID.randomUUID();
      var until = now.plusSeconds(300);
      db.update(sql("""
          update %s set token=?, attempts=attempts+1, state='BUILDING',
            next_at=?, rejected_pin=null where %s=?
          """), token, Timestamp.from(until), key);
      return new Attempt(token, prior.number + 1, prior.deadline, until, "BUILDING", null);
    });
    // Let the exhaustion transition commit even after a crash on the last attempt.
    if (reserved == null) throw new RowModelCatalog.Exhausted();
    return reserved;
  }

  // Removal and outbox admission commit together or both roll back. No index work in the transaction.
  void publish(Attempt attempt, Runnable admission) {
    tx.executeWithoutResult(status -> {
      if (generation != null) db.execute("set local lock_timeout='3s'");
      if (generation != null && !clock.instant().isBefore(attempt.deadline)) throw new RowModelCatalog.Temporary();
      if (db.update(sql("""
          delete from %s where %s=? and token=? and state='BUILDING'
            and next_at>?
          """), key, attempt.token, Timestamp.from(clock.instant())) != 1) throw new RowModelCatalog.Temporary();
      admission.run();
      var now = clock.instant();
      if (!now.isBefore(attempt.next) || generation != null && !now.isBefore(attempt.deadline)
          || Thread.currentThread().isInterrupted())
        throw new RowModelCatalog.Temporary();
    });
  }

  // A superseded replica gives its attempt back. An incident opened by others keeps its history.
  void withdraw(Attempt attempt) {
    if (attempt.number == 1)
      db.update(sql("delete from %s where %s=? and token=? and state='BUILDING' and next_at>?"), key, attempt.token, Timestamp.from(clock.instant()));
    else db.update(sql("""
        update %s set state='PAUSED', attempts=attempts-1, next_at=?
          where %s=? and token=? and state='BUILDING' and next_at>?
        """), Timestamp.from(clock.instant()), key, attempt.token, Timestamp.from(clock.instant()));
  }

  Instant failed(Attempt attempt, String rejected) {
    return failed(attempt, rejected, null);
  }

  Instant refusedFile(Attempt attempt, String key) {
    return failed(attempt, key, retryAt(clock.instant(), RowModelFailure.DELAYS.length));
  }

  Instant failed(Attempt attempt, String rejected, Instant minimum) {
    var now = clock.instant();
    boolean slow = attempt.expired(now) || generation != null && rejected != null;
    var next = retryAt(now, slow ? RowModelFailure.DELAYS.length : attempt.number);
    if (minimum != null && minimum.isAfter(next)) next = minimum;
    String state = rejected != null ? "BLOCKED" : attempt.expired(now) ? "EXHAUSTED" : "PAUSED";
    if (db.update(sql("""
        update %s set state=?, next_at=?, rejected_pin=?
          where %s=? and token=? and state='BUILDING' and next_at>?
        """), state, Timestamp.from(next), rejected, key, attempt.token, Timestamp.from(now)) != 1)
      throw new RowModelCatalog.Temporary();
    return next;
  }
}

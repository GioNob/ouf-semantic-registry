package it.comune.trieste.ouf.semantic.application;

import java.sql.Timestamp;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** One open incident per load or publication key. A crashed loader consumes its reservation. */
final class RowModelCatalogAttempts {
  private static final int[] DELAYS = {5, 15, 60, 300, 900};
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final String key;
  private final boolean publication;
  private final Clock clock;

  RowModelCatalogAttempts(JdbcTemplate db, TransactionTemplate tx, String tenant, Clock clock) {
    this(db, tx, tenant, clock, false);
  }

  private RowModelCatalogAttempts(JdbcTemplate db, TransactionTemplate tx, String key, Clock clock, boolean publication) {
    this.publication = publication;
    this.db = db;
    this.tx = tx;
    this.key = key;
    this.clock = clock;
  }

  RowModelCatalogAttempts publication(String identity) {
    return new RowModelCatalogAttempts(db, tx, operation(key, identity), clock, true);
  }

  static String operation(String tenant, String identity) {
    return SemanticReadService.definitionSha256(tenant + "\n" + identity);
  }

  // Only these two fixed identifier pairs are interpolated. All values remain bound.
  private String sql(String template) {
    return publication ? template.formatted("ouf_sem.ontopia_publication_attempt", "operation_id")
        : template.formatted("ouf_sem.row_model_catalog_load", "tenant_id");
  }

  record Attempt(UUID token, int number, Instant deadline, Instant next, String state, String rejected) {
    boolean expired(Instant now) { return number >= 128 || !now.isBefore(deadline); }
  }

  static Instant retryAt(Instant now, int number) {
    long base = DELAYS[Math.min(number, DELAYS.length) - 1] * 1000L;
    return now.plusMillis(base + ThreadLocalRandom.current().nextLong(base / 5 + 1));
  }

  Attempt begin(String pins) {
    Attempt reserved = tx.execute(status -> {
      if (publication) db.execute("set local lock_timeout='3s'");
      var now = clock.instant();
      db.update(sql("""
          insert into %s(%s,deadline,next_at)
          values (?,?,?) on conflict do nothing
          """), key, Timestamp.from(now.plus(Duration.ofHours(24))), Timestamp.from(now));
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
      if ("BLOCKED".equals(prior.state) && (publication || pins.equals(prior.rejected))) throw new RowModelCatalog.Unavailable();
      if (now.isBefore(prior.next) && now.isBefore(prior.deadline) && "BUILDING".equals(prior.state))
        throw new RowModelCatalog.Temporary(); // Poll for completion, not just lease expiry.
      if (prior.expired(now) || "EXHAUSTED".equals(prior.state)) {
        db.update(sql("update %s set state='EXHAUSTED' where %s=?"), key);
        return null;
      }
      if (now.isBefore(prior.next)) throw new RowModelCatalog.Temporary(prior.next);
      var token = UUID.randomUUID();
      var until = now.plusSeconds(300);
      if (until.isAfter(prior.deadline)) until = prior.deadline;
      db.update(sql("""
          update %s set token=?, attempts=attempts+1, state='BUILDING',
            next_at=?, rejected_pin=null where %s=?
          """), token, Timestamp.from(until), key);
      return new Attempt(token, prior.number + 1, prior.deadline, until, "BUILDING", null);
    });
    if (reserved == null) throw new RowModelCatalog.Exhausted();
    return reserved;
  }

  // Removal and outbox admission commit together or both roll back. No index work in the transaction.
  void publish(Attempt attempt, Runnable admission) {
    tx.executeWithoutResult(status -> {
      if (publication) db.execute("set local lock_timeout='3s'");
      if (db.update(sql("""
          delete from %s where %s=? and token=? and state='BUILDING'
            and next_at>?
          """), key, attempt.token, Timestamp.from(clock.instant())) != 1) throw new RowModelCatalog.Temporary();
      admission.run();
      if (!clock.instant().isBefore(attempt.next) || Thread.currentThread().isInterrupted())
        throw new RowModelCatalog.Temporary();
    });
  }

  // A superseded replica gives its attempt back. An incident opened by others keeps its history.
  void withdraw(Attempt attempt) {
    if (attempt.number == 1)
      db.update(sql("delete from %s where %s=? and token=? and state='BUILDING'"), key, attempt.token);
    else db.update(sql("""
        update %s set state='PAUSED', attempts=attempts-1, next_at=?
          where %s=? and token=? and state='BUILDING'
        """), Timestamp.from(clock.instant()), key, attempt.token);
  }

  Instant failed(Attempt attempt, String rejected) {
    var now = clock.instant();
    var next = rejected == null ? retryAt(now, attempt.number) : now;
    String state = attempt.expired(now) || !next.isBefore(attempt.deadline) ? "EXHAUSTED"
        : rejected == null ? "PAUSED" : "BLOCKED";
    if (db.update(sql("""
        update %s set state=?, next_at=?, rejected_pin=?
          where %s=? and token=? and state='BUILDING' and next_at>?
        """), state, Timestamp.from(next), rejected, key, attempt.token, Timestamp.from(now)) != 1)
      throw new RowModelCatalog.Temporary();
    if ("EXHAUSTED".equals(state)) throw new RowModelCatalog.Exhausted();
    return next;
  }
}

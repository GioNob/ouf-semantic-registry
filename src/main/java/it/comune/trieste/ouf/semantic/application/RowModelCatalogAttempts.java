package it.comune.trieste.ouf.semantic.application;

import java.sql.Timestamp;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** One open load incident per tenant. A crashed loader consumes its reservation. */
final class RowModelCatalogAttempts {
  private static final int[] DELAYS = {5, 15, 60, 300, 900};
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final String tenant;
  private final Clock clock;

  RowModelCatalogAttempts(JdbcTemplate db, TransactionTemplate tx, String tenant, Clock clock) {
    this.db = db;
    this.tx = tx;
    this.tenant = tenant;
    this.clock = clock;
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
      var now = clock.instant();
      db.update("""
          insert into ouf_sem.row_model_catalog_load(tenant_id,deadline,next_at)
          values (?,?,?) on conflict do nothing
          """, tenant, Timestamp.from(now.plus(Duration.ofHours(24))), Timestamp.from(now));
      var prior = db.queryForObject("""
          select * from ouf_sem.row_model_catalog_load where tenant_id=? for update
          """, (rs, i) -> new Attempt(rs.getObject("token", UUID.class), rs.getInt("attempts"),
          rs.getTimestamp("deadline").toInstant(), rs.getTimestamp("next_at").toInstant(),
          rs.getString("state"), rs.getString("rejected_pin")), tenant);
      now = clock.instant();
      if ("BLOCKED".equals(prior.state) && pins.equals(prior.rejected)) throw new RowModelCatalog.Unavailable();
      if (now.isBefore(prior.next) && now.isBefore(prior.deadline) && "BUILDING".equals(prior.state))
        throw new RowModelCatalog.Temporary(); // Poll for completion, not just lease expiry.
      if (prior.expired(now) || "EXHAUSTED".equals(prior.state)) {
        db.update("update ouf_sem.row_model_catalog_load set state='EXHAUSTED' where tenant_id=?", tenant);
        return null;
      }
      if (now.isBefore(prior.next)) throw new RowModelCatalog.Temporary(prior.next);
      var token = UUID.randomUUID();
      var until = now.plusSeconds(300);
      if (until.isAfter(prior.deadline)) until = prior.deadline;
      db.update("""
          update ouf_sem.row_model_catalog_load set token=?, attempts=attempts+1, state='BUILDING',
            next_at=?, rejected_pin=null where tenant_id=?
          """, token, Timestamp.from(until), tenant);
      return new Attempt(token, prior.number + 1, prior.deadline, until, "BUILDING", null);
    });
    if (reserved == null) throw new RowModelCatalog.Exhausted();
    return reserved;
  }

  // Removal and outbox admission commit together or both roll back. No index work in the transaction.
  void publish(Attempt attempt, Runnable admission) {
    tx.executeWithoutResult(status -> {
      if (db.update("""
          delete from ouf_sem.row_model_catalog_load where tenant_id=? and token=? and state='BUILDING'
            and next_at>?
          """, tenant, attempt.token, Timestamp.from(clock.instant())) != 1) throw new RowModelCatalog.Temporary();
      admission.run();
      if (!clock.instant().isBefore(attempt.next) || Thread.currentThread().isInterrupted())
        throw new RowModelCatalog.Temporary();
    });
  }

  // A superseded replica gives its attempt back. An incident opened by others keeps its history.
  void withdraw(Attempt attempt) {
    if (attempt.number == 1)
      db.update("delete from ouf_sem.row_model_catalog_load where tenant_id=? and token=?", tenant, attempt.token);
    else db.update("""
        update ouf_sem.row_model_catalog_load set state='PAUSED', attempts=attempts-1, next_at=?
          where tenant_id=? and token=?
        """, Timestamp.from(clock.instant()), tenant, attempt.token);
  }

  Instant failed(Attempt attempt, String rejected) {
    var now = clock.instant();
    var next = rejected == null ? retryAt(now, attempt.number) : now;
    String state = attempt.expired(now) || !next.isBefore(attempt.deadline) ? "EXHAUSTED"
        : rejected == null ? "PAUSED" : "BLOCKED";
    if (db.update("""
        update ouf_sem.row_model_catalog_load set state=?, next_at=?, rejected_pin=?
          where tenant_id=? and token=? and state='BUILDING' and next_at>?
        """, state, Timestamp.from(next), rejected, tenant, attempt.token, Timestamp.from(now)) != 1)
      throw new RowModelCatalog.Temporary();
    if ("EXHAUSTED".equals(state)) throw new RowModelCatalog.Exhausted();
    return next;
  }
}

package it.comune.trieste.ouf.semantic.application;

import java.sql.Timestamp;
import java.time.*;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One open load incident per tenant. A crashed loader consumes its reservation.
 * PAUSED -> BUILDING -> removed on admission, else PAUSED again. BLOCKED means that these exact files were
 * refused: a new installation is tried at once, the same one at the pace of the incident, since a file can be
 * restored under unchanged pins. EXHAUSTED is only read, from the previous version.
 */
final class RowModelCatalogAttempts {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RowModelCatalogAttempts.class);
  private static final Duration WINDOW = Duration.ofHours(24);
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
    return now.plus(RowModelFailure.backoff(number));
  }

  Attempt begin(String pins) {
    return tx.execute(status -> {
      var now = clock.instant();
      db.update("""
          insert into ouf_sem.row_model_catalog_load(tenant_id,deadline,next_at)
          values (?,?,?) on conflict do nothing
          """, tenant, Timestamp.from(now.plus(WINDOW)), Timestamp.from(now));
      var prior = db.queryForObject("""
          select * from ouf_sem.row_model_catalog_load where tenant_id=? for update
          """, (rs, i) -> new Attempt(rs.getObject("token", UUID.class), rs.getInt("attempts"),
          rs.getTimestamp("deadline").toInstant(), rs.getTimestamp("next_at").toInstant(),
          rs.getString("state"), rs.getString("rejected_pin")), tenant);
      now = clock.instant();
      if (now.isBefore(prior.next)) switch (prior.state) {
        case "BUILDING" -> throw new RowModelCatalog.Temporary(); // Poll for completion, not just lease expiry.
        case "BLOCKED" -> { if (pins.equals(prior.rejected)) throw new RowModelCatalog.Unavailable(); }
        default -> throw new RowModelCatalog.Temporary(prior.next);
      }
      int number = prior.number;
      var deadline = prior.deadline;
      if (prior.expired(now)) {
        // The window includes the time spent switched off. It bounds the counter, never the recovery.
        number = Math.min(number, RowModelFailure.DELAYS.length);
        deadline = now.plus(WINDOW);
        log.warn("row-model catalog still not loaded tenant={} attempts={}", tenant, prior.number);
      }
      var token = UUID.randomUUID();
      var until = now.plusSeconds(300);
      db.update("""
          update ouf_sem.row_model_catalog_load set token=?, attempts=?, deadline=?, state='BUILDING',
            next_at=?, rejected_pin=null where tenant_id=?
          """, token, number + 1, Timestamp.from(deadline), Timestamp.from(until), tenant);
      return new Attempt(token, number + 1, deadline, until, "BUILDING", null);
    });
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
    var next = retryAt(now, attempt.number);
    String state = rejected == null ? "PAUSED" : "BLOCKED";
    if (db.update("""
        update ouf_sem.row_model_catalog_load set state=?, next_at=?, rejected_pin=?
          where tenant_id=? and token=? and state='BUILDING' and next_at>?
        """, state, Timestamp.from(next), rejected, tenant, attempt.token, Timestamp.from(now)) != 1)
      throw new RowModelCatalog.Temporary();
    return next;
  }
}

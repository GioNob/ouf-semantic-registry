package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.sql.Timestamp;
import java.time.*;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** D-174. An HTTP replay cannot grant itself another window. Only one probe per hour and scope. */
final class CsvReaderRecovery {
  static final String PREFIX = "csv-reader-v1:";
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final String destination;

  CsvReaderRecovery(JdbcTemplate db, TransactionTemplate tx, Clock clock, String destination) {
    this.db = db;
    this.tx = tx;
    this.clock = clock;
    this.destination = destination;
  }

  static boolean exhausted(RowModelCsvStore.Claim claim, Instant next) {
    return claim.attempt() >= 128 || !next.isBefore(claim.deadline());
  }

  RowModelCsvStore.Checkpoint lockState(String scope) {
    var states = db.queryForList("""
        select reader_state from ouf_sem.row_model_csv_checkpoint
        where scope_hash=? and reader_state is not null for update
        """, String.class, scope);
    return states.isEmpty() ? null : RowModelCsvStore.Checkpoint.valueOf(states.getFirst());
  }

  // Called in the successor admission transaction, after identity and lineage checks.
  void supersede(String scope, RowModelCsvStore.Checkpoint previous) {
    if (previous == RowModelCsvStore.Checkpoint.SUPERSEDED) throw new RowModelRemote.Stale();
    if (db.update("""
        update ouf_sem.row_model_csv_checkpoint set reader_state='SUPERSEDED',reader_probe=null
        where scope_hash=? and reader_state=?
        """, scope, previous.name()) != 1) throw new RowModelRemote.Stale();
    // A daily attempt can still have an open incident while READING or BLOCKED.
    int retired = db.update("""
          update ouf_sem.csv_reader_window set superseded_at=?
          where scope_hash=? and superseded_at is null and recovered_at is null
          """, Timestamp.from(clock.instant()), scope);
    if (previous == RowModelCsvStore.Checkpoint.EXHAUSTED && retired != 1) throw new RowModelRemote.Stale();
  }

  Duration pause(RowModelCsvStore.Claim claim, String dependency, Duration delay) {
    var now = clock.instant();
    boolean stop = claim.daily() || exhausted(claim, now.plus(delay));
    boolean daily = claim.daily() || stop && RowModelFailure.UNKNOWN.equals(dependency);
    var wait = daily && delay.compareTo(Duration.ofDays(1)) < 0 ? Duration.ofDays(1) : delay;
    var next = now.plus(wait);
    tx.executeWithoutResult(status -> {
      if (db.update("""
          update ouf_sem.row_model_csv_checkpoint set reader_state=?,next_at=?,reader_dependency=?,reader_destination=?,reader_daily=?
          where scope_hash=? and snapshot_hash=? and session_id=? and attempt=? and deadline=? and reader_state='READING'
            and next_at>?
          """, stop ? "EXHAUSTED" : "PAUSED", Timestamp.from(next), daily ? RowModelFailure.UNKNOWN : dependency,
          destination, daily, claim.scope(),
          claim.pin(), claim.session(), claim.attempt(), Timestamp.from(claim.deadline()), Timestamp.from(now)) != 1)
        throw new RowModelRemote.Stale();
      if (stop && !claim.daily()) record(claim, dependency);
    });
    return wait;
  }

  private void record(RowModelCsvStore.Claim claim, String dependency) {
    db.update("""
        insert into ouf_sem.csv_reader_window(scope_hash,session_id,deadline,dependency,attempts,exhausted_at)
        values (?,?,?,?,?,?)
        """, claim.scope(), claim.session(), Timestamp.from(claim.deadline()), dependency,
        claim.attempt(), Timestamp.from(clock.instant()));
  }

  private record Probe(String scope, String cause, UUID token) {}

  void poll(RowModelGateway gateway, RowModelCatalog catalog) {
    var probe = tx.execute(status -> {
      var now = clock.instant();
      var rows = db.query("""
          select scope_hash,coalesce(reader_dependency,'DATABASE') from ouf_sem.row_model_csv_checkpoint
          where reader_destination=? and next_at<=? and not reader_daily
            and (reader_state='EXHAUSTED' or reader_state in ('PAUSED','READING') and (attempt>=128 or deadline<=?))
          order by next_at,scope_hash limit 1 for update skip locked
          """, (rs,i) -> new Probe(rs.getString(1),rs.getString(2),UUID.randomUUID()),
          destination, Timestamp.from(now), Timestamp.from(now));
      if (rows.isEmpty()) return null;
      var p = rows.getFirst();
      db.update("""
          insert into ouf_sem.csv_reader_window(scope_hash,session_id,deadline,dependency,attempts,exhausted_at)
          select scope_hash,session_id,deadline,?,attempt,? from ouf_sem.row_model_csv_checkpoint
          where scope_hash=? and reader_state<>'EXHAUSTED'
          """, p.cause, Timestamp.from(now), p.scope);
      // The window may expire during a pause or after a worker crash.
      if (RowModelFailure.UNKNOWN.equals(p.cause)) {
        db.update("""
            update ouf_sem.row_model_csv_checkpoint set reader_state='EXHAUSTED',reader_daily=true,
              reader_probe=null,next_at=? where scope_hash=?
            """, Timestamp.from(now.plus(Duration.ofDays(1))), p.scope);
        return null;
      }
      db.update("""
          update ouf_sem.row_model_csv_checkpoint set reader_state='EXHAUSTED',reader_probe=?,next_at=? where scope_hash=?
          """, p.token, Timestamp.from(now.plusSeconds(3600)), p.scope);
      return p;
    });
    if (probe == null) return;
    boolean ready = switch (probe.cause) {
      case "DATABASE" -> db.queryForObject("select 1 from ouf_sem.row_model_csv_checkpoint where scope_hash=?",
          Integer.class, probe.scope) == 1;
      case "CATALOG" -> catalog.snapshot() != null;
      default -> gateway.readerProbe(probe.scope, probe.cause);
    };
    if (!ready) return;
    tx.executeWithoutResult(status -> {
      var now = Timestamp.from(clock.instant());
      if (db.update("""
          update ouf_sem.row_model_csv_checkpoint set reader_state='READY',reader_probe=null,next_at=?
          where scope_hash=? and reader_probe=? and reader_state='EXHAUSTED' and next_at>?
          """, now, probe.scope, probe.token, now) != 1) throw new RowModelRemote.Stale();
      if (db.update("""
          update ouf_sem.csv_reader_window set recovered_at=? where scope_hash=? and recovered_at is null and superseded_at is null
          """, now, probe.scope) != 1) throw new RowModelRemote.Stale();
    });
  }
}

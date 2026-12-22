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

  static String dependency(RuntimeException failure) {
    if (failure instanceof RowModelCatalog.Temporary) return "CATALOG";
    if (failure instanceof org.springframework.dao.TransientDataAccessException
        || failure instanceof org.springframework.jdbc.CannotGetJdbcConnectionException) return "DATABASE";
    if (failure instanceof RowModelGateway.Unavailable unavailable) {
      if ("WINDOW_ENDED".equals(unavailable.getMessage())) return "DATABASE";
      String code = unavailable.getMessage();
      if (code == null || code.matches("HTTP_(408|425|429|500|502|503|504)|INTERRUPTED|PROVIDER_(TIMEOUT|UNAVAILABLE|IO_ERROR)"))
        return unavailable.route;
    }
    return null;
  }

  void pause(RowModelCsvStore.Claim claim, String dependency, Duration delay) {
    var now = clock.instant();
    var next = now.plus(delay);
    boolean stop = exhausted(claim, next);
    tx.executeWithoutResult(status -> {
      if (db.update("""
          update ouf_sem.row_model_csv_checkpoint set state=?,next_at=?,reader_claim=gen_random_uuid(),reader_dependency=?,reader_destination=?
          where scope_hash=? and snapshot_hash=? and session_id=? and attempt=? and deadline=? and state='READING'
            and next_at>?
          """, stop ? "EXHAUSTED" : "PAUSED", Timestamp.from(next), dependency, destination, claim.scope(),
          claim.pin(), claim.session(), claim.attempt(), Timestamp.from(claim.deadline()), Timestamp.from(now)) != 1)
        throw new RowModelRemote.Stale();
      if (stop) record(claim, dependency);
    });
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
          where snapshot_hash like 'csv-reader-v1:%' and reader_destination=? and next_at<=?
            and (state='EXHAUSTED' or state in ('PAUSED','READING') and (attempt>=128 or deadline<=?))
            and not reader_ready order by next_at,scope_hash limit 1 for update skip locked
          """, (rs,i) -> new Probe(rs.getString(1),rs.getString(2),UUID.randomUUID()),
          destination, Timestamp.from(now), Timestamp.from(now));
      if (rows.isEmpty()) return null;
      var p = rows.getFirst();
      db.update("""
          insert into ouf_sem.csv_reader_window(scope_hash,session_id,deadline,dependency,attempts,exhausted_at)
          select scope_hash,session_id,deadline,?,attempt,? from ouf_sem.row_model_csv_checkpoint
          where scope_hash=? and state<>'EXHAUSTED'
          """, p.cause, Timestamp.from(now), p.scope);
      db.update("""
          update ouf_sem.row_model_csv_checkpoint set state='EXHAUSTED',reader_claim=gen_random_uuid(),reader_probe=?,next_at=? where scope_hash=?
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
          update ouf_sem.row_model_csv_checkpoint set reader_ready=true,reader_probe=null,next_at=?
          where scope_hash=? and reader_probe=? and state='EXHAUSTED' and next_at>?
          """, now, probe.scope, probe.token, now) != 1) throw new RowModelRemote.Stale();
      if (db.update("""
          update ouf_sem.csv_reader_window set recovered_at=? where scope_hash=? and recovered_at is null
          """, now, probe.scope) != 1) throw new RowModelRemote.Stale();
    });
  }
}

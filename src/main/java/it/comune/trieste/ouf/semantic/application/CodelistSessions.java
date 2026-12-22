package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.sql.Timestamp;
import java.time.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Reserve before I/O. Only sealed input and actor identity survive, never a bearer token. */
final class CodelistSessions {
  record Claim(String tenant, String operation, long session, long fence, int attempts, long cumulative,
               Instant deadline, String state, Instant next) {}
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final Clock clock;

  CodelistSessions(JdbcTemplate db, Clock clock) {
    this.db = db;
    this.clock = clock;
    tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(db.getDataSource())));
  }

  void remember(String tenant, String source) {
    db.update("insert into ouf_sem.codelist_scope values (?,?,?) on conflict do nothing",
        tenant, CodelistExchangeStore.scope(tenant, source), source);
  }

  long epoch(String tenant, String scope, String cause, RowModelNegotiation config) {
    var sources = db.queryForList("""
        select source_hash from ouf_sem.codelist_scope where tenant_id=? and scope_hash=?
        """, String.class, tenant, scope);
    // A request can encounter pressure even before reservation.
    if (sources.isEmpty() && config.sources() != null) for (var entry : config.sources()) {
      String digest = hash(JSON.valueToTree(entry.sourceId()));
      if (scope.equals(CodelistExchangeStore.scope(tenant,digest))) sources = List.of(digest);
    }
    if (sources.isEmpty()) {
      sources = db.queryForList("""
          select distinct h from (select 'sha256:' || encode(sha256(convert_to(to_json(source_id)::text,'UTF8')),'hex') h
          from ouf_sem.row_model_pin_locator where tenant_id=?) s
          where 'sha256:' || encode(sha256(convert_to('[' || to_json(?::text)::text ||
          ',"ouf.semantic.row-model.assess/codelist:' || h || '"]','UTF8')),'hex')=?
          """, String.class, tenant, tenant, scope);
    }
    if (sources.size() != 1 || !scope.equals(CodelistExchangeStore.scope(tenant,sources.getFirst())))
      throw new SecurityException();
    String source = sources.getFirst();
    boolean unknown = "SOURCE_OUTCOME_UNKNOWN".equals(cause);
    Boolean ready = db.queryForObject("""
        select not pg_is_in_recovery() and current_setting('transaction_read_only')='off'
          and (select count(*) from ouf_sem.codelist_pending where tenant_id=?) < 64
          and (select count(*) from ouf_sem.codelist_pending where tenant_id=? and source_hash=?) < 8
          and not exists (select 1 from ouf_sem.codelist_pending p join ouf_sem.codelist_session s
            using(tenant_id,operation) where tenant_id=? and source_hash=? and state in ('OPEN','PAUSED','RUNNING')
            and (next_at > ? or ? and state='RUNNING'))
          and coalesce((select sum(stored_bytes) from ouf_sem.codelist_upload where tenant_id=?),0)
            + coalesce((select sum(octet_length(sealed)) from ouf_sem.codelist_artifact where tenant_id=?),0)
            < 1073741824
        """, Boolean.class, tenant, tenant, source, tenant, source, Timestamp.from(clock.instant()), unknown, tenant, tenant);
    if (!Boolean.TRUE.equals(ready)) return 0;
    return db.queryForObject("select nextval('ouf_sem.codelist_ready_epoch')", Long.class);
  }

  private Claim current(String tenant, String operation) {
    return db.queryForObject("""
        select session_no,fence,attempts,cumulative,deadline,state,next_at from ouf_sem.codelist_session
        where tenant_id=? and operation=? and state <> 'RENEWED' for update
        """, (rs,i) -> new Claim(tenant, operation, rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getLong(4),
            rs.getTimestamp(5).toInstant(), rs.getString(6), rs.getTimestamp(7).toInstant()), tenant, operation);
  }

  private int start(String tenant, String operation, long number, long cumulative, Instant now) {
    return db.update("""
        insert into ouf_sem.codelist_session values (?, ?, ?, 'RUNNING', ?, ?, ?, 1, ?, ?, 'PIN', null)
        on conflict do nothing
        """, tenant, operation, number, Timestamp.from(now), Timestamp.from(now.plusSeconds(86400)),
        Timestamp.from(now.plusSeconds(300)), cumulative + 1, cumulative + 1);
  }

  record Pending(String operation, byte[] sealed) {}

  Pending due(String tenant) {
    var rows = db.query("""
        select p.operation,p.sealed from ouf_sem.codelist_pending p join ouf_sem.codelist_session s
        using(tenant_id,operation) where tenant_id=? and s.state in ('OPEN','PAUSED','RUNNING')
        and next_at<=? order by next_at,p.operation limit 1
        """, (rs,i) -> new Pending(rs.getString(1), rs.getBytes(2)), tenant, Timestamp.from(clock.instant()));
    return rows.isEmpty() ? null : rows.getFirst();
  }

  Claim reserve(String tenant, String operation) { return reserve(tenant, operation, null, null); }

  Claim reserve(String tenant, String operation, String source, byte[] sealed) {
    return tx.execute(status -> {
      var now = clock.instant();
      if (start(tenant, operation, 1, 0, now) == 1) {
        if (sealed != null) {
          // Admission is serialized only for this short transaction. No database lock during evaluation.
          db.query("select pg_advisory_xact_lock(hashtextextended(?, 169))", (rs,i) -> true, tenant);
          if (db.update("""
              insert into ouf_sem.codelist_pending
              select ?,?,?,? where (select count(*) from ouf_sem.codelist_pending where tenant_id=?) < 64
              and (select count(*) from ouf_sem.codelist_pending where tenant_id=? and source_hash=?) < 8
              """, tenant, operation, source, sealed, tenant, tenant, source) != 1)
            throw new RowModelGateway.Unavailable(Duration.ofSeconds(60),"HTTP_429");
        }
        return current(tenant, operation);
      }
      var c = current(tenant, operation);
      if ("DONE".equals(c.state())) return c;
      if ("BLOCKED".equals(c.state())) throw new RowModelRemote.Stale();
      if (now.isBefore(c.next())) throw new RowModelGateway.Unavailable(Duration.between(now, c.next()));
      // OPEN admits only recovery probes. A restart is not a recovery signal.
      boolean probe = c.attempts() >= 128 || !now.isBefore(c.deadline()) || "OPEN".equals(c.state());
      db.update("""
          update ouf_sem.codelist_session set state=?, attempts=attempts+?, cumulative=cumulative+?,
          reason=case when state='RUNNING' then 'SOURCE_OUTCOME_UNKNOWN' else reason end,
          fence=fence+1, next_at=? where tenant_id=? and operation=? and session_no=?
          """, probe ? "OPEN" : "RUNNING", probe ? 0 : 1, probe ? 0 : 1,
          Timestamp.from(now.plusSeconds(probe ? 3600 : 300)), tenant, operation, c.session());
      return current(tenant, operation);
    });
  }

  Claim healthy(Claim c) {
    if (!"OPEN".equals(c.state())) return c;
    return tx.execute(status -> {
      if (!current(c.tenant(), c.operation()).equals(c)) throw new RowModelRemote.Stale();
      // Authority, catalog and owner pin were just checked by executeVerification.
      String reason = db.queryForObject("""
          select reason from ouf_sem.codelist_session where tenant_id=? and operation=? and session_no=?
          """, String.class, c.tenant(), c.operation(), c.session());
      if ("STORE_FULL".equals(reason) && !Boolean.TRUE.equals(db.queryForObject("""
          select coalesce((select sum(stored_bytes) from ouf_sem.codelist_upload where tenant_id=?),0)
              + coalesce((select sum(octet_length(sealed)) from ouf_sem.codelist_artifact where tenant_id=?),0)
              < 1073741824
          """, Boolean.class,c.tenant(),c.tenant()))) throw new RowModelGateway.Unavailable(Duration.ofHours(1),"STORE_FULL");
      // Older sessions recorded exception names. Require the store probe for unclassified causes too.
      if (!"PIN".equals(reason) && !"CATALOG".equals(reason) && !"AUTHORITY".equals(reason)) {
        Boolean ready = db.queryForObject("""
            select current_setting('transaction_read_only') = 'off' and not pg_is_in_recovery()
            from ouf_sem.codelist_session s
            left join ouf_sem.codelist_evaluation e using (tenant_id,operation)
            left join ouf_sem.codelist_receipt r using (tenant_id,operation)
            where s.tenant_id=? and s.operation=? and s.state='OPEN'
            """, Boolean.class, c.tenant(), c.operation());
        if (!Boolean.TRUE.equals(ready)) throw new RowModelGateway.Unavailable(Duration.ofHours(1));
      }
      db.update("""
          update ouf_sem.codelist_session set state='RENEWED' where tenant_id=? and operation=? and session_no=?
          """, c.tenant(), c.operation(), c.session());
      if (start(c.tenant(), c.operation(), c.session()+1, c.cumulative(), clock.instant()) != 1)
        throw new RowModelRemote.Stale();
      return current(c.tenant(), c.operation());
    });
  }

  void check(Claim c) {
    if (!current(c.tenant(), c.operation()).equals(c)) throw new RowModelRemote.Stale();
    if (!clock.instant().isBefore(c.deadline())) throw new RowModelGateway.Unavailable(Duration.ZERO);
  }

  ObjectNode evaluate(Claim c, String binding, java.util.function.Supplier<ObjectNode> compute) {
    var saved = db.query("""
        select binding,result::text,result_hash from ouf_sem.codelist_evaluation
        where tenant_id=? and operation=?
        """, (rs,i) -> {
          if (!binding.equals(rs.getString(1))) throw new RowModelRemote.Stale();
          var result = read(rs.getBytes(2));
          require(hash(result).equals(rs.getString(3)), "CODELIST_CHECKPOINT");
          return result;
        }, c.tenant(), c.operation());
    if (!saved.isEmpty()) return saved.getFirst();
    if ("DONE".equals(c.state())) throw new RowModelRemote.Stale();
    var result = compute.get();
    tx.executeWithoutResult(status -> {
      check(c);
      db.update("""
          insert into ouf_sem.codelist_evaluation values (?,?,?,cast(? as jsonb),?)
          """, c.tenant(), c.operation(), binding, canonical(result), hash(result));
      db.update("""
          update ouf_sem.codelist_session set checkpoint='EVALUATED'
          where tenant_id=? and operation=? and session_no=?
          """, c.tenant(), c.operation(), c.session());
    });
    return result;
  }

  void complete(Claim c, Runnable persist) {
    tx.executeWithoutResult(status -> {
      check(c);
      persist.run();
      db.update("delete from ouf_sem.codelist_pending where tenant_id=? and operation=?", c.tenant(), c.operation());
      check(c);
      db.update("""
          update ouf_sem.codelist_session set state='DONE',checkpoint='RECEIPT',reason=null
          where tenant_id=? and operation=? and session_no=?
          """, c.tenant(), c.operation(), c.session());
    });
  }

  private static boolean transientDatabase(RuntimeException failure) {
    if (!RowModelFailure.temporaryDatabase(failure)) return false;
    boolean transientCause = false;
    var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
    for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
      if (cause instanceof org.springframework.dao.TransientDataAccessException
          || cause instanceof java.sql.SQLTransientException
          || cause instanceof org.springframework.transaction.TransactionTimedOutException)
        transientCause = true;
      if (cause instanceof java.sql.SQLException sql && sql.getSQLState() != null) {
        switch (sql.getSQLState()) {
          case "08000", "08001", "08003", "08006", "40001", "40P01", "55P03",
               "57P01", "57P02", "57P03", "53300" -> transientCause = true;
          default -> { return false; }
        }
      }
    }
    return transientCause;
  }

  RuntimeException failed(Claim c, RuntimeException failure) {
    if ("DONE".equals(c.state())) return failure;
    Duration hint = switch (failure) {
      case RowModelGateway.Unavailable e -> e.retryAfter;
      case RowModelCatalog.Temporary e -> Duration.ofSeconds(e.retrySeconds());
      case RowModelRemote.PolicyUnavailable e -> Duration.ZERO;
      case RowModelRemote.NotPermitted e -> e.retryAfter;
      default -> transientDatabase(failure) ? Duration.ZERO : null;
    };
    var now = clock.instant();
    var wait = RowModelFailure.backoff(c.attempts());
    if (hint != null && hint.compareTo(wait) > 0) wait = hint;
    boolean exhausted = c.attempts() >= 128 || !now.plus(wait).isBefore(c.deadline()) || "OPEN".equals(c.state());
    if ("OPEN".equals(c.state()) && wait.toSeconds() < 3600) wait = Duration.ofHours(1);
    String state = hint == null ? "BLOCKED" : exhausted ? "OPEN" : "PAUSED";
    String reason = switch (failure) {
      case RowModelGateway.Unavailable e -> "STORE_FULL".equals(e.getMessage()) ? "STORE_FULL"
          : "HTTP_429".equals(e.getMessage()) ? "SOURCE_RATE_LIMITED"
          : "OUTCOME_UNKNOWN".equals(e.getMessage()) || "INTERRUPTED".equals(e.getMessage())
              ? "SOURCE_OUTCOME_UNKNOWN" : "PIN";
      case RowModelCatalog.Temporary e -> "CATALOG";
      case RowModelRemote.NotPermitted e -> "AUTHORITY";
      default -> hint == null ? failure.getClass().getSimpleName() : "DATABASE";
    };
    db.update("""
        update ouf_sem.codelist_session set state=?,next_at=?,
        reason=case when state='OPEN' and ?='OPEN' then coalesce(reason,?) else ? end
        where tenant_id=? and operation=? and session_no=? and fence=? and state in ('RUNNING','OPEN')
        """, state, Timestamp.from(now.plus(wait)), state, reason, reason,
        c.tenant(), c.operation(), c.session(), c.fence());
    if (hint == null) db.update("""
        delete from ouf_sem.codelist_pending p using ouf_sem.codelist_session s
        where s.tenant_id=p.tenant_id and s.operation=p.operation and s.state='BLOCKED'
        and p.tenant_id=? and p.operation=?
        """, c.tenant(), c.operation());
    return hint == null ? failure : new RowModelGateway.Unavailable(wait,
        "SOURCE_RATE_LIMITED".equals(reason) ? "HTTP_429" : null);
  }
}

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
  private final CodelistArchive archive;

  CodelistSessions(JdbcTemplate db, Clock clock) { this(db, clock, CodelistArchive.DEFAULT); }

  CodelistSessions(JdbcTemplate db, Clock clock, CodelistArchive archive) {
    this.archive = archive;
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
    // HEAD is already authorized for this exact scope. A failed first CSV registration
    // leaves no reverse mapping. Probe capacity only, never create a binding or admit work.
    String source = sources.isEmpty() ? null : sources.getFirst();
    if (source != null && (sources.size() != 1 || !scope.equals(CodelistExchangeStore.scope(tenant,source))))
      throw new SecurityException();
    boolean unknown = "SOURCE_OUTCOME_UNKNOWN".equals(cause);
    Boolean ready = db.queryForObject("""
        select not pg_is_in_recovery() and current_setting('transaction_read_only')='off'
          and (select count(*) from ouf_sem.codelist_pending where tenant_id=?) < 64
          and (select count(*) from ouf_sem.codelist_pending where tenant_id=? and source_hash=?) < 8
          and not exists (select 1 from ouf_sem.codelist_pending p join ouf_sem.codelist_session s
            using(tenant_id,operation) where tenant_id=? and source_hash=? and state in ('OPEN','PAUSED','RUNNING')
            and (next_at > ? or ? and state='RUNNING'))
        """, Boolean.class, tenant, tenant, source, tenant, source, Timestamp.from(clock.instant()), unknown);
    if (!Boolean.TRUE.equals(ready) || !archive.room(db, tenant, 1)) return 0;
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
        insert into ouf_sem.codelist_session
          (tenant_id,operation,session_no,state,started_at,deadline,next_at,attempts,cumulative,fence,checkpoint,reason)
        values (?, ?, ?, 'RUNNING', ?, ?, ?, 1, ?, ?, 'PIN', null)
        on conflict do nothing
        """, tenant, operation, number, Timestamp.from(now), Timestamp.from(now.plusSeconds(86400)),
        Timestamp.from(now.plusSeconds(300)), cumulative + 1, cumulative + 1);
  }

  record Pending(String operation, byte[] sealed, boolean second) {}

  Pending due(String tenant) {
    return due(tenant,true);
  }

  Pending due(String tenant, boolean enabled) {
    return due(tenant,enabled,enabled);
  }

  Pending due(String tenant, boolean enabled, boolean third) {
    var rows = db.query("""
        select p.operation,p.sealed,s.joint_evidence from ouf_sem.codelist_pending p join ouf_sem.codelist_session s
        using(tenant_id,operation) where tenant_id=? and s.state in ('OPEN','PAUSED','RUNNING')
        and (not s.joint_evidence or case when s.third_profile then ? else ? end) and next_at<=? order by next_at,p.operation limit 1
        """, (rs,i) -> new Pending(rs.getString(1), rs.getBytes(2), rs.getBoolean(3)), tenant, third, enabled,
        Timestamp.from(clock.instant()));
    return rows.isEmpty() ? null : rows.getFirst();
  }

  Claim reserve(String tenant, String operation) { return reserve(tenant, operation, null, null); }

  Claim reserve(String tenant, String operation, String source, byte[] sealed) {
    return reserve(tenant,operation,source,sealed,false);
  }

  private void admit(String tenant, String operation, String source, byte[] sealed) {
    // Admission is serialized only for this short transaction. No database lock during evaluation.
    db.query("select pg_advisory_xact_lock(hashtextextended(?, 169))", (rs,i) -> true, tenant);
    if (db.update("""
        insert into ouf_sem.codelist_pending
        select ?,?,?,? where (select count(*) from ouf_sem.codelist_pending where tenant_id=?) < 64
        and (select count(*) from ouf_sem.codelist_pending where tenant_id=? and source_hash=?) < 8
        """, tenant, operation, source, sealed, tenant, tenant, source) != 1)
      throw new RowModelGateway.Unavailable(Duration.ofSeconds(60),"HTTP_429");
  }

  Claim reserve(String tenant, String operation, String source, byte[] sealed, boolean second) {
    return reserve(tenant,operation,source,sealed,second,false);
  }

  Claim reserve(String tenant, String operation, String source, byte[] sealed, boolean second, boolean third) {
    return tx.execute(status -> {
      var now = clock.instant();
      if (start(tenant, operation, 1, 0, now) == 1) {
        if (second) db.update("""
            update ouf_sem.codelist_session set joint_evidence=true,third_profile=? where tenant_id=? and operation=?
            """,third,tenant,operation);
        if (sealed != null) admit(tenant,operation,source,sealed);
        return current(tenant, operation);
      }
      Claim c;
      try { c = current(tenant, operation); }
      catch (org.springframework.dao.EmptyResultDataAccessException expired) {
        // Its retention ended just now: the next attempt finds it free.
        throw new RowModelGateway.Unavailable(Duration.ofSeconds(1));
      }
      if ("DONE".equals(c.state())) {
        db.update("""
            update ouf_sem.codelist_session set used_at=now(),denied_at=null where tenant_id=? and operation=? and session_no=?
            """, tenant, operation, c.session());
        return c;
      }
      if ("BLOCKED".equals(c.state())) {
        // Only a new authorized request can supply a fresh sealed actor. A due
        // worker cannot reopen a revocation. Keep the fence and retry history.
        if (!second || sealed==null) throw new RowModelRemote.Stale();
        db.update("delete from ouf_sem.codelist_pending where tenant_id=? and operation=?",tenant,operation);
        admit(tenant,operation,source,sealed);
      } else if (now.isBefore(c.next())) throw new RowModelGateway.Unavailable(Duration.between(now, c.next()));
      // D-155 keeps v2 OPEN through the full attempt. Only fenced completion clears it.
      boolean probe = c.attempts() >= 128 || !now.isBefore(c.deadline()) || "OPEN".equals(c.state());
      db.update("""
          update ouf_sem.codelist_session set state=?, attempts=attempts+?,
          cumulative=cumulative+case when joint_evidence then 1 else ? end,
          reason=case when state='RUNNING' then 'SOURCE_OUTCOME_UNKNOWN' else reason end,
          fence=fence+1, next_at=case when not joint_evidence and reason='CREDENTIAL' then ?::timestamptz
            when joint_evidence and ? then ?::timestamptz else ?::timestamptz end
          where tenant_id=? and operation=? and session_no=?
          """, probe ? "OPEN" : "RUNNING", probe ? 0 : 1, probe ? 0 : 1,
          // Reserve the daily issuer probe before I/O, even if the worker dies before failed().
          Timestamp.from(now.plus(Duration.ofDays(1))), probe, Timestamp.from(now.plus(RowModelFailure.backoff(128))),
          Timestamp.from(now.plusSeconds(probe ? 3600 : 300)), tenant, operation, c.session());
      return current(tenant, operation);
    });
  }

  /** A page confirmed long ago whose upload has expired: it is collected again. */
  void collectAgain(String tenant, String operation, ObjectNode page) {
    db.update("""
        with expired as (
          delete from ouf_sem.codelist_session where tenant_id=? and operation=? and state='DONE'
            and not exists (select from ouf_sem.codelist_chunk where tenant_id=? and page_offset=? and page_hash=?)
          returning operation
        )
        delete from ouf_sem.codelist_session s using expired where s.tenant_id=? and s.operation=expired.operation
          and s.state='RENEWED'
        """, tenant, operation, tenant, page.get("offset").intValue(), page.get("pageHash").asText(), tenant);
  }

  Claim healthy(Claim c) {
    if (!"OPEN".equals(c.state())) return c;
    return tx.execute(status -> {
      if (!current(c.tenant(), c.operation()).equals(c)) throw new RowModelRemote.Stale();
      // Authority, catalog and owner pin were just checked by executeVerification.
      String reason = db.queryForObject("""
          select reason from ouf_sem.codelist_session where tenant_id=? and operation=? and session_no=?
          """, String.class, c.tenant(), c.operation(), c.session());
      if ("STORE_FULL".equals(reason) && !archive.room(db, c.tenant(), 1)) throw new RowModelGateway.Unavailable(Duration.ofHours(1),"STORE_FULL");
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
    if (!"OPEN".equals(c.state()) && !clock.instant().isBefore(c.deadline()))
      throw new RowModelGateway.Unavailable(Duration.ZERO);
  }

  CodelistV2Verification.Blocks blocks(Claim c, String binding, RowModelCsvStore vault) {
    return new CodelistV3Blocks(db,tx,this,c,binding,vault);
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
          update ouf_sem.codelist_session set state='DONE',checkpoint='RECEIPT',reason=null,used_at=now()
          where tenant_id=? and operation=? and session_no=?
          """, c.tenant(), c.operation(), c.session());
    });
  }

  RuntimeException failed(Claim c, RuntimeException failure) {
    return failed(c,failure,false);
  }

  RuntimeException failedV2(Claim c, RuntimeException failure) {
    return failed(c,failure,true);
  }

  private RuntimeException failed(Claim c, RuntimeException failure, boolean second) {
    if ("DONE".equals(c.state())) return failure;
    var retry = second && (failure instanceof RowModelRemote.NotPermitted
        || failure instanceof it.comune.trieste.ouf.semantic.adapters.discovery.RowModelGatewayClient.CredentialFailure
        || RowModelFailure.temporaryDatabase(failure) || failure instanceof RowModelCatalog.Unavailable)
        ? RowModelFailure.readerRetry(failure) : RowModelFailure.exchangeRetry(failure);
    Duration hint = retry == null ? null : retry.after();
    var now = clock.instant();
    var wait = RowModelFailure.backoff(c.attempts());
    if (hint != null && hint.compareTo(wait) > 0) wait = hint;
    boolean exhausted = c.attempts() >= 128 || !now.plus(wait).isBefore(c.deadline()) || "OPEN".equals(c.state());
    if (second && exhausted && wait.toSeconds() < 900) wait = RowModelFailure.backoff(128);
    if (!second && "OPEN".equals(c.state()) && wait.toSeconds() < 3600) wait = Duration.ofHours(1);
    String state = hint == null ? "BLOCKED" : exhausted ? "OPEN" : "PAUSED";
    String reason = retry == null ? failure.getClass().getSimpleName() : retry.dependency();
    db.update("""
        update ouf_sem.codelist_session set state=?,next_at=?,
        reason=case when state='OPEN' and ?='OPEN' and reason <> 'CREDENTIAL' and ? <> 'CREDENTIAL'
                    then reason else ? end
        where tenant_id=? and operation=? and session_no=? and fence=? and state in ('RUNNING','OPEN')
        """, state, Timestamp.from(now.plus(wait)), state, reason, reason,
        c.tenant(), c.operation(), c.session(), c.fence());
    if (hint == null) db.update("""
        delete from ouf_sem.codelist_pending p using ouf_sem.codelist_session s
        where s.tenant_id=p.tenant_id and s.operation=p.operation and s.state='BLOCKED'
        and p.tenant_id=? and p.operation=?
        """, c.tenant(), c.operation());
    // Keep the issuer refusal observable through the existing credential error handler.
    return hint == null || "CREDENTIAL".equals(reason) ? failure : new RowModelGateway.Unavailable(wait,
        "SOURCE_RATE_LIMITED".equals(reason) ? "HTTP_429" : null);
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Frees the archive of verifications. The states of uploaded pages and of a finished verification are:
 *
 * <pre>
 * RECENT  used within the retention                 -> IDLE when the retention ends
 * IDLE    nobody used it                            -> ASKING when a process takes the lease
 * ASKING  the owner of the practice is being asked  -> RECENT if cited, RELEASED if not cited or refused for a whole
 *                                                      retention, IDLE again when the lease ends without an answer
 * CITED   in a model sent as accepted               final, never released
 * </pre>
 *
 * The lease and every answer are durable and fenced by used_at and asked_at, so that two processes, or one that
 * stops half way, cannot delete something that has been used in the meantime. No transaction is open while asking.
 */
final class CodelistRetention {
  private static final org.slf4j.Logger log = LoggerFactory.getLogger(CodelistRetention.class);
  private static final int BATCH = 64, SILENT = 3;
  private static final Duration LEASE = Duration.ofMinutes(10);

  record Report(int released, int waiting, long used) {}

  private enum Kind {
    PAGES("codelist_upload", "upload_id", "true", "true"),
    PROOF("codelist_session", "operation", "state='DONE'", """
        x.state='DONE' and exists (select from ouf_sem.codelist_receipt r where r.tenant_id=x.tenant_id
          and r.operation=x.operation and r.attestation is not null and r.cited_at is null)
        """);

    final String table, id, current, ready;
    Kind(String table, String id, String current, String ready) {
      this.current = current;
      this.table = table;
      this.id = id;
      this.ready = ready;
    }
  }

  private record Lease(Kind kind, String id, Timestamp used, Timestamp asked) {}

  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final CodelistExchangeStore store;
  private final RowModelPins pins;
  private final String tenant;
  private final CodelistArchive limits;
  private boolean full;

  CodelistRetention(JdbcTemplate db, TransactionTemplate tx, String tenant, CodelistExchangeStore store, RowModelPins pins,
      CodelistArchive limits) {
    this.db = db;
    this.tx = tx;
    this.tenant = tenant;
    this.store = store;
    this.pins = pins;
    this.limits = limits;
  }

  Report run() {
    var idle = waiting() > 0 ? limits.whenFull() : limits.retention();
    int released = verificationsWithoutProof(idle);
    for (var kind : Kind.values()) released += ask(kind, idle);
    released += indexes();
    var report = new Report(released, waiting(), CodelistArchive.used(db, tenant));
    if (report.waiting() > 0 != full) {
      full = report.waiting() > 0;
      if (full) log.warn("SEM_CODELIST_STORE_FULL used={} limit={} waiting={}: verifications resume by themselves when "
          + "something expires, or with a higher codelist-store-bytes", report.used(), limits.bytes(), report.waiting());
      else log.info("SEM_CODELIST_STORE_AVAILABLE used={} limit={}", report.used(), limits.bytes());
    }
    return report;
  }

  private int waiting() {
    return db.queryForObject("""
        select count(*) from ouf_sem.codelist_session where tenant_id=? and state in ('PAUSED','OPEN') and reason='STORE_FULL'
        """, Integer.class, tenant);
  }

  private static double seconds(Duration time) { return time.toMillis() / 1000.0; }

  // Pages already confirmed, abstentions and negative results: no model can cite them.
  private int verificationsWithoutProof(Duration idle) {
    return db.update("""
        with due as (
          select s.operation from ouf_sem.codelist_session s where s.tenant_id=? and s.state='DONE'
            and s.used_at<now()-make_interval(secs => ?) and not exists (select from ouf_sem.codelist_receipt r
              where r.tenant_id=s.tenant_id and r.operation=s.operation and (r.attestation is not null or r.cited_at is not null))
          order by s.used_at limit 1024 for update skip locked
        ), evaluations as (
          delete from ouf_sem.codelist_evaluation e using due where e.tenant_id=? and e.operation=due.operation
        ), receipts as (
          delete from ouf_sem.codelist_receipt r using due where r.tenant_id=? and r.operation=due.operation
        )
        delete from ouf_sem.codelist_session s using due where s.tenant_id=? and s.operation=due.operation
        """, tenant, seconds(idle), tenant, tenant, tenant);
  }

  private int ask(Kind kind, Duration idle) {
    int released = 0, silent = 0;
    for (int i = 0; i < BATCH && silent < SILENT; i++) {
      var lease = lease(kind, idle);
      if (lease == null) break;
      RowModelPins.Citation answer;
      try {
        answer = kind == Kind.PAGES ? pages(lease.id()) : proof(lease.id());
      } catch (RowModelGateway.Unavailable hold) {
        db.update("""
            update ouf_sem.%s set denied_at=null,
              ask_not_before=greatest(ask_not_before,ouf_sem.discovery_retry_at(clock_timestamp(),?))
            where tenant_id=? and %s=? and used_at=? and asked_at=? and %s
            """.formatted(kind.table,kind.id,kind.current),
            it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy.retrySeconds(hold.retryAfter),
            tenant,lease.id(),lease.used(),lease.asked());
        break;
      }
      silent = answer == RowModelPins.Citation.UNREACHABLE ? silent + 1 : 0;
      if (apply(lease, answer)) released++;
    }
    return released;
  }

  private Lease lease(Kind kind, Duration idle) {
    var rows = db.query("""
        with due as materialized (
          select x.%2$s due_id from ouf_sem.%1$s x where x.tenant_id=? and x.used_at<now()-make_interval(secs => ?)
            and (x.ask_not_before is null or x.ask_not_before<=now())
            and (x.asked_at is null or x.asked_at<now()-make_interval(secs => ?)) and %4$s
          order by x.asked_at nulls first,x.used_at limit 1 for update of x skip locked)
        update ouf_sem.%1$s set asked_at=clock_timestamp() from due
        where tenant_id=? and %2$s=due_id and %3$s returning due_id,used_at,asked_at
        """.formatted(kind.table, kind.id, kind.current, kind.ready), (rs,i) -> new Lease(kind, rs.getString(1), rs.getTimestamp(2),
            rs.getTimestamp(3)), tenant, seconds(idle), seconds(LEASE), tenant);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private RowModelPins.Citation pages(String id) {
    ObjectNode request;
    try { request = store.firstPage(tenant, id); }
    catch (IllegalArgumentException | SecurityException unreadable) { return RowModelPins.Citation.UNREACHABLE; }
    // The sealed proof has the same content.
    if (request == null) return RowModelPins.Citation.UNREACHABLE;
    if (store.sealedEvidence(tenant, request) != null) return RowModelPins.Citation.GONE;
    return pins.cites(UUID.fromString(request.get("profileId").asText()), request.get("profileVersion").asInt(),
        request.at("/extensions/0").asText(), RowModelPins.selectors(request), request.at("/context/practiceRef").textValue(),
        CodelistExchangeStore.attestation(request));
  }

  private record Proof(ObjectNode receipt, String attestation, String batch, int revision, UUID profile, int version) {}

  private RowModelPins.Citation proof(String operation) {
    var rows = db.query("""
        select r.receipt::text,r.attestation,r.batch_id,r.expected_revision,h.profile_id,h.profile_version
        from ouf_sem.codelist_receipt r join ouf_sem.row_model_pin_locator h on h.tenant_id=r.tenant_id
          and h.source_id=r.receipt->>'sourceId' and h.profile_hash=r.receipt->>'profileHash'
        where r.tenant_id=? and r.operation=?
        """, (rs,i) -> new Proof(read(rs.getBytes(1)), rs.getString(2), rs.getString(3), rs.getInt(4),
            rs.getObject(5, UUID.class), rs.getInt(6)), tenant, operation);
    // Without its profile nobody can be asked: keep it.
    if (rows.size() != 1) return RowModelPins.Citation.UNREACHABLE;
    var proof = rows.getFirst();
    var receipt = proof.receipt();
    var group = proof.batch() == null ? null : new RowModelGateway.Selectors(UUID.fromString(receipt.get("practiceRef").asText()),
        proof.batch(), UUID.fromString(receipt.get("analysisId").asText()), proof.revision());
    String profile = switch (receipt.path("contract").asText()) {
      case "ouf.codelist.receipt.v2" -> CodelistV2Contract.PROFILE;
      case CodelistV2Contract.RECEIPT3 -> CodelistV2Contract.THIRD;
      default -> CODELIST;
    };
    return pins.cites(proof.profile(), proof.version(), profile, group, receipt.path("practiceRef").textValue(), proof.attestation());
  }

  private boolean apply(Lease lease, RowModelPins.Citation answer) {
    var kind = lease.kind();
    return Boolean.TRUE.equals(tx.execute(status -> {
      var refused = db.queryForList("""
          select coalesce(denied_at<now()-make_interval(secs => ?),false) from ouf_sem.%s x
          where tenant_id=? and %s=? and used_at=? and asked_at=? and %s for update
          """.formatted(kind.table, kind.id, kind.ready), Boolean.class, seconds(limits.retention()), tenant, lease.id(),
          lease.used(), lease.asked());
      if (refused.isEmpty()) return false; // Used, or taken by another process, in the meantime.
      if (answer == RowModelPins.Citation.GONE || answer == RowModelPins.Citation.DENIED && refused.getFirst())
        return kind == Kind.PAGES ? store.delete(tenant, lease.id()) : deleteProof(lease.id());
      db.update("update ouf_sem.%s set %s where tenant_id=? and %s=? and %s".formatted(kind.table,
          switch (answer) {
            case CITED -> "used_at=now(),denied_at=null";
            case DENIED -> "denied_at=coalesce(denied_at,now())";
            case UNREACHABLE -> "denied_at=null";
            case GONE -> throw new IllegalStateException();
          },
          kind.id, kind.current), tenant, lease.id());
      return false;
    }));
  }

  private boolean deleteProof(String operation) {
    // A model leaving now either cites the receipt first, and the row is no longer free, or finds nothing to cite.
    if (db.queryForList("""
        select operation from ouf_sem.codelist_receipt where tenant_id=? and operation=? and cited_at is null for update
        """, String.class, tenant, operation).isEmpty()) return false;
    for (String table : List.of("artifact", "receipt", "evaluation", "session"))
      db.update("delete from ouf_sem.codelist_" + table + " where tenant_id=? and operation=?", tenant, operation);
    return true;
  }

  private int indexes() {
    double idle = seconds(limits.retention());
    db.update("""
        update ouf_sem.codelist_v2_run set used_at=now() where tenant_id=? and (serving or is_current)
          and used_at<now()-interval '1 hour' and publication_set_id in (
            select p.publication_set_id from ouf_sem.semantic_publication_set p where exists (
              select from ouf_sem.codelist_v2_run r where r.tenant_id=? and r.publication_set_id=p.publication_set_id)
            order by p.publication_no desc limit ?)
        """, tenant, tenant, limits.publications());
    int released = 0;
    for (int i = 0; i < BATCH; i++) {
      boolean more = Boolean.TRUE.equals(tx.execute(status -> scheme(idle)));
      if (!more) break;
      released++;
    }
    tx.executeWithoutResult(status -> {
      var runs = db.queryForList("""
          select id from ouf_sem.codelist_v2_run r where tenant_id=? and used_at<now()-make_interval(secs => ?)
            and not exists (select from ouf_sem.codelist_v2_scheme s where s.run_id=r.id) limit 64 for update skip locked
          """, UUID.class, tenant, idle);
      for (var run : runs) {
        db.update("delete from ouf_sem.codelist_v2_checkpoint where run_id=?", run);
        db.update("delete from ouf_sem.codelist_v2_run where id=?", run);
      }
    });
    for (int i = 0; i < BATCH; i++) {
      boolean more = Boolean.TRUE.equals(tx.execute(status -> first(idle) | values(idle)));
      if (!more) break;
      released++;
    }
    return released;
  }

  private boolean scheme(double idle) {
    var due = db.queryForList("""
        select s.id from ouf_sem.codelist_v2_run r join ouf_sem.codelist_v2_scheme s on s.run_id=r.id
        where r.tenant_id=? and r.used_at<now()-make_interval(secs => ?) and not exists (
          select from ouf_sem.codelist_receipt c where c.tenant_id=r.tenant_id
            and c.candidate #>> '{rule,indexHash}'=s.index_hash)
        limit 1 for update skip locked
        """, UUID.class, tenant, idle);
    if (due.isEmpty()) return false;
    db.update("delete from ouf_sem.codelist_v2_page where scheme_id=?", due.getFirst());
    return db.update("delete from ouf_sem.codelist_v2_scheme where id=?", due.getFirst()) == 1;
  }

  private boolean first(double idle) {
    var due = db.queryForList("""
        select index_ref from ouf_sem.codelist_index i where tenant_id=? and used_at<now()-make_interval(secs => ?)
          and not exists (select from ouf_sem.codelist_receipt r where r.tenant_id=i.tenant_id and r.index_ref=i.index_ref)
          and not exists (select from ouf_sem.codelist_evaluation e where e.tenant_id=i.tenant_id
            and e.result #>> '{candidate,rule,vocabulary,indexRef}'=i.index_ref)
        limit 1 for update skip locked
        """, String.class, tenant, idle);
    if (due.isEmpty()) return false;
    db.update("delete from ouf_sem.codelist_page where tenant_id=? and index_ref=?", tenant, due.getFirst());
    return db.update("delete from ouf_sem.codelist_index where tenant_id=? and index_ref=?", tenant, due.getFirst()) == 1;
  }

  // Only a step towards codelist_index: it is built again on the next use.
  private boolean values(double idle) {
    var due = db.query("""
        select generation,index_hash from ouf_sem.codelist_value_index
        where tenant_id=? and used_at<now()-make_interval(secs => ?) limit 1 for update skip locked
        """, (rs,i) -> new String[] {rs.getString(1), rs.getString(2)}, tenant, idle);
    if (due.isEmpty()) return false;
    Object[] key = {tenant, due.getFirst()[0], due.getFirst()[1]};
    db.update("delete from ouf_sem.codelist_value_page where tenant_id=? and generation=? and index_hash=?", key);
    return db.update("delete from ouf_sem.codelist_value_index where tenant_id=? and generation=? and index_hash=?", key) == 1;
  }
}

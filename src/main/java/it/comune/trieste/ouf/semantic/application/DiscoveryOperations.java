package it.comune.trieste.ouf.semantic.application;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class DiscoveryOperations {
  private final JdbcClient db;
  private final DiscoveryService service;

  public DiscoveryOperations(JdbcClient db, DiscoveryService service) {
    this.service=service;
    this.db = db;
  }

  public record Drain(String state,long generation,OffsetDateTime deadline,boolean urgent,String configurationDigest) {}

  @org.springframework.transaction.annotation.Transactional(readOnly=true)
  public Drain drain(){
    return db.sql("select state,generation,deadline,urgent from ouf_sem.discovery_drain_status")
        .query((rs,n)->new Drain(rs.getString(1),rs.getLong(2),rs.getObject(3,OffsetDateTime.class),
            rs.getBoolean(4),service.configurationDigest())).single();
  }

  public record Incident(UUID incidentId, String code, OffsetDateTime firstSeenAt, OffsetDateTime lastSeenAt,
                         int attempts, boolean operatorRecoveryAllowed) {}
  public record Dependency(UUID dependencyId, String providerId, String state, long generation, int attempts,
                           long cumulativeAttempts, OffsetDateTime nextAttemptAt, OffsetDateTime budgetDeadline,
                           OffsetDateTime retryNotBefore, boolean retryHoldIndefinite, Incident openIncident) {}
  public record Snapshot(List<Dependency> dependencies, boolean truncated) {}
  public record Receipt(UUID incidentId, long expectedGeneration, UUID sessionId) {}

  public Snapshot snapshot(int limit) {
    var rows = db.sql("""
        select d.dependency_id,d.provider_id,d.state,d.generation,d.attempts,d.cumulative_attempts,
          case when d.state='RETRY_WAIT' then coalesce(d.next_attempt_at,%s)
            when (d.state='PAUSED_EXHAUSTED' and ouf_sem.discovery_slow_read(i.code) or d.state='BLOCKED' and %s) then %s end as next_attempt_at,
          d.budget_deadline,i.incident_id,i.code,i.first_seen_at,i.last_seen_at,
          case when isfinite(d.retry_not_before) then d.retry_not_before end as retry_not_before,
          coalesce(not isfinite(d.retry_not_before),false) as retry_hold_indefinite,
          i.attempts as incident_attempts,ouf_sem.discovery_operator_recoverable(d.state,i.code)
            and coalesce(greatest(d.retry_not_before,d.next_attempt_at)<=statement_timestamp(),true) as recoverable
        from ouf_sem.discovery_dependency d
        left join ouf_sem.discovery_incident i on i.incident_id=d.incident_id and i.state='OPEN'
        where d.scope_subject<>:reserved
        order by case when d.state='BLOCKED' then 0 when d.state='PAUSED_EXHAUSTED' then 1
                      when i.incident_id is not null then 2 else 3 end,
          i.last_seen_at desc nulls last,d.dependency_id
        limit :fetch
        """.formatted(DiscoveryRecovery.PROBE_AT,DiscoveryRecovery.PROBE_CAUSE,DiscoveryRecovery.PROBE_AT)).param("fetch",limit+1)
        .param("reserved",DiscoveryJobService.SELFCHECK_SUBJECT)
        .param("cap",service.recoveryPolicy().backoffCap().getSeconds()).query((rs, row) -> {
          UUID incidentId=rs.getObject("incident_id",UUID.class);
          Incident incident=incidentId==null?null:new Incident(incidentId,rs.getString("code"),
              rs.getObject("first_seen_at",OffsetDateTime.class),rs.getObject("last_seen_at",OffsetDateTime.class),
              rs.getInt("incident_attempts"),rs.getBoolean("recoverable"));
          return new Dependency(rs.getObject("dependency_id",UUID.class),rs.getString("provider_id"),
              rs.getString("state"),rs.getLong("generation"),rs.getInt("attempts"),rs.getLong("cumulative_attempts"),
              rs.getObject("next_attempt_at",OffsetDateTime.class),rs.getObject("budget_deadline",OffsetDateTime.class),
              rs.getObject("retry_not_before",OffsetDateTime.class),rs.getBoolean("retry_hold_indefinite"),incident);
        }).list();
    return new Snapshot(List.copyOf(rows.subList(0,Math.min(rows.size(),limit))),rows.size()>limit);
  }

  @org.springframework.transaction.annotation.Transactional
  public Receipt resume(UUID incident, long expectedGeneration, String actor, String tenant, String issuer,
                        String decisionRef, String reason) {
    var frame=service.activeRecovery();
    UUID session=db.sql("""
        select ouf_sem.resume_discovery_dependency(:incident,:generation,:actor,:tenant,:issuer,:decision,:reason,
          :budget,:limit,:frameDigest,:frameGeneration)
        where not exists(select from ouf_sem.discovery_incident
          where incident_id=:incident and scope_subject=:reserved)
        """).param("incident",incident).param("generation",expectedGeneration).param("actor",actor)
        .param("reserved",DiscoveryJobService.SELFCHECK_SUBJECT)
        .param("tenant",tenant).param("issuer",issuer).param("decision",decisionRef).param("reason",reason)
        .param("budget",frame.policy().budget().getSeconds()).param("limit",frame.policy().maxAttempts())
        .param("frameDigest",frame.digest()).param("frameGeneration",frame.generation()).query(UUID.class).optional()
        .orElseThrow(()->new ArtifactService.Conflict("SEM_DISCOVERY_RECOVERY_CONFLICT"));
    return new Receipt(incident,expectedGeneration,session);
  }
}

package it.comune.trieste.ouf.semantic.application;

import java.time.OffsetDateTime;
import it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic.Route;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Short PostgreSQL transitions. The caller supplies the transaction, never the clock. */
final class DiscoveryRecovery {
  static final String INVALID="SEM_DISCOVERY_STATE_INVALID";
  static final String SLOT_BUSY="SEM_DISCOVERY_PROVIDER_SLOT_BUSY";
  private static final String PAUSED="SEM_DISCOVERY_DEPENDENCY_PAUSED";
  private final JdbcClient db;
  private final DiscoveryRecoveryPolicy policy;
  private final String version;

  DiscoveryRecovery(JdbcClient db,DiscoveryRecoveryPolicy policy,String version){
    this.db=db;
    this.policy=policy;
    this.version=version;
  }

  record Job(UUID id,String actor,long generation,Map<String,Object> row) {
    Job(Map<String,Object> row){
      this((UUID)row.get("request_id"),(String)row.get("created_by_subject"),
          ((Number)row.get("worker_generation")).longValue(),row);
    }
  }
  record Lease(Job job,String provider,long token) {}
  enum Attempt { RESERVED, STARTED, PARKED, RESUMING }
  record Open(String provider,long token,Attempt state,boolean waitingForSlot) {
    boolean reserved(){return state==Attempt.RESERVED;}
    boolean parked(){return waitingForSlot || state==Attempt.RESUMING;}
  }

  private void lockScope(Job job){
    db.sql("select pg_advisory_xact_lock(hashtextextended('discovery:' || cast(? as text),0))")
        .param(job.actor()).query().singleRow();
  }

  // The predecessor could drop the owner row on slot exhaustion. Only retirement
  // may accept its absence. V28 also advanced the job fence on exhaustion
  // without moving the attached attempt. Require evidence of that exact exit.
  private static final String OPEN_FOR_JOB="""
      ouf_sem.discovery_dependency d
      join ouf_sem.discovery_attempt a using(scope_subject,provider_id,generation)
      left join ouf_sem.discovery_provider_owner o using(scope_subject,provider_id)
      where d.scope_subject=r.created_by_subject and d.active_request=r.request_id and d.state='ACTIVE'
        and (d.request_generation=r.worker_generation
          or (r.state='CANCELLED' and d.request_generation=r.worker_generation-1)
          or (r.lease_until is null and d.request_generation=r.worker_generation-1
            and ((r.state='PENDING' and r.recovery_state='PAUSED_EXHAUSTED'
              and (r.attempt_count>=r.recovery_attempt_limit or r.budget_deadline<=clock_timestamp()))
              or (r.state='FAILED' and r.recovery_state='BLOCKED' and r.completed_at is not null
                and r.last_error_code='SEM_DISCOVERY_NO_ENABLED_PROVIDER' and d.busy_until is null
                and a.code is null))
            and (d.busy_until is null or d.busy_until<=clock_timestamp())
            and not exists(select from ouf_sem.discovery_attempt newer
              where newer.scope_subject=d.scope_subject and newer.provider_id=d.provider_id
                and newer.generation>d.generation)
            and not exists(select from ouf_sem.discovery_attempt newer
              where newer.request_id=r.request_id and newer.request_generation>d.request_generation)))
        and a.request_id=r.request_id and a.request_generation=d.request_generation
        and a.completed_at is null and a.outcome is null and (a.code is null or a.code in ('RESERVED','RESUMING'))
        and (o.request_id is null or o.request_id=r.request_id)
      """;

  // An unverified attached owner is neither releasable nor maintenance work.
  private static final String DETACHED_OWNER="""
      not exists(select from ouf_sem.discovery_dependency d
        where d.active_request=o.request_id and d.scope_subject=o.scope_subject and d.provider_id=o.provider_id)
      """;

  // Never run the compatibility sweeper against an attached attempt. First
  // reconcile the owning job, even when its retry date is still in the future.
  void retireOne(){
    var rows=db.sql("""
        select r.* from ouf_sem.discovery_request r
        where (r.state='RUNNING' and r.recovery_state='ACTIVE'
          and r.lease_until<=clock_timestamp() and r.budget_deadline<=clock_timestamp())
        or ((r.state in ('CANCELLED','FAILED','SUCCEEDED') or r.recovery_state='PAUSED_EXHAUSTED')
          and (exists(select from %s) or exists(select from ouf_sem.discovery_provider_owner o
            where o.request_id=r.request_id and o.scope_subject=r.created_by_subject and %s)))
        order by r.budget_deadline,r.request_id for update of r skip locked limit 1
        """.formatted(OPEN_FOR_JOB,DETACHED_OWNER)).query().listOfRows();
    if(rows.isEmpty())return;
    Job job=new Job(rows.getFirst());
    lockScope(job);
    boolean exhausted="PAUSED_EXHAUSTED".equals(job.row().get("recovery_state"));
    String state=(String)job.row().get("state");
    if(exhausted || !("RUNNING".equals(state) || "PENDING".equals(state))){
      String reason=exhausted?"SEM_DISCOVERY_BUDGET_EXHAUSTED":
          "CANCELLED".equals(state)?"SEM_DISCOVERY_JOB_CANCELLED":"SEM_DISCOVERY_WORKER_STOPPED";
      closeOpen(job,matching(job,true),reason);
      release(job);
      return;
    }
    var open=verified(job);
    if(open==null){
      blockInvalidOwner(job);
      return;
    }
    closeOpen(job,open,"SEM_DISCOVERY_BUDGET_EXHAUSTED");
    stop(job,null);
  }

  void blockInvalidOwner(Job job){
    // Close only independently proven attempts before stop advances the fence.
    closeOpen(job,matching(job,true),INVALID);
    stop(job,INVALID);
  }

  // No automatic retry or publication from this path. An urgent return first
  // needs an owner decision, expired leases and reconciliation of physical I/O.
  void terminalOne(long frame,boolean urgent){
    var rows=db.sql("""
        select r.* from ouf_sem.discovery_request r
        where (r.state='PENDING' or (r.state='RUNNING' and r.lease_until<=clock_timestamp()))
          and (:urgent or (r.recovery_state='PAUSED_EXHAUSTED' and exists(
            select from ouf_sem.discovery_frame where configuration_digest='LEGACY')))
          and not exists(select from ouf_sem.discovery_execution x
            where x.request_id=r.request_id and stopped_by_decision is null)
          and not exists(select from ouf_sem.discovery_provider_slot s
            where s.request_id=r.request_id and outcome in ('RESERVED','IN_FLIGHT','UNCERTAIN'))
          and not exists(select from ouf_sem.discovery_slot_waiter w where w.request_id=r.request_id)
        order by r.created_at,r.request_id for update of r skip locked limit 1
        """).param("urgent",urgent).query().listOfRows();
    if(rows.isEmpty())return;
    Job job=new Job(rows.getFirst());
    lockScope(job);
    var open=verified(job);
    if(open==null)return;
    boolean exhausted="PAUSED_EXHAUSTED".equals(job.row().get("recovery_state"));
    String code=exhausted?"SEM_DISCOVERY_BUDGET_EXHAUSTED":"SEM_DISCOVERY_RETURN_REQUIRED";
    closeOpen(job,open,code);
    release(job);
    // Associate the provider incident only when its link to this request is
    // proven. A queue-only failure must not overwrite a provider's real cause.
    UUID incident=db.sql("""
        select i.incident_id from ouf_sem.discovery_request r
        cross join lateral (
          select cast(r.provider_policy->>'deniedIncident' as uuid) incident_id,
            r.provider_policy->>'deniedProvider' provider_id, 'infinity'::timestamptz observed
          union all
          select a.incident_id,a.provider_id,a.started_at from ouf_sem.discovery_attempt a
          where a.request_id=r.request_id and a.scope_subject=r.created_by_subject
        ) link
        join ouf_sem.discovery_incident i on i.incident_id=link.incident_id and i.provider_id=link.provider_id
        where r.request_id=? and i.scope_subject=r.created_by_subject and i.state='OPEN'
        order by link.observed desc,i.provider_id limit 1 for share of i
        """).param(job.id()).query(UUID.class).optional().orElseGet(()->db.sql("""
            insert into ouf_sem.discovery_incident(incident_id,scope_subject,provider_id,state,code,attempts)
            values(gen_random_uuid(),?,'DISCOVERY_QUEUE','OPEN',?,?)
            on conflict(scope_subject,provider_id) where state='OPEN' do update set last_seen_at=clock_timestamp()
            returning incident_id
            """).param(job.actor()).param(code).param(job.row().get("attempt_count")).query(UUID.class).single());
    db.sql("""
        insert into ouf_sem.discovery_terminal_evidence(request_id,frame_generation,incident_id,state,recovery_state,
          worker_generation,attempt_count,budget_deadline,last_error_code)
        select request_id,?,?,state,recovery_state,worker_generation,attempt_count,budget_deadline,last_error_code
        from ouf_sem.discovery_request where request_id=?
        """).param(frame).param(incident).param(job.id()).update();
    db.sql("""
        update ouf_sem.discovery_request set state='FAILED',completed_at=clock_timestamp(),lease_until=null,
          worker_generation=worker_generation+1,recovery_state=case when ? then 'PAUSED_EXHAUSTED' else 'BLOCKED' end,
          last_error_code=coalesce(last_error_code,?) where request_id=?
        """).param(exhausted).param(code).param(job.id()).update();
  }

  void reconcileDeferred(){
    db.sql("""
        with candidate as (
          select d.dependency_id from ouf_sem.discovery_dependency d
          where d.state in ('ACTIVE','RETRY_WAIT') and d.active_request is null
            and d.busy_until is null and d.request_generation is null
            and d.attempts>0 and d.budget_deadline is not null and ouf_sem.discovery_only_deferred(d,0,0)
          order by d.dependency_id for update skip locked limit 1
        )
        update ouf_sem.discovery_dependency set state='RETRY_WAIT',budget_deadline=null,deferred_generation=generation
        from candidate where discovery_dependency.dependency_id=candidate.dependency_id
        """).update();
  }

  void expireOne(){
    db.sql("""
        select scope_subject,provider_id,state from ouf_sem.discovery_dependency
        where state in ('ACTIVE','RETRY_WAIT') and active_request is null
          and budget_deadline<=clock_timestamp() and (busy_until is null or busy_until<=clock_timestamp())
        order by budget_deadline,dependency_id for update skip locked limit 1
        """).query().listOfRows().forEach(this::expireLocked);
  }

  // Both entry points hold the dependency lock. V28 charged every reservation,
  // even a sibling never reached. Prove the entire charged suffix by its PK.
  private void expireLocked(Map<String,Object> dependency){
    String actor=(String)dependency.get("scope_subject");
    String provider=(String)dependency.get("provider_id");
    if(db.sql("""
        update ouf_sem.discovery_dependency d set state='RETRY_WAIT',budget_deadline=null,deferred_generation=generation
        where d.scope_subject=:actor and d.provider_id=:provider and d.state in ('ACTIVE','RETRY_WAIT')
          and d.active_request is null and d.request_generation is null and d.busy_until is null
          and d.attempts>0 and ouf_sem.discovery_only_deferred(d,0,0)
        """)
        .param("actor",actor).param("provider",provider).update()==1)return;
    // A health probe has a generation but no discovery_attempt row. V28 would
    // replace its verified cause with RESULT_UNPROVEN on expiry or process loss.
    if(db.sql("""
        update ouf_sem.discovery_dependency d set state='PAUSED_EXHAUSTED',
          next_attempt_at=null,retry_not_before=greatest(d.retry_not_before,d.next_attempt_at)
        from ouf_sem.discovery_incident i
        where d.scope_subject=? and d.provider_id=? and d.state='RETRY_WAIT'
          and d.active_request is null and d.busy_until is null and i.incident_id=d.incident_id
          and i.state='OPEN' and %s and (d.attempts>=d.recovery_attempt_limit or d.budget_deadline<=clock_timestamp())
          and not exists(select from ouf_sem.discovery_attempt a where a.scope_subject=d.scope_subject
            and a.provider_id=d.provider_id and a.generation=d.generation)
        """.formatted(PROBE_CAUSE)).param(actor).param(provider).update()==1)return;
    db.sql("select ouf_sem.expire_discovery_dependency(?,?,?)")
        .param(actor).param(provider).param(policy.maxAttempts()).query().singleRow();
  }

  // Hash the JSONB representation on both sides, independent of Java map order.
  private static final String STEP_DIGEST="""
      encode(sha256(convert_to((jsonb_build_array(provider_policy->'completedSteps',
        provider_policy->'remainingProviders') || case when jsonb_exists(provider_policy,'catalogStates')
          then jsonb_build_array(provider_policy->'catalogStates',provider_policy->'continuedFrom',
            provider_policy->'inheritedSteps') else '[]'::jsonb end
          || case when jsonb_exists(provider_policy,'residualHash')
            then jsonb_build_array(provider_policy->'residualHash',provider_policy->'discoveryContext',
              provider_policy->'localMatches') else '[]'::jsonb end
          || case when jsonb_exists(provider_policy,'globalSearchOnly')
            then jsonb_build_array(provider_policy->'globalSearchOnly') else '[]'::jsonb end)::text,'UTF8')),'hex')
      """;

  void checkpoint(Job job,String payload){
    db.sql("update ouf_sem.discovery_request set provider_policy=provider_policy || cast(? as jsonb) where request_id=?")
        .param(payload).param(job.id()).update();
    // A sibling may have committed dispatch since the coordinator read the plan.
    db.sql("""
        update ouf_sem.discovery_request r set provider_policy=jsonb_set(provider_policy,'{catalogStates}',
          (provider_policy->'catalogStates') || (select jsonb_object_agg(a.provider_id,'SENT'::text)
            from ouf_sem.discovery_attempt a where a.request_id=r.request_id and a.completed_at is null and a.code is null))
        where request_id=? and jsonb_exists(provider_policy,'catalogStates')
          and exists(select from ouf_sem.discovery_attempt a
            where a.request_id=r.request_id and a.completed_at is null and a.code is null)
        """).param(job.id()).update();
    seal(db,job.id());
  }

  static void seal(JdbcClient db,UUID id){
    db.sql("""
        update ouf_sem.discovery_request set provider_policy=provider_policy || jsonb_build_object('stepDigest',%s)
        where request_id=? and jsonb_exists(provider_policy,'completedSteps')
        """.formatted(STEP_DIGEST)).param(id).update();
  }

  Job next(String[] required,boolean fallback){
    return next(required,fallback,false);
  }

  Job next(String[] required,boolean fallback,boolean mirrorOnly){
    var rows=db.sql("""
        select r.*,r.attempt_count>=coalesce(r.recovery_attempt_limit,:limit) as slow,
          r.provider_policy @> '{"roundStarted":true}'::jsonb as started_round,
          case when jsonb_exists(r.provider_policy,'completedSteps') or jsonb_exists(r.provider_policy,'remainingProviders')
            then r.provider_policy->>'stepDigest'=%s
            else not jsonb_exists(r.provider_policy,'stepDigest') end as checkpoint_valid
        from ouf_sem.discovery_request r
        where r.recovery_state in ('ACTIVE','RETRY_WAIT','PAUSED_EXHAUSTED') and r.next_attempt_at<=clock_timestamp()
          and (not :mirrorOnly or coalesce(r.provider_policy->'remainingProviders',
            r.provider_policy->'admittedProviderIds')->>0=:mirror)
          and (r.state='PENDING' or (r.state='RUNNING' and r.lease_until<=clock_timestamp()))
          and (r.recovery_state<>'PAUSED_EXHAUSTED' or not exists(
            select from ouf_sem.discovery_dependency attached where attached.active_request=r.request_id))
          and (:independent or r.state='RUNNING'
            -- After the local checkpoint, record a sibling's existing cooldown
            -- through admission once, without dispatching or spending a retry.
            or r.recovery_state='ACTIVE' and jsonb_exists(r.provider_policy,'mirrorResidual')
            or exists(select from ouf_sem.discovery_dependency own where own.active_request=r.request_id)
            or not exists (
              select from ouf_sem.discovery_dependency d
              left join ouf_sem.discovery_request live on live.request_id=d.active_request
              where d.scope_subject=r.created_by_subject and d.provider_id=any(:providers)
                and (not :fallback or d.provider_id=:mirror
                  or jsonb_exists(r.provider_policy,'remainingProviders')
                    and not jsonb_exists(r.provider_policy->'remainingProviders',:mirror))
                and (not jsonb_exists(r.provider_policy,'remainingProviders')
                  or jsonb_exists(r.provider_policy->'remainingProviders',d.provider_id))
                and ((d.state='RETRY_WAIT' and d.active_request is null
                    and greatest(d.retry_not_before,d.next_attempt_at)>clock_timestamp()
                    and d.budget_deadline>clock_timestamp() and d.attempts<d.recovery_attempt_limit)
                  or (live.created_by_subject=d.scope_subject and live.worker_generation=d.request_generation
                    and (live.state='RUNNING' or (live.state='PENDING' and live.recovery_state='RETRY_WAIT'
                      and d.busy_until is null)) and exists(
                      select from ouf_sem.discovery_provider_owner o join ouf_sem.discovery_attempt a
                        using(scope_subject,provider_id,request_id)
                      where o.scope_subject=d.scope_subject and o.provider_id=d.provider_id and o.request_id=live.request_id
                        and a.generation=d.generation and a.request_generation=d.request_generation
                        and a.completed_at is null and a.outcome is null)))))
        order by r.created_at,r.request_id for update of r skip locked limit 1
        """.formatted(STEP_DIGEST)).param("limit",policy.maxAttempts()).param("providers",required).param("fallback",fallback)
        .param("independent",required.length>(fallback?2:1)).param("mirrorOnly",mirrorOnly)
        .param("mirror",it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider.ID).query().listOfRows();
    if(rows.isEmpty())return null;
    Job job=new Job(rows.getFirst());
    lockScope(job);
    return job;
  }

  // The checkpoint and the completed mirror attempt commit with this yield.
  // Keep the budget, generation, idempotency key and all provider gates intact.
  void yieldToCatalogs(Job job){
    if(db.sql("""
        update ouf_sem.discovery_request set state='PENDING',lease_until=null
        where request_id=? and worker_generation=? and state='RUNNING' and recovery_state='ACTIVE'
          and lease_until>clock_timestamp() and budget_deadline>clock_timestamp()
        """).param(job.id()).param(job.generation()).update()!=1)throw new JobDiscoveryTraffic.Stale();
  }

  private List<Open> matching(Job job,boolean retiring){
    db.sql("select provider_id from ouf_sem.discovery_provider_owner where request_id=? and scope_subject=? for update")
        .param(job.id()).param(job.actor()).query(String.class).list();
    return db.sql("""
        select d.provider_id,d.generation,coalesce(a.code,
            case when d.busy_until is null then 'PARKED' else 'STARTED' end) as attempt_state,
          d.busy_until is null as waiting_for_slot
        from ouf_sem.discovery_request r, %s
          and r.request_id=:id and (:retiring or o.request_id is not null)
        order by d.provider_id for update of d,a
        """.formatted(OPEN_FOR_JOB))
        .param("id",job.id()).param("retiring",retiring)
        .query((rs,n)->new Open(rs.getString(1),rs.getLong(2),Attempt.valueOf(rs.getString(3)),rs.getBoolean(4))).list();
  }

  // A partial join is not proof of ownership. Never repair mismatched generations.
  List<Open> verified(Job job){
    var open=matching(job,false);
    boolean matches=db.sql("""
        select (select count(*) from ouf_sem.discovery_attempt where request_id=:id and completed_at is null)=:size
           and (select count(*) from ouf_sem.discovery_dependency where active_request=:id)=:size
        """).param("id",job.id()).param("size",open.size()).query(Boolean.class).single();
    return matches?open:null;
  }

  Set<String> history(Job job){
    return new HashSet<>(db.sql("""
        select provider_id from ouf_sem.discovery_attempt where scope_subject=:actor and request_id=:id
        union select provider_id from ouf_sem.discovery_provider_owner where scope_subject=:actor and request_id=:id
        union select saved.key from ouf_sem.discovery_request child
          join ouf_sem.discovery_request parent on parent.request_id=cast(child.provider_policy->>'continuedFrom' as uuid)
          cross join lateral jsonb_each_text(parent.provider_policy->'catalogStates') saved
          where child.request_id=:id and parent.created_by_subject=:actor and parent.state='SUCCEEDED'
            and parent.provider_policy->>'continuationRequestId'=child.request_id::text
            and saved.value in ('ANSWERED','REJECTED')
        """).param("actor",job.actor()).param("id",job.id()).query(String.class).list());
  }

  // A lost worker and a refused admission use the same fenced close.
  void closeOpen(Job job,List<Open> open,String code){
    for(var attempt:open){
      boolean deferred=attempt.parked() || attempt.reserved();
      db.sql("""
          update ouf_sem.discovery_attempt set completed_at=clock_timestamp(),outcome=?,code=?
          where scope_subject=? and provider_id=? and generation=? and completed_at is null
          """).param(deferred?"DEFERRED":"LEASE_EXPIRED").param(deferred?code:"PROVIDER_RESULT_UNPROVEN")
          .param(job.actor()).param(attempt.provider()).param(attempt.token()).update();
      // An owner wait is not slot contention. Keep the durable attempt without
      // appending another slot to the job on every retry.
      if(deferred && !"MEANING_VERIFICATION_UNAVAILABLE".equals(code)){
        db.sql("""
            update ouf_sem.discovery_request r set provider_policy=jsonb_set(r.provider_policy,'{deferredSlots}',
              coalesce(r.provider_policy->'deferredSlots','[]'::jsonb) || jsonb_build_object(
                'provider_id',d.provider_id,'generation',d.generation,'budget_deadline',d.budget_deadline))
            from ouf_sem.discovery_dependency d where r.request_id=? and d.active_request=r.request_id
              and d.provider_id=? and d.generation=?
            """).param(job.id()).param(attempt.provider()).param(attempt.token()).update();
      }
      db.sql("""
          update ouf_sem.discovery_dependency d set state='RETRY_WAIT',
            active_request=null,request_generation=null,busy_until=null,
            deferred_generation=case when :deferred and ouf_sem.discovery_only_deferred(d,1,:charged) then generation end,
            budget_deadline=case when :deferred and ouf_sem.discovery_only_deferred(d,1,:charged) then null else budget_deadline end
          where scope_subject=:actor and provider_id=:provider and generation=:token
          """).param("deferred",deferred).param("charged",attempt.reserved()?0:1)
          .param("actor",job.actor()).param("provider",attempt.provider()).param("token",attempt.token()).update();
    }
  }

  Job claim(Job previous,boolean continuing){
    // The read window may roll over, but its attempts, checkpoint and provider gates survive.
    var rows=db.sql("""
        with tick as (select clock_timestamp() as started,
            r.budget_deadline is null or r.budget_deadline<=clock_timestamp() as renew
          from ouf_sem.discovery_request r where r.request_id=:id and r.next_attempt_at<=clock_timestamp())
        update ouf_sem.discovery_request set state='RUNNING',recovery_state='ACTIVE',
          worker_generation=worker_generation+1, last_error_code=null,
          provider_policy=case when :continuing then provider_policy || '{"roundStarted":true}'::jsonb
            else provider_policy-'roundStarted'-'catalogRoundWait' end,
          budget_started_at=coalesce(budget_started_at,started),
          recovery_attempt_limit=coalesce(recovery_attempt_limit,:limit),
          budget_deadline=case when renew or budget_deadline is null then started+make_interval(secs=>:budget)
            else budget_deadline end,
          lease_until=least(case when not renew then budget_deadline end,
            started+make_interval(secs=>least(:lease,:budget))) from tick
        where request_id=:id
        returning discovery_request.*
        """).param("continuing",continuing).param("budget",policy.budget().getSeconds())
        .param("lease",policy.workerLease().getSeconds()).param("limit",policy.maxAttempts())
        .param("id",previous.id()).query().listOfRows();
    return rows.isEmpty()?null:new Job(rows.getFirst());
  }

  void stop(Job job,String error){
    db.sql("""
        update ouf_sem.discovery_request set state=case when :failed then 'FAILED' else 'PENDING' end,
          recovery_state=case when :failed then 'BLOCKED' else 'RETRY_WAIT' end,
          provider_policy=case when :failed then provider_policy else provider_policy-'roundStarted' end,
          next_attempt_at=case when :failed then next_attempt_at
            else greatest(next_attempt_at,clock_timestamp()+interval '15 minutes') end,
          worker_generation=worker_generation+1,lease_until=null,last_error_code=coalesce(:code,last_error_code),
          completed_at=case when :failed then clock_timestamp() end
        where request_id=:id
        """).param("failed",error!=null).param("code",error).param("id",job.id()).update();
    release(job);
  }

  void release(Job job){
    db.sql("delete from ouf_sem.discovery_provider_owner o where request_id=? and scope_subject=? and "+DETACHED_OWNER)
        .param(job.id()).param(job.actor()).update();
  }

  boolean lock(Job job){
    DiscoveryFrame.requireExecution(db);
    var current=db.sql("""
        select request_id from ouf_sem.discovery_request where request_id=? and worker_generation=?
          and state='RUNNING' and recovery_state='ACTIVE' and lease_until>clock_timestamp()
          and budget_deadline>clock_timestamp() for update
        """).param(job.id()).param(job.generation()).query(UUID.class).optional();
    if(current.isEmpty())return false;
    lockScope(job);
    return true;
  }

  static final String PROBE_AT="""
      greatest(d.next_attempt_at,d.retry_not_before,
        case when d.state='PAUSED_EXHAUSTED' then i.last_seen_at+interval '15 minutes'
          else coalesce(i.catalog_probe_after,i.last_seen_at+make_interval(secs=>:cap)) end)
      """;

  // Same transaction as finish_owner_dependency, while the dependency is still locked.
  void recordFailureRoute(Lease lease,Route route){
    db.sql("""
        update ouf_sem.discovery_incident i set failed_route=?
        from ouf_sem.discovery_attempt a where a.incident_id=i.incident_id and i.state='OPEN'
          and a.request_id=? and a.provider_id=? and a.generation=? and a.request_generation=?
        """).param(route==null?null:route.name()).param(lease.job().id()).param(lease.provider())
        .param(lease.token()).param(lease.job().generation()).update();
    db.sql("""
        update ouf_sem.discovery_incident i set catalog_probe_step=greatest(1,r.attempt_count),
          catalog_probe_after=clock_timestamp()+make_interval(
            secs=>ouf_sem.discovery_backoff(r.attempt_count,:steps,:cap,:jitter))
        from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
        where r.request_id=:job and jsonb_exists(r.provider_policy,'catalogStates')
          and a.provider_id=:provider and a.generation=:token and a.request_generation=r.worker_generation
          and i.incident_id=a.incident_id and i.state='OPEN' and a.outcome='TRANSIENT'
        """).param("job",lease.job().id()).param("provider",lease.provider()).param("token",lease.token())
        .param("steps",policy.backoffSeconds()).param("cap",policy.backoffCap().getSeconds())
        .param("jitter",policy.jitter()).update();
  }

  record Probe(UUID incident,long generation,Route route,String provider) {}

  // Under the job and dependency fences: suspended -> ACTIVE -> HEALTHY only with
  // route evidence. An unrelated success releases ACTIVE into immediately admissible
  // RETRY_WAIT, leaving the incident and probe clock intact. Failure uses V28.
  boolean releaseUnproven(Lease lease,java.util.function.Predicate<Route> covered){
    var job=lease.job();
    boolean incomplete=db.sql("""
        select i.failed_route from ouf_sem.discovery_dependency d
        join ouf_sem.discovery_incident i using(incident_id)
        where d.active_request=? and d.request_generation=? and d.provider_id=? and d.generation=? and i.state='OPEN'
        """).param(job.id()).param(job.generation()).param(lease.provider()).param(lease.token())
        .query((rs,n)->!covered.test(rs.getString(1)==null?null:Route.valueOf(rs.getString(1)))).optional().orElse(false);
    if(!incomplete)return false;
    // Undo only the provisional dependency charge. The job and wire traffic are real.
    int released=db.sql("""
        with released as (
          update ouf_sem.discovery_dependency set state='RETRY_WAIT',active_request=null,
            request_generation=null,busy_until=null,next_attempt_at=null,
            attempts=attempts-1,cumulative_attempts=cumulative_attempts-1,
            budget_deadline=case when attempts>1 then budget_deadline end
          where active_request=? and request_generation=? and provider_id=? and generation=?
          returning scope_subject,provider_id,generation,incident_id
        ), refunded as (
          update ouf_sem.discovery_incident i set attempts=i.attempts-1
          from released r where i.incident_id=r.incident_id
        )
        update ouf_sem.discovery_attempt a set completed_at=clock_timestamp(),outcome='SUCCESS'
        from released r where (a.scope_subject,a.provider_id,a.generation)=(r.scope_subject,r.provider_id,r.generation)
          and a.completed_at is null and a.code is null
        """).param(job.id()).param(job.generation()).param(lease.provider()).param(lease.token()).update();
    if(released!=1)throw new JobDiscoveryTraffic.Stale();
    return true;
  }

  // A route probe uses neither the job payload nor another job's authority.
  static final String PROBE_CAUSE="""
      (i.code ~ '^PROVIDER_HTTP_5[0-9]{2}$' or i.code in ('PROVIDER_HTTP_408','PROVIDER_HTTP_425',
        'PROVIDER_HTTP_429','PROVIDER_TIMEOUT','PROVIDER_UNAVAILABLE','PROVIDER_TLS_UNPROVEN'))
      """;

  Probe reserveProbe(String[] providers,boolean suspended){
    return db.sql("""
        with candidate as (
          select d.dependency_id,i.failed_route from ouf_sem.discovery_dependency d
          join ouf_sem.discovery_incident i on i.incident_id=d.incident_id
          where d.provider_id=any(:providers) and i.provider_id=d.provider_id and i.scope_subject=d.scope_subject
            and (case when :suspended then d.state in ('PAUSED_EXHAUSTED','BLOCKED')
                else d.state='RETRY_WAIT' and d.attempts<d.recovery_attempt_limit
                  and d.budget_deadline>clock_timestamp() end)
            and d.active_request is null and d.busy_until is null and i.state='OPEN'
            and (i.catalog_probe_step is null or exists (
              select from ouf_sem.discovery_request waiting
              where waiting.created_by_subject=d.scope_subject and waiting.state in ('PENDING','RUNNING')
                and waiting.recovery_state in ('ACTIVE','RETRY_WAIT')
                and jsonb_exists(coalesce(waiting.provider_policy->'remainingProviders',
                    waiting.provider_policy->'admittedProviderIds'),d.provider_id)))
            and %s and %s<=clock_timestamp()
          order by i.last_seen_at,d.dependency_id limit 1 for update of d skip locked
        ), reserved as (
          update ouf_sem.discovery_dependency d set generation=generation+1,
            attempts=attempts+case when :suspended then 0 else 1 end,cumulative_attempts=cumulative_attempts+1,
            retry_not_before=least(case when not :suspended then d.budget_deadline end,
              clock_timestamp()+make_interval(secs=>:cap))
          from candidate c where c.dependency_id=d.dependency_id returning d.incident_id,d.generation,c.failed_route,d.provider_id
        )
        update ouf_sem.discovery_incident i set attempts=attempts+case when :suspended then 0 else 1 end
        from reserved r where i.incident_id=r.incident_id returning r.incident_id,r.generation,r.failed_route,r.provider_id
        """.formatted(PROBE_CAUSE,PROBE_AT)).param("providers",providers).param("suspended",suspended)
        .param("cap",policy.backoffCap().getSeconds())
        .query((rs,n)->new Probe(rs.getObject(1,UUID.class),rs.getLong(2),
            rs.getString(3)==null?null:Route.valueOf(rs.getString(3)),rs.getString(4))).optional().orElse(null);
  }

  void finishProbe(Probe probe, String code,long delay){
    boolean healthy=code==null;
    boolean retry=!healthy && ProviderFailurePolicy.code(code)
        .kind()==ProviderFailurePolicy.Kind.TRANSIENT;
    int changed=db.sql("""
        with due as (
          select dependency_id,greatest(ouf_sem.discovery_retry_at(clock_timestamp(),:delay),
            clock_timestamp()+make_interval(secs=>ouf_sem.discovery_backoff(attempts,:steps,:cap,:jitter))) as next
          from ouf_sem.discovery_dependency where incident_id=:id and generation=:generation
            and active_request is null and busy_until is null and retry_not_before>clock_timestamp()
            and (state in ('PAUSED_EXHAUSTED','BLOCKED')
              or state='RETRY_WAIT' and budget_deadline>clock_timestamp()) for update
        )
        update ouf_sem.discovery_dependency d set
          state=case when :ok then 'HEALTHY' when not :retry then 'BLOCKED'
            when state<>'RETRY_WAIT' or attempts>=recovery_attempt_limit or due.next>=budget_deadline then 'PAUSED_EXHAUSTED'
            else 'RETRY_WAIT' end,
          attempts=case when :ok then 0 else attempts end,
          budget_deadline=case when not :ok then budget_deadline end,
          recovery_budget_seconds=case when not :ok then recovery_budget_seconds end,
          recovery_attempt_limit=case when not :ok then recovery_attempt_limit end,
          next_attempt_at=case when :retry and state='RETRY_WAIT'
            and attempts<recovery_attempt_limit and due.next<budget_deadline then due.next end,
          retry_not_before=case when :retry then ouf_sem.discovery_retry_at(clock_timestamp(),:delay) end,
          incident_id=case when not :ok then incident_id end
        from due where d.dependency_id=due.dependency_id
        """).param("ok",healthy).param("retry",retry).param("delay",delay).param("id",probe.incident())
        .param("steps",policy.backoffSeconds()).param("cap",policy.backoffCap().getSeconds())
        .param("jitter",policy.jitter()).param("generation",probe.generation()).update();
    if(changed==1 && db.sql("""
        update ouf_sem.discovery_incident i set last_seen_at=clock_timestamp(),code=coalesce(:code,code),
          state=case when :ok then 'RESOLVED' else 'OPEN' end,
          resolved_at=case when :ok then clock_timestamp() end,
          catalog_probe_step=case when :retry and catalog_probe_step is not null
            then least(catalog_probe_step+1,:maxStep) end,
          catalog_probe_after=case when :retry and catalog_probe_step is not null
            then clock_timestamp()+make_interval(secs=>ouf_sem.discovery_backoff(catalog_probe_step+1,:steps,:cap,:jitter)) end
        where incident_id=:id and state='OPEN' and %s and failed_route is not distinct from cast(:route as text)
        """.formatted(PROBE_CAUSE)).param("route",probe.route()==null?null:probe.route().name())
        .param("retry",retry).param("steps",policy.backoffSeconds()).param("maxStep",policy.backoffSteps().size())
        .param("cap",policy.backoffCap().getSeconds()).param("jitter",policy.jitter())
        .param("ok",healthy).param("code",code).param("id",probe.incident()).update()!=1)
      throw new JobDiscoveryTraffic.Stale();
  }

  void resumeTls(String digest,long generation,String provider){
    db.sql("""
        with candidate as (
          select d.dependency_id,i.blocked_budget_deadline as deadline,
            greatest(d.retry_not_before,i.last_seen_at+make_interval(
              secs=>ouf_sem.discovery_backoff(d.attempts,:steps,:cap,:jitter))) as due
          from ouf_sem.discovery_dependency d join ouf_sem.discovery_incident i using(incident_id)
          where d.provider_id=:provider and d.state='BLOCKED' and d.active_request is null
            and d.busy_until is null and i.state='OPEN' and i.code='PROVIDER_TLS_UNPROVEN'
          order by i.last_seen_at,d.dependency_id limit 1 for update of d skip locked
        )
        update ouf_sem.discovery_dependency d set generation=generation+1,
          budget_deadline=c.deadline,
          state=case when d.attempts<d.recovery_attempt_limit and greatest(c.due,statement_timestamp())<c.deadline
            then 'RETRY_WAIT' else 'PAUSED_EXHAUSTED' end,
          next_attempt_at=case when d.attempts<d.recovery_attempt_limit and greatest(c.due,statement_timestamp())<c.deadline then c.due end
        from candidate c where d.dependency_id=c.dependency_id
        """).param("provider",provider)
        .param("steps",policy.backoffSeconds()).param("cap",policy.backoffCap().getSeconds())
        .param("jitter",policy.jitter()).update();

    db.sql("""
        with candidate as (
          select r.request_id,greatest(r.next_attempt_at,d.next_attempt_at,d.retry_not_before) as due
          from ouf_sem.discovery_request r
          join ouf_sem.discovery_dependency d on d.scope_subject=r.created_by_subject and d.provider_id=?
          where r.state='FAILED' and r.recovery_state='BLOCKED' and r.last_error_code='PROVIDER_TLS_UNPROVEN'
            and r.lease_until is null and d.state<>'BLOCKED'
            and r.provider_policy->'remainingProviders'->>0=d.provider_id
            and r.provider_policy->>'frameDigest'=? and r.provider_policy->>'frameGeneration'=?
          order by r.completed_at,r.request_id limit 1 for update of r skip locked
        )
        update ouf_sem.discovery_request r set state='PENDING',completed_at=null,
          worker_generation=worker_generation+1,next_attempt_at=c.due,
          recovery_state='RETRY_WAIT'
        from candidate c where r.request_id=c.request_id
        """).param(provider)
        .param(digest).param(Long.toString(generation)).update();
  }

  void resolveMirrorRejections(){
    db.sql("""
        with reopened as (
          update ouf_sem.discovery_dependency d set state='HEALTHY',generation=d.generation+1,attempts=0,
            budget_deadline=null,recovery_budget_seconds=null,recovery_attempt_limit=null,
            next_attempt_at=null,retry_not_before=null,request_generation=null,incident_id=null
          from ouf_sem.discovery_incident i
          where d.provider_id='ONTOPIA_MIRROR' and d.state='BLOCKED'
            and d.active_request is null and d.busy_until is null
            and i.incident_id=d.incident_id and i.state='OPEN' and i.code='ONTOPIA_SNAPSHOT_REJECTED'
          returning i.incident_id
        )
        update ouf_sem.discovery_incident set state='RESOLVED',resolved_at=clock_timestamp()
        where incident_id in (select incident_id from reopened) and state='OPEN'
        """).update();
  }

  record Denial(String state,String code,OffsetDateTime next) {}

  // Inspect the complete phase without creating attempts for unvisited siblings.
  Denial admission(Job job,String provider,boolean monitored){
    var existing=db.sql("""
        select scope_subject,provider_id,state,active_request,budget_deadline from ouf_sem.discovery_dependency
        where scope_subject=? and provider_id=? for update
        """).param(job.actor()).param(provider).query().listOfRows();
    if(existing.isEmpty())return null;
    var dependency=existing.getFirst();
    if(dependency.get("active_request")==null && dependency.get("budget_deadline")!=null)expireLocked(dependency);
    // Without a route probe, retry the same read. Keep the incident until proven success.
    db.sql("""
        update ouf_sem.discovery_dependency d set state='RETRY_WAIT',budget_deadline=null
        from ouf_sem.discovery_incident i
        where d.scope_subject=:actor and d.provider_id=:provider and d.state='PAUSED_EXHAUSTED'
          and d.active_request is null and d.busy_until is null and d.request_generation is null
          and i.incident_id=d.incident_id and i.scope_subject=d.scope_subject and i.provider_id=d.provider_id
          and i.state='OPEN' and ouf_sem.discovery_slow_read(i.code) and (not :monitored or not %s)
          and %s<=clock_timestamp()
        """.formatted(PROBE_CAUSE,PROBE_AT)).param("monitored",monitored).param("actor",job.actor())
        .param("provider",provider).param("cap",policy.backoffCap().getSeconds()).update();
    return db.sql("""
        select d.state,i.code,d.active_request,o.request_id,
          case when i.state='OPEN' and (%s or d.state='PAUSED_EXHAUSTED' and ouf_sem.discovery_slow_read(i.code)) then %s end as probe_at,
          greatest(d.next_attempt_at,d.retry_not_before)>clock_timestamp() as cooling,
          greatest(d.next_attempt_at,d.retry_not_before) as resume_at
        from ouf_sem.discovery_dependency d
        left join ouf_sem.discovery_incident i on i.incident_id=d.incident_id
        left join ouf_sem.discovery_provider_owner o on o.scope_subject=d.scope_subject and o.provider_id=d.provider_id
        where d.scope_subject=:actor and d.provider_id=:provider
        """.formatted(PROBE_CAUSE,PROBE_AT))
        .param("cap",policy.backoffCap().getSeconds()).param("actor",job.actor()).param("provider",provider).query((rs,n)->{
          String state=rs.getString("state");
          if("BLOCKED".equals(state) || "PAUSED_EXHAUSTED".equals(state)){
            var probeAt=rs.getObject("probe_at",OffsetDateTime.class);
            if(probeAt!=null && (monitored || "PAUSED_EXHAUSTED".equals(state)))
              return new Denial("RETRY_WAIT",PAUSED,probeAt);
            return new Denial("BLOCKED",rs.getString("code"),null);
          }
          UUID active=rs.getObject("active_request",UUID.class);
          UUID owner=rs.getObject("request_id",UUID.class);
          if(rs.getBoolean("cooling") || (active!=null && !job.id().equals(active))
              || (owner!=null && !job.id().equals(owner)))
            return new Denial("RETRY_WAIT",PAUSED,rs.getObject("resume_at",OffsetDateTime.class));
          return (Denial)null;
        }).optional().orElse(null);
  }

  Lease admit(Job job,List<String> phase,List<Open> parked){
    return admit(job,phase,parked,false);
  }

  Lease admit(Job job,List<String> phase,List<Open> parked,boolean monitored){
    release(job);
    for(String provider:phase.stream().sorted().toList()){
      Denial denied=admission(job,provider,monitored);
      if(denied!=null){
        closeOpen(job,parked,denied.code());
        release(job);
        if("RETRY_WAIT".equals(denied.state())){
          waitFor(job,PAUSED,denied.next());
          // An authorized urgent return must retain the proven provider incident.
          db.sql("""
              update ouf_sem.discovery_request r set provider_policy=r.provider_policy ||
                jsonb_build_object('deniedIncident',d.incident_id,'deniedProvider',d.provider_id)
              from ouf_sem.discovery_dependency d
              where r.request_id=? and r.worker_generation=? and d.scope_subject=r.created_by_subject
                and d.provider_id=? and d.incident_id is not null
              """).param(job.id()).param(job.generation()).param(provider).update();
        }
        else pause(job,denied.state(),denied.code(),null);
        return null;
      }
    }
    String provider=phase.getFirst();
    if(!parked.isEmpty()){
      var previous=parked.getFirst();
      db.sql("""
          update ouf_sem.discovery_dependency d set request_generation=r.worker_generation,
            budget_deadline=case when d.budget_deadline<=clock_timestamp() then r.budget_deadline else d.budget_deadline end,
            busy_until=least(r.lease_until,case when d.budget_deadline>clock_timestamp() then d.budget_deadline end,
              clock_timestamp()+make_interval(secs=>coalesce(d.recovery_budget_seconds,?)))
          from ouf_sem.discovery_request r where r.request_id=? and d.active_request=r.request_id and d.provider_id=?
          """).param(policy.budget().getSeconds()).param(job.id()).param(provider).update();
      db.sql("""
          update ouf_sem.discovery_attempt set request_generation=?,code=coalesce(code,'RESUMING')
          where scope_subject=? and provider_id=? and generation=?
          """).param(job.generation()).param(job.actor()).param(provider).param(previous.token()).update();
      return new Lease(job,provider,previous.token());
    }
    if(!db.sql("select ouf_sem.bind_discovery_owner(?,?,?)").param(job.id()).param(job.actor())
        .param(provider).query(Boolean.class).single()){
      waitFor(job,PAUSED,null);
      return null;
    }
    db.sql("""
        insert into ouf_sem.discovery_dependency(scope_subject,provider_id,next_attempt_at)
        values(?,?,null) on conflict do nothing
        """).param(job.actor()).param(provider).update();
    long token=db.sql("""
        with reserved as (
          update ouf_sem.discovery_dependency d set generation=d.generation+1,state='ACTIVE',
            active_request=r.request_id,request_generation=r.worker_generation,
            busy_until=least(r.lease_until,d.budget_deadline,
              clock_timestamp()+make_interval(secs=>coalesce(d.recovery_budget_seconds,:budget)))
          from ouf_sem.discovery_request r where r.request_id=:job and d.scope_subject=r.created_by_subject
            and d.provider_id=:provider and d.active_request is null
          returning d.*
        )
        insert into ouf_sem.discovery_attempt(scope_subject,provider_id,generation,request_id,request_generation,
          incident_id,worker_version,code)
        select scope_subject,provider_id,generation,active_request,request_generation,incident_id,:version,'RESERVED'
        from reserved returning generation
        """).param("job",job.id()).param("provider",provider).param("version",version)
        .param("budget",policy.budget().getSeconds()).query(Long.class).single();
    return new Lease(job,provider,token);
  }

  // Called under discovery_owner_deadline. Commit the first charge before
  // dispatch. Later GETs share the same logical attempt.
  static void started(JdbcClient db,DiscoveryRecoveryPolicy policy,Lease lease,boolean chargeJob){
    var job=lease.job();
    db.sql("""
        with started as (
          update ouf_sem.discovery_attempt set code=null,started_at=clock_timestamp()
          where request_id=:job and request_generation=:worker and provider_id=:provider
            and generation=:token and code='RESERVED' and completed_at is null
          returning scope_subject,provider_id,generation,started_at
        ), charged as (
          update ouf_sem.discovery_dependency d set
            attempts=case when budget_deadline is null and incident_id is null then 1 else attempts+1 end,
            cumulative_attempts=cumulative_attempts+1,
            recovery_attempt_limit=coalesce(recovery_attempt_limit,:limit),
            recovery_budget_seconds=coalesce(recovery_budget_seconds,:budget),
            budget_deadline=coalesce(budget_deadline,a.started_at+make_interval(secs=>coalesce(recovery_budget_seconds,:budget))),
            next_attempt_at=null,retry_not_before=null
          from started a where (d.scope_subject,d.provider_id,d.generation)=(a.scope_subject,a.provider_id,a.generation)
          returning d.incident_id
        )
        update ouf_sem.discovery_incident set attempts=attempts+1 where incident_id in (select incident_id from charged)
        """).param("job",job.id()).param("worker",job.generation()).param("provider",lease.provider())
        .param("token",lease.token()).param("limit",policy.maxAttempts()).param("budget",policy.budget().getSeconds()).update();
    db.sql("""
        update ouf_sem.discovery_attempt set code=null where request_id=? and provider_id=? and generation=?
          and request_generation=? and completed_at is null and code='RESUMING'
        """).param(job.id()).param(lease.provider()).param(lease.token()).param(job.generation()).update();
    if(db.sql("""
        update ouf_sem.discovery_request set provider_policy=jsonb_set(provider_policy,
          array['catalogStates',cast(:provider as text)],'"SENT"'::jsonb)
        where request_id=:id and worker_generation=:worker
          and provider_policy->'catalogStates'->>cast(:provider as text) in ('NEVER_SENT','WAITING')
        """).param("provider",lease.provider()).param("id",job.id()).param("worker",job.generation()).update()==1)
      seal(db,job.id());
    if(chargeJob)chargeRound(db,job);
  }

  static void chargeRound(JdbcClient db,Job job){
    db.sql("""
        update ouf_sem.discovery_request set attempt_count=attempt_count+1,
          provider_policy=provider_policy || '{"roundStarted":true}'::jsonb
        where request_id=? and worker_generation=? and not (provider_policy @> '{"roundStarted":true}'::jsonb)
        """).param(job.id()).param(job.generation()).update();
  }

  OffsetDateTime deadline(Lease lease){
    return db.sql("select ouf_sem.discovery_owner_deadline(?,?,?,?)")
        .param(lease.job().id()).param(lease.job().generation()).param(lease.provider()).param(lease.token())
        .query(OffsetDateTime.class).optional().orElse(null);
  }

  void deferSlot(Lease lease){
    Job job=lease.job();
    var open=verified(job);
    if(open==null)throw new JobDiscoveryTraffic.Stale();
    var own=open.stream().filter(a->a.token()==lease.token() && a.provider().equals(lease.provider()))
        .findFirst().orElseThrow(JobDiscoveryTraffic.Stale::new);
    // A later GET may wait after the first exchange was already charged.
    // Close it as deferred, keeping that charge and the durable slot evidence.
    closeOpen(job,List.of(new Open(lease.provider(),lease.token(),own.state(),true)),SLOT_BUSY);
    recordSlotWait(lease);
    release(job);
  }

  void continueRound(Job job,OffsetDateTime next,int inherited){
    var continuation=UUID.randomUUID();
    // Copy the same read intent and budget under the current owner fence.
    // Only new answers can create another publication (at most one per catalog).
    if(db.sql("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,preferred_languages,
          created_by_subject,provider_policy,state,recovery_state,attempt_count,recovery_attempt_limit,
          budget_started_at,budget_deadline,last_error_code,next_attempt_at)
        select :continuation,requested_artifact_type,intent,preferred_languages,created_by_subject,
          (provider_policy-'roundStarted'-'selfcheck') || jsonb_build_object('catalogRoundWait',true,
            'continuedFrom',request_id,'inheritedSteps',cast(:inherited as integer)),
          'PENDING','RETRY_WAIT',attempt_count,recovery_attempt_limit,budget_started_at,budget_deadline,:code,
          greatest(cast(:next as timestamptz),clock_timestamp()
            +case when attempt_count>=recovery_attempt_limit or clock_timestamp()>=budget_started_at+make_interval(secs=>:budget)
              then interval '15 minutes' else make_interval(secs=>ouf_sem.discovery_backoff(attempt_count,:steps,:cap,:jitter)) end)
        from ouf_sem.discovery_request where request_id=:job and worker_generation=:worker
          and state='RUNNING' and lease_until>clock_timestamp() and budget_deadline>clock_timestamp()
        """).param("continuation",continuation).param("inherited",inherited)
        .param("next",next).param("code",PAUSED).param("budget",policy.budget().getSeconds()).param("steps",policy.backoffSeconds())
        .param("cap",policy.backoffCap().getSeconds()).param("jitter",policy.jitter())
        .param("job",job.id()).param("worker",job.generation()).update()!=1)throw new JobDiscoveryTraffic.Stale();
    seal(db,continuation);
    db.sql("""
        update ouf_sem.discovery_request set provider_policy=provider_policy ||
          jsonb_build_object('continuationRequestId',cast(:continuation as uuid)) where request_id=:id
        """).param("continuation",continuation).param("id",job.id()).update();
  }

  void pauseRound(Job job,OffsetDateTime next){
    if(db.sql("""
        update ouf_sem.discovery_request set state='PENDING',recovery_state='RETRY_WAIT',lease_until=null,
          provider_policy=(provider_policy-'roundStarted') || '{"catalogRoundWait":true}'::jsonb,
          last_error_code=:code,next_attempt_at=greatest(cast(:next as timestamptz),clock_timestamp()
            +case when attempt_count>=recovery_attempt_limit or clock_timestamp()>=budget_started_at+make_interval(secs=>:budget)
              then interval '15 minutes' else make_interval(secs=>ouf_sem.discovery_backoff(attempt_count,:steps,:cap,:jitter)) end)
        where request_id=:job and worker_generation=:worker and state='RUNNING' and lease_until>clock_timestamp()
        """).param("next",next).param("code",PAUSED).param("budget",policy.budget().getSeconds()).param("steps",policy.backoffSeconds())
        .param("cap",policy.backoffCap().getSeconds()).param("jitter",policy.jitter())
        .param("job",job.id()).param("worker",job.generation()).update()!=1)throw new JobDiscoveryTraffic.Stale();
    release(job);
  }

  // The denial concerns one meaning, never the health of the shared catalog.
  void originDenied(Job job,MeaningAuthority.Denial denial){
    var open=verified(job);
    if(open==null){blockInvalidOwner(job);return;}
    closeOpen(job,open,denial.getMessage());
    if(denial.state==MeaningAuthority.State.WAIT){
      pauseRound(job,null);
      db.sql("""
          update ouf_sem.discovery_request set last_error_code=?,
            next_attempt_at=greatest(next_attempt_at,ouf_sem.discovery_retry_at(clock_timestamp(),?))
          where request_id=? and worker_generation=?
          """).param(denial.getMessage()).param(denial.retrySeconds).param(job.id()).param(job.generation()).update();
      recordWait(job,"OWNER:MEANING",denial.getMessage());
    }else{
      if(denial.confirmed)resolvedWait(job,"OWNER:MEANING","MEANING_VERIFICATION_UNAVAILABLE");
      stop(job,denial.getMessage());
    }
  }

  void rejectIntent(Lease lease){
    releaseRejected(lease);
    stop(lease.job(),"INTENT_INVALID");
  }

  void releaseRejected(Lease lease){
    var job=lease.job();
    // The rejection is evidence about the query only. Leave any unrelated
    // incident open and do not charge its budget for this request.
    if(!releaseUnproven(lease,route->false)){
      int released=db.sql("""
          update ouf_sem.discovery_dependency set state='HEALTHY',active_request=null,
            request_generation=null,busy_until=null,attempts=0,budget_deadline=null,
            recovery_attempt_limit=null,recovery_budget_seconds=null
          where active_request=? and request_generation=? and provider_id=? and generation=? and incident_id is null
          """).param(job.id()).param(job.generation()).param(lease.provider()).param(lease.token()).update();
      if(released!=1)throw new JobDiscoveryTraffic.Stale();
    }
    if(db.sql("""
        update ouf_sem.discovery_attempt set completed_at=clock_timestamp(),outcome='REJECTED',code='INTENT_INVALID'
        where request_id=? and request_generation=? and provider_id=? and generation=?
        """).param(job.id()).param(job.generation()).param(lease.provider()).param(lease.token()).update()!=1)
      throw new JobDiscoveryTraffic.Stale();
    release(job);
  }

  void slotTimeout(Lease lease){
    Job job=lease.job();
    db.sql("update ouf_sem.discovery_dependency set busy_until=null where active_request=? and provider_id=?")
        .param(job.id()).param(lease.provider()).update();
    db.sql("""
        update ouf_sem.discovery_attempt set code=null where request_id=? and provider_id=? and generation=?
          and request_generation=? and completed_at is null and code='RESUMING'
        """).param(job.id()).param(lease.provider()).param(lease.token()).param(job.generation()).update();
    waitFor(job,SLOT_BUSY,null);
    recordSlotWait(lease);
  }

  private void recordSlotWait(Lease lease){
    recordWait(lease.job(),"SLOT:"+lease.provider(),SLOT_BUSY);
  }

  private void recordWait(Job job,String dependency,String code){
    // Local waits must not replace a provider outage or charge a second send.
    db.sql("""
        insert into ouf_sem.discovery_incident as current_wait(incident_id,scope_subject,provider_id,state,code,attempts)
        select gen_random_uuid(),created_by_subject,:provider,'OPEN',:code,1
        from ouf_sem.discovery_request where request_id=:job and worker_generation=:worker
          and (attempt_count>=recovery_attempt_limit or greatest(clock_timestamp(),next_attempt_at)>=budget_started_at+make_interval(secs=>:budget))
        on conflict(scope_subject,provider_id) where state='OPEN' do update
          set last_seen_at=clock_timestamp(),attempts=current_wait.attempts+1
        """).param("provider",dependency).param("code",code).param("job",job.id())
        .param("worker",job.generation()).param("budget",policy.budget().getSeconds()).update();
  }

  void slotRecovered(Lease lease){
    resolvedWait(lease.job(),"SLOT:"+lease.provider(),SLOT_BUSY);
  }

  void originRecovered(Lease lease){
    resolvedWait(lease.job(),"OWNER:MEANING","MEANING_VERIFICATION_UNAVAILABLE");
  }

  private void resolvedWait(Job job,String dependency,String code){
    db.sql("""
        update ouf_sem.discovery_incident set state='RESOLVED',resolved_at=clock_timestamp(),last_seen_at=clock_timestamp()
        where scope_subject=? and provider_id=? and state='OPEN' and code=?
        """).param(job.actor()).param(dependency).param(code).update();
  }

  private void waitFor(Job job,String code,OffsetDateTime notBefore){
    if(db.sql("""
        with pause as (select greatest(cast(:next as timestamptz),
          clock_timestamp()+make_interval(secs=>:delay*(1+random()*:jitter))) as resume_at)
        update ouf_sem.discovery_request set state='PENDING',lease_until=null,
          recovery_state='RETRY_WAIT',
          next_attempt_at=case when resume_at>=budget_deadline or attempt_count>=recovery_attempt_limit
            or resume_at>=budget_started_at+make_interval(secs=>:budget)
            then greatest(resume_at,clock_timestamp()+interval '15 minutes') else resume_at end,last_error_code=:code
        from pause where request_id=:id and worker_generation=:worker and state='RUNNING'
        """).param("budget",policy.budget().getSeconds()).param("delay",policy.slotRetry().getSeconds()).param("jitter",policy.jitter()).param("next",notBefore)
        .param("code",code).param("id",job.id()).param("worker",job.generation()).update()!=1)throw new JobDiscoveryTraffic.Stale();
  }

  void pause(Job job,String outcome,String code,OffsetDateTime next){
    if(!db.sql("select ouf_sem.pause_discovery_job(?,?,?,?,?)")
        .param(job.id()).param(job.generation()).param(outcome).param(code).param(next).query(Boolean.class).single())
      throw new JobDiscoveryTraffic.Stale();
    boolean waiting=db.sql("""
        update ouf_sem.discovery_request set provider_policy=provider_policy-'roundStarted'
        where request_id=? returning recovery_state='RETRY_WAIT'
        """).param(job.id()).query(Boolean.class).single();
    if(!waiting || "PAUSED_EXHAUSTED".equals(outcome))release(job);
  }
}

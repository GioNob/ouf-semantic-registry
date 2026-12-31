package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import it.comune.trieste.ouf.semantic.adapters.discovery.BoundedGatewayClient.ProviderFailure;
import it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

final class JobDiscoveryTraffic implements DiscoveryTraffic {
  static final class Stale extends RuntimeException {}
  static final class SlotWaitExpired extends RuntimeException {}
  static final class ProfileDrift extends RuntimeException {}
  private final JdbcClient db;
  private final TransactionTemplate transactions;
  private final ProviderCapacityProfile profile;
  private final DiscoveryRecoveryPolicy recovery;
  private final DiscoveryRecovery.Lease lease;
  private final UUID job;
  private final long generation, token;
  private final String provider;
  private ProviderFailurePolicy.Decision optionalFailure;
  private Route operation;
  private final java.util.EnumSet<Route> successes=java.util.EnumSet.noneOf(Route.class);

  private Runnable beforeDispatch=()->{};
  void beforeDispatch(Runnable check){beforeDispatch=check;}

  private boolean globalOnly;
  void globalSearchOnly(boolean limited){globalOnly=limited;}
  @Override public boolean globalSearchOnly(){return globalOnly;}

  @Override public void succeeded(Route route){successes.add(route);}
  boolean covers(java.util.Set<Route> required){return successes.containsAll(required);}

  @Override public void operation(Route route){operation=route;}
  Route operation(){return operation;}

  JobDiscoveryTraffic(JdbcClient db, TransactionTemplate transactions, ProviderCapacityProfile profile,
      DiscoveryRecoveryPolicy recovery,DiscoveryRecovery.Lease lease) {
    this.db=db;this.transactions=transactions;this.profile=profile;this.recovery=recovery;this.lease=lease;
    this.job=lease.job().id();this.generation=lease.job().generation();
    this.provider=lease.provider();this.token=lease.token();
  }

  @Override public void optionalBackoff(String code, Duration delay) {
    optionalFailure=new ProviderFailurePolicy.Decision(ProviderFailurePolicy.Kind.TRANSIENT,code,delay);
  }
  ProviderFailurePolicy.Decision optionalFailure(){return optionalFailure;}

  @Override public Reservation acquire() {
    return acquire(Duration.ofSeconds(profile.slotWaitMaxSeconds()));
  }

  @Override public Reservation acquire(Duration allowance) {
    long deadline=System.nanoTime()+allowance.toNanos();
    UUID id=UUID.randomUUID();
    boolean first=true;
    while (true) {
      DiscoveryFrame.requireExecution(db);
      long beforePoll=System.nanoTime();
      var poll=db.sql("""
          select status,remaining_ms from ouf_sem.acquire_discovery_slot(:job,:worker,:provider,:token,
            :installation,:logical,:version,:capacity,:seconds,:reconcile,:wait,:id,:first)
          """).param("job",job).param("worker",generation).param("provider",provider).param("token",token)
          .param("installation",profile.installationId()).param("logical",profile.logicalProviderId())
          .param("version",profile.profileVersion()).param("capacity",profile.installationProviderInFlight())
          .param("seconds",profile.slotMaxSeconds()).param("reconcile",profile.reconciliationTimeoutSeconds())
          .param("wait",profile.slotWaitMaxSeconds()).param("id",id).param("first",first).query().singleRow();
      switch ((String)poll.get("status")) {
        case "ACQUIRED" -> { return new Slot(id); }
        case "TIMEOUT" -> throw new SlotWaitExpired();
        case "STALE" -> throw new Stale();
        case "DRIFT" -> throw new ProfileDrift();
        case "WAIT" -> first=false;
        default -> throw new IllegalStateException("DISCOVERY_ADMISSION_INVALID");
      }
      // The autocommit poll is over. Sleep with no database resource checked out.
      long left=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
      if(left<1){
        db.sql("delete from ouf_sem.discovery_slot_waiter where id=?").param(id).update();
        throw new SlotWaitExpired();
      }
      long remaining=((Number)poll.get("remaining_ms")).longValue()
          -TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-beforePoll);
      long jitter=ThreadLocalRandom.current().nextLong(50,61);
      try {
        Thread.sleep(Math.max(0,Math.min(left,Math.min(jitter,remaining))));
      } catch (InterruptedException interrupted) {
        db.sql("delete from ouf_sem.discovery_slot_waiter where id=?").param(id).update();
        Thread.currentThread().interrupt();
        throw new ProviderFailure("PROVIDER_INTERRUPTED");
      }
    }
  }

  private final class Slot implements Reservation {
    private final UUID id;
    private boolean refusedBeforeSend;
    Slot(UUID id){this.id=id;}

    @Override public void releaseUnused(){
      if(!transition("RESERVED","KNOWN_ERROR"))throw new Stale();
    }

    @Override public <T> T dispatch(Duration timeout, Function<Duration,T> start) {
      // Write ahead. Even a crash in sendAsync must leave a charged attempt.
      transactions.execute(tx->{
        DiscoveryFrame.requireExecution(db);
        if(!ownerValid() || !transition("RESERVED","IN_FLIGHT"))throw new Stale();
        DiscoveryRecovery.started(db,recovery,lease,true);
        return null;
      });
      // No transaction or shared lock during owner verification, even after a slot wait.
      try { beforeDispatch.run(); }
      catch(MeaningAuthority.Denial denied){ refusedBeforeSend=true; throw denied; }
      // Reacquire the fence after commit. Only enqueue under it, never await
      // the HTTP response here. A rollback cannot undo the previous charge.
      return transactions.execute(tx->{
        DiscoveryFrame.requireExecution(db);
        if(!ownerValid())throw new Stale();
        long checkedAt=System.nanoTime();
        var remaining=db.sql("""
            select floor(extract(epoch from s.expires_at-clock_timestamp())*1000)::bigint
            from ouf_sem.discovery_provider_slot s join ouf_sem.discovery_attempt a
              on a.request_id=s.request_id and a.request_generation=s.worker_generation
                and a.generation=s.dependency_generation and a.provider_id=?
            where s.reservation=? and s.outcome='IN_FLIGHT' and a.code is null
              and a.completed_at is null and a.outcome is null for update of s
            """).param(provider).param(id).query(Long.class).optional();
        if(remaining.isEmpty() || remaining.get()<1)throw new Stale();
        // The shared fence prevents activation, but its drain deadline can
        // expire while waiting for the owner or slot. Check after both locks.
        DiscoveryFrame.requireExecution(db);
        var maximum=Duration.ofMillis(remaining.get()).minusNanos(System.nanoTime()-checkedAt);
        if(maximum.toMillis()<1)throw new Stale();
        return start.apply(timeout.compareTo(maximum)<0?timeout:maximum);
      });
    }
    @Override public void finish(Outcome reported, Duration retryAfter) {
      var outcome=refusedBeforeSend?Outcome.KNOWN_ERROR:reported;
      boolean accepted=Boolean.TRUE.equals(transactions.execute(tx->{
        // Lock the frame first, but expiry only revokes execution. Evidence
        // belongs to the original live owner and reservation even after timeout.
        boolean executable=DiscoveryFrame.executionAllowed(db);
        if(!ownerValid() || !transition("IN_FLIGHT",outcome.name())){
          // A late, known response is evidence only for this exact reservation.
          // Preserve it for the reconciler without granting publication authority.
          if(outcome!=Outcome.UNCERTAIN)
            db.sql("""
                update ouf_sem.discovery_provider_slot set ended_at=clock_timestamp(),outcome='UNCERTAIN'
                where reservation=? and request_id=? and worker_generation=? and dependency_generation=?
                  and outcome in ('IN_FLIGHT','UNCERTAIN')
                """).param(id).param(job).param(generation).param(token).update();
          return false;
        }
        if(retryAfter!=null){
          // A crash between observing a transient response and scheduling the job
          // must not erase its Retry-After. Both clocks share the slot-close commit.
          db.sql("""
              with observed as (
                select clock_timestamp() as observed_at
              ), cooldown as (
                update ouf_sem.discovery_dependency d set
                  retry_not_before=greatest(d.retry_not_before,ouf_sem.discovery_retry_at(observed_at,:seconds)),
                  next_attempt_at=greatest(d.next_attempt_at,ouf_sem.discovery_retry_at(observed_at,:seconds),
                    observed_at+make_interval(secs=>ouf_sem.discovery_backoff(d.attempts,:steps,:cap,:jitter)))
                from observed
                where active_request=:job and request_generation=:worker and provider_id=:provider and generation=:token
                returning d.next_attempt_at
              )
              update ouf_sem.discovery_request r set next_attempt_at=
                case when isfinite(cooldown.next_attempt_at) then cooldown.next_attempt_at else r.budget_deadline end
              from cooldown where request_id=:job and worker_generation=:worker
              """).param("seconds",ProviderFailurePolicy.retrySeconds(retryAfter))
              .param("steps",recovery.backoffSeconds()).param("cap",recovery.backoffCap().getSeconds())
              .param("jitter",recovery.jitter()).param("job",job).param("worker",generation).param("provider",provider)
              .param("token",token).update();
        }
        return executable;
      }));
      if(!accepted)throw new Stale();
    }
    private boolean ownerValid() {
      return db.sql("select ouf_sem.discovery_owner_deadline(?,?,?,?) is not null")
          .param(job).param(generation).param(provider).param(token).query(Boolean.class).single();
    }
    private boolean transition(String expected,String next) {
      return db.sql("""
          update ouf_sem.discovery_provider_slot set outcome=:next
          where reservation=:id and request_id=:job and worker_generation=:worker and dependency_generation=:token
            and outcome=:expected and expires_at>clock_timestamp()
          """).param("next",next).param("id",id).param("expected",expected)
          .param("job",job).param("worker",generation).param("token",token).update()==1;
    }
  }

  @Override public void sent(Route route, String resource) {
    if (route == Route.search) {
      increment("searchSent", "", "");
      return;
    }
    db.sql("""
        insert into ouf_sem.discovery_fetch_traffic as t (request_id,resource_hash,sends)
        values (:job,decode(:hash,'hex'),1)
        on conflict (request_id,resource_hash) do update set sends=t.sends+1
        """).param("job",job).param("hash",DiscoveryJobService.hash(resource)).update();
  }

  @Override public void useful(String resource) {
    db.sql("""
        update ouf_sem.discovery_fetch_traffic set useful=true
        where request_id=:job and resource_hash=decode(:hash,'hex') and not useful
        """).param("job",job).param("hash",DiscoveryJobService.hash(resource)).update();
  }

  @Override public void excluded() {
    increment("getExcluded", "", "");
  }

  @Override public void http429(Route route, Origin origin) {
    increment("http429", route.name(), origin.name());
  }

  private void increment(String metric, String route, String origin) {
    db.sql("""
        insert into ouf_sem.discovery_traffic_count as t (request_id,metric,route,origin,amount)
        values (:job,:metric,:route,:origin,1)
        on conflict (request_id,metric,route,origin) do update set amount=t.amount+1
        """).param("job",job).param("metric",metric).param("route",route).param("origin",origin).update();
  }
}

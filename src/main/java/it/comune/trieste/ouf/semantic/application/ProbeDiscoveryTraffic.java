package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** One incident lease, one fresh physical reservation per exchange. */
record ProbeDiscoveryTraffic(JdbcClient db,TransactionTemplate transactions,ProviderCapacityProfile capacity,
    DiscoveryFrame frame,long generation,String provider,DiscoveryRecovery.Probe probe,Duration slotRetry)
    implements DiscoveryTraffic {
  static final class Deferred extends RuntimeException {}

  private void fence(){
    var gate=frame.enter();
    if(!gate.local() || gate.state()!=DiscoveryFrame.State.ACTIVE || gate.generation()!=generation)
      throw new JobDiscoveryTraffic.Stale();
  }

  @Override public Reservation acquire(){
    UUID id=UUID.randomUUID();
    boolean acquired=transactions.execute(tx->{
      fence();
      String status=db.sql("select status from ouf_sem.acquire_discovery_slot(?,?,?,?,?,?,?,?,?,?,?,?,true,true)")
          .param(probe.incident()).param(generation).param(provider).param(probe.generation())
          .param(capacity.installationId()).param(capacity.logicalProviderId()).param(capacity.profileVersion())
          .param(capacity.installationProviderInFlight()).param(capacity.slotMaxSeconds())
          .param(capacity.reconciliationTimeoutSeconds()).param(capacity.slotWaitMaxSeconds()).param(id)
          .query(String.class).single();
      if("ACQUIRED".equals(status))return true;
      if("STALE".equals(status))throw new JobDiscoveryTraffic.Stale();
      if(!"WAIT".equals(status))throw new JobDiscoveryTraffic.ProfileDrift();
      // Commit the short deferral under the reservation fence without touching last_seen_at.
      db.sql("""
          update ouf_sem.discovery_dependency set retry_not_before=least(retry_not_before,
            clock_timestamp()+make_interval(secs=>?))
          where incident_id=? and generation=? and active_request is null
          """).param(slotRetry.getSeconds()).param(probe.incident()).param(probe.generation()).update();
      return false;
    });
    if(!acquired)throw new Deferred();
    return new Reservation(){
      @Override public void releaseUnused(){
        if(db.sql("""
            update ouf_sem.discovery_provider_slot set outcome='KNOWN_ERROR'
            where reservation=? and request_id=? and dependency_generation=? and outcome='RESERVED'
              and expires_at>clock_timestamp()
            """).param(id).param(probe.incident()).param(probe.generation()).update()!=1)
          throw new JobDiscoveryTraffic.Stale();
      }

      @Override public <T> T dispatch(Duration timeout,Function<Duration,T> start){
        // Only enqueue under the fence. A crash leaves at most the original bounded cell.
        return transactions.execute(tx->{
          fence();
          long before=System.nanoTime();
          long millis=db.sql("""
              with owner as (
                select incident_id from ouf_sem.discovery_dependency
                where incident_id=? and generation=? and active_request is null and retry_not_before>clock_timestamp()
                for update
              )
              update ouf_sem.discovery_provider_slot s set outcome='IN_FLIGHT'
              from owner where s.reservation=? and s.request_id=owner.incident_id and s.outcome='RESERVED'
              returning floor(extract(epoch from s.expires_at-clock_timestamp())*1000)::bigint
              """).param(probe.incident()).param(probe.generation()).param(id).query(Long.class).optional()
              .orElseThrow(JobDiscoveryTraffic.Stale::new);
          Duration left=Duration.ofMillis(millis).minusNanos(System.nanoTime()-before);
          if(left.toMillis()<1)throw new JobDiscoveryTraffic.Stale();
          return start.apply(timeout.compareTo(left)<0?timeout:left);
        });
      }

      @Override public void finish(Outcome outcome,Duration retryAfter){
        transactions.executeWithoutResult(tx->{
          // Persist the hint even if the worker dies before recording the probe result.
          // Keep the reservation deadline distinct from the server's cooldown.
          if(retryAfter!=null && !retryAfter.isZero())
            db.sql("""
                update ouf_sem.discovery_dependency set next_attempt_at=greatest(next_attempt_at,
                  ouf_sem.discovery_retry_at(clock_timestamp(),?))
                where incident_id=? and generation=? and active_request is null
                """).param(it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy.retrySeconds(retryAfter))
                .param(probe.incident()).param(probe.generation()).update();
          if(db.sql("""
              update ouf_sem.discovery_provider_slot set outcome=?
              where reservation=? and request_id=? and dependency_generation=? and outcome='IN_FLIGHT'
                and expires_at>clock_timestamp()
              """).param(outcome.name()).param(id).param(probe.incident()).param(probe.generation()).update()!=1)
            throw new JobDiscoveryTraffic.Stale();
        });
      }
    };
  }

  @Override public void sent(Route route,String resource){
    count(route==Route.search?"searchSent":"getSent","","");
  }
  @Override public void http429(Route route,Origin origin){count("http429",route.name(),origin.name());}
  private void count(String metric,String route,String origin){
    db.sql("""
        insert into ouf_sem.discovery_probe_traffic as t(incident_id,metric,route,origin,amount)
        values(?,?,?,?,1) on conflict(incident_id,metric,route,origin) do update set amount=t.amount+1
        """).param(probe.incident()).param(metric).param(route).param(origin).update();
  }
}

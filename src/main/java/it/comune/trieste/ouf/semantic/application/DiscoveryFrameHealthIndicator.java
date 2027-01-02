package it.comune.trieste.ouf.semantic.application;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

@Component
final class DiscoveryFrameHealthIndicator implements HealthIndicator {
  private final DiscoveryService discovery;
  private final StartupDatabase database;
  @org.springframework.beans.factory.annotation.Autowired private DiscoverySelfcheck selfcheck;
  private final java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean();

  DiscoveryFrameHealthIndicator(DiscoveryService discovery, StartupDatabase database){
    this.database=database;
    this.discovery=discovery;
  }

  @Override public Health health(){
    var status=frameHealth();
    if(selfcheck==null)return status;
    var check=selfcheck.result();
    var result=Health.status(status.getStatus()).withDetails(status.getDetails())
        .withDetail("selfcheck",check.state()).withDetail("selfcheckCause",check.cause());
    var issue=discovery.catalogIssue();
    if(issue!=null)result.withDetail("liveCatalogs",issue);
    return result.build();
  }

  private Health frameHealth(){
    if (!database.started()) return Health.outOfService().build();
    try{
      String reason=discovery.frameReadinessFailure();
      failed.set(reason!=null);
      return reason==null ? Health.up().build() : Health.down().withDetail("reason",reason).build();
    }catch(DataAccessException unavailable){
      if (!failed.getAndSet(true)) return Health.up().withDetail("reason","SEM_DISCOVERY_FRAME_UNAVAILABLE").build();
      return Health.down().withDetail("reason","SEM_DISCOVERY_FRAME_UNAVAILABLE").build();
    }
  }
}

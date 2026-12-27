package it.comune.trieste.ouf.semantic.application;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

@Component
final class DiscoveryFrameHealthIndicator implements HealthIndicator {
  private final DiscoveryService discovery;
  private final StartupDatabase database;
  private final java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean();

  DiscoveryFrameHealthIndicator(DiscoveryService discovery, StartupDatabase database){
    this.database=database;
    this.discovery=discovery;
  }

  @Override public Health health(){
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

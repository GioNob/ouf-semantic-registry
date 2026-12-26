package it.comune.trieste.ouf.semantic.application;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

@Component
final class DiscoveryFrameHealthIndicator implements HealthIndicator {
  private final DiscoveryService discovery;

  DiscoveryFrameHealthIndicator(DiscoveryService discovery){
    this.discovery=discovery;
  }

  @Override public Health health(){
    try{
      String reason=discovery.frameReadinessFailure();
      return reason==null ? Health.up().build() : Health.down().withDetail("reason",reason).build();
    }catch(DataAccessException unavailable){
      return Health.down().withDetail("reason","SEM_DISCOVERY_FRAME_UNAVAILABLE").build();
    }
  }
}

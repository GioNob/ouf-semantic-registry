package it.comune.trieste.ouf.semantic;

import it.comune.trieste.ouf.semantic.application.DiscoveryRecoveryPolicy;
import it.comune.trieste.ouf.semantic.application.MemoryGuard;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableConfigurationProperties(DiscoveryRecoveryPolicy.class)
@EnableScheduling
public class SemanticRegistryApplication {
  public static void main(String[] args) {
    MemoryGuard.start(MemoryGuard.PERIOD_MILLIS);
    SpringApplication.run(SemanticRegistryApplication.class, args);
  }
}

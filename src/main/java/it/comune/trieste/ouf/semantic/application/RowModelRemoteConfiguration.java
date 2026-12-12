package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.Clock;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"ouf.semantic.row-model.enabled", "ouf.semantic.row-model.remote-enabled",
    "ouf.iam.enabled"}, havingValue = "true")
@EnableConfigurationProperties({RowModelRemoteProperties.class, RowModelNegotiation.class})
public class RowModelRemoteConfiguration {
  @Bean RowModelGateway rowModelGateway(RowModelRemoteProperties properties, ObjectMapper json,
      RowModelNegotiation negotiation) {
    if (negotiation.v2Enabled() && (!properties.attestUri().getRawPath().endsWith("/api/internal/v2/onboarding/row-model/attest")
        || !properties.invalidateUri().getRawPath().endsWith("/api/internal/v2/onboarding/row-model/catalog-changed")))
      throw new IllegalArgumentException("ROW_MODEL_CALLBACK_CONFIGURATION");
    return new RowModelGatewayClient(properties, json);
  }

  @Bean RowModelOutbox rowModelOutbox(JdbcTemplate db, PlatformTransactionManager manager,
      RowModelRemoteProperties properties) {
    var destination = SemanticReadService.definitionSha256(String.join("\n", properties.clientId(),
        properties.onboardingClient(), properties.invalidateUri().toASCIIString(), properties.tokenEndpoint().toASCIIString()));
    return new RowModelOutbox(db, new TransactionTemplate(manager), properties.tenant(), destination, Clock.systemUTC());
  }

  @Bean RowModelCatalog rowModelCatalog(RowModelRemoteProperties properties, OntopiaMirrorProperties mirror,
      RowModelOutbox outbox) {
    return new RowModelCatalog(properties.releaseFile(), properties.catalogFile(), mirror, outbox);
  }

  @Bean RowModelRemote rowModelRemote(RowModelCatalog catalog, RowModelGateway gateway,
      RowModelNegotiation negotiation, JdbcTemplate db) {
    return new RowModelRemote(catalog, gateway, negotiation, new RowModelProofs(db));
  }

  @Bean(destroyMethod = "close")
  AutoCloseable rowModelNotifications(RowModelCatalog catalog, RowModelOutbox outbox,
      RowModelGateway gateway, MeterRegistry metrics) {
    var worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("row-model-catalog").factory());
    var ready = metrics.gauge("ouf.semantic.row.model.catalog.ready", new AtomicInteger());
    var pending = metrics.gauge("ouf.semantic.row.model.notifications.pending", new AtomicInteger());
    var stopped = metrics.gauge("ouf.semantic.row.model.notifications.stopped", new AtomicInteger());
    var failures = metrics.counter("ouf.semantic.row.model.notifications.errors");
    worker.scheduleWithFixedDelay(() -> {
      try {
        catalog.snapshot();
        ready.set(1);
      } catch (RuntimeException unavailable) {
        ready.set(0);
      }
      try {
        // Already committed release events remain deliverable even at the admission limit.
        outbox.deliver(gateway);
        pending.set(outbox.pending());
        stopped.set(outbox.stopped());
      } catch (RuntimeException unavailable) {
        failures.increment();
      }
    }, 0, 5, TimeUnit.SECONDS);
    return worker::shutdownNow;
  }
}

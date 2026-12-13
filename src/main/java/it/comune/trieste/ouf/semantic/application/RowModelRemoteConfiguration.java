package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.time.Clock;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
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
    return new RowModelGatewayClient(properties, json, negotiation.v2Enabled());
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

  @Bean RowModelCsvStore rowModelCsvStore(JdbcTemplate db, PlatformTransactionManager manager,
      RowModelNegotiation negotiation, @Value("${ouf.semantic.row-model.csv-key-file:}") String file)
      throws java.io.IOException {
    SecretKeySpec key = null;
    if (negotiation.v2Enabled() && negotiation.sources() != null
        && negotiation.sources().stream().anyMatch(source -> "table:0".equals(source.unitRef()))) {
      var path = Path.of(file);
      if (!path.isAbsolute() || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        throw new IllegalArgumentException("CSV_KEY_FILE");
      try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
        byte[] bytes = stream.readNBytes(33);
        try {
          if (bytes.length != 32) throw new IllegalArgumentException("CSV_KEY_SIZE");
          key = new SecretKeySpec(bytes, "AES");
        } finally {
          Arrays.fill(bytes, (byte) 0);
        }
      }
    }
    return new RowModelCsvStore(db, new TransactionTemplate(manager), key, Clock.systemUTC());
  }

  @Bean RowModelRemote rowModelRemote(RowModelCatalog catalog, RowModelGateway gateway,
      RowModelNegotiation negotiation, JdbcTemplate db, RowModelCsvStore csv) {
    return new RowModelRemote(catalog, gateway, negotiation, new RowModelProofs(db), csv);
  }

  @Bean(destroyMethod = "close")
  AutoCloseable rowModelNotifications(RowModelCatalog catalog, RowModelOutbox outbox,
      RowModelGateway gateway, MeterRegistry metrics, RowModelCsvStore csv, RowModelNegotiation negotiation) {
    var worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("row-model-catalog").factory());
    var ready = metrics.gauge("ouf.semantic.row.model.catalog.ready", new AtomicInteger());
    var pending = metrics.gauge("ouf.semantic.row.model.notifications.pending", new AtomicInteger());
    var stopped = metrics.gauge("ouf.semantic.row.model.notifications.stopped", new AtomicInteger());
    var csvPaused = metrics.gauge("ouf.semantic.row.model.csv.paused", new AtomicInteger());
    var csvStopped = metrics.gauge("ouf.semantic.row.model.csv.stopped", new AtomicInteger());
    var failures = metrics.counter("ouf.semantic.row.model.notifications.errors");
    worker.scheduleWithFixedDelay(() -> {
      boolean validated;
      try {
        catalog.snapshot();
        validated = true;
        ready.set(1);
      } catch (RuntimeException unavailable) {
        // A validated release waiting for space can drain the backlog. Never reuse a previous
        // cycle's validation after a missing, inconsistent or stale release.
        validated = unavailable instanceof RowModelCatalog.AdmissionFull;
        ready.set(0);
      }
      try {
        if (validated) outbox.deliver(gateway);
        pending.set(outbox.pending());
        stopped.set(outbox.stopped());
        if (negotiation.v2Enabled()) {
          csv.expire();
          csvPaused.set(csv.paused());
          csvStopped.set(csv.stopped());
        }
      } catch (RuntimeException unavailable) {
        failures.increment();
      }
    }, 0, 5, TimeUnit.SECONDS);
    return worker::shutdownNow;
  }
}

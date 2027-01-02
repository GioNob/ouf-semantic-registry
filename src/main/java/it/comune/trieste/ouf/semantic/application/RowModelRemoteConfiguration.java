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
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.health.application.ReadinessStateHealthIndicator;
import org.springframework.boot.health.contributor.Health;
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
  // Looked up by each cycle: the database observer needs discovery, which needs the Gateway client built here.
  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<StartupDatabase> database;
  private boolean initializing() {
    var observer = database == null ? null : database.getIfAvailable();
    return observer != null && !observer.started();
  }

  @Bean TlsProbeSchedule tlsProbeSchedule(JdbcTemplate db, PlatformTransactionManager manager,
      RowModelRemoteProperties properties) {
    return new TlsProbeSchedule(db, new TransactionTemplate(manager), properties);
  }

  @Bean RowModelGatewayClient rowModelGateway(RowModelRemoteProperties properties, ObjectMapper json,
      RowModelNegotiation negotiation) {
    if (negotiation.codelistV1Enabled() && properties.pinUri() == null)
      throw new IllegalArgumentException("ouf.semantic.row-model.remote.pin-uri required for codelist-v1-enabled");
    if (negotiation.v2Enabled() && (!properties.attestUri().getRawPath().endsWith("/api/internal/v2/onboarding/row-model/attest")
        || !properties.invalidateUri().getRawPath().endsWith("/api/internal/v2/onboarding/row-model/catalog-changed")))
      throw new IllegalArgumentException("ROW_MODEL_CALLBACK_CONFIGURATION");
    return new RowModelGatewayClient(properties, json, negotiation.v2Enabled());
  }

  @Bean RowModelOutbox rowModelOutbox(JdbcTemplate db, PlatformTransactionManager manager,
      RowModelRemoteProperties properties, RowModelNegotiation negotiation) {
    var destination = SemanticReadService.definitionSha256(String.join("\n", properties.clientId(),
        properties.onboardingClient(), properties.invalidateUri().toASCIIString(), properties.tokenEndpoint().toASCIIString()));
    return new RowModelOutbox(db, new TransactionTemplate(manager), properties.tenant(), destination, Clock.systemUTC(),
        negotiation.codelistV1Enabled());
  }

  @Bean RowModelCatalog rowModelCatalog(RowModelRemoteProperties properties, OntopiaMirrorProperties mirror,
      RowModelOutbox outbox, RowModelNegotiation negotiation, java.util.Optional<OntopiaMirrorProvider> discovery,
      JdbcTemplate db, PlatformTransactionManager manager,
      @Value("${ouf.semantic.row-model.live-catalog:false}") boolean live,
      @Value("${ouf.semantic.ontopia-publication.enabled:false}") boolean publish,
      @Value("${ouf.semantic.ontopia-publication.policy-ref:}") String policy,
      @Value("${ouf.semantic.column-meaning-enabled:false}") boolean columns,
      org.springframework.beans.factory.ObjectProvider<DiscoveryService> service) {
    if (publish && (!live || !negotiation.v2Enabled()))
      throw new IllegalArgumentException("ONTOPIA_REQUIRES_LIVE_CATALOG");
    var publisher = publish ? new OntopiaPublication(db, service.getObject(), mirror, policy, columns) : null;
    if (!negotiation.v2Enabled())
      return new RowModelCatalog(properties.releaseFile(), properties.catalogFile(), mirror, outbox);
    var attempts = new RowModelCatalogAttempts(db, new TransactionTemplate(manager), properties.tenant(), Clock.systemUTC());
    return new RowModelCatalog(properties.releaseFile(), properties.catalogFile(), mirror, outbox,
        discovery.orElse(null), attempts, live ? new LiveCatalog(db, properties.tenant(), publisher) : null);
  }

  @Bean
  @ConditionalOnProperty(name = "ouf.semantic.row-model.v2-enabled", havingValue = "true")
  ReadinessStateHealthIndicator readinessStateHealthIndicator(RowModelCatalog catalog,
      ApplicationAvailability availability) {
    return new ReadinessStateHealthIndicator(availability) {
      @Override protected void doHealthCheck(Health.Builder builder) throws Exception {
        super.doHealthCheck(builder);
        var phase = catalog.phase();
        builder.withDetail("catalog", phase);
        String publicationCause = catalog.publicationCause();
        if (publicationCause != null) builder.withDetail("publicationCause",publicationCause);
        if (phase != RowModelCatalog.Phase.READY)
          builder.down().withDetail("cause", catalog.cause());
      }
    };
  }

  @Bean RowModelCsvStore rowModelCsvStore(JdbcTemplate db, PlatformTransactionManager manager,
      RowModelNegotiation negotiation, @Value("${ouf.semantic.row-model.csv-key-file:}") String file,
      RowModelRemoteProperties settings, @Value("${ouf.semantic.row-model.csv.max-bytes:134217728}") int maxBytes)
      throws java.io.IOException {
    SecretKeySpec key = null;
    if (negotiation.v2Enabled()) {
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
    String destination = SemanticReadService.definitionSha256(String.join("\n", settings.tenant(),
        settings.onboardingClient(), settings.clientId(), settings.attestUri().toASCIIString(),
        settings.tokenEndpoint().toASCIIString()));
    return new RowModelCsvStore(db, new TransactionTemplate(manager), key, Clock.systemUTC(), destination, maxBytes);
  }

  @Bean
  @ConditionalOnProperty(name = "ouf.semantic.row-model.v2-enabled", havingValue = "true")
  RowModelPins rowModelPins(RowModelRemoteProperties settings, RowModelCatalog catalog, RowModelGateway gateway,
      JdbcTemplate db, RowModelNegotiation negotiation, @Value("${ouf.semantic.row-model.csv.max-rows:10000}") int rows,
      @Value("${ouf.semantic.row-model.csv.max-columns:512}") int columns,
      @Value("${ouf.semantic.row-model.csv.max-cells:2000000}") int cells,
      @Value("${ouf.semantic.row-model.csv.page-rows:8192}") int pageRows) {
    return new RowModelPins(settings.tenant(), catalog, gateway, db, Clock.systemUTC(),
        new RowModelLimits(rows, columns, cells, pageRows), negotiation.csvReaderProofsV1(), negotiation.codelistV1Enabled());
  }

  @Bean CodelistArchive codelistArchive(@Value("${ouf.semantic.row-model.codelist-store-bytes:1073741824}") long bytes,
      @Value("${ouf.semantic.row-model.codelist-retention:P7D}") String retention,
      @Value("${ouf.semantic.row-model.codelist-retention-when-full:PT1H}") String whenFull,
      @Value("${ouf.semantic.row-model.codelist-index-publications:8}") int publications) {
    return CodelistArchive.configured(bytes, java.time.Duration.parse(retention), java.time.Duration.parse(whenFull),
        publications);
  }

  @Bean RowModelRemote rowModelRemote(RowModelCatalog catalog, RowModelGateway gateway,
      RowModelNegotiation negotiation, JdbcTemplate db, RowModelCsvStore csv, java.util.Optional<RowModelPins> pins,
      @Value("${ouf.semantic.row-model.codelist-v2-enabled:false}") boolean second,
      @Value("${ouf.semantic.row-model.codelist-v2-identities-file:}") String file,
      org.springframework.beans.factory.ObjectProvider<CodelistV2Indexes> indexes, CodelistArchive archive) {
    var identities = second ? CodelistV2Identities.load(file) : CodelistV2Identities.NONE;
    var remote = new RowModelRemote(catalog, gateway, negotiation, new RowModelProofs(db,identities,archive), csv,
        negotiation.v2Enabled() ? pins.orElseThrow() : null);
    if (second || negotiation.codelistV3Enabled()) {
      if (!negotiation.v2Enabled() || !negotiation.codelistV1Enabled())
        throw new IllegalArgumentException("CODELIST_V2_CONFIGURATION");
      var store = indexes.getObject();
      if (second) remote.enable(new CodelistV2Exchange(store,db,identities));
      if (negotiation.codelistV3Enabled())
        remote.enable(new CodelistV2Exchange(store,db,CodelistV2Identities.NONE,true));
    }
    return remote;
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnProperty(name = "ouf.semantic.row-model.v2-enabled", havingValue = "true")
  @ConditionalOnProperty(name = "ouf.semantic.row-model.codelist-v1-enabled", havingValue = "true")
  AutoCloseable codelistRecovery(RowModelRemote remote, RowModelRemoteProperties settings,
      it.comune.trieste.ouf.authorization.LocalAuthorization runtime, MeterRegistry metrics, JdbcTemplate db) {
    var worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("codelist-recovery").factory());
    var failures = metrics.counter("ouf.semantic.row.model.codelist.recovery.errors");
    var open = metrics.gauge("ouf.semantic.row.model.codelist.open", new AtomicInteger());
    worker.scheduleWithFixedDelay(() -> {
      if (initializing()) return;
      try {
        open.set(db.queryForObject("select count(*) from ouf_sem.codelist_session where tenant_id=? and state='OPEN'",
            Integer.class, settings.tenant()));
        remote.resumeVerification(settings.tenant(),
            actor -> it.comune.trieste.ouf.semantic.api.RowModelApi.deliveryAuthority(runtime, settings, actor));
      } catch (RuntimeException | Error failure) {
        failures.increment();
      }
    }, 0, 5, TimeUnit.SECONDS);
    return worker::shutdownNow;
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnProperty(name = "ouf.semantic.row-model.v2-enabled", havingValue = "true")
  @ConditionalOnProperty(name = "ouf.semantic.row-model.codelist-v1-enabled", havingValue = "true")
  AutoCloseable codelistRetention(RowModelPins pins, RowModelRemoteProperties settings, RowModelCsvStore vault,
      CodelistArchive archive, MeterRegistry metrics, JdbcTemplate db, PlatformTransactionManager manager) {
    var store = new RowModelProofs(db, CodelistV2Identities.NONE, archive).exchangeStore(vault);
    var retention = new CodelistRetention(db, new TransactionTemplate(manager), settings.tenant(), store, pins, archive);
    var errors = metrics.counter("ouf.semantic.row.model.codelist.store.errors");
    var released = metrics.counter("ouf.semantic.row.model.codelist.store.released");
    var waiting = metrics.gauge("ouf.semantic.row.model.codelist.store.waiting", new AtomicInteger());
    var used = metrics.gauge("ouf.semantic.row.model.codelist.store.bytes", new java.util.concurrent.atomic.AtomicLong());
    metrics.gauge("ouf.semantic.row.model.codelist.store.limit", archive, CodelistArchive::bytes);
    var worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("codelist-retention").factory());
    worker.scheduleWithFixedDelay(() -> {
      if (initializing()) return;
      try {
        var report = retention.run();
        released.increment(report.released());
        waiting.set(report.waiting());
        used.set(report.used());
      } catch (RuntimeException | Error unavailable) { // The next round starts from what is stored.
        errors.increment();
      }
    }, 1, 1, TimeUnit.MINUTES);
    return worker::shutdownNow;
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnProperty(name = "ouf.semantic.row-model.v2-enabled", havingValue = "true")
  AutoCloseable rowModelDelivery(RowModelRemote remote, RowModelRemoteProperties settings,
      it.comune.trieste.ouf.authorization.LocalAuthorization runtime, MeterRegistry metrics) {
    var worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("row-model-delivery").factory());
    var failures = metrics.counter("ouf.semantic.row.model.csv.delivery.errors");
    worker.scheduleWithFixedDelay(() -> {
      if (initializing()) return;
      try {
        remote.deliverPending(actor -> it.comune.trieste.ouf.semantic.api.RowModelApi.deliveryAuthority(runtime, settings, actor));
      } catch (RuntimeException | Error unavailable) { // The executor would drop the schedule.
        failures.increment();
      }
    }, 0, 5, TimeUnit.SECONDS);
    return worker::shutdownNow;
  }

  @Bean
  @ConditionalOnProperty(name="ouf.semantic.ontopia-publication.enabled",havingValue="true")
  @org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
      "${ouf.semantic.row-model.codelist-v2-enabled:false} or ${ouf.semantic.row-model.codelist-v3-enabled:false}")
  CodelistV2Store codelistV2Store(JdbcTemplate db, RowModelRemoteProperties settings, RowModelCatalog catalog,
      @Value("${ouf.semantic.row-model.codelist-v2-cache-bytes:536870912}") long capacity,
      @Value("${ouf.semantic.row-model.codelist-heap-fraction:0.4}") double heapFraction) {
    return new CodelistV2Store(db,settings.tenant(),catalog,capacity,heapFraction);
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnProperty(name="ouf.semantic.ontopia-publication.enabled",havingValue="true")
  @org.springframework.boot.autoconfigure.condition.ConditionalOnExpression(
      "${ouf.semantic.row-model.codelist-v2-enabled:false} or ${ouf.semantic.row-model.codelist-v3-enabled:false}")
  AutoCloseable codelistV2Worker(RowModelCatalog catalog, RowModelRemoteProperties settings, JdbcTemplate db,
      PlatformTransactionManager manager, RowModelNegotiation config, MeterRegistry metrics) {
    var builder = new CodelistV2Worker(db,new TransactionTemplate(manager),settings.tenant(),config);
    var errors = metrics.counter("ouf.semantic.codelist.v2.storage.errors");
    var worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("codelist-v2").factory());
    worker.scheduleWithFixedDelay(new Runnable() {
      private int failures;
      private java.time.Instant next = java.time.Instant.EPOCH;

      @Override public void run() {
        if (initializing()) return;
        if (java.time.Instant.now().isBefore(next)) return;
        try {
          builder.advance(catalog.admittedForIndex());
          failures = 0;
        } catch (RuntimeException | Error unavailable) {
          errors.increment();
          next = RowModelCatalogAttempts.retryAt(java.time.Instant.now(),++failures);
        }
      }
    },0,5,TimeUnit.SECONDS);
    return worker::shutdownNow;
  }

  @Bean(destroyMethod = "close")
  AutoCloseable rowModelNotifications(RowModelCatalog catalog, RowModelOutbox outbox,
      RowModelGateway gateway, MeterRegistry metrics, RowModelCsvStore csv, RowModelNegotiation negotiation) {
    var worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("row-model-catalog").factory());
    var legacyReady = new AtomicInteger();
    metrics.gauge("ouf.semantic.row.model.catalog.ready", catalog,
        value -> negotiation.v2Enabled() ? (value.phase() == RowModelCatalog.Phase.READY ? 1 : 0) : legacyReady.get());
    if (negotiation.v2Enabled()) {
      for (var phase : RowModelCatalog.Phase.values())
        metrics.gauge("ouf.semantic.row.model.catalog.phase", io.micrometer.core.instrument.Tags.of("state", phase.name()),
            catalog, value -> value.phase() == phase ? 1 : 0);
    }
    if (catalog.publicationPhase() != null) {
      for (var phase : OntopiaPublicationWorker.Phase.values())
        metrics.gauge("ouf.semantic.ontopia.publication.phase", io.micrometer.core.instrument.Tags.of("state", phase.name()),
            catalog, value -> value.publicationPhase() == phase ? 1 : 0);
    }
    var pending = metrics.gauge("ouf.semantic.row.model.notifications.pending", new AtomicInteger());
    var stopped = metrics.gauge("ouf.semantic.row.model.notifications.stopped", new AtomicInteger());
    var csvPaused = metrics.gauge("ouf.semantic.row.model.csv.paused", new AtomicInteger());
    var csvStopped = metrics.gauge("ouf.semantic.row.model.csv.stopped", new AtomicInteger());
    var failures = metrics.counter("ouf.semantic.row.model.notifications.errors");
    worker.scheduleWithFixedDelay(() -> {
      if (initializing()) return;
      RowModelCatalog.Revision validated = null;
      try {
        validated = catalog.poll().revision();
        legacyReady.set(1);
      } catch (RuntimeException | Error unavailable) { // The executor would drop the schedule.
        legacyReady.set(0);
      }
      try {
        if (validated != null) outbox.deliver(gateway, validated);
        pending.set(outbox.pending());
        stopped.set(outbox.stopped());
        if (negotiation.v2Enabled()) {
          csv.expire();
          if (negotiation.csvReaderProofsV1()) csv.readers.poll(gateway, catalog);
          csvPaused.set(csv.paused());
          csvStopped.set(csv.stopped());
        }
      } catch (RuntimeException | Error unavailable) {
        failures.increment();
      }
    }, 0, 5, TimeUnit.SECONDS);
    return worker::shutdownNow;
  }
}

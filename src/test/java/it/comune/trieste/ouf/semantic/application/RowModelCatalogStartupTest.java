package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.*;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.availability.*;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.actuate.endpoint.HttpCodeStatusMapper;
import org.springframework.boot.health.autoconfigure.actuate.endpoint.*;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.support.TransactionTemplate;

class RowModelCatalogStartupTest {
  @TempDir Path temp;
  private final RowModelOutbox outbox = mock(RowModelOutbox.class);
  private final CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
  private WebApplicationContextRunner runner;
  private OntopiaMirrorProperties settings;

  @BeforeEach void setup() throws Exception {
    var dir = temp.resolve("mirror");
    var file = Path.of("contracts/ouf.row-model.v1/catalogo.json");
    RowModelMirror.load(dir, read(Files.readAllBytes(file)).get("turtle").asText());
    settings = RowModelMirror.settings(dir);
    publish(1);
    var app = mock(ApplicationAvailability.class);
    when(app.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
    when(app.getLivenessState()).thenReturn(LivenessState.CORRECT);
    var key = Files.write(temp.resolve("fixture"), new byte[32]);
    var db = mock(JdbcTemplate.class);
    when(db.update(anyString(), any(Object[].class))).thenReturn(1);
    when(db.queryForObject(contains("row_model_catalog_load"), any(RowMapper.class), eq("tenant-a")))
        .thenReturn(new RowModelCatalogAttempts.Attempt(null, 0, Instant.MAX, Instant.EPOCH, "PAUSED", null));
    runner = RowModelRecoveryTest.remoteContext(temp, key, mock(RowModelRemote.class))
        .withBean("loadDatabase", JdbcTemplate.class, () -> db, def -> def.setPrimary(true))
        .withPropertyValues("ouf.semantic.row-model.remote.tenant=tenant-a", "management.endpoint.health.probes.enabled=true", "management.endpoints.web.exposure.include=health")
        .withConfiguration(AutoConfigurations.of(HealthEndpointAutoConfiguration.class,
            org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration.class,
            org.springframework.boot.health.autoconfigure.contributor.HealthContributorAutoConfiguration.class,
            AvailabilityProbesAutoConfiguration.class))
        .withBean(ApplicationAvailability.class, () -> app)
        .withBean(OntopiaMirrorProperties.class, () -> settings)
        .withBean("testQueue", RowModelOutbox.class, () -> outbox, def -> def.setPrimary(true));
  }

  private void publish(int epoch) throws Exception {
    var data = read(Files.readAllBytes(Path.of("contracts/ouf.row-model.v1/catalogo.json")))
        .put("version", "release-" + epoch);
    Files.writeString(temp.resolve("catalog"), canonical(data));
    Files.writeString(temp.resolve("release"), JSON.createObjectNode().put("epoch", epoch)
        .put("catalogHash", hash(data)).put("mirrorManifestSha256", settings.manifestSha256()).toString());
  }

  private void hold(int epoch) {
    doAnswer(call -> {
      if (call.getArgument(0, RowModelCatalog.Release.class).pins().epoch() == epoch) {
        entered.countDown();
        if (!resume.await(20, TimeUnit.SECONDS)) throw new AssertionError("publication timeout");
      }
      return null;
    }).when(outbox).observe(any());
  }

  private static String probe(HealthEndpoint health, String group) {
    return health.healthForPath(group).getStatus().getCode();
  }

  private WebApplicationContextRunner boot(boolean v2) {
    return runner.withPropertyValues("ouf.semantic.row-model.v2-enabled=" + v2);
  }

  @Test void drainedFrameAndEmptyRegistryServeInstalledCatalog() {
    var db = mock(JdbcTemplate.class);
    var service = mock(DiscoveryService.class);
    when(service.requireActiveFrame()).thenThrow(new ArtifactService.Conflict(DiscoveryFrame.DENIED));
    var publisher = new OntopiaPublication(db, service, settings, "D-180");
    var live = spy(new LiveCatalog(db, "tenant-a", publisher));
    var empty = new LiveCatalog.Head(null, 0, null);
    var baseline = new LiveCatalog.Head(null, 0, new LiveCatalog.Previous(1, 1, null, null, null, 0));
    doReturn(empty, baseline).when(live).latest();
    doNothing().when(live).fence(any());
    var attempts = mock(RowModelCatalogAttempts.class);
    doAnswer(call -> {
      call.getArgument(1, Runnable.class).run();
      return null;
    }).when(attempts).publish(any(), any());
    var budget = mock(RowModelCatalogAttempts.class);
    when(attempts.publication(anyString())).thenReturn(budget);
    var catalog = new RowModelCatalog(temp.resolve("release"), temp.resolve("catalog"), settings,
        outbox, new OntopiaMirrorProvider(settings), attempts, live);
    var app = mock(ApplicationAvailability.class);
    when(app.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
    var health = new RowModelRemoteConfiguration().readinessStateHealthIndicator(catalog, app);
    var base = catalog.poll();
    when(outbox.currentRevision()).thenReturn(base.revision());
    assertThat(HttpCodeStatusMapper.DEFAULT.getStatusCode(health.health().getStatus())).isEqualTo(200);
    assertThat(catalog.poll()).isSameAs(base);
    assertThat(catalog.snapshot()).isSameAs(base);
    assertThat(catalog.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.WAITING_FOR_FRAME);
    verify(outbox).observe(base);
    verify(live, never()).recordRelease(any());
  }

  @Test void onlyV2GatesReadinessAndNeverLiveness() {
    hold(1);
    boot(true).run(ctx -> {
      var health = ctx.getBean(HealthEndpoint.class);
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(probe(health, "liveness")).isEqualTo("UP");
        assertThat(probe(health, "readiness")).isEqualTo("DOWN");
      } finally { resume.countDown(); }
      await().untilAsserted(() -> assertThat(probe(health, "readiness")).isEqualTo("UP"));
      assertThat(ctx.getBean(RowModelCatalog.class).snapshot().pins().epoch()).isOne();
    });
  }

  @Test void legacyReadinessDoesNotWaitForCatalog() {
    hold(1);
    boot(false).run(ctx -> {
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(probe(ctx.getBean(HealthEndpoint.class), "readiness")).isEqualTo("UP");
      } finally { resume.countDown(); }
      verify(outbox, timeout(5000)).requireCurrent(any());
    });
  }

  @Test void requestsDuringStartupDoNotJoinTheBuild() {
    hold(1);
    boot(true).run(ctx -> {
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertWaiting(ctx.getBean(RowModelCatalog.class));
      } finally { resume.countDown(); }
    });
  }

  private void assertWaiting(RowModelCatalog catalog) throws Exception {
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      Runnable request = () -> assertThatThrownBy(catalog::snapshot).isInstanceOf(RowModelCatalog.Temporary.class);
      var first = pool.submit(request);
      var second = pool.submit(request);
      try {
        first.get(1, TimeUnit.SECONDS);
        second.get(1, TimeUnit.SECONDS);
      } finally { resume.countDown(); }
    }
  }

  @Test void concurrentChangeIsBuiltOnceAndNeverServesOldPins() {
    hold(2);
    boot(true).run(ctx -> {
      var catalog = ctx.getBean(RowModelCatalog.class);
      var health = ctx.getBean(HealthEndpoint.class);
      verify(outbox, timeout(5000)).requireCurrent(any());
      publish(2);
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(probe(health, "readiness")).isEqualTo("DOWN");
        assertThat(ctx.getBean(io.micrometer.core.instrument.MeterRegistry.class)
            .get("ouf.semantic.row.model.catalog.ready").gauge().value()).isZero();
        assertWaiting(catalog);
      } finally { resume.countDown(); }
      await().untilAsserted(() -> assertThat(probe(health, "readiness")).isEqualTo("UP"));
      assertThat(catalog.snapshot().pins().epoch()).isEqualTo(2);
      verify(outbox, times(2)).observe(any());
    });
  }

  @Test void failedAdmissionPausesUntilBackgroundRecovery() {
    doThrow(new QueryTimeoutException("fixture")).doNothing().when(outbox).observe(any());
    boot(true).run(ctx -> {
      var health = ctx.getBean(HealthEndpoint.class);
      verify(outbox, timeout(5000)).observe(any());
      assertWaiting(ctx.getBean(RowModelCatalog.class));
      assertThat(probe(health, "readiness")).isEqualTo("DOWN");
      await().atMost(Duration.ofSeconds(16)).untilAsserted(() ->
          assertThat(probe(health, "readiness")).isEqualTo("UP"));
      verify(outbox, times(2)).observe(any());
    });
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
  @org.junit.jupiter.params.provider.MethodSource("it.comune.trieste.ouf.semantic.application.RowModelFailureTest#outages")
  void outageAtPublicationResumesWithTheSamePins(String state, RuntimeException failure) {
    var attempts = mock(RowModelCatalogAttempts.class);
    var ticket = new RowModelCatalogAttempts.Attempt(java.util.UUID.randomUUID(), 1, Instant.MAX,
        Instant.now().plusSeconds(300), "BUILDING", null);
    when(attempts.begin(anyString())).thenReturn(ticket);
    when(attempts.failed(ticket, null)).thenReturn(Instant.EPOCH);
    doThrow(failure).doAnswer(call -> {
      call.getArgument(1, Runnable.class).run();
      return null;
    }).when(attempts).publish(eq(ticket), any());
    var catalog = catalog(attempts);
    assertThatThrownBy(catalog::poll).isInstanceOf(RowModelCatalog.Temporary.class);
    assertThat(catalog.phase()).isEqualTo(RowModelCatalog.Phase.PAUSED);
    verify(attempts).failed(ticket, null);
    verify(outbox, never()).observe(any());
    var release = catalog.poll();
    verify(attempts, times(2)).begin(release.pins().toString());
    verify(outbox).observe(release);
    assertThat(catalog.phase()).isEqualTo(RowModelCatalog.Phase.READY);
  }

  @Test void poolTimeoutAtPublicationResumesWithTheSamePins() throws Exception {
    var pool = mock(javax.sql.DataSource.class);
    var connection = mock(java.sql.Connection.class);
    when(pool.getConnection()).thenReturn(connection)
        .thenThrow(new SQLTransientConnectionException("pool timeout")).thenReturn(connection);
    var tx = new TransactionTemplate(new DataSourceTransactionManager(pool));
    var db = mock(JdbcTemplate.class);
    when(db.update(anyString(), any(Object[].class))).thenReturn(1);
    when(db.queryForObject(contains("row_model_catalog_load"), any(RowMapper.class), eq("tenant-a")))
        .thenReturn(new RowModelCatalogAttempts.Attempt(null, 0, Instant.MAX, Instant.EPOCH, "PAUSED", null));
    var attempts = spy(new RowModelCatalogAttempts(db, tx, "tenant-a", Clock.systemUTC()));
    var catalog = catalog(attempts);
    assertThatThrownBy(catalog::poll).isInstanceOf(RowModelCatalog.Temporary.class);
    assertThat(catalog.phase()).isEqualTo(RowModelCatalog.Phase.PAUSED);
    verify(db).update(contains("rejected_pin=?"), eq("PAUSED"), any(), isNull(), eq("tenant-a"), any(), any());
    verify(outbox, never()).observe(any());
    await().atMost(Duration.ofSeconds(12)).ignoreException(RowModelCatalog.Temporary.class)
        .until(() -> catalog.poll() != null);
    var release = catalog.snapshot();
    verify(attempts, times(2)).begin(release.pins().toString());
    verify(outbox).observe(release);
    assertThat(catalog.phase()).isEqualTo(RowModelCatalog.Phase.READY);
  }

  private RowModelCatalog catalog(RowModelCatalogAttempts attempts) {
    return new RowModelCatalog(temp.resolve("release"), temp.resolve("catalog"), settings, outbox, null, attempts);
  }

  @Test void acquisitionTimeoutBeforeReservationUsesStorageBackoff() {
    var attempts = mock(RowModelCatalogAttempts.class);
    when(attempts.begin(anyString())).thenThrow(new CannotGetJdbcConnectionException("acquire",
        new SQLTransientConnectionException("pool timeout")));
    var catalog = catalog(attempts);
    for (int i = 0; i < 2; i++)
      assertThatThrownBy(catalog::poll).isInstanceOfSatisfying(RowModelCatalog.Temporary.class,
          wait -> assertThat(wait.next).isAfter(Instant.now()));
    assertThat(catalog.phase()).isEqualTo(RowModelCatalog.Phase.PAUSED);
    verify(attempts).begin(anyString());
    verify(outbox, never()).observe(any());
  }

  @Test void permanentPoolFailureStopsAcquisitionUntilRestartAndExplainsReadiness() throws Exception {
    var attempts = mock(RowModelCatalogAttempts.class);
    var driver = new org.postgresql.util.PSQLException("Invalid sslmode value: internal",
        org.postgresql.util.PSQLState.CONNECTION_UNABLE_TO_CONNECT);
    var pool = new SQLTransientConnectionException("pool", driver.getSQLState(), driver);
    pool.setNextException(driver);
    when(attempts.begin(anyString())).thenThrow(new CannotCreateTransactionException("internal", pool));
    var catalog = catalog(attempts);
    var availability = mock(ApplicationAvailability.class);
    when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
    var readiness = new RowModelRemoteConfiguration().readinessStateHealthIndicator(catalog, availability);
    for (int cycle = 1; cycle <= 3; cycle++) {
      assertThatThrownBy(catalog::poll).isInstanceOf(RowModelCatalog.Unavailable.class);
      assertThat(catalog.phase()).isEqualTo(RowModelCatalog.Phase.BLOCKED);
      assertThat(readiness.health().getStatus().getCode()).isEqualTo("DOWN");
      verify(attempts, times(1)).begin(anyString());
    }
    assertThat(readiness.health().getDetails()).containsEntry("cause", "DATABASE_PERMANENT")
        .doesNotContainValue("internal");
    assertThatThrownBy(catalog::snapshot).isInstanceOf(org.springframework.dao.NonTransientDataAccessException.class);
    assertThatThrownBy(catalog(attempts)::poll).isInstanceOf(RowModelCatalog.Unavailable.class);
    verify(attempts, times(2)).begin(anyString());
  }

  @Test void permanentReadFailureStopsPollingAndDependentClaims() {
    var attempts = mock(RowModelCatalogAttempts.class);
    var catalog = catalog(attempts);
    var release = catalog.poll();
    doThrow(new CannotGetJdbcConnectionException("internal", new java.sql.SQLException("denied", "28P01")))
        .when(outbox).requireCurrent(release);
    assertThatThrownBy(catalog::snapshot).isInstanceOf(org.springframework.dao.NonTransientDataAccessException.class);
    var csv = mock(RowModelCsvStore.class);
    var remote = new RowModelRemote(catalog, null, new RowModelNegotiation(true, java.util.List.of()),
        null, csv, mock(RowModelPins.class));
    for (int cycle = 2; cycle <= 3; cycle++) {
      assertThatThrownBy(catalog::poll).isExactlyInstanceOf(RowModelCatalog.Unavailable.class);
      remote.deliverPending(actor -> fail("blocked catalog"));
    }
    verify(attempts).begin(anyString());
    verify(outbox).requireCurrent(release);
    verifyNoInteractions(csv);
  }

  @Test void permanentPublicationFailureDoesNotReacquireOrRejectPins() {
    var attempts = mock(RowModelCatalogAttempts.class);
    var ticket = new RowModelCatalogAttempts.Attempt(java.util.UUID.randomUUID(), 1, Instant.MAX,
        Instant.now().plusSeconds(300), "BUILDING", null);
    when(attempts.begin(anyString())).thenReturn(ticket);
    doThrow(new CannotCreateTransactionException("tx", new java.sql.SQLException("denied", "42501")))
        .when(attempts).publish(eq(ticket), any());
    var catalog = catalog(attempts);
    for (int cycle = 1; cycle <= 3; cycle++)
      assertThatThrownBy(catalog::poll).isExactlyInstanceOf(RowModelCatalog.Unavailable.class);
    verify(attempts).begin(anyString());
    verify(attempts).publish(eq(ticket), any());
    verifyNoMoreInteractions(attempts);
    assertThatThrownBy(catalog::snapshot).isInstanceOf(org.springframework.dao.NonTransientDataAccessException.class);
  }

  @Test void unprovenOrContradictoryCausesStayBlocked() {
    var cycle = new SQLTransientConnectionException();
    var wrapped = new CannotCreateTransactionException("tx", cycle);
    cycle.initCause(wrapped);
    RuntimeException deep = new CannotGetJdbcConnectionException("pool", new SQLTransientConnectionException());
    for (int i = 0; i < 64; i++) deep = new CannotCreateTransactionException("tx", deep);
    for (var failure : java.util.List.of(wrapped, deep,
        new CannotCreateTransactionException("configuration", new IllegalArgumentException()),
        new CannotGetJdbcConnectionException("auth", new java.sql.SQLException("denied", "28P01")),
        new CannotCreateTransactionException("pool", new SQLTransientConnectionException("auth", "28P01")),
        new CannotCreateTransactionException("pool", new SQLTransientConnectionException(
            new java.sql.SQLIntegrityConstraintViolationException())),
        new CannotCreateTransactionException("unknown", new java.sql.SQLException()),
        new CannotCreateTransactionException("tx"),
        new CannotCreateTransactionException("pool", new SQLTransientConnectionException("unknown", "XXXXX")),
        new CannotCreateTransactionException("pool", new SQLTransientConnectionException(new SecurityException())),
        new QueryTimeoutException("integrity", new java.sql.SQLException("fixture", "23505")),
        new SecurityException(new SQLTransientConnectionException()))) {
      var attempts = mock(RowModelCatalogAttempts.class);
      when(attempts.begin(anyString())).thenThrow(failure);
      var catalog = catalog(attempts);
      assertThatThrownBy(catalog::poll).isExactlyInstanceOf(RowModelCatalog.Unavailable.class);
      assertThat(catalog.phase()).isEqualTo(RowModelCatalog.Phase.BLOCKED);
    }
  }

  @Test void storageTimeoutWhileSavingTheFailurePreservesTheReservation() {
    var attempts = mock(RowModelCatalogAttempts.class);
    var ticket = new RowModelCatalogAttempts.Attempt(java.util.UUID.randomUUID(), 1, Instant.MAX,
        Instant.now().plusSeconds(300), "BUILDING", null);
    when(attempts.begin(anyString())).thenReturn(ticket);
    doThrow(new QueryTimeoutException("publication")).when(attempts).publish(eq(ticket), any());
    when(attempts.failed(ticket, null)).thenThrow(new CannotCreateTransactionException("store",
        new java.sql.SQLException("temporarily unavailable", "57P03")));
    var catalog = catalog(attempts);
    assertThatThrownBy(catalog::poll).isInstanceOfSatisfying(RowModelCatalog.Temporary.class,
        wait -> assertThat(wait.next).isAfter(Instant.now()));
    assertThat(catalog.phase()).isEqualTo(RowModelCatalog.Phase.PAUSED);
    assertThatThrownBy(catalog::poll).isInstanceOf(RowModelCatalog.Temporary.class);
    verify(attempts).begin(anyString());
    verify(attempts).failed(ticket, null);
    verify(outbox, never()).observe(any());
  }

  @Test void pinChangedDuringAdmissionCannotPublishTheLateResult() {
    hold(1);
    boot(true).run(ctx -> {
      var catalog = ctx.getBean(RowModelCatalog.class);
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        publish(2);
      } finally { resume.countDown(); }
      await().untilAsserted(() -> assertThat(catalog.phase()).isEqualTo(RowModelCatalog.Phase.PAUSED));
      assertThatThrownBy(catalog::snapshot).isInstanceOf(RowModelCatalog.Temporary.class);
      verify(outbox, never()).deliver(any(), any());
    });
  }

  @Test void reusedProjectionStillChecksBothMountedDigests() throws Exception {
    var provider = new OntopiaMirrorProvider(settings);
    assertThat(OntopiaMirrorProvider.forCatalog(settings, provider)).isSameAs(provider);
    for (String file : java.util.List.of("manifest.json", "resources.json")) {
      var path = settings.snapshotDirectory().resolve(file);
      var original = Files.readAllBytes(path);
      Files.writeString(path, " ");
      var mismatch = catchThrowable(() -> OntopiaMirrorProvider.forCatalog(settings, provider));
      assertThat(mismatch).isInstanceOf(java.io.IOException.class);
      assertThat(RowModelFailure.transientDatabase(new java.sql.SQLException("fixture", "08006", mismatch)))
          .isFalse();
      Files.write(path, original);
    }
  }

  @Test void httpWaitHasRetryAfterAndNoPartialBody() {
    hold(1);
    boot(true).run(ctx -> {
      try {
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var api = ctx.getBean("rowModelRemote", RowModelRemote.class);
        var controller = new it.comune.trieste.ouf.semantic.api.RowModelApi(api,
            ctx.getBean(RowModelRemoteProperties.class), ctx.getBean(RowModelNegotiation.class), mock(SemanticReadService.class));
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .post("/api/internal/v1/semantic/row-model/catalog").secure(true).with(request -> {
              it.comune.trieste.ouf.authorization.TestAuthorization.bind(request, "owner", "SERVICE",
                  java.util.Set.of("ouf.semantic.row-model.read"));
              request.setAttribute("jakarta.servlet.request.X509Certificate",
                  new java.security.cert.X509Certificate[]{mock(java.security.cert.X509Certificate.class)});
              return request;
            })).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo("5");
        assertThat(response.getContentAsByteArray()).isEmpty();
      } finally { resume.countDown(); }
    });
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void restartHonoursThePriorDelayDeadlineAndAttemptLimit(boolean publication) {
    var db = mock(JdbcTemplate.class);
    var tx = new org.springframework.transaction.support.TransactionTemplate(
        mock(org.springframework.transaction.PlatformTransactionManager.class));
    var now = Instant.parse("2026-12-15T00:00:00Z");
    var clock = java.time.Clock.fixed(now, java.time.ZoneOffset.UTC);
    var deadline = now.plus(Duration.ofHours(24));
    var hold = now.plus(Duration.ofHours(4));
    var id = java.util.UUID.randomUUID();
    String table = publication ? "ontopia_publication_attempt" : "row_model_catalog_load";
    String key = publication ? RowModelCatalogAttempts.operation("tenant-a","pins") : "tenant-a";
    when(db.queryForObject(contains(table), any(RowMapper.class), eq(key)))
        .thenReturn(new RowModelCatalogAttempts.Attempt(id, 12, deadline, hold, "PAUSED", null),
            new RowModelCatalogAttempts.Attempt(id, 12, deadline, hold, "PAUSED", null),
            new RowModelCatalogAttempts.Attempt(id, 128, deadline, now, "PAUSED", null),
            new RowModelCatalogAttempts.Attempt(id, 1, now, now, "BUILDING", null));
    var loads = new RowModelCatalogAttempts(db, tx, "tenant-a", clock);
    var attempts = publication ? loads.publication("pins") : loads;
    assertThatThrownBy(() -> attempts.begin("pins")).isInstanceOf(RowModelCatalog.Temporary.class);
    var restarted = new RowModelCatalogAttempts(db, tx, "tenant-a",
        java.time.Clock.offset(clock, Duration.ofHours(5)));
    var later = publication ? restarted.publication("pins") : restarted;
    var resumed = later.begin("pins");
    assertThat(resumed.number()).isEqualTo(13);
    assertThat(resumed.deadline()).isEqualTo(deadline);
    assertThatThrownBy(() -> later.publish(resumed, () -> fail("lost lease")))
        .isInstanceOf(RowModelCatalog.Temporary.class);
    for (int i = 0; i < 2; i++) assertThatThrownBy(() -> attempts.begin("pins"))
        .isInstanceOf(RowModelCatalog.Exhausted.class);
    int number = 0;
    for (int delay : new int[]{5, 15, 60, 300, 900, 900}) {
      var next = RowModelCatalogAttempts.retryAt(now, ++number);
      assertThat(next).isBetween(now.plusSeconds(delay), now.plusMillis(delay * 1200L));
    }
  }
}

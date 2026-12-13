package it.comune.trieste.ouf.semantic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.sun.net.httpserver.HttpServer;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.application.ArtifactService;
import it.comune.trieste.ouf.semantic.application.DiscoveryWorker;
import it.comune.trieste.ouf.semantic.application.ReviewBatchProperties;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.PropertiesPropertySourceLoader;
import org.springframework.boot.origin.OriginLookup;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.classreading.MetadataReaderFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.context.support.StandardServletEnvironment;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@ExtendWith(OutputCaptureExtension.class)
class SemanticEmptyStartTest {
  private static final String PASSWORD = "spring.datasource.password";
  private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
  @TempDir Path directory;
  private Path binding;
  private final Set<String> markers = new HashSet<>();

  private Map<String, Object> projection(String url, String user, String password) throws IOException {
    markers.add(password);
    binding = directory.resolve("private.properties");
    Files.writeString(binding, "spring.datasource.password=" + password + "\n");
    assertThat(binding.toFile().setReadOnly()).isTrue();
    var values = new HashMap<String, Object>();
    values.put("SPRING_PROFILES_ACTIVE", "install");
    values.put("SPRING_CONFIG_ADDITIONAL_LOCATION", binding.toUri().toString());
    values.put("OUF_SEM_DB_URL", url);
    values.put("OUF_SEM_DB_USER", user);
    values.put("SERVER_ADDRESS", LOOPBACK.getHostAddress());
    try (var socket = new ServerSocket(0, 1, LOOPBACK)) {
      values.put("SERVER_PORT", String.valueOf(socket.getLocalPort()));
    }
    return values;
  }

  @AfterEach void checkOutput(CapturedOutput output) {
    if (binding != null && Files.exists(binding)) assertThat(binding.toFile().setWritable(true)).isTrue();
    checkRedaction(output.getAll());
  }

  private void checkRedaction(String text) {
    // Keep both the text and the matching credential out of assertion diagnostics.
    assertThat(markers.stream().anyMatch(text::contains)).as("private value exposed").isFalse();
  }

  private Throwable checkedFailure(ThrowingCallable action) {
    var failure = catchThrowable(action);
    assertThat(failure).isNotNull();
    var trace = new StringWriter();
    failure.printStackTrace(new PrintWriter(trace));
    checkRedaction(trace.toString());
    return failure;
  }

  private Throwable startupFailure(Map<String, Object> values) {
    return checkedFailure(() -> {
      try (var ignored = start(values)) {
        // Close any unexpectedly started context before checkedFailure fails the test.
      }
    });
  }

  private static StandardServletEnvironment environment(Map<String, Object> values) {
    // Spring also exposes getSystemEnvironment() as a bean, independently of property lookup.
    // Both views must see only the application projection, never the CI control database.
    var projection = Map.copyOf(values);
    var env = new StandardServletEnvironment() {
      @Override public Map<String, Object> getSystemEnvironment() {
        return projection;
      }
    };
    ConfigurationPropertySources.attach(env);
    return env;
  }

  @Test void bootstrapUsesOnlyTheProjectedEnvironment() throws Exception {
    var values = synthetic();
    var env = environment(values);
    try (var context = new GenericApplicationContext()) {
      initialize(context, env);
      assertThat(env.getActiveProfiles()).contains("install", "file-first");
      assertThat(env.getSystemEnvironment().equals(values)).as("isolated Spring environment").isTrue();
      assertThat(env.containsProperty("OUF_SEM_DB_PASSWORD")).isFalse();
      assertThat(env.getProperty("spring.datasource.url")).isEqualTo(values.get("OUF_SEM_DB_URL"));
      assertThat(env.getProperty("spring.datasource.username")).isEqualTo(values.get("OUF_SEM_DB_USER"));
      assertThat(markers.contains(env.getProperty(PASSWORD))).as("effective private value").isTrue();
      checkWinningFile(env, binding);
      validate(context);
    }
  }

  @Test void identicalOverrideCannotBorrowThePrivateFileOrigin() throws Exception {
    var env = environment(synthetic());
    try (var context = new GenericApplicationContext()) {
      initialize(context, env);
      validate(context);
      var sources = env.getPropertySources();
      sources.addFirst(new MapPropertySource("shadow", Map.of(PASSWORD, env.getRequiredProperty(PASSWORD))));
      assertThat(checkedFailure(() -> validate(context))).hasMessage("code=SEM_INSTALL_INVALID field=" + PASSWORD);
      sources.remove("shadow");
      validate(context);
    }
  }

  @Test void relaxedSpellingInThePrivateFileCannotReplaceTheLiteralKey() throws Exception {
    var values = synthetic();
    assertThat(binding.toFile().setWritable(true)).isTrue();
    Files.writeString(binding, Files.readString(binding).replace(PASSWORD, "spring.datasource.pass-word"));
    assertThat(binding.toFile().setReadOnly()).isTrue();
    rejected(values, PASSWORD);
  }

  @Test void lowerPriorityPoolSettingsRemainForbiddenAfterTheWinningFile() throws Exception {
    var env = environment(synthetic());
    try (var context = new GenericApplicationContext()) {
      initialize(context, env);
      validate(context);
      env.getPropertySources().addLast(new MapPropertySource("pool",
          Map.of("spring.datasource.hikari.maximum-pool-size", "2")));
      assertThat(checkedFailure(() -> validate(context)))
          .hasMessage("code=SEM_INSTALL_INVALID field=spring.datasource.hikari");
    }
  }

  private static void preflight(Map<String, Object> values) {
    preflight(environment(values));
  }

  private static void preflight(StandardServletEnvironment env) {
    try (var context = new GenericApplicationContext()) {
      initialize(context, env);
      validate(context);
    }
  }

  private static void initialize(GenericApplicationContext context, StandardServletEnvironment env) {
    context.setEnvironment(env);
    new ConfigDataApplicationContextInitializer().initialize(context);
  }

  private static void validate(GenericApplicationContext context) {
    SemanticInstallConfiguration.installPreflight(context.getEnvironment())
        .postProcessBeanFactory(context.getBeanFactory());
  }

  private Map<String, Object> synthetic() throws IOException {
    return projection("jdbc:postgresql://db.invalid:15432/synthetic", "fixture", UUID.randomUUID().toString());
  }

  private void rejected(Map<String, Object> values, String field) {
    var error = checkedFailure(() -> preflight(values));
    assertThat(error.getMessage()).isEqualTo("code=SEM_INSTALL_INVALID field=" + field);
  }

  @Test void acceptsProjectedFileWhenResourceReportsIsFileFalse() throws Exception {
    var env = environment(synthetic());
    // Keep the real file and Boot's properties loader. Only the optional Resource hint changes.
    var resource = new FileSystemResource(binding) {
      @Override public boolean isFile() { return false; }
    };
    var loaded = new PropertiesPropertySourceLoader().load("wrapped binding", resource);
    env.getPropertySources().addBefore(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
        loaded.getFirst());
    preflight(env);
    assertThat(checkWinningFile(env, binding).getResource().isFile()).isFalse();
  }

  private TextResourceOrigin checkWinningFile(StandardServletEnvironment env, Path expected) throws IOException {
    var key = ConfigurationPropertyName.of(PASSWORD);
    for (var source : ConfigurationPropertySources.get(env)) {
      var property = source.getConfigurationProperty(key);
      if (property == null) continue;
      assertThat(markers.contains(property.getValue())).as("literal from the fixture").isTrue();
      if (!(OriginLookup.getOrigin(source.getUnderlyingSource(), PASSWORD) instanceof TextResourceOrigin origin)) {
        throw new AssertionError("Missing text origin for the literal key on the winning source");
      }
      assertThat(Files.isSameFile(expected, Path.of(origin.getResource().getURI()))).as("winning file").isTrue();
      return origin;
    }
    throw new AssertionError("Missing datasource password binding");
  }

  @Test void importedFileCannotRepeatThePrivateValue() throws Exception {
    var values = synthetic();
    var imported = Files.writeString(directory.resolve("other.properties"), Files.readString(binding));
    assertThat(binding.toFile().setWritable(true)).isTrue();
    Files.writeString(binding, "spring.config.import=" + imported.toUri() + "\n",
        java.nio.file.StandardOpenOption.APPEND);
    assertThat(binding.toFile().setReadOnly()).isTrue();
    var env = environment(values);
    var failure = checkedFailure(() -> preflight(env));
    checkWinningFile(env, imported);
    assertThat(failure).hasMessage("code=SEM_INSTALL_INVALID field=spring.datasource.password");
  }

  @Test void requiresPrivateReadOnlyFileAndHonoursWinningSource() throws Exception {
    var values = synthetic();
    preflight(values);
    markers.add("invalid-override");
    values.put("SPRING_DATASOURCE_PASSWORD", "invalid-override");
    rejected(values, "spring.datasource.password");
    values.remove("SPRING_DATASOURCE_PASSWORD");
    assertThat(binding.toFile().setWritable(true)).isTrue();
    rejected(values, "spring.config.additional-location");
    Files.writeString(binding, "unrelated.property=empty\n");
    assertThat(binding.toFile().setReadOnly()).isTrue();
    rejected(values, "spring.datasource.password");
    assertThat(binding.toFile().setWritable(true)).isTrue();
    Files.delete(binding);
    assertThat(checkedFailure(() -> preflight(values))).isInstanceOf(
        org.springframework.boot.context.config.ConfigDataNotFoundException.class);
    values.remove("SPRING_CONFIG_ADDITIONAL_LOCATION");
    rejected(values, "spring.config.additional-location");
  }

  @Test void preExistingProfileCannotSupplyItsOwnPrivateLocation() throws Exception {
    var values = synthetic();
    values.remove("SPRING_CONFIG_ADDITIONAL_LOCATION");
    values.put("SPRING_CONFIG_LOCATION", "classpath:/," + directory.toUri());
    assertThat(binding.toFile().setWritable(true)).isTrue();
    binding = Files.move(binding, directory.resolve("application-install.properties"));
    Files.writeString(binding, "spring.config.additional-location=" + binding.toUri() + "\n",
        java.nio.file.StandardOpenOption.APPEND);
    assertThat(binding.toFile().setReadOnly()).isTrue();
    var env = environment(values);
    var failure = checkedFailure(() -> preflight(env));
    // Prove the existing profile really was loaded, even without the C3 projection.
    assertThat(env.getProperty("spring.config.additional-location")).isEqualTo(binding.toUri().toString());
    assertThat(markers.contains(env.getProperty("spring.datasource.password"))).isTrue();
    assertThat(failure).hasMessage("code=SEM_INSTALL_INVALID field=spring.config.additional-location");
  }

  @Test void higherPrioritySourceCannotReplaceProjectedLocationEvenWithSamePath() throws Exception {
    var env = environment(synthetic());
    env.getPropertySources().addBefore(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
        new MapPropertySource("override", Map.of("spring.config.additional-location", binding.toUri().toString())));
    var failure = checkedFailure(() -> preflight(env));
    assertThat(failure).hasMessage("code=SEM_INSTALL_INVALID field=spring.config.additional-location");
  }

  @Test void requiresExplicitDatabaseIdentityAndPort() throws Exception {
    var values = synthetic();
    for (String key : List.of("OUF_SEM_DB_URL", "OUF_SEM_DB_USER", "SERVER_PORT")) {
      var missing = new HashMap<>(values);
      missing.remove(key);
      rejected(missing, key.equals("SERVER_PORT") ? "server.port" : key);
    }
    values.put("OUF_SEM_DB_URL", values.get("OUF_SEM_DB_URL") + "?user=other");
    rejected(values, "OUF_SEM_DB_URL");
  }

  @ParameterizedTest
  @CsvSource({"OUF_SEM_DB_URL,OUF_SEM_DB_URL", "OUF_SEM_DB_USER,OUF_SEM_DB_USER", "SERVER_PORT,server.port"})
  void existingProfileCannotCompleteProjection(String variable, String field) throws Exception {
    var values = synthetic();
    values.put("SPRING_CONFIG_LOCATION", "classpath:/," + directory.toUri());
    Files.writeString(directory.resolve("application-install.properties"), """
        OUF_SEM_DB_URL=jdbc:postgresql://existing.invalid:15432/existing
        OUF_SEM_DB_USER=existing
        server.port=18080
        """);
    preflight(values);
    values.remove(variable);
    var env = environment(values);
    var failure = checkedFailure(() -> preflight(env));
    assertThat(env.getProperty(field)).isNotBlank();
    assertThat(markers.contains(env.getProperty("spring.datasource.password"))).isTrue();
    assertThat(failure).hasMessage("code=SEM_INSTALL_INVALID field=" + field);
  }

  @ParameterizedTest
  @CsvSource({"OUF_SEM_DB_URL,OUF_SEM_DB_URL", "OUF_SEM_DB_USER,OUF_SEM_DB_USER", "SERVER_PORT,server.port"})
  void higherPrioritySourceCannotRepeatProjectedValue(String variable, String field) throws Exception {
    var values = synthetic();
    var env = environment(values);
    env.getPropertySources().addBefore(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
        new MapPropertySource("override", Map.of(field, values.get(variable))));
    var failure = checkedFailure(() -> preflight(env));
    assertThat(failure).hasMessage("code=SEM_INSTALL_INVALID field=" + field);
  }

  @Test void genericPortCannotReplaceProjectedPort() throws Exception {
    var values = synthetic();
    values.put("PORT", values.remove("SERVER_PORT"));
    rejected(values, "server.port");
  }

  @ParameterizedTest
  @CsvSource({"OUF_SEM_DB_URL,SPRING_DATASOURCE_URL", "OUF_SEM_DB_USER,SPRING_DATASOURCE_USERNAME"})
  void directDatasourceBindingCannotReplaceProjection(String variable, String override) throws Exception {
    var values = synthetic();
    values.put(override, values.get(variable));
    rejected(values, variable);
  }

  @Test void refusesWorkerDuringRealBootstrapBeforeOpeningTheDatabase() throws Exception {
    try (var listener = new ServerSocket(0, 1, LOOPBACK)) {
      var url = "jdbc:postgresql://" + URI.create(origin(listener.getLocalPort())).getRawAuthority() + "/fixture";
      var values = projection(url, "fixture", UUID.randomUUID().toString());
      values.put("OUF_DISCOVERY_WORKER_ENABLED", "true");
      var failure = startupFailure(values);
      assertThat(failure).hasMessageContaining("code=SEM_INSTALL_INVALID field=ouf.semantic.discovery-worker.enabled");
      listener.setSoTimeout(200);
      assertThat(catchThrowable(() -> listener.accept().close())).isInstanceOf(java.net.SocketTimeoutException.class);
    }
  }

  @Test void rejectsMaskedAndEffectiveOverridesBeforeCreatingClients() throws Exception {
    var values = synthetic();
    var options = Map.of(
        "OUF_SCHEMA_GOV_ENABLED", "providers.schema-gov",
        "OUF_SCHEMA_GOV_GATEWAY_AUTH_ENABLED", "providers.schema-gov.gateway-auth",
        "OUF_ONTOPIA_MIRROR_ENABLED", "providers.ontopia-mirror",
        "OUF_DISCOVERY_WORKER_ENABLED", "discovery-worker",
        "OUF_SEM_REVIEW_BATCH_ENABLED", "review-batch",
        "OUF_SEM_PUBLISHED_BATCH_ENABLED", "published-batch");
    options.forEach((variable, option) -> {
      var changed = new HashMap<>(values);
      changed.put(variable, "true");
      rejected(changed, "ouf.semantic." + option + ".enabled");
    });
    values.put("OUF_SEMANTIC_DISCOVERYWORKER_ENABLED", "true");
    rejected(values, "ouf.semantic.discovery-worker.enabled");
    values.remove("OUF_SEMANTIC_DISCOVERYWORKER_ENABLED");
    values.put("SPRING_FLYWAY_ENABLED", "true");
    rejected(values, "spring.flyway.enabled");
  }

  private static ConfigurableApplicationContext start(Map<String, Object> values) {
    var app = new SpringApplication(SemanticRegistryApplication.class);
    app.setEnvironment(environment(values));
    app.setRegisterShutdownHook(false);
    // A standalone SpringApplication must not discover other tests' provider and IAM fixtures.
    app.addInitializers(context -> context.getBeanFactory()
        .registerSingleton("excludeTestFixtures", new TestFixtureFilter()));
    return app.run();
  }

  private static final class TestFixtureFilter extends TypeExcludeFilter {
    @Override public boolean match(MetadataReader reader, MetadataReaderFactory factory) {
      return reader.getAnnotationMetadata().hasAnnotation(TestConfiguration.class.getName());
    }

    @Override public boolean equals(Object other) { return other instanceof TestFixtureFilter; }
    @Override public int hashCode() { return TestFixtureFilter.class.hashCode(); }
  }

  @Nested
  class PostgreSql {
    // Use the suite's disposable PostgreSQL harness without caching a second Spring context or pool.
    private final DataSource control = new DriverManagerDataSource(
        Objects.requireNonNull(System.getenv("OUF_SEM_DB_URL"), "isolated PostgreSQL fixture required"),
        Objects.requireNonNull(System.getenv("OUF_SEM_DB_USER"), "fixture user required"),
        Objects.requireNonNull(System.getenv("OUF_SEM_DB_PASSWORD"), "fixture credential required"));

    @ParameterizedTest
    @ValueSource(strings = {"audit_event", "semantic_publication_member"})
    void incompleteDraftSchemaBlocksStartupWithValidHistory(String missing) throws Exception {
      try (var fixture = new SemanticInstallDatabase(control, markers)) {
        fixture.prepare(null);
        var flyway = fixture.flyway();
        flyway.migrate();
        fixture.grantApplicationAccess();
        try (var connection = flyway.getConfiguration().getDataSource().getConnection();
             var ddl = connection.createStatement()) {
          ddl.execute("alter table ouf_sem." + missing + " rename to omitted_table");
        }
        flyway.validate();
        var values = projection(fixture.url, fixture.application, fixture.password);
        var failure = startupFailure(values);
        assertThat(failure).hasRootCauseMessage("code=SEM_INSTALL_INVALID field=storage.databases.schema");
        flyway.validate();
      }
    }

    @ParameterizedTest
    @CsvSource({
        "audit_event, INSERT",
        "semantic_artifact, UPDATE (artifact_id)",
        "artifact_revision, UPDATE (revision_id)",
        "revision_batch_term, SELECT",
        "revision_batch_term, DELETE",
        "revision_batch_term, INSERT",
        "norm_v1_fold, SELECT"
    })
    void missingDraftPrivilegeBlocksStartupWithValidHistory(String table, String privilege) throws Exception {
      try (var fixture = new SemanticInstallDatabase(control, markers)) {
        fixture.prepare(null);
        var flyway = fixture.flyway();
        flyway.migrate();
        fixture.grantApplicationAccess();
        var values = projection(fixture.url, fixture.application, fixture.password);
        try (var connection = flyway.getConfiguration().getDataSource().getConnection();
             var ddl = connection.createStatement()) {
          ddl.execute("revoke " + privilege + " on ouf_sem." + table + " from " + fixture.application);
        }
        flyway.validate();
        assertThat(startupFailure(values)).hasRootCauseMessage("code=SEM_INSTALL_INVALID field=storage.databases.schema");
      }
    }

    @Test void pendingMigrationBlocksReadinessWithoutAdvancingHistory() throws Exception {
      try (var fixture = new SemanticInstallDatabase(control, markers)) {
        fixture.prepare(null);
        var current = fixture.flyway();
        Flyway.configure().configuration(current.getConfiguration()).target("28").load().migrate();
        fixture.grantApplicationAccess();
        var values = projection(fixture.url, fixture.application, fixture.password);
        var failure = startupFailure(values);
        assertThat(failure).hasRootCauseMessage("code=SEM_INSTALL_INVALID field=storage.databases.migrations");
        assertThat(current.info().current().getVersion().toString()).isEqualTo("28");
      }
    }

    @ParameterizedTest
    @ValueSource(strings = {"pg_trgm", "pgcrypto"})
    void migrationCannotInstallMissingExtension(String missing) throws Exception {
      try (var fixture = new SemanticInstallDatabase(control, markers)) {
        fixture.prepare(missing);
        var failure = checkedFailure(() -> fixture.flyway().migrate());
        assertThat(failure).isInstanceOf(FlywayException.class).hasRootCauseInstanceOf(SQLException.class);
        Throwable cause = failure;
        while (cause.getCause() != null) cause = cause.getCause();
        // Flyway can omit SQL details from its wrapper. Check the actual PostgreSQL denial.
        var denied = (SQLException) cause;
        assertThat(denied.getSQLState()).isEqualTo("42501");
        assertThat(denied.getMessage()).contains(missing);
      }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Prisma", "Quarzo"})
    void emptyDatabaseThenApplicationRestart(String term) throws Exception {
      var calls = new AtomicInteger();
      var gateway = HttpServer.create(new InetSocketAddress(LOOPBACK, 0), 0);
      gateway.createContext("/", exchange -> {
        calls.incrementAndGet();
        exchange.sendResponseHeaders(503, -1);
        exchange.close();
      });
      gateway.start();
      try (var fixture = new SemanticInstallDatabase(control, markers)) {
        fixture.prepare(null);
        var flyway = fixture.flyway();
        assertThat(flyway.info().applied()).isEmpty();
        assertThat(flyway.migrate().migrationsExecuted).isGreaterThanOrEqualTo(29);
        flyway.validate();
        fixture.grantApplicationAccess();
        var values = projection(fixture.url, fixture.application, fixture.password);
        values.put("OUF_SCHEMA_GOV_GATEWAY_BASE_URL", origin(gateway.getAddress().getPort()));
        Map<String, Object> draft;
        List<Map<String, Object>> history;
        try (var first = start(values)) {
          history = verifyRuntime(first, fixture);
          var artifacts = first.getBean(ArtifactService.class);
          assertThat(artifacts.search(term, "DRAFT", 10)).isEmpty();
          var command = new CreateArtifact("urn:fixture:" + term, "CLASS", "fixture", term,
              "owner", "authority", "1.0.0", Map.of("it", term), Map.of());
          draft = artifacts.create(command, "fixture", "SERVICE", UUID.randomUUID().toString());
          assertThat(draft.get("status")).isEqualTo("DRAFT");
          assertThat(first.getBean(JdbcClient.class).sql("""
              select kind from ouf_sem.revision_batch_term where revision_id = :revision and language = 'it'
              """).param("revision", draft.get("revisionId")).query(String.class).list())
              .containsExactlyInAnyOrder("LABEL", "LOCAL");
          verifyDraft(artifacts, term, draft);
        }
        // Simulate rematerialisation of the same credential, without reusing a pool or Spring context.
        assertThat(binding.toFile().setWritable(true)).isTrue();
        Files.delete(binding);
        Files.writeString(binding, "spring.datasource.password=" + fixture.password + "\n");
        assertThat(binding.toFile().setReadOnly()).isTrue();
        try (var second = start(values)) {
          assertThat(verifyRuntime(second, fixture)).isEqualTo(history);
          verifyDraft(second.getBean(ArtifactService.class), term, draft);
        }
        assertThat(calls.get()).isZero();
      } finally {
        gateway.stop(0);
      }
    }
  }

  private static String origin(int port) throws Exception {
    return new URI("http", null, LOOPBACK.getHostAddress(), port, null, null, null).toString();
  }

  private static List<Map<String, Object>> verifyRuntime(ConfigurableApplicationContext context,
                                                       SemanticInstallDatabase fixture) throws Exception {
    assertThat(context.getEnvironment().getActiveProfiles()).contains("install", "file-first");
    assertThat(context.getBeansOfType(DiscoveryWorker.class)).isEmpty();
    assertThat(context.getBeansOfType(SemanticDiscoveryProvider.class).values())
        .isNotEmpty().noneMatch(SemanticDiscoveryProvider::enabled);
    assertThat(context.getBean(ReviewBatchProperties.class).enabled()).isFalse();
    var mappings = context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
    assertThat(mappings.getHandlerMethods().keySet().stream().flatMap(info -> info.getPatternValues().stream()))
        .contains("/api/semantic/v1/search")
        .noneMatch(path -> path.contains("discovery") || path.endsWith("-batch") || path.endsWith("/adopt"));
    int port = context.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    try (var client = HttpClient.newHttpClient()) {
      for (String probe : List.of("liveness", "readiness")) {
        var request = HttpRequest.newBuilder(URI.create(origin(port) + "/actuator/health/" + probe))
            .timeout(Duration.ofSeconds(5)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
      }
    }
    var db = context.getBean(JdbcClient.class);
    assertThat(db.sql("select current_database()").query(String.class).single()).isEqualTo(fixture.database);
    assertThat(db.sql("select current_user").query(String.class).single()).isEqualTo(fixture.application);
    assertThat(db.sql("select count(*) from ouf_sem.discovery_request").query(Long.class).single()).isZero();
    var history = db.sql("""
        select version, checksum, success from ouf_sem.flyway_schema_history
        where version is not null order by installed_rank
        """).query().listOfRows();
    assertThat(history).hasSizeGreaterThanOrEqualTo(29).allSatisfy(row -> {
      assertThat(row.get("success")).isEqualTo(true);
      assertThat(row.get("checksum")).isNotNull();
    });
    return history;
  }

  private static void verifyDraft(ArtifactService artifacts, String term, Map<String, Object> draft) {
    var id = (UUID) draft.get("artifactId");
    assertThat(artifacts.get(id)).containsEntry("revision_id", draft.get("revisionId"))
        .containsEntry("status", "DRAFT").containsEntry("semantic_id", draft.get("semanticId"));
    assertThat(artifacts.search(term, "DRAFT", 10)).singleElement().satisfies(row ->
        assertThat(row).containsEntry("artifact_id", id).containsEntry("revision_id", draft.get("revisionId")));
    assertThat(artifacts.search(term, "ACTIVE", 10)).isEmpty();
  }
}

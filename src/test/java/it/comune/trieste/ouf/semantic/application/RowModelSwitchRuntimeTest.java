package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import it.comune.trieste.ouf.semantic.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelMirror;
import it.comune.trieste.ouf.semantic.api.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.*;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.WebApplicationContext;

/** D-138. Each run closes the web context and its scheduler, never the isolated database. */
class RowModelSwitchRuntimeTest {
  private static final String ARTIFACTS = "/api/semantic/v1/artifacts";
  private static final String CATALOG = "/api/internal/v1/semantic/row-model/catalog";
  private static final String READY = "ouf.semantic.row.model.catalog.ready";
  private static final String CLIENT = "onboarding-fixture";
  private static final String TENANT = "tenant-a";

  // Same component tree as SemanticRegistryApplication, excluding unrelated test fixtures.
  @TestConfiguration(proxyBeanMethods = false)
  @EnableAutoConfiguration
  @EnableScheduling
  @EnableConfigurationProperties(DiscoveryRecoveryPolicy.class)
  @ComponentScan(basePackageClasses = SemanticRegistryApplication.class,
      excludeFilters = @ComponentScan.Filter({TestConfiguration.class, SpringBootApplication.class}))
  static class Application {}

  @TempDir Path temp;
  private final IsolatedSemanticDatabase database = new IsolatedSemanticDatabase();
  private final RowModelGateway gateway = mock(RowModelGateway.class);
  private final List<UUID> sent = new CopyOnWriteArrayList<>();
  private record Validation(long epoch, String version, boolean full) {
    Validation(RowModelCatalog.Revision revision, boolean full) {
      this(revision.epoch(), revision.view().catalog().version(), full);
    }
  }
  private final List<Validation> validatedAtSend = new CopyOnWriteArrayList<>();
  private WebApplicationContextRunner runner;
  private Path catalog, pins;
  private String mirrorPin;
  private ObjectNode csvBasis;
  private String priorId, priorSemanticId;
  private List<String> before;
  private List<UUID> expected;

  @BeforeEach void prepare() throws Exception {
    catalog = temp.resolve("catalog.json");
    pins = temp.resolve("release.json");
    var mirror = temp.resolve("mirror");
    RowModelMirror.load(mirror, manifest().get("turtle").asText());
    mirrorPin = RowModelMirror.settings(mirror).manifestSha256();
    publish(1);
    var generator = KeyGenerator.getInstance("AES");
    generator.init(256);
    var key = Files.write(temp.resolve("fixture.key"), generator.generateKey().getEncoded());
    csvBasis = (ObjectNode) RowModelV2Test.vector("casi-riferimento/esclusione").get("model");
    csvBasis.remove("result");
    var source = csvBasis.get("source");
    var ref = source.get("unitProfileRef");
    var rule = "ouf.semantic.row-model.sources[0].";
    runner = new WebApplicationContextRunner()
        .withPropertyValues("spring.config.location=classpath:/application.yml",
            "spring.datasource.url=" + database.create(),
            "ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.schema-gov.enabled=false",
            "ouf.iam.enabled=true", "ouf.iam.audience=fixture",
            "OUF_ONTOPIA_MIRROR_ENABLED=true", "OUF_ONTOPIA_SNAPSHOT_DIRECTORY=" + mirror,
            "OUF_ONTOPIA_MANIFEST_SHA256=" + mirrorPin,
            "OUF_SEM_ROW_MODEL_TENANT=" + TENANT, "OUF_SEM_ROW_MODEL_ONBOARDING_CLIENT=" + CLIENT,
            "OUF_SEM_ROW_MODEL_CLIENT_ID=semantic-fixture",
            "OUF_SEM_ROW_MODEL_RELEASE_FILE=" + pins, "OUF_SEM_ROW_MODEL_CATALOG_FILE=" + catalog,
            "OUF_SEM_ROW_MODEL_CLIENT_SECRET_FILE=" + temp.resolve("unused"),
            "OUF_SEM_ROW_MODEL_TOKEN_ENDPOINT=https://fixture.invalid/token",
            "OUF_SEM_ROW_MODEL_ATTEST_URI=https://fixture.invalid/api/internal/v2/onboarding/row-model/attest",
            "OUF_SEM_ROW_MODEL_INVALIDATE_URI=https://fixture.invalid/api/internal/v2/onboarding/row-model/catalog-changed",
            "OUF_SEM_ROW_MODEL_CSV_KEY_FILE=" + key,
            rule + "unit-ref=" + ref.get("unitRef").asText(), rule + "profile-id=" + ref.get("profileId").asText(),
            rule + "profile-version=" + ref.get("profileVersion").asInt(),
            rule + "schema-hash=" + ref.get("schemaHash").asText(), rule + "profile-hash=" + hash(source),
            rule + "source-id=" + source.get("sourceId").asText(),
            rule + "contracts=ouf.row-model.v2,ouf.mapping-bundle.v1,ouf.lot-outcome.v1")
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withUserConfiguration(Application.class);
  }

  @AfterEach void cleanup() throws Exception { database.close(); }

  private ObjectNode manifest() throws Exception {
    return read(Files.readAllBytes(Path.of("contracts/ouf.row-model.v1/catalogo.json")));
  }

  private void publish(int epoch) throws Exception {
    publish(epoch, catalog, pins);
  }

  private void publish(int epoch, Path catalog, Path pins) throws Exception {
    var data = manifest().put("version", "release-" + epoch);
    Files.writeString(catalog, canonical(data));
    Files.writeString(pins, JSON.createObjectNode().put("epoch", epoch).put("catalogHash", hash(data))
        .put("mirrorManifestSha256", mirrorPin).toString());
  }

  @FunctionalInterface interface Check {
    void run(WebApplicationContext context, JdbcTemplate db, MockMvc http) throws Exception;
  }

  private void boot(boolean enabled, Check check) {
    var cycle = new CountDownLatch(1);
    var validated = new ThreadLocal<Validation>();
    runner.withPropertyValues("OUF_SEM_ROW_MODEL_ENABLED=" + enabled,
            "OUF_SEM_ROW_MODEL_REMOTE_ENABLED=" + enabled, "OUF_SEM_ROW_MODEL_V2_ENABLED=" + enabled)
        .withInitializer(context -> context.addBeanFactoryPostProcessor(factory -> {
          // No issuer discovery. Keep the actual conditional beans and replace the outbound port
          // before the zero-delay scheduler can see it.
          factory.registerSingleton("jwtDecoder", mock(JwtDecoder.class));
          factory.addBeanPostProcessor(new BeanPostProcessor() {
            @Override public Object postProcessAfterInitialization(Object bean, String name) {
              if (bean instanceof RowModelGateway) {
                doAnswer(call -> {
                  validatedAtSend.add(validated.get());
                  sent.add(UUID.fromString(read(call.getArgument(0, byte[].class)).get("eventId").asText()));
                  return null;
                }).when(gateway).catalogChanged(any());
                return gateway;
              }
              if (bean instanceof RowModelCatalog local) {
                var observed = spy(local);
                doAnswer(call -> {
                  validated.remove();
                  try {
                    var release = (RowModelCatalog.Release) call.callRealMethod();
                    validated.set(new Validation(release.revision(), false));
                    return release;
                  } catch (RowModelCatalog.AdmissionFull full) {
                    validated.set(new Validation(full.validated, true));
                    throw full;
                  }
                }).when(observed).snapshot();
                return observed;
              }
              if (bean instanceof RowModelCsvStore store) {
                var observed = spy(store);
                doAnswer(call -> {
                  var value = call.callRealMethod();
                  validated.remove();
                  cycle.countDown(); // last DB operation of a real notification cycle
                  return value;
                }).when(observed).stopped();
                return observed;
              }
              return bean;
            }
          });
        })).run(context -> {
          assertThat(context).hasNotFailed();
          if (enabled) {
            assertThat(context).hasSingleBean(RowModelApi.class).hasSingleBean(RowModelRecoveryApi.class);
            assertThat(context.getBean(RowModelNegotiation.class).v2Enabled()).isTrue();
            assertThat(cycle.await(20, TimeUnit.SECONDS)).as("first worker cycle").isTrue();
          } else {
            assertThat(context).doesNotHaveBean("rowModelNotifications").doesNotHaveBean(RowModelRemote.class)
                .doesNotHaveBean(RowModelApi.class).doesNotHaveBean(RowModelRecoveryApi.class)
                .doesNotHaveBean(RowModelGateway.class).doesNotHaveBean(RowModelAssessmentService.class)
                .doesNotHaveBean(RowModelCatalog.class).doesNotHaveBean(RowModelOutbox.class)
                .doesNotHaveBean(RowModelCsvStore.class);
          }
          var db = context.getBean(JdbcTemplate.class);
          assertThat(db.queryForObject("""
              select version from ouf_sem.flyway_schema_history where success order by installed_rank desc limit 1
              """, String.class)).isEqualTo("33");
          assertThat(db.queryForObject("""
              select configuration_digest from ouf_sem.discovery_frame where state='ACTIVE' and generation=0
              """, String.class)).isEqualTo(context.getBean(DiscoveryService.class).configurationDigest());
          var http = MockMvcBuilders.webAppContextSetup(context).build();
          v1(http);
          check.run(context, db, http);
        });
  }

  private void v1(MockMvc http) throws Exception {
    if (priorId != null) readArtifact(http);
    priorSemanticId = "ouf:switch:" + UUID.randomUUID();
    var body = JSON.createObjectNode().put("semanticId", priorSemanticId).put("artifactType", "CLASS")
        .put("namespace", "ouf").put("localName", "Place" + UUID.randomUUID().toString().replace("-", ""))
        .put("ownerRef", "owner").put("authorityRef", "authority").put("semanticVersion", "1.0.0");
    body.putObject("labels").put("it", "Luogo");
    body.putObject("definition");
    var result = http.perform(post(ARTIFACTS).with(request -> {
      TestAuthorization.bind(request, "author", "SERVICE", Set.of("ouf.semantic.propose"));
      return request;
    }).contentType("application/json").content(canonical(body))).andExpect(status().isCreated()).andReturn();
    priorId = read(result.getResponse().getContentAsByteArray()).get("artifactId").asText();
    readArtifact(http);
  }

  private void readArtifact(MockMvc http) throws Exception {
    http.perform(get(ARTIFACTS + "/{id}", priorId).with(request -> {
      TestAuthorization.bind(request, "reader", "SERVICE", Set.of("ouf.semantic.read", "ouf.semantic.propose"));
      return request;
    })).andExpect(status().isOk()).andExpect(jsonPath("$.semantic_id").value(priorSemanticId));
  }

  private void checkCatalog(MockMvc http, int statusCode) throws Exception {
    http.perform(post(CATALOG).secure(true).with(request -> {
      TestAuthorization.bind(request, CLIENT, "SERVICE", Set.of("ouf.semantic.row-model.read"));
      request.setAttribute("jakarta.servlet.request.X509Certificate", new X509Certificate[]{mock(X509Certificate.class)});
      return request;
    })).andExpect(status().is(statusCode));
  }

  private static List<String> snapshot(JdbcTemplate db) {
    // Include ciphertext, fences, lease times, retry histories and Flyway checksums.
    var rows = new ArrayList<String>();
    for (String table : List.of("row_model_catalog_outbox", "row_model_catalog_recovery",
        "row_model_codelist_proof", "row_model_csv_checkpoint", "row_model_csv_page", "flyway_schema_history")) {
      rows.add(table);
      rows.addAll(db.queryForList("select to_jsonb(t)::text from ouf_sem." + table + " t order by 1", String.class));
    }
    return rows;
  }

  private static List<String> states(JdbcTemplate db) {
    return db.queryForList("""
        select state || '/' || attempts from ouf_sem.row_model_catalog_outbox order by epoch
        """, String.class);
  }

  private void startAndQueue() {
    boot(false, (context, db, http) -> assertThat(states(db)).isEmpty());
    boot(true, (context, db, http) -> {
      checkCatalog(http, 200);
      assertThat(states(db)).containsExactly("BASELINE/0");
      // Stop only the sender after its first pass so both changes commit before the next boot.
      context.getBean("rowModelNotifications", AutoCloseable.class).close();
      for (int epoch : List.of(2, 3)) {
        publish(epoch);
        checkCatalog(http, 200);
      }
      assertThat(states(db)).containsExactly("BASELINE/0", "READY/0", "READY/0");
      expected = db.queryForList("""
          select event_id from ouf_sem.row_model_catalog_outbox where state='READY' order by epoch
          """, UUID.class);
      var csv = context.getBean(RowModelCsvStore.class);
      var paused = csv.open("paused", "snapshot");
      csv.append(paused, paused.cursor(), 1, "synthetic-page".getBytes(UTF_8));
      csv.pause(paused, Duration.ofHours(5));
      var revoked = csv.open("revoked", "snapshot");
      csv.discard(revoked, "BLOCKED");
      new RowModelProofs(db).save(TENANT, JSON.createObjectNode().put("generation",
          context.getBean(RowModelCatalog.class).snapshot().view().generation()));
      assertThat(db.queryForList("""
          select state || '/' || page_count from ouf_sem.row_model_csv_checkpoint order by scope_hash
          """, String.class)).containsExactly("PAUSED/1", "BLOCKED/0");
      assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_csv_page", Integer.class)).isOne();
      before = snapshot(db);
      verifyNoInteractions(gateway);
    });
  }

  private void offWithBacklog() {
    boot(false, (context, db, http) -> {
      assertThat(snapshot(db)).isEqualTo(before);
      verifyNoInteractions(gateway);
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"missing", "hash-mismatch", "stale-epoch"})
  void invalidCatalogCannotClaimPendingWorkOnActivation(String fault) throws Exception {
    startAndQueue();
    offWithBacklog();
    switch (fault) {
      case "missing" -> Files.delete(catalog);
      case "hash-mismatch" -> Files.writeString(catalog, canonical(manifest()));
      case "stale-epoch" -> publish(2);
      default -> throw new AssertionError(fault);
    }
    boot(true, (context, db, http) -> {
      checkCatalog(http, 503);
      assertThat(context.getBean(MeterRegistry.class).get(READY).gauge().value()).isZero();
      var remote = context.getBean(RowModelRemote.class);
      var basis = read(Files.readAllBytes(Path.of("contracts/ouf.row-model.v1/esempi/prima.json")));
      basis.remove("result");
      for (var input : List.of(basis, csvBasis)) {
        var command = JSON.createObjectNode().put("practiceRef", UUID.randomUUID().toString())
            .put("expectedVersion", 1).put("analysisId", input.get("analysisId").asText());
        command.set("basis", input);
        var sourceId = input == csvBasis ? input.at("/source/sourceId") : input.at("/source/unitProfileRef/profileId");
        assertThatThrownBy(() -> remote.assess(canonical(command).getBytes(UTF_8), input.get("tenant").asText(),
            source -> assertThat(source).isEqualTo(sourceId.asText())))
            .isInstanceOf(RowModelCatalog.Unavailable.class);
      }
      verifyNoInteractions(gateway);
      assertThat(snapshot(db)).isEqualTo(before);
      if ("missing".equals(fault)) {
        publish(3);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
            assertThat(states(db)).containsExactly("BASELINE/0", "ACKED/1", "ACKED/1"));
        assertThat(sent).containsExactlyElementsOf(expected);
        assertThat(validatedAtSend).hasSize(2).containsOnly(new Validation(3, "release-3", false));
      }
    });
  }

  @Test void replicaCannotClaimAReleasePublishedAfterItsLocalValidation() throws Exception {
    publish(3);
    boot(true, (context, db, http) -> {
      // Drive the two workers synchronously, with separate mounts and a shared tenant stream.
      context.getBean("rowModelNotifications", AutoCloseable.class).close();
      var a = context.getBean(RowModelOutbox.class);
      var b = new RowModelRemoteConfiguration().rowModelOutbox(db,
          context.getBean(PlatformTransactionManager.class), context.getBean(RowModelRemoteProperties.class));
      var otherCatalog = temp.resolve("catalog-b.json");
      var otherPins = temp.resolve("release-b.json");
      publish(4, otherCatalog, otherPins);
      var replicaB = new RowModelCatalog(otherPins, otherCatalog, RowModelMirror.settings(temp.resolve("mirror")), b);

      var validatedA = context.getBean(RowModelCatalog.class).snapshot();
      assertThat(validatedA.pins().epoch()).isEqualTo(3L);
      assertThat(states(db)).containsExactly("BASELINE/0");
      var validatedB = replicaB.snapshot();
      assertThat(validatedB.pins().epoch()).isEqualTo(4L);
      assertThat(states(db)).containsExactly("BASELINE/0", "READY/0");
      var queued = snapshot(db);

      a.deliver(gateway, validatedA.revision());
      verifyNoInteractions(gateway);
      assertThat(snapshot(db)).isEqualTo(queued);
      var gatewayB = mock(RowModelGateway.class);
      b.deliver(gatewayB, validatedB.revision());
      verify(gatewayB).catalogChanged(any());
      assertThat(states(db)).containsExactly("BASELINE/0", "ACKED/1");
    });
  }

  @Test void capacityAloneMustNotDeadlockAValidatedRelease() throws Exception {
    startAndQueue();
    boot(false, (context, db, http) -> {
      db.update("""
          insert into ouf_sem.row_model_catalog_outbox
          (tenant_id,epoch,event_id,catalog_version,publication_set_id,catalog_hash,generation,
           destination_hash,state,deadline,next_at)
          select tenant_id,n,gen_random_uuid(),catalog_version,publication_set_id,catalog_hash,generation,
                 destination_hash,state,deadline,next_at
          from ouf_sem.row_model_catalog_outbox cross join generate_series(4,257) s(n)
          where epoch=3
          """);
    });
    publish(258);
    boot(true, (context, db, http) -> {
      assertThat(sent).startsWith(expected.getFirst());
      assertThat(validatedAtSend).startsWith(new Validation(258, "release-258", true));
      checkCatalog(http, 200);
      assertThat(db.queryForObject("select max(epoch) from ouf_sem.row_model_catalog_outbox", Long.class))
          .isEqualTo(258L);
    });
  }

  @Test void returnWithPendingWorkAndRevocationWithoutSqlDowngrade() {
    startAndQueue();
    offWithBacklog();
  }

  @Test void orderedRestartAndReturnWithoutSqlDowngrade() {
    startAndQueue();
    boot(true, (context, db, http) -> {
      await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
          assertThat(states(db)).containsExactly("BASELINE/0", "ACKED/1", "ACKED/1"));
      assertThat(sent).containsExactlyElementsOf(expected);
      assertThat(validatedAtSend).hasSize(2).containsOnly(new Validation(3, "release-3", false));
      assertThatThrownBy(() -> context.getBean(RowModelCsvStore.class).open("revoked", "snapshot"))
          .isInstanceOf(RowModelRemote.Stale.class);
      before = snapshot(db);
    });
    boot(true, (context, db, http) -> assertThat(snapshot(db)).isEqualTo(before));
    boot(false, (context, db, http) -> assertThat(snapshot(db)).isEqualTo(before));
    assertThat(sent).containsExactlyElementsOf(expected);
    verify(gateway, times(2)).catalogChanged(any());
    verifyNoMoreInteractions(gateway);
  }
}

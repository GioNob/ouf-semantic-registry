package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelMirror;
import it.comune.trieste.ouf.semantic.api.RowModelApi;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RowModelRemoteTest {
  private static final Path ROOT = Path.of("contracts/ouf.row-model.v1");
  private static final String PRACTICE = UUID.randomUUID().toString();
  @TempDir Path temp;
  private Path catalog, pins;
  private String tenant;
  private RowModelRemote remote;
  private final Onboarding owner = new Onboarding();

  @Test void pinConfiguration() {
    var base = java.net.URI.create("https://ordinary.invalid/api/internal/v2/onboarding/row-model/");
    java.util.function.Function<java.net.URI, RowModelRemoteProperties> settings = pin ->
        new RowModelRemoteProperties("tenant", "owner", temp, temp, base.resolve("attest"),
            base.resolve("catalog-changed"), base.resolve("token"), "consumer", temp, pin);
    var config = new RowModelRemoteConfiguration();
    var codes = new RowModelNegotiation(true, List.of(), false, true, List.of());
    assertThatIllegalArgumentException().isThrownBy(() -> config.rowModelGateway(settings.apply(null),
        new com.fasterxml.jackson.databind.ObjectMapper(), codes)).withMessageContaining("pin-uri");
    for (String invalid : List.of("http://codes.invalid" + base.getPath() + "pin", "pin?x", "pin#x",
        "pin/", "../row-model/pin", "https://user@codes.invalid" + base.getPath() + "pin")) {
      var uri = invalid.startsWith("http") ? java.net.URI.create(invalid) : java.net.URI.create(base + invalid);
      assertThatIllegalArgumentException().isThrownBy(() -> settings.apply(uri)).withMessageContaining("pin-uri");
    }
  }

  private final class Onboarding implements RowModelGateway {
    RowModelCatalog.View pinned;
    final List<ObjectNode> received = new ArrayList<>();
    @Override public byte[] csvEvidence(byte[] bytes) { throw new AssertionError("no CSV in v1"); }
    @Override public byte[] attest(byte[] bytes) {
      var message = read(bytes);
      assertThat(message.size()).isEqualTo(6);
      assertThat(message.path("practiceRef").asText()).isEqualTo(PRACTICE);
      assertThat(message.path("analysisId")).isEqualTo(message.at("/model/analysisId"));
      assertThat(message.at("/model/result").has("approval")).isFalse();
      assertThat(message.has("Arguments")).isFalse();
      assertThat(hash(message.get("manifest"))).isEqualTo(pinned.catalog().hash());
      assertThat(message.at("/model/catalog/hash").asText()).isEqualTo(pinned.catalog().hash());
      if (!message.path("generation").asText().equals(pinned.generation())) throw new Rejected();
      var basis = (ObjectNode) message.get("model").deepCopy();
      var result = basis.remove("result");
      assertThat(result.at("/binding/basisHash").asText()).isEqualTo(hash(basis));
      assertThat(result.at("/binding/profileHash").asText()).isEqualTo(hash(basis.get("source")));
      assertThat(result.at("/binding/planHash").asText()).isEqualTo(hash(basis.get("plan")));
      received.add(message);
      return JSON.createObjectNode().put("version", message.get("expectedVersion").asLong() + 1)
          .put("state", result.get("status").asText()).put("receiptRef", UUID.randomUUID().toString())
          .<ObjectNode>set("next", JSON.createObjectNode().put("contract", "ouf.next-step.v1")
              .put("action", "DONE").put("reasonCode", "ROW_MODEL_RECORDED")
              .put("outcome", "SUCCEEDED").put("userMessage", "Verifica registrata."))
          .toString().getBytes(UTF_8);
    }
    @Override public void catalogChanged(byte[] body) { fail("unexpected notification"); }
  }

  private void publish(int epoch, String pin) throws Exception {
    Files.writeString(pins, JSON.createObjectNode().put("epoch", epoch).put("mirrorManifestSha256", pin)
        .put("catalogHash", hash(read(Files.readAllBytes(catalog)))).toString());
  }

  @BeforeEach void setup() throws Exception {
    pins = temp.resolve("release.json");
    catalog = Files.copy(ROOT.resolve("catalogo.json"), temp.resolve("catalog.json"));
    var directory = temp.resolve("snapshot");
    RowModelMirror.load(directory, read(Files.readAllBytes(catalog)).get("turtle").asText());
    var settings = RowModelMirror.settings(directory);
    publish(1, settings.manifestSha256());
    var releases = new RowModelCatalog(pins, catalog, settings, mock(RowModelOutbox.class));
    remote = new RowModelRemote(releases, owner);
    tenant = example("prima").get("tenant").asText();
    owner.pinned = remote.catalog(id -> assertThat(id).isNull());
  }

  private ObjectNode example(String name) throws Exception {
    return read(Files.readAllBytes(ROOT.resolve("esempi/" + name + ".json")));
  }

  private ObjectNode command(ObjectNode basis) {
    var request = JSON.createObjectNode().put("practiceRef", PRACTICE)
        .put("analysisId", basis.get("analysisId").asText()).put("expectedVersion", basis.get("revision").asInt());
    request.set("basis", basis);
    return request;
  }

  private ObjectNode assess(ObjectNode request) {
    return remote.assess(request.toString().getBytes(UTF_8), tenant,
        id -> assertThat(id).isEqualTo(request.at("/basis/source/unitProfileRef/profileId").asText()));
  }

  @Test void ownerChecksSequenceAndFourDeferredObligationsWithoutConsumingTheApproval() throws Exception {
    var results = new ArrayList<JsonNode>();
    for (String name : List.of("prima", "rettifica", "attesa")) {
      var basis = example(name);
      var expected = basis.remove("result");
      assertThat(basis.get("revision").asInt()).isEqualTo(results.size() + 1);
      var ack = assess(command(basis));
      assertThat(ack.get("state").asText()).isEqualTo("VERIFICATO_SU_SCHEMA");
      var sent = owner.received.getLast();
      assertThat(sent.get("manifest")).isEqualTo(read(Files.readAllBytes(catalog)));
      var result = sent.at("/model/result");
      assertThat(result.get("binding")).isEqualTo(expected.get("binding"));
      assertThat(deferred(result)).hasSize(4).isEqualTo(deferred(expected));
      results.add(result);
    }
    assertThat(results.get(1).get("rules")).isEqualTo(results.get(2).get("rules"));
    assertThat(results.get(1).at("/binding/planHash")).isEqualTo(results.get(2).at("/binding/planHash"));
    assertThat(results.get(1).at("/binding/basisHash")).isNotEqualTo(results.get(2).at("/binding/basisHash"));
  }

  private static List<JsonNode> deferred(JsonNode result) {
    var pending = new ArrayList<JsonNode>();
    for (var rule : result.get("rules")) if ("DEFERRED".equals(rule.get("status").asText())) pending.add(rule);
    return pending;
  }

  @Test void noCsvInstancesMeansBlocked() throws Exception {
    var basis = example("csv");
    basis.remove("result");
    assertThat(assess(command(basis)).get("state").asText()).isEqualTo("BLOCKED");
    var result = owner.received.getFirst().at("/model/result");
    assertThat(deferred(result)).isEmpty();
    assertThat(result.get("rules").findValuesAsText("code")).contains("VALUE_EVIDENCE_MISSING");
  }

  @Test void absentMountIsTemporaryButBrokenIntegrityIsNot() throws Exception {
    var original = Files.readAllBytes(catalog);
    Files.delete(catalog);
    assertThatThrownBy(() -> remote.catalog(id -> {})).isInstanceOf(RowModelCatalog.Temporary.class);
    Files.writeString(catalog, "{}");
    assertThatThrownBy(() -> remote.catalog(id -> {})).isExactlyInstanceOf(RowModelCatalog.Unavailable.class);
    Files.write(catalog, original);
    assertThat(remote.catalog(id -> {})).isEqualTo(owner.pinned);
  }

  @Test void changedManifestAndSupersededMirrorDoNotUseCachedEvidence() throws Exception {
    var basis = example("prima");
    basis.remove("result");
    var request = command(basis);
    byte[] original = Files.readAllBytes(catalog);
    Files.writeString(catalog, read(original).put("version", "changed").toString());
    assertThatThrownBy(() -> assess(request)).isInstanceOf(RowModelCatalog.Unavailable.class);
    Files.write(catalog, original);
    var snapshot = temp.resolve("snapshot");
    Files.move(snapshot, temp.resolve("previous"));
    RowModelMirror.load(snapshot, read(original).get("turtle").asText() + "\n# updated source\n");
    publish(2, RowModelMirror.settings(snapshot).manifestSha256());
    assertThatThrownBy(() -> assess(request)).isInstanceOf(RowModelGateway.Rejected.class);
    assertThat(owner.received).isEmpty();
    var next = remote.catalog(id -> {});
    assertThat(next.generation()).isNotEqualTo(owner.pinned.generation());
    owner.pinned = next;
    assess(request);
    assertThat(owner.received).hasSize(1);
    Files.writeString(catalog, read(original).put("version", "changed").toString());
    publish(3, RowModelMirror.settings(snapshot).manifestSha256());
    assertThatThrownBy(() -> assess(request)).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(owner.received).hasSize(1);
  }

  @Test void noPriorResultForeignTenantOverridesOrUnreviewedAccess() throws Exception {
    var basis = example("attesa");
    assertThatIllegalArgumentException().isThrownBy(() -> assess(command(basis)));
    basis.remove("result");
    assertThatIllegalArgumentException().isThrownBy(() -> assess(command(basis).put("manifest", "override")));
    assertThatIllegalArgumentException().isThrownBy(() -> assess(command(basis).put("analysisId", UUID.randomUUID().toString())));
    assertThatThrownBy(() -> assess(command(basis.put("tenant", "foreign")))).isInstanceOf(SecurityException.class);
    basis.put("tenant", tenant);
    ((ObjectNode) basis.at("/plan/leaves/0")).put("dataAccessLabel", "PERSONAL");
    assertThatThrownBy(() -> assess(command(basis))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> remote.assess(new byte[RowModelRemote.LIMIT + 1], tenant, id -> {}))
        .isInstanceOf(RowModelRemote.TooLarge.class);
    assertThat(owner.received).isEmpty();
  }

  @Test void noRemoteSurfaceByDefaultOrWithJustOneSwitch() {
    var runner = new ApplicationContextRunner().withUserConfiguration(RowModelRemoteConfiguration.class, RowModelApi.class);
    for (String flag : List.of("ouf.semantic.row-model.enabled", "ouf.semantic.row-model.remote-enabled", "ouf.iam.enabled"))
      runner.withPropertyValues(flag + "=true").run(context -> {
        assertThat(context).doesNotHaveBean(RowModelApi.class).doesNotHaveBean(RowModelGateway.class);
      });
    runner.run(context -> assertThat(context).doesNotHaveBean(RowModelRemote.class));
    runner.withPropertyValues("ouf.semantic.row-model.enabled=true", "ouf.semantic.row-model.remote-enabled=true",
        "ouf.iam.enabled=false").run(context -> assertThat(context).doesNotHaveBean(RowModelApi.class));
  }
}

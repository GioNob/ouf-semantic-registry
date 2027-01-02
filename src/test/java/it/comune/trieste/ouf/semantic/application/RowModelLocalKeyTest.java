package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class RowModelLocalKeyTest {
  static final Path ROOT = Path.of("contracts/ouf.row-model.v2/csv-130");
  static final UUID PRACTICE = UUID.fromString("390978ca-df5a-5662-8367-e8e45af9b093");
  static RowModelCatalog.Release release;

  @BeforeAll static void setup() throws Exception {
    RowModelV2Test.verifyInventoryBeforeBuildingIndex();
    release = RowModelV2Test.release;
  }

  static ObjectNode vector(String id) throws Exception {
    return RowModelV2Test.vector("csv-130/" + switch (id) {
      case "V1" -> "128-01-local";
      case "V2" -> "128-02-composite";
      case "V3" -> "128-03-property";
      default -> throw new AssertionError(id);
    });
  }

  static ObjectNode basis(JsonNode revision) {
    ObjectNode basis = revision.get("model").deepCopy();
    basis.remove("result");
    return basis;
  }

  static byte[] command(ObjectNode basis, long version) {
    var cmd = JSON.createObjectNode().put("practiceRef", PRACTICE.toString())
        .put("expectedVersion", version).put("analysisId", basis.get("analysisId").asText());
    cmd.set("basis", basis);
    return canonical(cmd).getBytes(UTF_8);
  }

  static byte[] page(JsonNode rows, byte[] input) {
    var request = read(input);
    assertThat(request.size()).isEqualTo(6);
    int offset = request.get("offset").intValue();
    var page = JSON.createObjectNode().put("offset", offset).put("profileHash", request.get("profileHash").asText());
    page.putArray("notRecords");
    if (offset + 1 == rows.size()) page.putNull("nextOffset");
    else page.put("nextOffset", offset + 1);
    var columns = page.putObject("columns");
    rows.get(offset).properties().forEach(e -> columns.putArray(e.getKey()).add(e.getValue()));
    return canonical(page).getBytes(UTF_8);
  }

  static byte[] ack(byte[] body) {
    var callback = read(body);
    var ack = JSON.createObjectNode().put("receiptRef", UUID.randomUUID().toString())
        .put("version", callback.get("expectedVersion").longValue() + 1)
        .put("state", callback.at("/model/result/status").asText());
    ack.putObject("next").put("contract", "ouf.next-step.v1").put("action", "DONE")
        .put("reasonCode", "ROW_MODEL_RECORDED").put("outcome", "SUCCEEDED").put("userMessage", "OK");
    return canonical(ack).getBytes(UTF_8);
  }

  static RowModelRemote remote(boolean enabled, RowModelCsvStore store, RowModelGateway owner, RowModelPins pins,
      ObjectNode basis) {
    var properties = new MapConfigurationPropertySource();
    properties.put("ouf.semantic.row-model.v2-enabled", "true");
    if (enabled) properties.put("ouf.semantic.row-model.csv-local-key-enabled", "true");
    var settings = new Binder(properties).bind("ouf.semantic.row-model", RowModelNegotiation.class).get();
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(release);
    var source = mock(RowModelNegotiation.Source.class);
    when(source.sourceId()).thenReturn(basis.at("/source/sourceId").asText());
    when(pins.pageSize(anyLong(), anyInt())).thenReturn(1);
    when(pins.model(any(), eq(release), any())).thenReturn(new RowModelPins.Pin(source, "pin", PRACTICE,
        PRACTICE, basis.at("/source/observed/fileHash").asText()));
    return new RowModelRemote(catalog, owner, settings, mock(RowModelProofs.class), store, pins);
  }

  private static RowModelCsvStore reading() {
    var store = mock(RowModelCsvStore.class);
    doCallRealMethod().when(store).attempt(any(), any());
    // The real window of an attempt needs the real clock of the store.
    org.springframework.test.util.ReflectionTestUtils.setField(store, "clock", java.time.Clock.systemUTC());
    when(store.admit(any(), any(), anyString(), any())).thenAnswer(call ->
        new RowModelCsvStore.Progress(RowModelCsvStore.Phase.READING,
            new RowModelCsvStore.Claim(call.getArgument(1, RowModelCsvStore.Review.class).scope(),
                call.getArgument(2), UUID.randomUUID(), 1, Instant.MAX, new RowModelCsvStore.Cursor(0, 0, 0)), null, null));
    return store;
  }

  private ObjectNode assess(boolean enabled, ObjectNode basis, JsonNode rows) {
    var store = reading();
    var owner = mock(RowModelGateway.class, CALLS_REAL_METHODS);
    var pins = mock(RowModelPins.class);
    var remote = remote(enabled, store, owner, pins, basis);
    when(owner.csvEvidence(any())).thenAnswer(call -> page(rows, call.getArgument(0)));
    var sent = new ArrayList<ObjectNode>();
    when(owner.attest(any())).thenAnswer(call -> {
      byte[] body = call.getArgument(0);
      sent.add(read(body));
      return ack(body);
    });
    remote.assess(command(basis, 1), basis.get("tenant").asText(), id ->
        assertThat(id).isEqualTo(basis.at("/source/sourceId").asText()));
    verify(owner, times(rows.size())).csvEvidence(any());
    verify(pins, times(2)).model(any(), eq(release), any());
    return (ObjectNode) sent.getFirst().get("model");
  }

  @ParameterizedTest
  @CsvSource({"V1,1", "V1,2", "V2,1", "V2,2", "V3,1", "V3,2"})
  void frozenAssessment(String id, int revision) throws Exception {
    var vector = vector(id);
    var scenario = vector.get("revision" + revision);
    mapping(scenario);
    validate((ObjectNode) scenario.get("model"), true);
    var basis = basis(scenario);
    var rows = vector.get("rawRows");
    if (!id.equals("V3")) {
      assertThatIllegalArgumentException().isThrownBy(() -> validate((ObjectNode) scenario.get("model")));
      assertThatIllegalArgumentException().isThrownBy(() -> assess(false, basis, rows));
    } else assertThat(assess(false, basis, rows)).isEqualTo(scenario.at("/reviewInput/model"));
    var model = assess(true, basis, rows);
    assertThat(model).isEqualTo(scenario.at("/reviewInput/model"));
    assertThat(hash(model.at("/result/rules"))).isEqualTo(scenario.at("/hashes/rulesHash").asText());
    for (String name : List.of("basisHash", "planHash", "profileHash"))
      assertThat(model.at("/result/binding/" + name)).isEqualTo(scenario.at("/hashes/" + name));
  }

  @Test void datasetAndRestrictedAreCheckedIndependentlyOfTechnicalKeys() throws Exception {
    var v = vector("V3");
    var basis = basis(v.get("revision1"));
    var field = (ObjectNode) basis.at("/plan/leaves/1");
    for (boolean enabled : List.of(false, true)) {
      field.put("policyRef", "other");
      assertThatThrownBy(() -> assess(enabled, basis, v.get("rawRows"))).isInstanceOf(SecurityException.class);
      field.put("policyRef", "urn:ouf:csv:access:v1").put("accessReason", "   ");
      assertThatIllegalArgumentException().isThrownBy(() -> assess(enabled, basis, v.get("rawRows")))
          .withMessage("$.plan.leaves[1].accessReason:pattern");
      field.put("accessReason", "Riservata per difetto.");
      var roots = (ObjectNode) basis.at("/plan/roots");
      roots.put("dataset", "urn:other");
      assertThatIllegalArgumentException().isThrownBy(() -> assess(enabled, basis, v.get("rawRows")))
          .withMessage("ROW_EXECUTION_PINS");
      roots.put("dataset", "http://www.w3.org/ns/dcat#Dataset");
    }
  }

  @Test void installedCsvCannotAuthorizeRestrictedOrTechnicalFields() throws Exception {
    var settings = mock(RowModelNegotiation.class);
    when(settings.v2Enabled()).thenReturn(true);
    when(settings.csvLocalKeyEnabled()).thenReturn(true);
    var owner = mock(RowModelGateway.class);
    var source = mock(RowModelNegotiation.Source.class);
    when(settings.check(any())).thenReturn(source);
    var installed = new RowModelRemote(mock(RowModelCatalog.class), owner, settings, mock(RowModelProofs.class), reading());
    var local = basis(vector("V1").get("revision1"));
    var ordinary = basis(vector("V3").get("revision2"));
    assertThatIllegalArgumentException().isThrownBy(() -> installed.assess(command(local, 1), "ente-1", id -> {}))
        .withMessage("$.plan.leaves[0].target:required");
    assertThatThrownBy(() -> installed.assess(command(ordinary, 2), "ente-1", id -> {}))
        .isInstanceOf(SecurityException.class);
    verifyNoInteractions(owner);
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"resume", "disabled", "revoked"})
  void lostReceiptAfterRestart(String mode) throws Exception {
    var v = vector("V2");
    var basis = basis(v.get("revision2"));
    var store = reading();
    var owner = mock(RowModelGateway.class, CALLS_REAL_METHODS);
    var pins = mock(RowModelPins.class);
    var first = remote(true, store, owner, pins, basis);
    when(owner.csvEvidence(any())).thenAnswer(call -> page(v.get("rawRows"), call.getArgument(0)));
    var wait = java.time.Duration.ofHours(3);
    when(store.pause(any(), eq(wait))).thenReturn(wait);
    var pending = new ArrayList<RowModelCsvStore.Delivery>();
    doAnswer(call -> {
      pending.add(new RowModelCsvStore.Delivery(call.getArgument(0), call.getArgument(1), call.getArgument(2), null));
      return null;
    }).when(store).sending(any(), any(), any(), any());
    when(owner.attest(any())).thenThrow(new RowModelGateway.Unavailable(wait))
        .thenAnswer(call -> ack(call.getArgument(0)));
    assertThatThrownBy(() -> first.assess(command(basis, 3), "ente-1", id -> {}))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    var saved = pending.getFirst();
    verify(store).pause(saved.claim(), wait);
    when(store.due(false)).thenReturn(saved);
    var next = remote(!mode.equals("disabled"), store, owner, pins, basis);
    if (mode.equals("resume")) {
      next.deliverPending(actor -> id -> {});
      verify(owner, times(2)).attest(saved.body());
      verify(store).acknowledge(eq(saved.claim()), eq(saved.review()), anyString());
    } else {
      if (mode.equals("disabled"))
        assertThatIllegalArgumentException().isThrownBy(() -> next.deliverPending(actor -> id -> {}));
      else assertThatThrownBy(() -> next.deliverPending(actor -> id -> { throw new SecurityException(); }))
          .isInstanceOf(SecurityException.class);
      verify(owner).attest(any());
      verify(store, never()).acknowledge(any(), any(), any());
    }
    verify(owner, times(3)).csvEvidence(any());
  }

  @TestFactory List<DynamicTest> commonMutations() throws Exception {
    var tests = new ArrayList<DynamicTest>();
    for (var mutation : JSON.readTree(Files.readAllBytes(ROOT.resolve("mutazioni.json")))) {
      String stage = mutation.get("stage").asText();
      if (!Set.of("row-schema", "bundle-schema", "plan", "values", "binding").contains(stage)) continue;
      tests.add(DynamicTest.dynamicTest(mutation.get("id").asText(), () -> {
        var vector = vector(mutation.get("vector").asText());
        for (var op : mutation.get("patch")) {
          String path = op.get("path").asText();
          int slash = path.lastIndexOf('/');
          var parent = vector.at(path.substring(0, slash));
          String key = path.substring(slash + 1);
          if (key.equals("-")) ((ArrayNode) parent).add(op.get("value"));
          else if ("remove".equals(op.get("op").asText())) assertThat(((ObjectNode) parent).remove(key)).isNotNull();
          else if (parent.isArray()) ((ArrayNode) parent).set(Integer.parseInt(key), op.get("value"));
          else ((ObjectNode) parent).set(key, op.get("value"));
        }
        var model = (ObjectNode) vector.at("/revision1/model");
        // D-210 supersedes the shared CSV-130 refusal for an empty local key.
        String expected = "empty".equals(mutation.path("id").asText())
            ? "CSV_ROW_NUMBER_USAGE" : mutation.get("expectedCode").asText();
        switch (stage) {
          case "row-schema", "binding" ->
              assertThatIllegalArgumentException().isThrownBy(() -> validate(model, true)).withMessage(expected);
          case "bundle-schema" -> assertThatIllegalArgumentException()
              .isThrownBy(() -> mapping(vector.get("revision1"))).withMessage(expected);
          case "plan" -> assertThatIllegalArgumentException().isThrownBy(() ->
              assess(true, basis(vector.get("revision1")), vector.get("rawRows"))).withMessage(expected);
          case "values" -> {
            // Only mutate the input of the values phase. Production also checks the frozen frequencies.
            var profile = new RowModelProfile(model, Map.of());
            for (String field : profile.included) {
              var cells = new ArrayList<String>();
              for (var row : vector.get("rawRows")) cells.add(row.get(field).textValue());
              profile.values.put(field, cells);
            }
            var result = new RowModelRules(release.evaluator().second(), profile, read(release.manifest()))
                .evaluate(RowModelAssessmentService.binding(model));
            // The frozen vectors predate partial CSV acceptance: these rows are held alone,
            // and with a held row the remaining ones cannot tell that a component is superfluous.
            if (Set.of("trim-duplicate", "null", "empty-cell", "spaces").contains(mutation.get("id").asText())) {
              assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.PASS);
              return;
            }
            assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.BLOCKED);
            assertThat(result.rules()).filteredOn(rule -> "FAIL".equals(rule.status()))
                .extracting(RowModelAssessmentService.Rule::code).containsExactly(expected);
          }
          default -> throw new AssertionError(stage);
        }
      }));
    }
    return tests;
  }

  private static void mapping(JsonNode revision) throws Exception {
    var schema = read(Files.readAllBytes(ROOT.resolveSibling("ouf.mapping-bundle.v1.csv-key-128.schema.json")));
    RowModelJson.validateCsvShape(schema, revision.get("mapping"), schema);
  }

  @Test void mixedKeyStillValidatesTheRealProperty() throws Exception {
    var v = vector("V2");
    var basis = basis(v.get("revision1"));
    var target = (ObjectNode) basis.at("/plan/leaves/0/target");
    target.put("role", "IDENTITY").put("propertyIri", "urn:fixture:prisma:sigla");
    assertThat(assess(true, basis, v.get("rawRows")).at("/result/status").asText()).isEqualTo("PASS");
    target.put("propertyIri", "urn:missing");
    assertThat(assess(true, basis, v.get("rawRows")).at("/result/status").asText()).isEqualTo("BLOCKED");
  }

  @Test void localComponentsAreRequiredOnlyWithinTheirOwnGroup() throws Exception {
    var v = vector("V2");
    var model = basis(v.get("revision1"));
    var groups = (ArrayNode) model.at("/plan/groups");
    var first = (ObjectNode) groups.get(0);
    first.putArray("key").add("numero");
    var second = first.deepCopy().put("id", "other");
    second.putArray("key").add("zona");
    first.putArray("when").addObject().put("field", "titolo").putArray("in").add("Uno").add("Due");
    groups.add(second);
    var profile = new RowModelProfile(model, Map.of());
    profile.values.put("titolo", List.of("Uno", "Due", "Tre"));
    profile.values.put("numero", Arrays.asList(" 01 ", "02", null));
    profile.values.put("zona", Arrays.asList(null, "", "01"));
    new RowModelV2Checks(profile).groups();
    profile.values.get("numero").set(1, "01");
    new RowModelV2Checks(profile).groups();
  }

  @Test void minimalityIsJudgedOnlyWithoutHeldRows() throws Exception {
    var model = basis(vector("V2").get("revision1"));
    ((ObjectNode) model.at("/source/observed")).put("rowCount", 4);
    var profile = new RowModelProfile(model, Map.of());
    var key = strings(model.at("/plan/groups/0/key"));
    for (String field : profile.included) profile.values.put(field, Collections.nCopies(4, "x"));
    profile.values.put(key.getFirst(), List.of("A", "A", "A", "B"));
    profile.values.put(key.getLast(), List.of("1", "2", "2", "1"));
    new RowModelV2Checks(profile).groups();
    // The held row may be the one that needs both components.
    profile.values.put(key.getFirst(), List.of("A", "B", "C", "A"));
    for (String last : List.of(" ", "1")) {
      profile.values.put(key.getLast(), List.of("1", "1", "1", last));
      new RowModelV2Checks(profile).groups();
    }
    profile.values.put(key.getFirst(), List.of("A", "B", "C", "D"));
    assertThatThrownBy(() -> new RowModelV2Checks(profile).groups())
        .isInstanceOfSatisfying(it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Violation.class,
            failure -> assertThat(failure.code).isEqualTo("KEY_NOT_MINIMAL"));
  }

  @Test void theConditionCanUseOnlyTheNonTechnicalPartOfAMixedKey() throws Exception {
    var model = basis(vector("V2").get("revision1"));
    var groups = (ArrayNode) model.at("/plan/groups");
    var other = ((ObjectNode) groups.get(0)).deepCopy().put("id", "other");
    groups.add(other);
    var key = strings(other.get("key"));
    var discriminator = (ObjectNode) model.at("/plan/leaves/0");
    var field = discriminator.get("field").asText();
    var condition = other.putArray("when").addObject().put("field", field);
    condition.putArray("in").add("A");
    assertThatIllegalArgumentException().isThrownBy(() -> validate(model, true)).withMessage("CSV_LOCAL_KEY_USAGE");
    assertThatIllegalArgumentException().isThrownBy(() -> new RowModelProfile(model, Map.of()))
        .withMessage("GROUP_CONDITION");
    var target = (ObjectNode) discriminator.get("target");
    target.put("propertyIri", model.at("/plan/leaves/2/target/propertyIri").asText());
    assertThatIllegalArgumentException().isThrownBy(() -> validate(model, true)).withMessage("CSV_LOCAL_KEY_INVALID");
    target.put("role", "IDENTITY").put("propertyIri", "urn:test:identity");
    validate(model, true);
    new RowModelProfile(model, Map.of());
    condition.put("field", key.stream().filter(k -> !k.equals(field)).findFirst().orElseThrow());
    assertThatIllegalArgumentException().isThrownBy(() -> validate(model, true)).withMessage("CSV_LOCAL_KEY_USAGE");
  }

  @Test void frozenFileAndHeaderCannotBeSubstituted() throws Exception {
    var v = vector("V2");
    var basis = basis(v.get("revision1"));
    ((ObjectNode) basis.at("/evidence/0")).put("detail", hash(basis));
    assertThatIllegalArgumentException().isThrownBy(() -> assess(true, basis, v.get("rawRows")))
        .withMessage("EVIDENCE_REF");
    var other = basis(v.get("revision1"));
    var leaves = (ArrayNode) other.at("/plan/leaves");
    leaves.add(leaves.remove(0));
    assertThatIllegalArgumentException().isThrownBy(() -> assess(true, other, v.get("rawRows")))
        .withMessage("CSV_LOCAL_KEY_INVALID");
  }
}

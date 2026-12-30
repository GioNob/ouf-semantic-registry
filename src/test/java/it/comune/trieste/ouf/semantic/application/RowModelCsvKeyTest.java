package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Violation;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

class RowModelCsvKeyTest {
  private static final Path ROOT = Path.of("contracts/ouf.csv-key.v1");

  @Test void identicalContract() throws Exception {
    var sha = MessageDigest.getInstance("SHA-256");
    assertThat(HexFormat.of().formatHex(sha.digest(Files.readAllBytes(ROOT.resolve("vectors.json")))))
        .isEqualTo("f76a0d923ab4c401f174d0511732a0878a55acd9ea479436b7047490d0799efd");
    assertThat(HexFormat.of().formatHex(sha.digest(Files.readAllBytes(ROOT.resolve("CONTRATTO.md")))))
        .isEqualTo("e017b275a59fc014f8d7cf89209dacfd6dd3a0f9c5b889ef3cf84894fbee561e");
  }

  static Stream<Arguments> vectors() throws Exception {
    var doc = read(Files.readAllBytes(ROOT.resolve("vectors.json")));
    assertThat(doc.required("cases").size()).isEqualTo(54);
    return StreamSupport.stream(doc.get("cases").spliterator(), false).map(c -> Arguments.of(
        c.required("id").asText(), doc.path("plans").required(c.required("plan").asText()),
        doc.at("/conventions/header"), c));
  }

  private static ObjectNode basis(JsonNode plan, JsonNode header, JsonNode rows, ObjectNode columns) throws Exception {
    var basis = (ObjectNode) RowModelV2Test.vector("casi-riferimento/csv").required("model");
    basis.remove("result");
    basis.set("plan", plan);
    basis.put("revision", plan.has("change") ? 2 : 1);
    var evidence = basis.putArray("evidence");
    evidence.addObject().put("id", "file").put("ref", "table:0").put("kind", "OBSERVED")
        .set("detail", basis.at("/source/observed/fileHash"));
    evidence.addObject().put("id", "attestation").put("ref", "scope").put("kind", "ATTESTED").put("detail", "fixture");
    var projection = (ObjectNode) basis.at("/source/projection");
    projection.set("header", header);
    var fields = projection.putObject("columns");
    var stats = ((ObjectNode) basis.at("/source/observed")).put("rowCount", rows.size()).putObject("columns");
    for (int i = 0; i < header.size(); i++) {
      String field = header.get(i).asText();
      var cells = columns.putArray(field);
      var counts = JSON.createObjectNode();
      int blanks = 0;
      for (var row : rows) {
        String value = row.path(i).textValue();
        cells.add(value);
        if (value == null) blanks++;
        else counts.put(value, counts.path(value).asInt() + 1);
      }
      fields.putObject(field).put("type", "string").put("description", field).put("nullable", blanks > 0);
      stats.putObject(field).put("nullCount", blanks).put("distinctCount", counts.size()).put("frequenciesHash", hash(counts));
    }
    return basis;
  }

  @Test void resumedPagesKeepAbsolutePositionsAndSkipInvalidCellsAndOwners() throws Exception {
    var doc = read(Files.readAllBytes(ROOT.resolve("vectors.json")));
    var rows = JSON.readTree("""
        [["A","x","bad"],["A","y","1"],["A","z","1"],["A","w","2"],["A","w","3"]]
        """);
    var columns = JSON.createObjectNode();
    var plan = doc.at("/plans/same-pair");
    ((ObjectNode) index(plan.get("leaves"), "field").get("Y")).put("reader", "INTEGER_V1");
    var basis = basis(plan, doc.at("/conventions/header"), rows, columns);
    var draft = new RowModelProfile(basis, Map.of());
    var pin = hash(basis.get("source"));
    var first = JSON.createObjectNode().put("profileHash", pin).put("offset", 0).put("nextOffset", 2);
    var last = JSON.createObjectNode().put("profileHash", pin).put("offset", 2).putNull("nextOffset");
    first.putArray("notRecords").add(0);
    last.putArray("notRecords").add(2);
    var prefix = first.putObject("columns");
    var suffix = last.putObject("columns");
    for (String field : draft.included) {
      var cells = columns.get(field);
      prefix.putArray(field).add(cells.get(0)).add(cells.get(1));
      suffix.putArray(field).add(cells.get(2)).add(cells.get(3)).add(cells.get(4));
    }
    var raw = JSON.writeValueAsBytes(first);
    var claim = new RowModelCsvStore.Claim("scope", "pin", UUID.randomUUID(), 2, java.time.Instant.MAX,
        new RowModelCsvStore.Cursor(1, 2, raw.length));
    var store = mock(RowModelCsvStore.class);
    when(store.load(claim, 0)).thenReturn(raw);
    var gateway = mock(RowModelGateway.class, CALLS_REAL_METHODS);
    doReturn(JSON.writeValueAsBytes(last)).when(gateway).csvEvidence(any());
    var data = RowModelCsv.evidence(gateway, JSON.createObjectNode(), pin, draft, () -> {}, store, claim, 3);
    var profile = new RowModelProfile(basis, data);
    assertThat(profile.notRecords.stream().toArray()).containsExactly(0, 2);
    var checks = new RowModelV2Checks(profile);
    var values = new RowModelValues(null, profile, JSON.createObjectNode());
    checks.groups(values);
    assertThat(checks.heldPositions()).containsExactly(3, 4);
    assertThat(values.invalid("Y")).isFalse();
    for (var node : profile.nodes.values()) for (var step : node.path("path"))
      checks.checkKey(node.get("id").asText(), step, strings(step.get("key")), () -> fail("unexpected owner"));
    last.putArray("notRecords").add(1);
    doReturn(JSON.writeValueAsBytes(last)).when(gateway).csvEvidence(any());
    assertThatIllegalArgumentException().isThrownBy(() ->
        RowModelCsv.evidence(gateway, JSON.createObjectNode(), pin, draft, () -> {}, store, claim, 3))
        .withMessage("CSV_PAGE");
  }

  @ParameterizedTest(name = "{0}") @MethodSource("vectors")
  void population(String id, JsonNode plan, JsonNode header, JsonNode input) throws Exception {
    var page = JSON.createObjectNode().put("offset", 0).putNull("nextOffset");
    var columns = page.putObject("columns");
    var basis = basis(plan, header, input.required("rows"), columns);
    page.set("notRecords", input.has("notRecords") ? input.get("notRecords") : JSON.createArrayNode());
    var issues = new ArrayList<String>();
    RowModelV2Checks checks = null;
    try {
      validate(basis, true);
      var draft = new RowModelProfile(basis, Map.of());
      columns.retain(draft.included);
      var pin = hash(basis.get("source"));
      page.put("profileHash", pin);
      var gateway = mock(RowModelGateway.class, CALLS_REAL_METHODS);
      doReturn(JSON.writeValueAsBytes(page)).when(gateway).csvEvidence(any());
      var claim = new RowModelCsvStore.Claim("scope", "pin", UUID.randomUUID(), 1, java.time.Instant.MAX,
          new RowModelCsvStore.Cursor(0, 0, 0));
      var data = RowModelCsv.evidence(gateway, JSON.createObjectNode(), pin, draft, () -> {},
          mock(RowModelCsvStore.class), claim, 512);
      var profile = new RowModelProfile(basis, data);
      checks = new RowModelV2Checks(profile);
      var values = new RowModelValues(null, profile, JSON.createObjectNode());
      checks.groups(values);
      for (String field : profile.included) if (values.invalid(field)) issues.add("TARGET_VALUES_INVALID");
      for (var node : profile.nodes.values()) for (var step : node.path("path")) if (!step.get("key").isEmpty())
        checks.checkKey(node.get("id").asText(), step, strings(step.get("key")), () -> issues.add("NODE_KEY_REPEATED"));
    } catch (ProposalRefusal refusal) {
      issues.add(refusal.reason.name());
    } catch (Violation violation) {
      issues.add(violation.code);
    } catch (IllegalArgumentException invalid) {
      issues.add(invalid.getMessage());
    }
    var expected = input.required("expect");
    var held = checks == null ? List.<Integer>of() : checks.heldPositions();
    boolean allHeld = held.size() == input.get("rows").size() - page.get("notRecords").size();
    String outcome = !issues.isEmpty() ? "REJECT" : allHeld ? "HELD" : "PASS";
    String code = !issues.isEmpty() ? issues.getFirst() : allHeld ? "NO_RECORD_GROUP" : null;
    assertThat(JSON.<JsonNode>valueToTree(held)).isEqualTo(expected.required("held"));
    // The frozen v1 corpus predates D-202. Keep the identity verdict and check each link separately.
    int links = switch (id) {
      case "missing-destination", "optional-reference-empty", "wrong-group-destination",
          "not-data-no-allowance", "held-destination" -> 1;
      case "missing-twice", "missing-across-steps", "missing-across-groups", "incomplete-destination" -> 2;
      default -> 0;
    };
    assertThat(checks == null ? 0 : checks.heldRelations()).isEqualTo(links);
    if ("RECORD_REFERENCE_UNRESOLVED".equals(expected.path("code").textValue())) {
      assertThat(links).isPositive();
      assertThat(issues).isEmpty();
      assertThat(outcome).isEqualTo("PASS");
      assertThat(code).isNull();
      return;
    }
    assertThat(JSON.<JsonNode>valueToTree(issues)).isEqualTo(expected.required("issues"));
    assertThat(outcome).isEqualTo(expected.required("outcome").asText());
    assertThat(code).isEqualTo(expected.required("code").textValue());
  }
}

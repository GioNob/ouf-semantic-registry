package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;

/** Compare the frozen Python projection only after the actual evaluation. */
final class RowModelParity {
  static void inventory() throws Exception {
    var root = Path.of("contracts/ouf.row-model.v2");
    var inventory = read(Files.readAllBytes(root.resolve("impronte.json")));
    assertThat(inventory.size()).isEqualTo(52);
    var namesExpected = new HashSet<>(inventory.properties().stream().map(Map.Entry::getKey).toList());
    var manifest = "csv-130/impronte.json";
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    var raw = Files.readAllBytes(root.resolve(manifest));
    assertThat(HexFormat.of().formatHex(digest.digest(raw)))
        .isEqualTo("57ee5e8d5aec09c7101cbd8caabb33cc6ca0bcbffb425182605c5cfa112adee3");
    namesExpected.add(manifest);
    for (var entry : read(raw).properties()) {
      String name = entry.getKey().endsWith(".schema.json") ? entry.getKey() : "csv-130/" + entry.getKey();
      namesExpected.add(name);
      assertThat("sha256:" + HexFormat.of().formatHex(digest.digest(Files.readAllBytes(root.resolve(name)))))
          .as(name).isEqualTo(entry.getValue().asText());
    }
    try (var files = Files.walk(root)) {
      var names = files.filter(p -> p.toString().endsWith(".json")).map(root::relativize)
          .map(p -> p.toString().replace(java.io.File.separatorChar, '/'))
          .filter(n -> !n.equals("impronte.json")).toList();
      assertThat(names).containsExactlyInAnyOrderElementsOf(namesExpected);
    }
    for (var entry : inventory.properties()) {
      byte[] bytes = Files.readAllBytes(root.resolve(entry.getKey()));
      // Geometry payloads contain binary64 values outside the model hash domain.
      String actual = entry.getKey().equals("geometry-vectors.json")
          ? "sha256:" + HexFormat.of().formatHex(digest.digest(bytes)) : hash(read(bytes));
      assertThat(actual).as(entry.getKey()).isEqualTo(entry.getValue().asText());
    }
  }

  static void compare(String version, String name, JsonNode vector, JsonNode result) {
    var expected = vector.get("expected");
    var basis = vector.get("model");
    var rules = result.get("rules");
    var errors = rules.findValuesAsText("counterexample");
    var deferred = rules.findValuesAsText("obligation");
    var obligations = expected.get("obligations").findValuesAsText("controllo");
    var actual = result.get("status").asText();
    var wanted = expected.get("verification").asText();
    var same = wanted.equals(actual) && strings(expected.get("errors")).equals(errors) && obligations.equals(deferred);
    System.out.printf("PARITY | %s/%s | %s | %s | %s | errors=%d deferred=%d%n",
        version, name, wanted, actual, same ? "=" : "DIFF", errors.size(), deferred.size());
    assertThat(result.has("approval")).isFalse();
    assertThat(actual).isEqualTo(wanted);
    assertThat(errors).isEqualTo(strings(expected.get("errors")));
    assertThat(deferred).isEqualTo(obligations);
    assertThat(result.get("binding")).isEqualTo(basis.at("/result/binding"));
    var projected = new ArrayList<JsonNode>();
    var observed = new ArrayList<JsonNode>();
    for (var rule : basis.at("/result/rules")) if (!rule.path("status").asText().equals("PASS")) projected.add(rule);
    for (var rule : rules) if (!rule.path("status").asText().equals("PASS")) observed.add(rule);
    assertThat(observed).isEqualTo(projected);
    var mapping = expected.get("mapping");
    var plan = basis.get("plan");
    var nodes = index(plan.get("nodes"), "id");
    var maps = index(plan.get("valueMaps"), "valueMapRef");
    assertThat(mapping.size()).isEqualTo(plan.get("leaves").size());
    for (var leaf : plan.get("leaves")) {
      var field = leaf.get("field").asText();
      var entry = mapping.path(field);
      assertThat(entry.get("verdetto")).isEqualTo(leaf.get("verdict"));
      assertThat(entry.get("dataAccessLabel")).isEqualTo(leaf.get("dataAccessLabel"));
      if (!RowModelProfile.include(leaf)) {
        assertThat(entry.path("ruolo").asText()).isEqualTo("escluso");
        continue;
      }
      var role = switch (leaf.at("/target/role").asText()) {
        case "IDENTITY" -> "identita";
        case "PROPERTY" -> "proprieta";
        case "CONCEPT" -> switch (leaf.at("/nativeList/kind").asText()) {
          case "LIST" -> "lista_locale";
          case "CONCEPT" -> "concetto_locale";
          default -> "valore_vocabolario";
        };
        default -> throw new AssertionError(field);
      };
      assertThat(entry.path("ruolo").asText()).isEqualTo(role);
      String reader = role.equals("proprieta") ? switch (leaf.path("reader").asText()) {
        case "IDENTITY" -> "testo";
        case "INTEGER_V1" -> "intero";
        case "DATETIME_ISO_OFFSET_V1" -> "istante";
        case "DECIMAL_DOT_V1" -> "decimale";
        default -> throw new AssertionError(field);
      } : null;
      assertThat(entry.path("lettore").textValue()).isEqualTo(reader);
      if (!"LIST".equals(leaf.at("/nativeList/kind").asText()))
        assertThat(entry.get("iri")).isEqualTo(leaf.at("/target/propertyIri"));
      if (leaf.has("valueMapRef")) {
        var codes = RowModelValues.codes(maps.get(leaf.get("valueMapRef").asText()));
        assertThat(JSON.<JsonNode>valueToTree(codes)).isEqualTo(entry.get("valori"));
      }
      var steps = new ArrayList<JsonNode>();
      for (var node = nodes.get(leaf.at("/target/node").asText()); node != null; node = nodes.get(node.get("parent").asText())) {
        var path = node.get("path");
        for (int i = path.size() - 1; i >= 0; i--) steps.addFirst(path.get(i));
      }
      var path = entry.get("percorso");
      assertThat(steps).hasSize(path.size());
      for (int i = 0; i < steps.size(); i++) {
        assertThat(RowModelRules.inverse(steps.get(i))).isEqualTo(path.get(i).get("inverso").asBoolean());
        assertThat(steps.get(i).get("propertyIri")).isEqualTo(path.get(i).get("proprieta"));
        assertThat(steps.get(i).get("classIri")).isEqualTo(path.get(i).get("classe"));
      }
    }
  }
}

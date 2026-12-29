package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelAssessmentService.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.RowModelProfile.include;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Violation;
import java.util.*;

final class RowModelRules {
  record Obligation(String code, String owner, String phase, String text) {}
  static final List<Obligation> BASE = List.of(
      new Obligation("KEY_COMPLETENESS_UNIQUENESS", "INGESTION", "LOT", "Unicità e completezza effettive delle chiavi"),
      new Obligation("VALUE_COVERAGE", "INGESTION", "LOT", "Frequenze, sentinelle e copertura dei valori"),
      new Obligation("INSTANCE_CARDINALITY", "INGESTION", "LOT", "Cardinalità e condizioni sulle istanze"),
      new Obligation("GRAPH_RECONCILIATION", "UDP", "GRAPH", "Referenti, identità e triple nel grafo del lotto"));

  private final RowModelIndex index;
  private final RowModelProfile profile;
  private final RowModelValues values;
  private final RowModelV2Checks checks;
  private final Map<String, Set<String>> owners = new HashMap<>();
  private final Map<String, List<String>> fieldsByOwner = new HashMap<>();
  private final Map<String, Identity> identities = new HashMap<>();
  private final Set<Rule> rules = new LinkedHashSet<>();
  private record Identity(String type, List<String> keyTypes) {}

  RowModelRules(RowModelIndex index, RowModelProfile profile, JsonNode manifest) {
    this.index = index;
    this.profile = profile;
    this.values = new RowModelValues(index, profile, manifest);
    this.checks = new RowModelV2Checks(profile);
    profile.leaves.forEach((field, leaf) -> {
      if (include(leaf)) fieldsByOwner.computeIfAbsent(leaf.at("/target/node").asText(),
          ignored -> new ArrayList<>()).add(field);
    });
  }

  // A semantic PASS concerns the model. Onboarding decides which rows may enter.
  List<Integer> heldPositions() { return checks.heldPositions(); }

  Result evaluate(Binding binding) {
    var proofs = profile.leaves.values().stream().flatMap(leaf -> strings(leaf.get("evidenceRefs")).stream())
        .distinct().filter(id -> profile.kind(id).equals(profile.schema ? "DECLARED" : "OBSERVED")).toList();
    require(!proofs.isEmpty(), "SOURCE_EVIDENCE_MISSING");
    if (profile.v2) check("GROUP_PARTITION", "ROW", List.of(), proofs, () -> checks.groups(values));
    var roots = profile.plan.get("roots");
    String record = roots.get("record").asText();
    check("RECORD_CLASS", "ROW", List.of(), proofs, () -> {
      index.checkClass(record);
      var classes = new TreeSet<String>();
      for (var group : profile.groups.values()) if (include(group)) {
        String type = group.get("classIri").asText();
        index.recordClass(type, record);
        classes.add(type);
      }
      owners.put("record", classes);
    });
    if (fieldsByOwner.containsKey("dataset") || profile.nodes.values().stream()
        .anyMatch(node -> node.get("parent").asText().equals("dataset"))) {
      String dataset = roots.get("dataset").asText();
      check("DATASET_CLASS", "MODEL", List.of(), proofs, () -> {
        if (!profile.knownDataset) index.checkClass(dataset);
        owners.put("dataset", Set.of(dataset));
      });
    }
    int number = 0;
    for (String id : profile.order) node(id, ++number);
    profile.leaves.forEach(this::leaf);
    if (profile.schema) obligations();
    boolean failed = rules.stream().anyMatch(rule -> rule.status().equals("FAIL") && rule.severity().equals("ERROR"));
    return new Result(AssessmentRules.rowModelStatus(profile.schema, failed), binding, List.copyOf(rules));
  }

  private void node(String id, int number) {
    var node = profile.nodes.get(id);
    var types = owners.get(node.get("parent").asText());
    var proofs = strings(node.get("evidenceRefs"));
    var fields = fields(id);
    int position = 0;
    for (var step : node.get("path")) {
      var subjects = types;
      String next = step.get("classIri").asText();
      int stepNumber = ++position;
      boolean valid = check("NODE_" + number + "_STEP_" + stepNumber, "MODEL", fields, proofs, () -> {
        if (subjects == null) throw new Violation("PARENT_UNPROVEN", id);
        for (String subject : subjects) index.step(step.get("propertyIri").asText(), subject, next, inverse(step));
        if (step.has("recordGroup")) {
          var group = profile.groups.get(step.get("recordGroup").asText());
          index.recordClass(group.get("classIri").asText(), next);
        }
        if (profile.v2 && !profile.schema && !step.get("key").isEmpty()) {
          var key = strings(step.get("key"));
          checks.checkKey(id, step, key, () -> {
            // Report one-based document positions, even if parent resolution reordered the nodes.
            int nodeIndex = List.copyOf(profile.nodes.keySet()).indexOf(id) + 1;
            var columns = key.stream().map(k -> profile.header.indexOf(k) + 1).toList();
            rules.add(new Rule("NODE_KEY_REPEATED", "FAIL", "ERROR", "SEMANTIC", "VALUES", List.of(), null,
                "NODE_" + nodeIndex + "_STEP_" + stepNumber + " COLUMNS " + columns, null));
          });
        }
        if (step.has("identityScope")) identity(node, step, proofs);
      });
      if (!valid) return;
      types = Set.of(next);
    }
    owners.put(id, types);
  }

  private void identity(JsonNode node, JsonNode step, List<String> proofs) {
    String scope = step.get("identityScope").asText();
    var key = step.get("key");
    if (proofs.stream().noneMatch(id -> profile.kind(id).equals("ATTESTED")))
      throw new Violation("IDENTITY_UNATTESTED", scope);
    // CSV record references have already been checked against their declared group in the profile.
    // Linked identities can share the scope name with records without sharing their role.
    boolean csv = profile.v2 && !profile.schema;
    if (!csv || !step.has("recordGroup")) {
      var signature = new Identity(step.get("classIri").asText(), profile.signature(strings(key)));
      var previous = identities.putIfAbsent(scope, signature);
      if (previous != null && !previous.equals(signature)) throw new Violation("IDENTITY_SCOPE", scope);
    }
    if (profile.v2 && profile.schema) for (var group : profile.groups.values()) {
      if (!scope.equals(group.path("scope").textValue())) continue;
      if (!group.path("id").equals(step.get("recordGroup"))) throw new Violation("IDENTITY_SCOPE", scope);
    }
    while (node != null) {
      for (var prior : node.get("path")) {
        if (prior == step) break;
        if ((!csv || prior.has("recordGroup") == step.has("recordGroup"))
            && scope.equals(prior.path("identityScope").asText()) && key.equals(prior.get("key")))
          throw new Violation("IDENTITY_CYCLE", scope);
      }
      node = profile.nodes.get(node.get("parent").asText());
    }
  }

  private void leaf(String field, JsonNode leaf) {
    var fields = List.of(field);
    var proofs = strings(leaf.get("evidenceRefs"));
    if (!include(leaf)) {
      pass("EXCLUSION_REASON", "FIELDS", fields, proofs);
      return;
    }
    var target = leaf.get("target");
    String name = target.get("node").asText();
    var subjects = owners.get(name);
    boolean owner = check("TARGET_OWNER", "FIELDS", fields, proofs, () -> {
      if (subjects == null) throw new Violation("OWNER_UNPROVEN", name);
      String role = target.get("role").asText();
      boolean identity = role.equals("IDENTITY") || profile.localKey && RowModelLocalKey.technical(leaf);
      if (profile.keys.contains(field) != identity
          || identity && !name.equals("record")
          || name.equals("dataset") != role.equals("METADATA")) throw new Violation("TARGET_ROLE", field);
    });
    boolean terminal = owner && !(profile.localKey && RowModelLocalKey.technical(leaf));
    boolean map = leaf.has("valueMapRef");
    String phase = map ? "VALUES" : "FIELDS";
    var errors = values.errors(field, leaf, terminal ? subjects : null);
    values.geometryErrors(field).forEach((code, rows) -> rules.add(
        new Rule(code, "FAIL", "WARNING", "SEMANTIC", "VALUES", fields, null,
            "Geometria non valida in " + rows.cardinality() + " righe. Posizioni "
                + rows.stream().limit(16).map(i -> i + 1).boxed().toList()
                + (rows.cardinality() > 16 ? " (prime 16)" : ""), null)));
    for (var error : errors) fail(error, phase, fields);
    if (terminal && errors.isEmpty() && profile.typed.containsKey(field))
      pass("CSV_READER_PROVEN", "VALUES", fields, proofs);
    if (terminal && errors.isEmpty()) pass(map ? "VOCABULARY_MEMBERSHIP" : "TERMINAL_RANGE", phase, fields, proofs);
  }

  private void obligations() {
    var deferred = profile.evidence.keySet().stream().filter(id -> profile.kind(id).equals("DEFERRED")).toList();
    require(!deferred.isEmpty(), "LOT_EVIDENCE_MISSING");
    for (var item : BASE) defer(item, List.of(), deferred);
    for (var entry : profile.nodes.entrySet()) {
      var node = entry.getValue();
      if (profile.arrays.get(node.get("portion").asText()).isEmpty()) continue;
      var path = node.get("path");
      var last = path.get(path.size() - 1);
      String text = last.get("key").isEmpty()
          ? "Conservare ogni occorrenza. Per riconciliarla occorre una chiave attestata."
          : "Verificare completezza e unicità della chiave nell'ambito dichiarato.";
      defer(new Obligation("KEEP_OCCURRENCES", "UDP", "GRAPH", text), fields(entry.getKey()), deferred);
    }
  }

  private List<String> fields(String id) { return List.copyOf(fieldsByOwner.getOrDefault(id, List.of())); }
  static boolean inverse(JsonNode item) { return "INVERSE".equals(item.get("direction").asText()); }

  private boolean check(String code, String phase, List<String> fields, List<String> proofs, Runnable verify) {
    try {
      verify.run();
      pass(code, phase, fields, proofs);
      return true;
    } catch (Violation failure) {
      fail(failure, phase, fields);
      return false;
    }
  }

  private void fail(Violation failure, String phase, List<String> fields) {
    rules.add(new Rule(failure.code, "FAIL", "ERROR", "SEMANTIC", phase, fields, null, failure.getMessage(), null));
  }

  private void pass(String code, String phase, List<String> fields, List<String> proofs) {
    rules.add(new Rule(code, "PASS", "INFO", "SEMANTIC", phase, fields, proofs, null, null));
  }

  private void defer(Obligation item, List<String> fields, List<String> proofs) {
    rules.add(new Rule(item.code(), "DEFERRED", "ERROR", item.owner(), item.phase(), fields, proofs, null, item.text()));
  }
}

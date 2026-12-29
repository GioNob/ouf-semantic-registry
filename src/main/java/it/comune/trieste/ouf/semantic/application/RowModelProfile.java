package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ProposalRefusal.Reason.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Cross-field invariants. A malformed document is distinct from a well-formed rejected plan. */
final class RowModelProfile {
  final boolean schema, v2, localKey, numbered;
  boolean knownDataset;
  Map<String,CsvReaderBinding.Selection> typed = Map.of();

  void verifyReaders(CsvReaderProofs proofs, Map<String,CsvReaderBinding.Selection> selections) {
    for (var selection : selections.values()) {
      var cells = values.get(selection.field());
      require(cells != null && cells.size() == rowCount, CsvReaderProofs.MISMATCH);
      proofs.verify(selection.ordinal(), cells);
    }
    typed = selections;
  }
  final long rowCount;
  final BitSet notRecords;
  final List<String> header;
  final Set<String> included = new HashSet<>();
  final JsonNode plan;
  final Map<String, String> pointRanges = new HashMap<>();
  final Map<String, JsonNode> evidence, nodes, groups, leaves, maps;
  final Map<String, JsonNode> columns = new LinkedHashMap<>();
  final Map<String, List<String>> values = new HashMap<>();
  final Map<String, Set<String>> arrays = new HashMap<>();
  final List<String> order = new ArrayList<>();
  final Set<String> keys = new HashSet<>();
  final Map<String, List<String>> groupKeys = new HashMap<>();
  final Set<String> mandatory = new HashSet<>();

  RowModelProfile(JsonNode model, Map<String, List<String>> csvColumns) {
    this(model, new RowModelCsv.Evidence(csvColumns, new BitSet()));
  }

  RowModelProfile(JsonNode model, RowModelCsv.Evidence csv) {
    var csvColumns = csv.columns();
    notRecords = csv.notRecords();
    var source = model.get("source");
    v2 = V2.equals(model.path("contract").asText());
    rowCount = source.at("/observed/rowCount").asLong();
    var projection = source.get("projection");
    header = strings(projection.path("header"));
    schema = source.path("mode").asText().equals("SCHEMA");
    if (v2) require(source.at("/unitProfileRef/unitRef").asText().startsWith(schema ? "collection:" : "table:"),
        "UNIT_MODE");
    if (schema) {
      require(csvColumns.isEmpty(), "SCHEMA_INSTANCES");
      walk(projection.get("document"), "", true, Set.of());
      require(mandatory.containsAll(strings(projection.get("key"))), "API_KEY");
    } else {
      csv(projection, source.get("observed"), csvColumns);
    }
    plan = model.get("plan");
    localKey = v2 && RowModelLocalKey.present(plan);
    evidence = index(model.get("evidence"), "id");
    nodes = index(plan.get("nodes"), "id");
    groups = index(plan.get("groups"), "id");
    leaves = index(plan.get("leaves"), "field");
    maps = index(plan.get("valueMaps"), "valueMapRef");
    proposal(columns.keySet().equals(leaves.keySet()), LEAF_COVERAGE);
    Set<String> used = new HashSet<>();
    leaves.forEach((field, leaf) -> {
      if (include(leaf)) included.add(field);
      if (leaf.has("valueMapRef")) used.add(leaf.get("valueMapRef").asText());
    });
    require(used.equals(maps.keySet()), "MAP_REFERENCE");
    numbered = numberedCsv(model);
    if (numbered) checkNumberedRows();
    if (v2 && !schema && !localKey && RowModelLocalKey.governed(model))
      for (var group : groups.values()) if (include(group))
        proposal(included.containsAll(strings(group.path("key"))), CSV_LOCAL_KEY_USAGE);
    groups(projection.path("key"), included);
    nodes(included);
    leaves.forEach(this::leaf);
    if (v2) {
      columns.values().forEach(RowModelV2Checks::scalar);
      new RowModelV2Checks(this).leaves(model);
    }
    if (plan.has("change")) {
      var change = plan.get("change");
      var recheck = strings(change.get("recheck"));
      require(change.get("previousRevision").asInt() < model.get("revision").asInt()
          && recheck.containsAll(strings(change.get("fields"))) && columns.keySet().containsAll(recheck), "REVIEW_SCOPE");
      for (var pair : change.get("newCollisions")) require(columns.keySet().containsAll(strings(pair)), "COLLISION_REF");
    }
  }

  private void walk(JsonNode node, String path, boolean required, Set<String> scope) {
    arrays.put(path, scope);
    boolean present = required && !node.get("nullable").asBoolean();
    String type = node.get("type").asText();
    switch (type) {
      case "object" -> {
        var fields = node.get("properties");
        var names = new HashSet<>(strings(node.get("required")));
        require(names.stream().allMatch(fields::has), "UNKNOWN_REQUIRED");
        fields.properties().forEach(entry -> {
          String key = entry.getKey();
          String pointer = path + "/" + key.replace("~", "~0").replace("/", "~1");
          walk(entry.getValue(), pointer, present && names.contains(key), scope);
        });
      }
      case "array" -> {
        require(node.path("maxItems").asLong(Long.MAX_VALUE) >= node.get("minItems").asLong(), "ARRAY_BOUNDS");
        var nested = new HashSet<>(scope);
        nested.add(path);
        walk(node.get("items"), path + "/*", false, Set.copyOf(nested));
      }
      default -> {
        columns.put(path, node);
        if (present) mandatory.add(path);
        for (var value : node.path("enum")) {
          boolean valid = switch (type) {
            case "string" -> value.isTextual();
            case "boolean" -> value.isBoolean();
            default -> value.isIntegralNumber() || v2 && type.equals("number") && value.isObject();
          };
          require(valid || value.isNull() && node.get("nullable").asBoolean(), "ENUM_TYPE");
        }
      }
    }
  }

  private void csv(JsonNode projection, JsonNode observed, Map<String, List<String>> csvColumns) {
    require(!projection.get("delimiter").equals(projection.get("quote")), "CSV_DIALECT");
    projection.get("columns").properties().forEach(item -> columns.put(item.getKey(), item.getValue()));
    if (v2) {
      require("UTF-8".equals(projection.path("encoding").asText())
          && Set.of(",", ";").contains(projection.path("delimiter").asText())
          && "\"".equals(projection.path("quote").asText()), "CSV_DIALECT");
      RowModelLimits.CONTRACT.check(rowCount, columns.size());
    }
    var stats = observed.get("columns");
    require((!v2 || projection.path("header").size() == columns.size())
        && columns.keySet().equals(new HashSet<>(header))
        && stats.size() == columns.size() && columns.keySet().stream().allMatch(stats::has)
        && columns.keySet().containsAll(csvColumns.keySet()), "CSV_HEADER");
    arrays.put("", Set.of());
    for (String field : columns.keySet()) {
      arrays.put(field, Set.of());
      mandatory.add(field);
      var counts = stats.get(field);
      long rows = observed.get("rowCount").asLong();
      long remaining = rows - counts.get("nullCount").asLong();
      long distinct = counts.get("distinctCount").asLong();
      require(distinct <= remaining && (remaining == 0) == (distinct == 0), "CSV_COUNTS");
      if (!csvColumns.containsKey(field)) continue;
      var cells = new ArrayList<>(csvColumns.get(field));
      require(cells.size() == rows, "CSV_COUNTS");
      var frequencies = new HashMap<String, Integer>();
      int nonNull = 0;
      for (String value : cells) if (value != null) {
        frequencies.merge(value, 1, Integer::sum);
        nonNull++;
      }
      require(nonNull == remaining && distinct == frequencies.size()
          && hash(JSON.valueToTree(frequencies)).equals(counts.get("frequenciesHash").asText()), "CSV_FREQUENCIES");
      values.put(field, cells);
    }
  }

  static boolean include(JsonNode row) { return row.path("action").asText().equals("INCLUDE"); }

  static boolean numberedCsv(JsonNode model) {
    if (!V2.equals(model.path("contract").textValue()) || !"CSV".equals(model.at("/source/mode").textValue()))
      return false;
    boolean keyed = false, unkeyed = false;
    for (var group : model.at("/plan/groups")) if (include(group)) {
      var key = group.path("key");
      if (key.isArray() && key.isEmpty()) unkeyed = true;
      else keyed = true;
    }
    proposal(!keyed || !unkeyed, CSV_ROW_NUMBER_MIXED);
    return unkeyed;
  }

  private void checkNumberedRows() {
    for (var group : groups.values()) if (include(group))
      proposal("LOT".equals(group.path("scope").textValue()), CSV_ROW_NUMBER_USAGE);
    for (var leaf : leaves.values()) if (include(leaf) && "record".equals(leaf.at("/target/node").textValue()))
      proposal(!RowModelLocalKey.technical(leaf) && !"IDENTITY".equals(leaf.at("/target/role").textValue()),
          CSV_ROW_NUMBER_USAGE);
    for (var node : nodes.values()) for (var step : node.path("path"))
      proposal(!step.has("recordGroup"), CSV_ROW_NUMBER_USAGE);
    proposal(leaves.values().stream().anyMatch(RowModelLocalKey::recordProperty), CSV_RECORD_PROPERTY_REQUIRED);
  }

  String kind(String id) { return evidence.get(id).get("kind").asText(); }

  private void proofs(JsonNode row) {
    for (String ref : strings(row.get("evidenceRefs"))) {
      require(evidence.containsKey(ref), "EVIDENCE_REF");
      require(!kind(ref).equals("DEFERRED"), "PENDING_EVIDENCE");
    }
  }

  private void groups(JsonNode declared, Set<String> included) {
    proposal(groups.values().stream().anyMatch(RowModelProfile::include), NO_RECORD_GROUP);
    int defaults = 0;
    for (var group : groups.values()) {
      if (v2 && !include(group)) proposal(!group.path("reason").asText().isBlank(), "EXCLUSION_REASON", GROUP_REASON);
      var key = strings(group.path("key"));
      if (!schema && !numbered && include(group)) proposal(!key.isEmpty(), RECORD_KEY);
      proposal(mandatory.containsAll(key) && included.containsAll(key), RECORD_KEY);
      if (include(group)) groupKeys.put(group.get("id").asText(), key);
      if (v2 && schema && !localKey && include(group) && key.size() > 1)
        for (String field : key)
          proposal(columns.get(field).path("enum").size() != 1, "KEY_NOT_MINIMAL", KEY_UNIQUENESS_OR_MINIMALITY);
      if (schema && include(group) && !declared.isEmpty())
        proposal(declared.equals(group.get("key")), "DECLARED_KEY_ORDER", RECORD_KEY);
      keys.addAll(key);
      if (group.get("when").isEmpty()) defaults++;
    }
    proposal(defaults <= 1, DUPLICATE_DEFAULT);
    for (var group : groups.values()) for (var condition : group.get("when")) {
      String field = condition.get("field").asText();
      proposal(columns.containsKey(field) && arrays.get(field).isEmpty(), GROUP_CONDITION);
      if (keys.contains(field)) {
        var target = leaves.get(field).path("target");
        proposal(v2 && !schema && "record".equals(target.path("node").textValue())
            && "IDENTITY".equals(target.path("role").textValue()), GROUP_CONDITION);
      }
      var enumeration = columns.get(field).path("enum");
      if (!enumeration.isEmpty())
        proposal(strings(enumeration).containsAll(strings(condition.get("in"))), "GROUP_ENUM", GROUP_CONDITION);
    }
  }

  // Resolve structural parents in path order, including intermediates without a node name.
  private record LinkRole(String direction, String property, List<String> key, String scope, String target) {}

  private static final class Roles {
    private final Map<LinkRole, Roles> children = new HashMap<>();

    Roles child(JsonNode step, List<String> key, String scope) {
      var role = new LinkRole(step.path("direction").asText(), step.path("propertyIri").asText(), key,
          scope, step.path("recordGroup").textValue());
      proposal(!key.isEmpty() || !children.containsKey(role), NODE_SCOPE);
      return children.computeIfAbsent(role, ignored -> new Roles());
    }
  }

  private void nodes(Set<String> included) {
    var roots = plan.get("roots");
    var resolved = new HashSet<String>();
    var roles = new HashMap<String, Roles>();
    for (String name : nodes.keySet()) {
      proposal(!roots.has(name), ROOT_SHADOW);
      var chain = new LinkedHashSet<String>();
      String parent = name;
      while (!roots.has(parent) && !resolved.contains(parent)) {
        proposal(nodes.containsKey(parent), UNKNOWN_PARENT);
        proposal(chain.add(parent), NODE_CYCLE);
        parent = nodes.get(parent).get("parent").asText();
      }
      for (String id : chain.reversed()) {
        var node = nodes.get(id);
        proofs(node);
        String portion = node.get("portion").asText();
        proposal(arrays.containsKey(portion), NODE_PORTION);
        var ancestor = nodes.get(node.get("parent").asText());
        if (ancestor != null) {
          String base = ancestor.get("portion").asText();
          proposal(base.equals(portion) || portion.startsWith(base + "/"), NODE_SCOPE);
        }
        var role = v2 && !schema ? roles.computeIfAbsent(node.get("parent").asText(), ignored -> new Roles()) : null;
        for (var step : node.get("path")) {
          var key = strings(step.get("key"));
          proposal(included.containsAll(key), NODE_KEY);
          for (String field : key) proposal(arrays.get(portion).containsAll(arrays.get(field)), KEY_SCOPE);
          if (v2) {
            for (String field : key) {
              var component = leaves.get(field);
              proposal(!RowGeometry.declared(component) && !component.has("constructor")
                  && !component.has("transformations")
                  && !component.has("valueMapRef") && !component.has("nativeList"), "IDENTITY_INPUT", NODE_KEY);
            }
          }
          String scope = step.path("identityScope").textValue();
          if (step.has("recordGroup")) {
            var target = groups.get(step.get("recordGroup").asText());
            if (v2) proposal(target != null && target.path("classIri").equals(step.get("classIri"))
                && (!step.has("identityScope") || step.get("identityScope").equals(target.get("scope")))
                && (!new HashSet<>(key).equals(new HashSet<>(strings(target.path("key"))))
                    || key.equals(strings(target.path("key")))), "RECORD_GROUP_IDENTITY", RECORD_GROUP_REF);
            proposal(target != null && include(target) && signature(key).equals(signature(strings(target.get("key")))),
                RECORD_GROUP_REF);
            scope = target.path("scope").textValue();
          }
          if (role != null) role = role.child(step, key, scope);
        }
        if (role != null) roles.put(id, role);
        order.add(id);
        resolved.add(id);
      }
    }
  }

  List<String> signature(List<String> key) {
    return key.stream().map(field -> columns.get(field).get("type").asText()).toList();
  }

  private void leaf(String field, JsonNode leaf) {
    proofs(leaf);
    if (v2 && !include(leaf)) proposal(!leaf.path("reason").asText().isBlank(), "EXCLUSION_REASON", LEAF_COVERAGE);
    for (String dep : strings(leaf.get("dependsOn"))) {
      proposal(columns.containsKey(dep) && !field.equals(dep), "DEPENDENCY_REF", INPUT_DEPENDENCY);
      proposal(arrays.get(field).containsAll(arrays.get(dep)), "ARRAY_DEPENDENCY", INPUT_DEPENDENCY);
    }
    if (include(leaf)) owner(field, leaf.get("target"));
    for (var choice : leaf.get("alternatives")) owner(field, choice.get("target"));
  }

  private void owner(String field, JsonNode target) {
    String name = target.get("node").asText();
    var node = nodes.get(name);
    proposal(node != null || plan.get("roots").has(name), "UNKNOWN_TARGET", UNKNOWN_PARENT);
    if (node != null) {
      String portion = node.get("portion").asText();
      proposal(arrays.get(field).containsAll(arrays.get(portion)), "TARGET_SCOPE", NODE_SCOPE);
      if (v2 && schema && !portion.isEmpty())
        proposal(field.equals(portion) || field.startsWith(portion + "/"), "TARGET_PORTION", NODE_PORTION);
    }
  }
}

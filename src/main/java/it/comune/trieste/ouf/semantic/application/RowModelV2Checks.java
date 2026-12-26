package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ProposalRefusal.Reason.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.RowModelProfile.include;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Violation;
import java.math.BigDecimal;
import java.util.*;

final class RowModelV2Checks {
  static final String LIST_IDENTIFIER = "http://purl.org/dc/terms/identifier";
  // Only the frozen v2 "liste" basis may use the old placeholder.
  private static final String LEGACY_LIST_BASIS = "sha256:0b714b49db8d60e99f0d06e871b0e038d2d18ce7c604651ffdc7451ce0bb6535";
  private static final Set<String> LIMITS = Set.of("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf");

  static BigDecimal exact(JsonNode token) {
    if (token.isIntegralNumber()) return BigDecimal.valueOf(token.longValue());
    require(token.path("decimal").isTextual(), "DECIMAL_TYPE");
    var number = new BigDecimal(token.get("decimal").textValue());
    require(number.precision() <= 38 && number.scale() <= 18 && (number.scale() > 0
        || number.abs().compareTo(BigDecimal.valueOf(9007199254740991L)) > 0), "DECIMAL_RANGE");
    return number;
  }

  static void scalar(JsonNode column) {
    boolean number = column.path("type").asText().equals("number");
    var limits = new HashMap<String, BigDecimal>();
    for (var entry : column.path("constraints").properties()) {
      require(!entry.getValue().isObject() || number && LIMITS.contains(entry.getKey()), "DECIMAL_CONSTRAINT");
      if (number && LIMITS.contains(entry.getKey())) limits.put(entry.getKey(), exact(entry.getValue()));
    }
    if (!number) return;
    var step = limits.get("multipleOf");
    require(step == null || step.signum() > 0, "DECIMAL_STEP");
    for (var lo : List.of("minimum", "exclusiveMinimum")) for (var hi : List.of("maximum", "exclusiveMaximum"))
      if (limits.containsKey(lo) && limits.containsKey(hi)) {
        int cmp = limits.get(lo).compareTo(limits.get(hi));
        require(cmp < 0 || cmp == 0 && lo.equals("minimum") && hi.equals("maximum"), "DECIMAL_BOUNDS");
      }
    var seen = new TreeSet<BigDecimal>();
    for (var token : column.path("enum")) if (!token.isNull()) {
      var value = exact(token);
      require(seen.add(value), "DECIMAL_DUPLICATE");
      limits.forEach((name, bound) -> {
        int cmp = value.compareTo(bound);
        require(switch (name) {
          case "minimum" -> cmp >= 0;
          case "maximum" -> cmp <= 0;
          case "exclusiveMinimum" -> cmp > 0;
          case "exclusiveMaximum" -> cmp < 0;
          default -> value.remainder(bound).signum() == 0;
        }, "DECIMAL_ENUM");
      });
    }
  }

  private final RowModelProfile profile;
  private BitSet represented = new BitSet();
  // Later occurrences of a record key: their values are checked, their nodes are counted once.
  private final BitSet repeatedRows = new BitSet();
  // Rows that cannot enter, as far as Semantic can tell. Only Onboarding decides.
  private final BitSet held = new BitSet();
  private final Set<List<Object>> missingDestinations = new HashSet<>();
  private final Map<String, Object[]> converted = new HashMap<>();
  private final Map<String, Set<List<Object>>> destinations = new HashMap<>();
  RowModelV2Checks(RowModelProfile profile) { this.profile = profile; }

  int heldRows() { return held.cardinality(); }

  private boolean text(String field) { return profile.columns.get(field).path("type").asText().equals("string"); }

  private void dependency(String field, String input, List<String> deps) {
    proposal(deps.contains(input) && profile.arrays.get(field).equals(profile.arrays.get(input)), INPUT_DEPENDENCY);
  }

  void leaves(JsonNode model) {
    profile.leaves.forEach(this::leaf);
    // Keep dependency and attestation errors for the historical negative examples.
    for (var leaf : profile.leaves.values()) {
      if (!include(leaf) || !"LIST".equals(leaf.at("/nativeList/kind").textValue())
          || LIST_IDENTIFIER.equals(leaf.at("/target/propertyIri").textValue())) continue;
      ObjectNode basis = model.deepCopy();
      basis.remove("result");
      proposal(LEGACY_LIST_BASIS.equals(hash(basis)), LIST_TARGET);
    }
    // Known here, before a reservation: a repeated request then gets the same answer.
    if (!profile.schema) profile.groups.values().forEach(this::conditions);
  }

  private void leaf(String field, JsonNode leaf) {
    if (!include(leaf)) return;
    var deps = strings(leaf.get("dependsOn"));
    for (String dep : deps) proposal(include(profile.leaves.get(dep)), EXCLUDED_DEPENDENCY);
    if (leaf.has("nativeList")) {
      var list = leaf.get("nativeList");
      proposal(text(field) && leaf.path("verdict").asText().equals("FIT"), LIST_TYPE);
      if (list.has("listField")) {
        String input = list.get("listField").asText();
        proposal(deps.contains(input) && profile.arrays.get(field).equals(profile.arrays.get(input)), LIST_DEPENDENCY);
        proposal("LIST".equals(profile.leaves.get(input).at("/nativeList/kind").asText()), LIST_DEPENDENCY);
      } else {
        String term = leaf.at("/target/propertyIri").asText();
        proposal(deps.isEmpty() && !profile.schema && (LIST_IDENTIFIER.equals(term)
            || "urn:ns:dcterms:identifier".equals(term)), LIST_TARGET);
        if (list.has("scope")) {
          require(strings(leaf.get("evidenceRefs")).stream().anyMatch(id -> profile.kind(id).equals("ATTESTED")),
              "LIST_ATTESTATION");
        }
      }
    }
    if (leaf.has("transformations")) proposal(text(field), TRANSFORM_TYPE);
    if (leaf.has("constructor")) {
      var constructor = leaf.get("constructor");
      boolean point = "POINT_FROM_LAT_LON_V1".equals(constructor.path("constructorId").asText());
      var seen = new HashSet<String>();
      var roles = new HashSet<String>();
      for (var arg : constructor.get("inputs")) {
        String input = arg.get("fieldName").asText();
        if (!input.equals(field)) dependency(field, input, deps);
        proposal(seen.add(input) && (point ? !profile.columns.get(input).path("type").asText().equals("boolean")
            : text(input)), INPUT_DEPENDENCY);
        roles.add(arg.path("role").asText());
      }
      proposal(seen.contains(field) && (!point || roles.equals(Set.of("lat", "lon"))), INPUT_DEPENDENCY);
    }
    if (indexed(leaf)) {
      var rule = leaf.at("/codelist/rule");
      var target = indexedV2(leaf) ? rule.get("target") : rule;
      require(field.equals(rule.path("field").textValue())
          && target.path("node").equals(leaf.at("/target/node"))
          && target.path("propertyIri").equals(leaf.at("/target/propertyIri"))
          && rule.path("valueMapRef").equals(leaf.path("valueMapRef"))
          && "FORWARD".equals(leaf.at("/target/direction").textValue())
          && !leaf.has("constructor") && !leaf.has("transformations"), "CODELIST_TARGET");
      if (indexedV2(leaf))
        require(rule.get("dependsOn").equals(leaf.get("dependsOn")), "CODELIST_DEPENDENCY");
      else CodelistEvidenceReader.dependencies(rule, deps);
      for (var input : deps) {
        dependency(field, input, deps);
        require(text(input) && !RowModelLocalKey.technical(profile.leaves.get(input)), "CODELIST_DEPENDENCY");
      }
      return;
    }
    if (leaf.has("codelist")) {
      var list = leaf.get("codelist");
      String id = list.get("evidenceRef").asText();
      boolean pair = "PAIR".equals(list.path("criterion").textValue());
      String kind = profile.schema ? (pair ? "ATTESTED" : "DECLARED") : "OBSERVED";
      require(text(field) && list.get("propertyIri").equals(leaf.at("/target/propertyIri"))
          && strings(leaf.get("evidenceRefs")).contains(id) && profile.kind(id).equals(kind), "CODELIST_PIN");
      proposal(list.has("descriptionField") == pair, PAIR_FIELD);
      if (list.has("descriptionField")) {
        String input = list.get("descriptionField").asText();
        dependency(field, input, deps);
        proposal(text(input), PAIR_FIELD);
      }
    }
  }

  private Map<String, Set<String>> conditions(JsonNode group) {
    var tests = new HashMap<String, Set<String>>();
    for (var when : group.get("when")) {
      String field = when.get("field").asText();
      proposal(include(profile.leaves.get(field)), EXCLUDED_CONDITION);
      var values = new HashSet<>(strings(when.get("in")));
      if (tests.containsKey(field)) values.retainAll(tests.get(field));
      proposal(!values.isEmpty(), "GROUP_EMPTY", GROUP_CONDITION);
      tests.put(field, values);
    }
    return tests;
  }

  // Standalone partition checks have no pinned vocabulary or node assessment.
  void groups() { groups(null); }

  // A residual group is selected only when no explicit conjunction matched.
  void groups(RowModelValues readers) {
    var conditions = new LinkedHashMap<String, Map<String, Set<String>>>();
    String fallback = null;
    var dimensions = new TreeSet<String>();
    for (var item : profile.groups.entrySet()) {
      var tests = conditions(item.getValue());
      dimensions.addAll(tests.keySet());
      if (tests.isEmpty()) fallback = item.getKey();
      else conditions.put(item.getKey(), tests);
    }
    if (!profile.schema) {
      csvGroups(conditions, fallback, readers);
      return;
    }
    // Count disjoint rectangles in the product of closed domains without enumerating records.
    var domains = new HashMap<String, Integer>();
    for (String field : dimensions) {
      var column = profile.columns.get(field);
      var enumeration = column.path("enum");
      var values = new HashSet<String>();
      if (enumeration.isEmpty()) {
        for (var test : conditions.values()) values.addAll(test.getOrDefault(field, Set.of()));
      } else for (var value : enumeration) if (!value.isNull()) values.add(value.asText());
      domains.put(field, values.size() + (enumeration.isEmpty() || !profile.mandatory.contains(field) ? 1 : 0));
    }
    var covered = java.math.BigInteger.ZERO;
    var previous = new ArrayList<Map<String, Set<String>>>();
    for (var test : conditions.values()) {
      for (var other : previous) if (test.keySet().stream().noneMatch(k -> other.containsKey(k)
          && Collections.disjoint(test.get(k), other.get(k)))) throw new Violation("GROUP_OVERLAP", "when");
      previous.add(test);
      covered = covered.add(volume(domains, test));
    }
    if (fallback == null && !covered.equals(volume(domains, Map.of()))) throw new Violation("GROUP_GAP", "when");
  }

  private java.math.BigInteger volume(Map<String, Integer> domains, Map<String, Set<String>> test) {
    var result = java.math.BigInteger.ONE;
    for (String field : domains.keySet()) result = result.multiply(java.math.BigInteger.valueOf(
        test.containsKey(field) ? test.get(field).size() : domains.get(field)));
    return result;
  }

  // One assessment covers one publication. Only records participate here, never linked nodes.
  private record Part(String reader, Object value) {}

  private static final class Population {
    final Map<List<Part>, Integer> firstRows = new HashMap<>();
    final Set<String> fields = new HashSet<>();
    // A group with data to cite in a minimality failure for each composite width.
    final Map<Integer, String> composite = new LinkedHashMap<>();
  }

  private void csvGroups(Map<String, Map<String, Set<String>>> tests, String fallback, RowModelValues values) {
    if (!profile.values.keySet().containsAll(profile.included)) throw new Violation("VALUE_EVIDENCE_MISSING", "CSV");
    var includedRows = new BitSet();
    var populations = new LinkedHashMap<String, Population>();
    var byGroup = new HashMap<String, Population>();
    profile.groups.forEach((group, definition) -> {
      var key = profile.groupKeys.get(group);
      if (key == null || key.isEmpty()) return;
      var population = populations.computeIfAbsent(definition.get("scope").asText(), ignored -> new Population());
      population.fields.addAll(key);
      byGroup.put(group, population);
    });
    var columns = keyColumns();
    String incompleteGroup = null, incompleteNode = null;
    boolean gap = false;
    for (int i = 0; i < profile.rowCount; i++) {
      int row = i;
      String group = null;
      for (var entry : tests.entrySet()) if (entry.getValue().entrySet().stream()
          .allMatch(e -> e.getValue().contains(profile.values.get(e.getKey()).get(row)))) {
        if (group != null) throw new Violation("GROUP_OVERLAP", "when");
        group = entry.getKey();
      }
      if (group == null) group = fallback;
      // An unreadable row arrives without any cell, so no group can claim it.
      boolean empty = profile.included.stream().allMatch(field -> blank(field, row));
      if (empty) held.set(row);
      if (group == null) {
        gap = true;
        held.set(row);
        continue;
      }
      var key = profile.groupKeys.get(group);
      if (key == null) continue; // An approved exclusion is not a held row.
      String node = incompleteNode(row);
      if (!key.isEmpty()) {
        if (key.stream().anyMatch(field -> blank(field, row))) {
          if (incompleteGroup == null) incompleteGroup = group;
          held.set(row);
          continue;
        }
        recordKey(byGroup.get(group), group, key, row, node == null, includedRows);
      } else if (empty) continue;
      if (node != null) {
        if (incompleteNode == null) incompleteNode = node;
        held.set(row);
        continue;
      }
      includedRows.set(row);
    }
    if (includedRows.isEmpty()) {
      if (gap) throw new Violation("GROUP_GAP", "when");
      if (incompleteGroup != null) throw new Violation("KEY_COMPLETENESS_UNIQUENESS", incompleteGroup);
      if (incompleteNode != null) throw new Violation("NODE_KEY_INCOMPLETE", incompleteNode);
      if (profile.localKey) throw new Violation("GROUP_PARTITION", "CSV");
    }
    if (values != null) prepare(values, includedRows, columns);
    // The held row may be the one that needs every component.
    if (held.isEmpty()) for (var population : populations.values()) {
      if (values != null && population.fields.stream().anyMatch(values::invalid)) continue;
      population.composite.forEach((width, group) -> minimal(group, width, population.firstRows.keySet()));
    }
    represented = includedRows;
  }

  private boolean blank(String field, int row) {
    String cell = profile.values.get(field).get(row);
    return cell == null || RowModelValues.trim(cell).isEmpty();
  }

  private void recordKey(Population population, String group, List<String> key, int row,
                         boolean completeNode, BitSet includedRows) {
    var identity = new ArrayList<Part>(key.size());
    for (String field : key) {
      var cell = profile.values.get(field).get(row);
      var leaf = profile.leaves.get(field);
      var reader = leaf.get("reader").asText();
      var value = leaf.has("valueMapRef") ? RowModelValues.trim(cell) : RowModelValues.keyPart(cell, reader);
      // Conversion still checks the row. A failed reading cannot identify an object by its spelling.
      if (value == null) return;
      identity.add(new Part(reader, value));
    }
    // References still select a group and check the reader tags against that group separately.
    var index = destinations.get(group);
    if (completeNode && index != null) index.add(identity.stream().map(Part::value).toList());
    if (key.size() > 1) population.composite.putIfAbsent(key.size(), group);
    var first = population.firstRows.putIfAbsent(identity, row);
    if (first != null) {
      held.set(first);
      held.set(row);
      if (includedRows.get(first)) repeatedRows.set(row);
      else population.firstRows.put(identity, row);
    }
  }

  // The first linked node this row cannot identify. An absent optional node is not a defect.
  private String incompleteNode(int row) {
    for (var node : profile.nodes.entrySet()) for (var step : node.getValue().get("path")) {
      var key = step.get("key");
      int missing = 0;
      for (var field : key) if (blank(field.asText(), row)) missing++;
      boolean optional = step.get("optionalKey").asBoolean() && !step.has("recordGroup");
      if (missing > 0 && !(optional && missing == key.size())) return node.getKey();
    }
    return null;
  }

  // The CSV partition uses the source spelling, the keys their reading.
  // Only referenced groups need an index of their destinations.
  private Set<String> keyColumns() {
    var columns = new HashSet<String>();
    for (var node : profile.nodes.values()) for (var step : node.get("path")) {
      columns.addAll(strings(step.get("key")));
      if (step.has("recordGroup")) {
        String target = step.get("recordGroup").asText();
        destinations.computeIfAbsent(target, ignored -> new HashSet<>());
        columns.addAll(profile.groupKeys.get(target));
      }
    }
    return columns;
  }

  private void prepare(RowModelValues values, BitSet rows, Set<String> columns) {
    values.select(rows);
    for (String field : profile.included) {
      var parts = values.convertCsv(field, rows, columns.contains(field));
      if (parts != null) converted.put(field, parts);
    }
    converted.keySet().removeIf(values::invalid);
  }

  private List<Object> tuple(List<String> key, int row) {
    var parts = new ArrayList<Object>(key.size());
    for (String field : key) parts.add(converted.get(field)[row]);
    return parts;
  }

  // One set per path step, scoped to this assessment. All pages have already been replayed.
  void checkKey(String id, JsonNode step, List<String> key, Runnable onRepeated) {
    if (!profile.values.keySet().containsAll(key)) throw new Violation("VALUE_EVIDENCE_MISSING", id);
    if (represented.isEmpty() || !converted.keySet().containsAll(key)) return;
    String target = step.path("recordGroup").textValue();
    if (target != null) {
      var names = profile.groupKeys.get(target);
      if (!converted.keySet().containsAll(names)) return;
      // UDP tags each component with the reader, even for equal lexical results.
      for (int i = 0; i < key.size(); i++)
        if (!profile.leaves.get(key.get(i)).get("reader").equals(profile.leaves.get(names.get(i)).get("reader")))
          throw new Violation("RECORD_REFERENCE_UNRESOLVED", target);
    }
    var seen = HashSet.<List<Object>>newHashSet(target == null ? represented.cardinality() : 0);
    boolean repeated = false;
    int allowance = heldRows();
    for (int row = represented.nextSetBit(0); row >= 0; row = represented.nextSetBit(row + 1)) {
      var tuple = tuple(key, row);
      if (target != null) {
        // A held row is one record: it explains one missing destination of the whole file.
        if (!destinations.getOrDefault(target, Set.of()).contains(tuple)
            && missingDestinations.add(List.of(target, tuple)) && missingDestinations.size() > allowance)
          throw new Violation("RECORD_REFERENCE_UNRESOLVED", target);
      } else if (!repeated && !repeatedRows.get(row) && !tuple.contains(null) && !seen.add(tuple)) {
        onRepeated.run();
        repeated = true;
      }
    }
  }

  // Remove one position at a time from every key of this width in the scope.
  private static void minimal(String group, int width, Set<List<Part>> tuples) {
    for (int omitted = 0; omitted < width; omitted++) {
      var reduced = new HashSet<List<Part>>();
      boolean needed = false;
      for (var tuple : tuples) {
        if (tuple.size() != width) continue;
        var projection = new ArrayList<>(tuple);
        projection.remove(omitted);
        // A shorter key already in use in this scope also prevents the deletion.
        if (tuples.contains(projection) || !reduced.add(projection)) {
          needed = true;
          break;
        }
      }
      if (!needed) throw new Violation("KEY_NOT_MINIMAL", group);
    }
  }
}

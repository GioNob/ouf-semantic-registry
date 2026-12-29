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
  // The first row number is a unique owner token even across different scopes.
  private int[] owners;
  // Rows that cannot enter, as far as Semantic can tell. Only Onboarding decides.
  private final BitSet held = new BitSet();
  private final Map<String, Set<Tuple>> missingDestinations = new HashMap<>();
  private int missingCount;
  private final Map<String, Object[]> converted = new HashMap<>();
  private final Map<String, Set<Tuple>> destinations = new HashMap<>();
  RowModelV2Checks(RowModelProfile profile) { this.profile = profile; }

  List<Integer> heldPositions() { return held.stream().boxed().toList(); }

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
    if (RowGeometry.declared(leaf)) {
      proposal(!profile.schema && text(field), TRANSFORM_TYPE);
      proposal(!profile.keys.contains(field), "IDENTITY_INPUT", RECORD_KEY);
    }
    var deps = strings(leaf.get("dependsOn"));
    for (String dep : deps) {
      proposal(include(profile.leaves.get(dep)), EXCLUDED_DEPENDENCY);
      proposal(!RowGeometry.declared(profile.leaves.get(dep)), INPUT_DEPENDENCY);
    }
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
      proposal(!RowGeometry.declared(profile.leaves.get(field)), GROUP_CONDITION);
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

  // keyPart returns comparable scalars, including decimals with trailing zeros stripped.
  private record Part(String reader, Object value) implements Comparable<Part> {
    @SuppressWarnings("unchecked")
    public int compareTo(Part other) {
      int tag = reader.compareTo(other.reader);
      if (tag != 0) return tag;
      int type = value.getClass().getName().compareTo(other.value.getClass().getName());
      if (type != 0) return type;
      return ((Comparable<Object>) value).compareTo(other.value);
    }
  }

  // HashMap can order even a whole population in a single collision bucket.
  private record Tuple(List<Part> parts) implements Comparable<Tuple> {
    public int compareTo(Tuple other) {
      int width = Integer.compare(parts.size(), other.parts.size());
      if (width != 0) return width;
      for (int i = 0; i < parts.size(); i++) {
        int cmp = parts.get(i).compareTo(other.parts.get(i));
        if (cmp != 0) return cmp;
      }
      return 0;
    }
  }

  // One record population per scope. Each linked step has its own owner index.
  private record Origin(int row, String group) {}
  private static final class Population {
    final Map<Tuple, Origin> identities = new HashMap<>();
    final Map<String, List<String>> keys = new LinkedHashMap<>();
    boolean hasHeldRows;
  }

  private void csvGroups(Map<String, Map<String, Set<String>>> tests, String fallback, RowModelValues values) {
    if (!profile.values.keySet().containsAll(profile.included)) throw new Violation("VALUE_EVIDENCE_MISSING", "CSV");
    var includedRows = new BitSet();
    if (!profile.numbered) owners = new int[Math.toIntExact(profile.rowCount)];
    var populations = new LinkedHashMap<String, Population>();
    var byGroup = new HashMap<String, Population>();
    profile.groups.forEach((group, definition) -> {
      var key = profile.groupKeys.get(group);
      if (key == null) return;
      var population = populations.computeIfAbsent(definition.get("scope").asText(), ignored -> new Population());
      byGroup.put(group, population);
    });
    var columns = keyColumns();
    var geometries = profile.included.stream().filter(f -> RowGeometry.declared(profile.leaves.get(f))).toList();
    String incompleteGroup = null, incompleteNode = null;
    boolean gap = false, unattributed = false;
    for (int i = 0; i < profile.rowCount; i++) {
      if (profile.notRecords.get(i)) continue;
      int row = i;
      String group = null;
      for (var entry : tests.entrySet()) if (matches(entry.getValue(), row)) {
        if (group != null) throw new Violation("GROUP_OVERLAP", "when");
        group = entry.getKey();
      }
      if (group == null) group = fallback;
      // An unreadable row arrives without any cell, so no group can claim it.
      boolean empty = profile.included.stream().allMatch(field -> blank(field, row));
      if (empty) {
        held.set(row);
        unattributed = true;
      }
      if (group == null) {
        gap = true;
        held.set(row);
        continue;
      }
      var key = profile.groupKeys.get(group);
      if (key == null) continue; // An approved exclusion is not a held row.
      var population = byGroup.get(group);
      if (values != null && !geometries.isEmpty() && values.invalidGeometry(geometries, row)) {
        held.set(row);
        population.hasHeldRows = true;
        continue;
      }
      String node = incompleteNode(row);
      if (!profile.numbered) {
        owners[row] = row;
        if (key.stream().anyMatch(field -> blank(field, row))) {
          if (incompleteGroup == null) incompleteGroup = group;
          population.hasHeldRows = true;
          held.set(row);
          continue;
        }
        recordKey(population, group, key, row, node == null);
      } else if (empty) continue;
      if (node != null) {
        if (incompleteNode == null) incompleteNode = node;
        population.hasHeldRows = true;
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
    if (!gap && !unattributed) for (var population : populations.values()) {
      if (population.hasHeldRows) continue;
      if (values != null && population.keys.values().stream().flatMap(List::stream).anyMatch(values::invalid)) continue;
      minimal(population);
    }
    represented = includedRows;
  }

  private boolean blank(String field, int row) {
    String cell = profile.values.get(field).get(row);
    return cell == null || RowModelValues.trim(cell).isEmpty();
  }

  private boolean matches(Map<String, Set<String>> test, int row) {
    for (var condition : test.entrySet())
      if (!condition.getValue().contains(profile.values.get(condition.getKey()).get(row))) return false;
    return true;
  }

  private void recordKey(Population population, String group, List<String> key, int row,
                         boolean completeNode) {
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
    population.keys.putIfAbsent(group, key);
    var index = destinations.get(group);
    var tuple = new Tuple(identity);
    if (completeNode && index != null) index.add(tuple);
    var first = population.identities.putIfAbsent(tuple, new Origin(row, group));
    if (first != null) {
      owners[row] = first.row;
      population.hasHeldRows = true;
      held.set(first.row);
      held.set(row);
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
      var parts = values.convertCsv(field, rows, columns.contains(field), held);
      if (parts != null) converted.put(field, parts);
    }
    if (profile.numbered) rows.andNot(held);
    else converted.keySet().removeIf(values::invalid);
  }

  private Tuple tuple(List<String> key, int row) {
    var parts = new ArrayList<Part>(key.size());
    for (String field : key) {
      var value = converted.get(field)[row];
      if (value == null) return null;
      parts.add(new Part(profile.leaves.get(field).get("reader").asText(), value));
    }
    return new Tuple(parts);
  }

  // One owner index per path step, scoped to this assessment.
  void checkKey(String id, JsonNode step, List<String> key, Runnable onRepeated) {
    if (!profile.values.keySet().containsAll(key)) throw new Violation("VALUE_EVIDENCE_MISSING", id);
    if (represented.isEmpty() || !converted.keySet().containsAll(key)) return;
    String target = step.path("recordGroup").textValue();
    if (profile.numbered && target == null) {
      var path = profile.nodes.get(id).get("path");
      if (step == path.get(path.size() - 1)) contradictions(id, key);
      return;
    }
    if (target != null) {
      var names = profile.groupKeys.get(target);
      if (!converted.keySet().containsAll(names)) return;
      // UDP tags each component with the reader, even for equal lexical results.
      for (int i = 0; i < key.size(); i++)
        if (!profile.leaves.get(key.get(i)).get("reader").equals(profile.leaves.get(names.get(i)).get("reader")))
          throw new Violation("RECORD_REFERENCE_UNRESOLVED", target);
    }
    var seen = new HashMap<Tuple, Integer>();
    int allowance = heldRows();
    for (int row = represented.nextSetBit(0); row >= 0; row = represented.nextSetBit(row + 1)) {
      var tuple = tuple(key, row);
      if (target != null) {
        // A held row is one record: it explains one missing destination of the whole file.
        if (!destinations.getOrDefault(target, Set.of()).contains(tuple)
            && missingDestinations.computeIfAbsent(target, ignored -> new HashSet<>()).add(tuple)
            && ++missingCount > allowance)
          throw new Violation("RECORD_REFERENCE_UNRESOLVED", target);
      } else if (tuple != null) {
        var owner = seen.putIfAbsent(tuple, owners[row]);
        if (owner != null && owner != owners[row]) {
          onRepeated.run();
          return;
        }
      }
    }
  }

  // Every node sees the original complete rows, including conflicts found for other nodes.
  private void contradictions(String id, List<String> key) {
    var leaves = profile.leaves.values().stream()
        .filter(leaf -> include(leaf) && id.equals(leaf.at("/target/node").asText())).toList();
    if (leaves.isEmpty()) return;
    var first = new HashMap<Tuple, Integer>();
    // Keep only the position for unique keys. Materialize the first copy on its first repeat.
    var originals = new HashMap<Tuple, List<Object>>();
    var conflicts = new HashSet<Tuple>();
    for (int row = represented.nextSetBit(0); row >= 0; row = represented.nextSetBit(row + 1)) {
      var identity = tuple(key, row);
      if (identity == null || conflicts.contains(identity)) continue;
      var previous = first.putIfAbsent(identity, row);
      if (previous == null) continue;
      var original = originals.computeIfAbsent(identity, ignored -> content(leaves, previous));
      if (!original.equals(content(leaves, row))) {
        conflicts.add(identity);
        originals.remove(identity);
      }
    }
    if (conflicts.isEmpty()) return;
    // Include earlier matching copies too, without retaining a list of rows per key.
    for (int row = represented.nextSetBit(0); row >= 0; row = represented.nextSetBit(row + 1))
      if (conflicts.contains(tuple(key, row))) held.set(row);
  }

  private List<Object> content(List<JsonNode> leaves, int row) {
    var values = new ArrayList<Object>(leaves.size());
    for (var leaf : leaves) {
      String raw = profile.values.get(leaf.get("field").asText()).get(row);
      if (leaf.has("constructor")) {
        for (var input : leaf.at("/constructor/inputs"))
          values.add(RowModelValues.published(profile.values.get(input.get("fieldName").asText()).get(row), input));
      } else if (leaf.has("codelist") || leaf.has("valueMapRef") || leaf.has("nativeList")
          || leaf.path("reader").asText().startsWith("VALUE_MAP_")) {
        values.add(raw);
        for (var dep : leaf.path("dependsOn")) values.add(profile.values.get(dep.asText()).get(row));
      } else values.add(RowModelValues.published(raw, leaf));
    }
    return values;
  }

  // Remove the same field from every composite that uses it. Single keys stay intact.
  private static void minimal(Population population) {
    var tested = new HashSet<String>();
    for (var entry : population.keys.entrySet()) {
      if (entry.getValue().size() < 2) continue;
      for (var field : entry.getValue())
        if (tested.add(field) && removable(population, field))
          throw new Violation("KEY_NOT_MINIMAL", entry.getKey());
    }
  }

  private static boolean removable(Population population, String field) {
    var positions = new HashMap<String, Integer>();
    population.keys.forEach((group, key) -> {
      if (key.size() > 1 && key.contains(field)) positions.put(group, key.indexOf(field));
    });
    var reduced = new HashSet<Tuple>();
    for (var entry : population.identities.entrySet()) {
      var tuple = entry.getKey();
      var position = positions.get(entry.getValue().group);
      if (position != null) {
        var parts = new ArrayList<>(tuple.parts);
        parts.remove(position.intValue());
        tuple = new Tuple(parts);
      }
      if (!reduced.add(tuple)) return false;
    }
    return true;
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.RowModelRules.inverse;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.DataType.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.ibm.icu.lang.UCharacter;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Subject;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Violation;
import it.comune.trieste.ouf.semantic.application.TableDiscovery.DataType;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.regex.Pattern;

final class RowModelValues {
  private static final Pattern WHOLE = Pattern.compile("[+-]?[0-9]+");
  private static final Pattern GROUPED = Pattern.compile("[+-]?[0-9]{1,3}(?:\\.[0-9]{3})*+");
  private static final Pattern DOT = Pattern.compile("[+-]?[0-9]+(?:\\.[0-9]+)?");
  private static final String MINUTES = "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}";
  private static final Pattern OFFSET = Pattern.compile(MINUTES
      + "(?::[0-9]{2}(?:\\.[0-9]{1,9})?)?(?:Z|[+-][0-9]{2}:[0-9]{2})");
  private static final Pattern ROME = Pattern.compile(MINUTES + "(?::[0-9]{2})?");
  private static final ZoneId ROME_ZONE = ZoneId.of("Europe/Rome");
  private static final DateTimeFormatter DMY = dateFormat("dd/MM/uuuu"), DMY_DASH = dateFormat("dd-MM-uuuu");

  private static DateTimeFormatter dateFormat(String pattern) {
    return DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
  }
  private static final Map<String, Pattern> DECIMALS = Map.of(
      "DECIMAL_COMMA_V1", Pattern.compile("[+-]?[0-9]+(?:,[0-9]+)?"),
      "DECIMAL_GROUP_DOT_COMMA_V1", Pattern.compile(GROUPED + "(?:,[0-9]+)?"),
      "DECIMAL_GROUP_COMMA_DOT_V1", Pattern.compile("[+-]?[0-9]{1,3}(?:,[0-9]{3})*+(?:\\.[0-9]+)?"));

  private final RowModelIndex index;
  private final RowModelProfile profile;
  private final Map<String, Map<String, String>> mappings = new HashMap<>();
  private final Map<String, BitSet> badRows = new HashMap<>();
  private final Map<String, Set<String>> pointErrors = new HashMap<>();
  private final Map<String, Map<String, BitSet>> geometryErrors = new HashMap<>();
  private BitSet selected;

  RowModelValues(RowModelIndex index, RowModelProfile profile, JsonNode manifest) {
    this.index = index;
    this.profile = profile;
    var published = RowModelJson.index(manifest.path("valueMaps"), "valueMapRef");
    long total = 0;
    for (var entry : profile.maps.entrySet()) {
      var map = entry.getValue();
      if ("INDEX_REF".equals(map.at("/definition/kind").textValue())) {
        require(profile.leaves.values().stream().filter(l -> entry.getKey().equals(l.path("valueMapRef").textValue()))
            .allMatch(RowModelJson::indexed), "CODELIST_REFERENCE");
        continue;
      }
      var codes = codes(map);
      total += canonical(map.get("definition")).getBytes(StandardCharsets.UTF_8).length;
      require(map.equals(published.get(entry.getKey())), "MAP_PIN");
      mappings.put(entry.getKey(), codes);
    }
    require(total <= 1048576, "MAP_BUNDLE");
  }

  static Map<String, String> codes(JsonNode map) {
    var definition = map.get("definition");
    require(map.get("targetVocabulary").equals(definition.get("targetVocabulary")), "MAP_VOCABULARY");
    String canonical = canonical(definition);
    int bytes = canonical.getBytes(StandardCharsets.UTF_8).length;
    require(bytes <= 786432, "MAP_SIZE");
    require(SemanticReadService.definitionSha256(canonical).equals(map.get("definitionSha256").asText()), "MAP_DIGEST");
    var codes = new LinkedHashMap<String, String>();
    String last = null;
    for (var item : definition.get("entries")) {
      String code = item.get("code").asText();
      require((last == null || last.compareTo(code) < 0) && code.equals(trim(code)), "MAP_CODES");
      codes.put(code, item.get("concept").asText());
      last = code;
    }
    return codes;
  }

  /** The rows that can enter. Without a choice every row counts. */
  void select(BitSet rows) { selected = rows; }

  // Exclude the whole row before it can collide with a usable identity or linked node.
  boolean invalidGeometry(List<String> fields, int row) {
    boolean invalid = false;
    for (String field : fields) {
      var reading = RowGeometry.read(profile.values.get(field).get(row), profile.leaves.get(field));
      if (reading.error() != null) {
        geometryErrors.computeIfAbsent(field, ignored -> new LinkedHashMap<>())
            .computeIfAbsent(reading.error(), ignored -> new BitSet()).set(row);
        invalid = true;
      }
    }
    return invalid;
  }

  Map<String, BitSet> geometryErrors(String field) { return geometryErrors.getOrDefault(field, Map.of()); }

  // Only key columns need to survive the validation pass. Empty cells have no key part.
  Object[] convertCsv(String field, BitSet rows, boolean key, BitSet held) {
    var leaf = profile.leaves.get(field);
    String reader = leaf.get("reader").asText();
    if (RowGeometry.declared(leaf)) return null; // Already checked before grouping identities.
    if (indexed(leaf)) {
      proposal(!key, "IDENTITY_INPUT", ProposalRefusal.Reason.NODE_KEY);
      return null;
    }
    var type = output(reader);
    var codes = mappings.get(leaf.path("valueMapRef").textValue());
    if (type == UNKNOWN && codes == null) return null; // verify reports TRANSFORM_UNSUPPORTED
    if (leaf.has("constructor")) {
      inputs(field, leaf.get("constructor"), rows);
      return null;
    }
    var cells = profile.values.get(field);
    var selection = profile.typed.get(field);
    boolean partial = selection != null && selection.partial(), evidence = false;
    var parts = key ? new Object[cells.size()] : null;
    boolean enumeration = codes != null && index.enumeration(leaf.at("/target/propertyIri").asText());
    boolean nodeProperty = profile.numbered && !key && profile.nodes.containsKey(leaf.at("/target/node").asText())
        && codes == null && !leaf.has("nativeList") && !leaf.has("valueMapRef");
    for (int row = rows.nextSetBit(0); row >= 0; row = rows.nextSetBit(row + 1)) {
      String raw = cells.get(row);
      if (raw == null || trim(raw).isEmpty()) continue;
      Object value = codes != null ? codes.get(trim(raw))
          : key ? keyPart(raw, reader) : scalar(transform(raw, leaf), type, reader);
      // An unreadable key cannot identify this row. An unreadable scalar publishes absence.
      if (value == null) {
        if (enumeration || key && profile.numbered) held.set(row);
        else if (!partial && !nodeProperty) reject(field, row);
        continue;
      }
      evidence = true; // only a cell that was read proves the format
      if (key) parts[row] = value;
    }
    if (selection != null && !evidence) throw new Violation("VALUE_EVIDENCE_MISSING", field);
    return parts;
  }

  private void reject(String field, int row) {
    badRows.computeIfAbsent(field, ignored -> new BitSet()).set(row + 1);
  }

  boolean invalid(String field) { return badRows.containsKey(field); }

  private Violation conversionError(String field, boolean incompatible) {
    String rows = badRows.get(field).stream().boxed().toList().toString();
    // Keep the published combined diagnosis when both the range and the cells are incompatible.
    String message = incompatible ? "Classe, percorso o valori incompatibili nelle righe indicate."
        : "Valore non convertibile.";
    String code = profile.leaves.get(field).has("valueMapRef") ? "VALUE_COVERAGE" : "TARGET_VALUES_INVALID";
    return new Violation(code, field + " " + rows + ": " + message);
  }

  private void inputs(String field, JsonNode constructor, BitSet rows) {
    boolean point = constructor.get("constructorId").asText().equals("POINT_FROM_LAT_LON_V1");
    for (int row = rows.nextSetBit(0); row >= 0; row = rows.nextSetBit(row + 1)) {
      int present = 0;
      for (var input : constructor.get("inputs")) {
        String name = input.get("fieldName").asText();
        String raw = profile.values.get(name).get(row);
        if (raw == null || trim(raw).isEmpty()) continue;
        present++;
        String reader = input.get("reader").asText();
        Object value = scalar(raw, output(reader), reader);
        if (value == null) reject(name, row);
        else if (point && outside((BigDecimal) value, input))
          pointErrors.computeIfAbsent(field, ignored -> new LinkedHashSet<>()).add("POINT_COORDINATE");
      }
      if (point && present != 2)
        pointErrors.computeIfAbsent(field, ignored -> new LinkedHashSet<>()).add("POINT_INCOMPLETE");
    }
  }

  private static boolean outside(BigDecimal value, JsonNode input) {
    int bound = input.get("role").asText().equals("lat") ? 90 : 180;
    return value.abs().compareTo(BigDecimal.valueOf(bound)) > 0;
  }

  // CSV findings belong to the input field even when its target cannot be checked.
  List<Violation> errors(String field, JsonNode leaf, Set<String> types) {
    var errors = new ArrayList<Violation>();
    boolean incompatible = false;
    if (types != null) {
      try {
        verify(field, leaf, types);
      } catch (Violation failure) {
        incompatible = invalid(field) && failure.code.equals("RANGE_TYPE_INCOMPATIBLE");
        if (!incompatible) errors.add(failure);
      }
    }
    if (invalid(field)) errors.add(conversionError(field, incompatible));
    for (String code : pointErrors.getOrDefault(field, Set.of())) errors.add(new Violation(code, field));
    return errors;
  }

  private void verify(String field, JsonNode leaf, Set<String> types) {
    var column = profile.columns.get(field);
    var target = leaf.get("target");
    String property = target.get("propertyIri").asText();
    String role = target.get("role").asText();
    boolean constant = profile.knownDataset && role.equals("METADATA");
    var subjects = types.stream().map(typeIri -> new Subject(typeIri, constant)).toList();
    String reader = leaf.get("reader").asText();
    String type = column.get("type").asText();
    if (invalid(field) && (leaf.has("valueMapRef") || leaf.has("constructor") || leaf.has("nativeList"))) return;
    String format = column.path("format").asText();
    if (indexed(leaf)) {
      var targetRule = leaf.at("/codelist/rule");
      if (indexedV2(leaf)) targetRule = targetRule.get("target");
      for (var owner : subjects) index.controlled(property, owner, targetRule.get("rangeIri").asText());
      return;
    }
    if (profile.schema) reader(field, type, format, reader);
    else if (!profile.v2 || !RowGeometry.declared(leaf)) {
      var values = profile.values.getOrDefault(field, List.of());
      if (AssessmentRules.missingValues(values.stream().filter(value -> present(value, reader)).count()))
        throw new Violation("VALUE_EVIDENCE_MISSING", field);
    }
    if (leaf.has("nativeList")) {
      if (leaf.get("nativeList").has("listField")) {
        for (var owner : subjects) index.nativeConcept(property, owner);
        if (!profile.schema) {
          var lists = profile.values.get(leaf.at("/nativeList/listField").asText());
          for (int i = 0; i < profile.rowCount; i++) if ((selected == null || selected.get(i))
              && present(profile.values.get(field).get(i), "CODE") && (lists == null || !present(lists.get(i), "CODE"))) throw new Violation("LIST_MISSING", field);
        }
      }
      return;
    }
    if (reader.equals("VALUE_MAP_V1") || reader.equals("VALUE_MAP_V2")) {
      vocabulary(field, leaf.get("valueMapRef").asText(), property, subjects, inverse(target));
      return;
    }
    if (role.equals("CONCEPT") || role.equals("RELATIONSHIP"))
      throw new Violation("OBJECT_RESOLUTION_REQUIRED", field);
    if (leaf.has("constructor")) {
      var ranges = new TreeSet<String>();
      for (var owner : subjects) ranges.addAll(index.literal(property, owner, inverse(target)));
      construct(field, leaf, ranges);
      return;
    }
    var ranges = new LinkedHashSet<Set<String>>();
    for (var owner : subjects) ranges.addAll(index.literalGroups(property, owner, inverse(target)));
    DataType actual = output(reader);
    if (profile.v2 && actual == GEOMETRY) {
      if (!RowGeometry.compatible(ranges)) throw new Violation("RANGE_TYPE_INCOMPATIBLE", field);
      return;
    }
    if (actual == UNKNOWN || actual == GEOMETRY) throw new Violation("TRANSFORM_UNSUPPORTED", reader);
    if (!profile.schema && !profile.v2) {
      var bad = new ArrayList<Integer>();
      int position = 0;
      for (String value : profile.values.get(field)) {
        position++;
        if (present(value, reader) && !validV1(transform(value, leaf), actual, reader)) bad.add(position);
      }
      if (!bad.isEmpty()) throw new Violation("TARGET_VALUES_INVALID",
          field + " " + bad + ": Classe, percorso o valori incompatibili nelle righe indicate.");
    }
    var selection = profile.typed.get(field);
    if (selection != null) {
      if (!selection.range().equals(CsvReaderProofs.member(selection.reader(), ranges))) throw new Violation("CSV_READER_BINDING_MISMATCH", field);
    } else for (var group : ranges) {
      if (!(profile.v2 && index.automatic() && AssessmentRules.textAsUri(actual, group))
          && group.stream().noneMatch(r -> AssessmentRules.acceptsLiteral(actual,
          AssessmentRules.expectedLiteral(actual, r, profile.v2))))
        throw new Violation("RANGE_TYPE_INCOMPATIBLE", field + " " + String.join(" ", group));
    }
    if (invalid(field)) return;
    for (var value : column.path("enum")) if (!value.isNull() && (value.isObject() || present(value.asText(), reader))) {
      String raw = transform(value.isObject() ? value.get("decimal").asText() : value.asText(), leaf);
      if (profile.v2 ? scalar(raw, actual, reader) == null : !validV1(raw, actual, reader))
        throw new Violation("ENUM_VALUE_INVALID", field);
    }
  }

  private static String transform(String raw, JsonNode leaf) {
    for (var operation : leaf.path("transformations")) {
      var out = new StringBuilder();
      String op = operation.asText();
      boolean space = false;
      for (int i = 0; i < raw.length(); i++) {
        char c = raw.charAt(i);
        if (op.equals("SPACES_V1") && UCharacter.isUWhiteSpace(c)) {
          space = !out.isEmpty();
          continue;
        }
        if (space) out.append(' ');
        space = false;
        if (op.equals("UPPER_ASCII_V1") && c >= 'a' && c <= 'z') c -= 32;
        if (op.equals("LOWER_ASCII_V1") && c >= 'A' && c <= 'Z') c += 32;
        out.append(c);
      }
      raw = out.toString();
    }
    return raw;
  }

  private void construct(String field, JsonNode leaf, Set<String> ranges) {
    var constructor = leaf.get("constructor");
    boolean point = constructor.get("constructorId").asText().equals("POINT_FROM_LAT_LON_V1");
    if (!point) {
      for (String range : ranges) if (AssessmentRules.expectedLiteral(STRING, range, profile.v2) != STRING)
        throw new Violation("RANGE_TYPE_INCOMPATIBLE", field);
      return;
    }
    if (!profile.pointRanges.containsKey(field)) throw new Violation("CRS_UNPROVEN", field);
    if (!ranges.equals(Set.of(profile.pointRanges.get(field)))) throw new Violation("POINT_RANGE", field);
    if (!profile.schema) return;
    for (var input : constructor.get("inputs")) {
      String name = input.get("fieldName").asText();
      String reader = input.get("reader").asText();
      for (var value : profile.columns.get(name).path("enum")) if (!value.isNull()) {
        String raw = value.isObject() ? value.get("decimal").asText() : value.asText();
        var coordinate = (BigDecimal) scalar(raw, DECIMAL, reader);
        if (coordinate == null || outside(coordinate, input)) throw new Violation("POINT_COORDINATE", field);
      }
    }
  }

  private void vocabulary(String field, String pin, String property, List<Subject> subjects, boolean inverse) {
    var map = profile.maps.get(pin);
    String target = map.get("targetVocabulary").asText();
    String scheme = target.substring(0, target.lastIndexOf('@'));
    var entries = mappings.get(pin);
    for (String concept : new LinkedHashSet<>(entries.values()))
      for (var owner : subjects) index.concept(property, owner, inverse, scheme, concept);
    // convertCsv already held the individual rows with unknown OUF codes.
    if (profile.v2 && !profile.schema && index.enumeration(property)) return;
    for (var value : profile.columns.get(field).path("enum"))
      if (!value.isNull() && !entries.containsKey(profile.leaves.get(field).has("codelist") ? trim(value.asText()) : value.asText())) throw new Violation("ENUM_COVERAGE", field);
    if (!profile.schema && !profile.v2) for (String cell : profile.values.get(field))
      if (present(cell, "VALUE_MAP_V1") && !entries.containsKey(trim(cell))) throw new Violation("VALUE_COVERAGE", field);
  }

  private static void reader(String field, String type, String format, String reader) {
    if (Set.of("IDENTITY", "TEXT_NFC_TRIM_V1", "VALUE_MAP_V1").contains(reader)) return;
    boolean compatible = switch (type) {
      case "integer" -> reader.startsWith("INTEGER_") || reader.startsWith("DECIMAL_");
      case "number" -> reader.startsWith("DECIMAL_");
      case "boolean" -> reader.startsWith("BOOLEAN_");
      default -> true;
    };
    if (!compatible) throw new Violation("READER_TYPE", field + ": Lettore incompatibile con il tipo " + type + ".");
    boolean matches = switch (format) {
      case "date-time" -> reader.equals("DATETIME_ISO_OFFSET_V1");
      case "date" -> reader.equals("DATE_ISO_V1");
      case "email", "uri", "uuid" -> false;
      default -> true;
    };
    if (!matches) throw new Violation("READER_FORMAT", field + ": Lettore incompatibile con il formato " + format + ".");
  }

  private static DataType output(String reader) {
    return switch (reader) {
      case RowGeometry.READER -> GEOMETRY;
      case "IDENTITY", "TEXT_NFC_TRIM_V1" -> STRING;
      case "INTEGER_V1", "INTEGER_GROUP_DOT_V1" -> INTEGER;
      case "DECIMAL_DOT_V1", "DECIMAL_COMMA_V1", "DECIMAL_GROUP_DOT_COMMA_V1", "DECIMAL_GROUP_COMMA_DOT_V1" -> DECIMAL;
      case "BOOLEAN_IT_V1" -> BOOLEAN;
      case "DATE_ISO_V1", "DATE_DMY_V1", "DATE_DMY_DASH_V1" -> DATE;
      case "DATETIME_ISO_OFFSET_V1", "DATETIME_LOCAL_ROME_V1" -> DATETIME;
      default -> UNKNOWN;
    };
  }

  private static boolean present(String value, String reader) {
    return value != null && (reader.equals("IDENTITY") || !trim(value).isEmpty());
  }

  static String trim(String value) {
    int start = 0, end = value.length();
    while (start < end && UCharacter.isUWhiteSpace(value.codePointAt(start))) start++;
    while (start < end && UCharacter.isUWhiteSpace(value.codePointBefore(end))) end--;
    return value.substring(start, end);
  }

  // V1 validates the spelling only, without the v2 lot conversion limits.
  private static boolean validV1(String raw, DataType type, String reader) {
    if (type == STRING) return true;
    String value = trim(raw);
    try {
      return switch (type) {
        case INTEGER -> (reader.equals("INTEGER_GROUP_DOT_V1") ? GROUPED : WHOLE).matcher(value).matches();
        case DECIMAL -> DECIMALS.getOrDefault(reader, DOT).matcher(value).matches();
        case BOOLEAN -> Set.of("sì", "si", "s", "vero", "v", "true", "1", "no", "n", "falso", "f", "false", "0")
            .contains(value.toLowerCase(Locale.ROOT));
        case DATE -> {
          LocalDate.parse(value, switch (reader) {
            case "DATE_DMY_V1" -> DMY;
            case "DATE_DMY_DASH_V1" -> DMY_DASH;
            default -> dateFormat("uuuu-MM-dd");
          });
          yield true;
        }
        case DATETIME -> {
          if (reader.equals("DATETIME_LOCAL_ROME_V1")) {
            if (!ROME.matcher(value.replace(' ', 'T')).matches()) yield false;
            var local = LocalDateTime.parse(value.replace(' ', 'T'));
            yield ROME_ZONE.getRules().getValidOffsets(local).size() == 1;
          }
          if (!value.matches(".*(?:Z|[+-][0-9]{2}:[0-9]{2})")) yield false;
          OffsetDateTime.parse(value);
          yield true;
        }
        default -> false;
      };
    } catch (DateTimeException | IllegalArgumentException invalid) {
      return false;
    }
  }

  // A plain IDENTITY property preserves its spelling, unlike a key component.
  static Object published(String raw, JsonNode column) {
    if (RowGeometry.declared(column)) {
      var reading = RowGeometry.read(raw, column);
      if (reading.error() != null) throw new IllegalArgumentException(reading.error());
      return reading.value();
    }
    if (raw == null || trim(raw).isEmpty()) return null;
    String reader = column.get("reader").asText();
    if (column.has("transformations")) raw = transform(trim(raw), column); // as UDP does: the edges go first
    return scalar(raw, output(reader), reader);
  }

  static Object keyPart(String value, String reader) {
    // LotGraph.parts trims the original even for IDENTITY.
    return scalar(trim(value), output(reader), reader);
  }

  // ConfiguredValueTransform followed by the decimal envelope of LotCells / LotValues.lotScalar.
  private static Object scalar(String raw, DataType type, String reader) {
    if (reader.equals("IDENTITY")) return raw;
    if (reader.equals("TEXT_NFC_TRIM_V1")) raw = Normalizer.normalize(raw, Normalizer.Form.NFC);
    String value = trim(raw);
    if (value.isEmpty()) return null;
    try {
      return switch (type) {
        case STRING -> value;
        case INTEGER -> {
          var pattern = reader.equals("INTEGER_GROUP_DOT_V1") ? GROUPED : WHOLE;
          if (!pattern.matcher(value).matches()) yield null;
          yield new java.math.BigInteger(value.replace(".", ""));
        }
        case DECIMAL -> {
          if ((reader.equals("DECIMAL_DOT_V1") || reader.equals("DECIMAL_COMMA_V1")) && value.length() > 256)
            yield null;
          if (!DECIMALS.getOrDefault(reader, DOT).matcher(value).matches()) yield null;
          String number = switch (reader) {
            case "DECIMAL_GROUP_DOT_COMMA_V1" -> value.replace(".", "");
            case "DECIMAL_GROUP_COMMA_DOT_V1" -> value.replace(",", "");
            default -> value;
          };
          var decimal = new BigDecimal(number.replace(',', '.')).stripTrailingZeros();
          if (decimal.scale() > 18 || decimal.precision() + Math.max(0, -decimal.scale()) > 38) yield null;
          yield decimal;
        }
        case BOOLEAN -> switch (value.toLowerCase(Locale.ROOT)) {
          case "sì", "si", "s", "vero", "v", "true", "1" -> true;
          case "no", "n", "falso", "f", "false", "0" -> false;
          default -> null;
        };
        case DATE -> {
          if (value.length() != 10) yield null;
          var date = LocalDate.parse(value, switch (reader) {
            case "DATE_DMY_V1" -> DMY;
            case "DATE_DMY_DASH_V1" -> DMY_DASH;
            default -> DateTimeFormatter.ISO_LOCAL_DATE;
          });
          yield date.getYear() < 1 && !reader.equals("DATE_DMY_DASH_V1") ? null : date;
        }
        case DATETIME -> {
          if (reader.equals("DATETIME_LOCAL_ROME_V1")) {
            String iso = value.replace(' ', 'T');
            if (!ROME.matcher(iso).matches()) yield null;
            var local = LocalDateTime.parse(iso);
            var offsets = ROME_ZONE.getRules().getValidOffsets(local);
            yield offsets.size() == 1 ? local.toInstant(offsets.getFirst()) : null;
          }
          if (!OFFSET.matcher(value).matches()) yield null;
          yield OffsetDateTime.parse(value).toInstant();
        }
        default -> null;
      };
    } catch (DateTimeException | IllegalArgumentException invalid) {
      return null;
    }
  }
}

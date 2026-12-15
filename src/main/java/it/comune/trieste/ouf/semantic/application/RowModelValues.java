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
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.regex.Pattern;

final class RowModelValues {
  private static final Pattern WHOLE = Pattern.compile("[+-]?[0-9]+");
  private static final Pattern GROUPED = Pattern.compile("[+-]?[0-9]{1,3}(?:\\.[0-9]{3})*+");
  private static final Pattern DOT = Pattern.compile("[+-]?[0-9]+(?:\\.[0-9]+)?");
  private static final Map<String, Pattern> DECIMALS = Map.of(
      "DECIMAL_COMMA_V1", Pattern.compile("[+-]?[0-9]+(?:,[0-9]+)?"),
      "DECIMAL_GROUP_DOT_COMMA_V1", Pattern.compile(GROUPED + "(?:,[0-9]+)?"),
      "DECIMAL_GROUP_COMMA_DOT_V1", Pattern.compile("[+-]?[0-9]{1,3}(?:,[0-9]{3})*+(?:\\.[0-9]+)?"));

  private final RowModelIndex index;
  private final RowModelProfile profile;
  private final Map<String, Map<String, String>> mappings = new HashMap<>();

  RowModelValues(RowModelIndex index, RowModelProfile profile, JsonNode manifest) {
    this.index = index;
    this.profile = profile;
    var published = RowModelJson.index(manifest.path("valueMaps"), "valueMapRef");
    long total = 0;
    for (var entry : profile.maps.entrySet()) {
      var map = entry.getValue();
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

  void verify(String field, JsonNode leaf, Set<String> types) {
    if (profile.localKey && RowModelLocalKey.technical(leaf)) return;
    var column = profile.columns.get(field);
    var target = leaf.get("target");
    String property = target.get("propertyIri").asText();
    String role = target.get("role").asText();
    boolean constant = profile.knownDataset && role.equals("METADATA");
    var subjects = types.stream().map(typeIri -> new Subject(typeIri, constant)).toList();
    String reader = leaf.get("reader").asText();
    String type = column.get("type").asText();
    String format = column.path("format").asText();
    if (profile.schema) reader(field, type, format, reader);
    else {
      var values = profile.values.getOrDefault(field, List.of());
      if (AssessmentRules.missingValues(values.stream().filter(value -> present(value, reader)).count()))
        throw new Violation("VALUE_EVIDENCE_MISSING", field);
    }
    if (leaf.has("nativeList")) {
      if (leaf.get("nativeList").has("listField")) {
        for (var owner : subjects) index.nativeConcept(property, owner);
        if (!profile.schema) {
          var lists = profile.values.get(leaf.at("/nativeList/listField").asText());
          for (int i = 0; i < profile.rowCount; i++) if (present(profile.values.get(field).get(i), "CODE")
              && (lists == null || !present(lists.get(i), "CODE"))) throw new Violation("LIST_MISSING", field);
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
    var ranges = new TreeSet<String>();
    for (var owner : subjects) ranges.addAll(index.literal(property, owner, inverse(target)));
    if (leaf.has("constructor")) {
      construct(field, leaf, ranges);
      return;
    }
    DataType actual = output(reader);
    if (actual == UNKNOWN) throw new Violation("TRANSFORM_UNSUPPORTED", reader);
    if (!profile.schema) {
      var bad = new ArrayList<Integer>();
      int position = 0;
      for (String value : profile.values.get(field)) {
        position++;
        if (present(value, reader) && !valid(transform(value, leaf), actual, reader)) bad.add(position);
      }
      if (!bad.isEmpty()) throw new Violation("TARGET_VALUES_INVALID",
          field + " " + bad + ": Classe, percorso o valori incompatibili nelle righe indicate.");
    }
    for (String range : ranges) {
      var expected = AssessmentRules.literalType(range);
      if (actual != expected && !(actual == INTEGER && expected == DECIMAL))
        throw new Violation("RANGE_TYPE_INCOMPATIBLE", field + " " + range);
    }
    for (var value : column.path("enum")) if (!value.isNull() && (value.isObject() || present(value.asText(), reader))
        && !valid(transform(value.isObject() ? value.get("decimal").asText() : value.asText(), leaf), actual, reader))
      throw new Violation("ENUM_VALUE_INVALID", field);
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
      for (String range : ranges) if (AssessmentRules.literalType(range) != STRING)
        throw new Violation("RANGE_TYPE_INCOMPATIBLE", field);
      return;
    }
    if (!profile.pointRanges.containsKey(field)) throw new Violation("CRS_UNPROVEN", field);
    if (!ranges.equals(Set.of(profile.pointRanges.get(field)))) throw new Violation("POINT_RANGE", field);
    if (!profile.schema) {
      var args = constructor.get("inputs");
      var first = profile.values.get(args.get(0).get("fieldName").asText());
      var second = profile.values.get(args.get(1).get("fieldName").asText());
      if (first == null || second == null) throw new Violation("VALUE_EVIDENCE_MISSING", field);
      for (int i = 0; i < first.size(); i++)
        if ((first.get(i) == null) != (second.get(i) == null)) throw new Violation("POINT_INCOMPLETE", field);
    }
    for (var input : constructor.get("inputs")) {
      String name = input.get("fieldName").asText();
      String reader = input.get("reader").asText();
      int bound = input.get("role").asText().equals("lat") ? 90 : 180;
      if (profile.schema) {
        for (var value : profile.columns.get(name).path("enum")) if (!value.isNull())
          coordinate(value.isObject() ? value.get("decimal").asText() : value.asText(), reader, bound, field);
      } else {
        var cells = profile.values.get(name);
        if (cells == null) throw new Violation("VALUE_EVIDENCE_MISSING", field);
        for (var value : cells) if (value != null) coordinate(value, reader, bound, field);
      }
    }
  }

  private static void coordinate(String raw, String reader, int bound, String field) {
    if (!valid(raw, DECIMAL, reader) || new java.math.BigDecimal(trim(raw).replace(',', '.')).abs()
        .compareTo(java.math.BigDecimal.valueOf(bound)) > 0) throw new Violation("POINT_COORDINATE", field);
  }

  private void vocabulary(String field, String pin, String property, List<Subject> subjects, boolean inverse) {
    var map = profile.maps.get(pin);
    String target = map.get("targetVocabulary").asText();
    String scheme = target.substring(0, target.lastIndexOf('@'));
    var entries = mappings.get(pin);
    for (String concept : new LinkedHashSet<>(entries.values()))
      for (var owner : subjects) index.concept(property, owner, inverse, scheme, concept);
    for (var value : profile.columns.get(field).path("enum"))
      if (!value.isNull() && !entries.containsKey(profile.leaves.get(field).has("codelist") ? trim(value.asText()) : value.asText())) throw new Violation("ENUM_COVERAGE", field);
    if (!profile.schema) for (String cell : profile.values.get(field))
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

  private static boolean valid(String raw, DataType type, String reader) {
    return type == STRING || scalar(trim(raw), type, reader, false) != null;
  }

  static Object keyPart(String value, String reader) {
    return scalar(value, output(reader), reader, true);
  }

  // Use the same grammar for validation and comparison. Only keys need canonical numeric values.
  private static Object scalar(String value, DataType type, String reader, boolean key) {
    try {
      return switch (type) {
        case STRING -> key && reader.equals("TEXT_NFC_TRIM_V1")
            ? java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC) : value;
        case INTEGER -> {
          var pattern = reader.equals("INTEGER_GROUP_DOT_V1") ? GROUPED : WHOLE;
          if (!pattern.matcher(value).matches()) yield null;
          yield key ? new java.math.BigInteger(value.replace(".", "")) : value;
        }
        case DECIMAL -> {
          if (!DECIMALS.getOrDefault(reader, DOT).matcher(value).matches()) yield null;
          if (!key) yield value;
          String number = switch (reader) {
            case "DECIMAL_GROUP_DOT_COMMA_V1" -> value.replace(".", "");
            case "DECIMAL_GROUP_COMMA_DOT_V1" -> value.replace(",", "");
            default -> value;
          };
          yield new java.math.BigDecimal(number.replace(',', '.')).stripTrailingZeros();
        }
        case BOOLEAN -> switch (value.toLowerCase(Locale.ROOT)) {
          case "sì", "si", "s", "vero", "v", "true", "1" -> true;
          case "no", "n", "falso", "f", "false", "0" -> false;
          default -> null;
        };
        case DATE -> {
          var pattern = switch (reader) {
            case "DATE_DMY_V1" -> "dd/MM/uuuu";
            case "DATE_DMY_DASH_V1" -> "dd-MM-uuuu";
            default -> "uuuu-MM-dd";
          };
          yield LocalDate.parse(value, DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT));
        }
        case DATETIME -> {
          if (reader.equals("DATETIME_LOCAL_ROME_V1")) {
            if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}[T ][0-9]{2}:[0-9]{2}(?::[0-9]{2})?")) yield null;
            var local = LocalDateTime.parse(value.replace(' ', 'T'));
            var offsets = ZoneId.of("Europe/Rome").getRules().getValidOffsets(local);
            yield offsets.size() == 1 ? local.toInstant(offsets.getFirst()) : null;
          }
          if (!value.matches(".*(?:Z|[+-][0-9]{2}:[0-9]{2})")) yield null;
          yield OffsetDateTime.parse(value).toInstant();
        }
        default -> null;
      };
    } catch (DateTimeException | IllegalArgumentException invalid) {
      return null;
    }
  }
}

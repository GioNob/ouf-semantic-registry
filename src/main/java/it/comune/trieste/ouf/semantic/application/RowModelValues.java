package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.RowModelRules.inverse;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.DataType.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.ibm.icu.lang.UCharacter;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Violation;
import it.comune.trieste.ouf.semantic.application.TableDiscovery.DataType;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.*;
import java.util.*;

final class RowModelValues {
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
      var definition = map.get("definition");
      require(map.get("targetVocabulary").equals(definition.get("targetVocabulary")), "MAP_VOCABULARY");
      String canonical = canonical(definition);
      int bytes = canonical.getBytes(StandardCharsets.UTF_8).length;
      require(bytes <= 786432, "MAP_SIZE");
      total += bytes;
      require(SemanticReadService.definitionSha256(canonical).equals(map.get("definitionSha256").asText()), "MAP_DIGEST");
      require(map.equals(published.get(entry.getKey())), "MAP_PIN");
      var codes = new LinkedHashMap<String, String>();
      String last = null;
      for (var item : definition.get("entries")) {
        String code = item.get("code").asText();
        require((last == null || last.compareTo(code) < 0) && code.equals(trim(code)), "MAP_CODES");
        codes.put(code, item.get("concept").asText());
        last = code;
      }
      mappings.put(entry.getKey(), codes);
    }
    require(total <= 1048576, "MAP_BUNDLE");
  }

  void verify(String field, JsonNode leaf, Set<String> subjects) {
    var column = profile.columns.get(field);
    var target = leaf.get("target");
    String property = target.get("propertyIri").asText();
    String role = target.get("role").asText();
    String reader = leaf.get("reader").asText();
    String type = column.get("type").asText();
    String format = column.path("format").asText();
    if (profile.schema) reader(field, type, format, reader);
    else {
      var values = profile.values.getOrDefault(field, List.of());
      if (AssessmentRules.missingValues(values.stream().filter(value -> present(value, reader)).count()))
        throw new Violation("VALUE_EVIDENCE_MISSING", field);
    }
    if (reader.equals("VALUE_MAP_V1")) {
      vocabulary(field, leaf.get("valueMapRef").asText(), property, subjects, inverse(target));
      return;
    }
    if (role.equals("CONCEPT") || role.equals("RELATIONSHIP"))
      throw new Violation("OBJECT_RESOLUTION_REQUIRED", field);
    var ranges = new TreeSet<String>();
    for (String owner : subjects) ranges.addAll(index.literal(property, owner, inverse(target)));
    DataType actual = output(reader);
    if (actual == UNKNOWN) throw new Violation("TRANSFORM_UNSUPPORTED", reader);
    if (!profile.schema) {
      var bad = new ArrayList<Integer>();
      int position = 0;
      for (String value : profile.values.get(field)) {
        position++;
        if (present(value, reader) && !valid(value, actual, reader)) bad.add(position);
      }
      if (!bad.isEmpty()) throw new Violation("TARGET_VALUES_INVALID",
          field + " " + bad + ": Classe, percorso o valori incompatibili nelle righe indicate.");
    }
    for (String range : ranges) {
      var expected = AssessmentRules.literalType(range);
      if (actual != expected && !(actual == INTEGER && expected == DECIMAL))
        throw new Violation("RANGE_TYPE_INCOMPATIBLE", field + " " + range);
    }
    for (var value : column.path("enum")) if (!value.isNull() && present(value.asText(), reader)
        && !valid(value.asText(), actual, reader))
      throw new Violation("ENUM_VALUE_INVALID", field);
  }

  private void vocabulary(String field, String pin, String property, Set<String> subjects, boolean inverse) {
    var map = profile.maps.get(pin);
    String target = map.get("targetVocabulary").asText();
    String scheme = target.substring(0, target.lastIndexOf('@'));
    var entries = mappings.get(pin);
    for (String concept : new LinkedHashSet<>(entries.values()))
      for (String owner : subjects) index.concept(property, owner, inverse, scheme, concept);
    for (var value : profile.columns.get(field).path("enum"))
      if (!value.isNull() && !entries.containsKey(value.asText())) throw new Violation("ENUM_COVERAGE", field);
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

  private static String trim(String value) {
    int start = 0, end = value.length();
    while (start < end && UCharacter.isUWhiteSpace(value.codePointAt(start))) start++;
    while (start < end && UCharacter.isUWhiteSpace(value.codePointBefore(end))) end--;
    return value.substring(start, end);
  }

  private static boolean valid(String raw, DataType type, String reader) {
    if (type == STRING) return true;
    String value = trim(raw);
    try {
      return switch (type) {
        case INTEGER -> value.matches(reader.equals("INTEGER_GROUP_DOT_V1")
            ? "[+-]?[0-9]{1,3}(?:\\.[0-9]{3})*+" : "[+-]?[0-9]+");
        case DECIMAL -> value.matches(switch (reader) {
          case "DECIMAL_COMMA_V1" -> "[+-]?[0-9]+(?:,[0-9]+)?";
          case "DECIMAL_GROUP_DOT_COMMA_V1" -> "[+-]?[0-9]{1,3}(?:\\.[0-9]{3})*+(?:,[0-9]+)?";
          case "DECIMAL_GROUP_COMMA_DOT_V1" -> "[+-]?[0-9]{1,3}(?:,[0-9]{3})*+(?:\\.[0-9]+)?";
          default -> "[+-]?[0-9]+(?:\\.[0-9]+)?";
        });
        case BOOLEAN -> Set.of("sì", "si", "s", "vero", "v", "true", "1", "no", "n", "falso", "f", "false", "0")
            .contains(value.toLowerCase(Locale.ROOT));
        case DATE -> {
          var pattern = switch (reader) {
            case "DATE_DMY_V1" -> "dd/MM/uuuu";
            case "DATE_DMY_DASH_V1" -> "dd-MM-uuuu";
            default -> "uuuu-MM-dd";
          };
          LocalDate.parse(value, DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT));
          yield true;
        }
        case DATETIME -> {
          if (reader.equals("DATETIME_LOCAL_ROME_V1")) {
            if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}[T ][0-9]{2}:[0-9]{2}(?::[0-9]{2})?")) yield false;
            var local = LocalDateTime.parse(value.replace(' ', 'T'));
            yield ZoneId.of("Europe/Rome").getRules().getValidOffsets(local).size() == 1;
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
}

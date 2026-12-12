package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Only the local, frozen v1 schema is interpreted. No schema or reference comes from the caller. */
final class RowModelJson {
  private static final long MAX_INTEGER = (1L << 53) - 1;
  static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
      .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(128).build())
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE).build())
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
  private static final JsonNode SCHEMA = schema();
  private static final JsonNode BASIS = basis();

  private static JsonNode basis() {
    var basis = SCHEMA.deepCopy();
    var required = (com.fasterxml.jackson.databind.node.ArrayNode) basis.get("required");
    required.remove(strings(required).indexOf("result"));
    return basis;
  }

  private static JsonNode schema() {
    try (var in = RowModelJson.class.getResourceAsStream("/ouf.row-model.v1.schema.json")) {
      return JSON.readTree(Objects.requireNonNull(in));
    } catch (IOException e) {
      throw new IllegalStateException("ROW_MODEL_SCHEMA", e);
    }
  }

  static void require(boolean valid, String code) {
    if (!valid) throw new IllegalArgumentException(code);
  }

  static ObjectNode read(byte[] input) {
    try {
      JsonNode root = JSON.readTree(StandardCharsets.UTF_8.newDecoder()
          .decode(java.nio.ByteBuffer.wrap(input)).toString());
      require(root instanceof ObjectNode, "JSON_OBJECT");
      canonical(root);
      return (ObjectNode) root;
    } catch (IOException e) {
      throw new IllegalArgumentException("JSON_INVALID");
    }
  }

  static String canonical(JsonNode value) {
    try {
      // Convert objects to maps so ORDER_MAP_ENTRIES_BY_KEYS sorts recursively by UTF-16.
      checkNumbers(value);
      String text = JSON.writeValueAsString(JSON.treeToValue(value, Object.class));
      require(StandardCharsets.UTF_8.newEncoder().canEncode(text), "JSON_SURROGATE");
      return text;
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("JSON_INVALID");
    }
  }

  private static void checkNumbers(JsonNode value) {
    if (value.isNumber()) require(value.isIntegralNumber() && value.canConvertToLong()
        && value.longValue() >= -MAX_INTEGER && value.longValue() <= MAX_INTEGER, "JSON_UNSAFE_NUMBER");
    value.forEach(RowModelJson::checkNumbers);
  }

  static String hash(JsonNode value) {
    return "sha256:" + SemanticReadService.definitionSha256(canonical(value));
  }

  static List<String> strings(JsonNode array) {
    var values = new ArrayList<String>();
    array.forEach(item -> values.add(item.asText()));
    return List.copyOf(values);
  }

  static Map<String, JsonNode> index(JsonNode array, String key) {
    var values = new LinkedHashMap<String, JsonNode>();
    for (var item : array)
      require(values.putIfAbsent(item.path(key).asText(), item) == null, "DUPLICATE_" + key);
    return values;
  }

  static void validate(ObjectNode model) {
    // Assessment accepts the pre-result basis too. Never synthesize observations or a prior result.
    var schema = model.has("result") ? SCHEMA : BASIS;
    String error = violation(model, schema, "$");
    if (error != null) throw new IllegalArgumentException(error);
  }

  private static boolean type(JsonNode value, String type) {
    return switch (type) {
      case "object" -> value.isObject();
      case "array" -> value.isArray();
      case "string" -> value.isTextual();
      case "integer" -> value.isIntegralNumber();
      case "boolean" -> value.isBoolean();
      case "null" -> value.isNull();
      default -> throw new IllegalStateException("ROW_MODEL_TYPE");
    };
  }

  private static boolean matches(JsonNode value, JsonNode schema) {
    return violation(value, schema, "$") == null;
  }

  // Keywords used by the document (referenceCase is a test-only wrapper).
  private static String violation(JsonNode v, JsonNode s, String path) {
    if (s.isBoolean()) return s.booleanValue() ? null : path + ":additionalProperties";
    if (s.has("$ref")) {
      String error = violation(v, SCHEMA.at(s.get("$ref").textValue().substring(1)), path);
      if (error != null) return error;
    }
    var types = s.path("type");
    if (types.isTextual() && !type(v, types.textValue())
        || types.isArray() && strings(types).stream().noneMatch(t -> type(v, t))) return path + ":type";
    if (s.has("const") && !s.get("const").equals(v)) return path + ":const";
    if (s.has("enum") && (!v.isTextual() || !strings(s.get("enum")).contains(v.textValue()))) return path + ":enum";
    if (v.isTextual()) {
      String text = v.textValue();
      if (s.has("pattern") && !Pattern.compile(s.path("pattern").asText(), Pattern.UNICODE_CHARACTER_CLASS)
          .matcher(text).find()) return path + ":pattern";
      int size = text.codePointCount(0, text.length());
      if (size < s.path("minLength").asInt() || size > s.path("maxLength").asInt(Integer.MAX_VALUE))
        return path + ":length";
    }
    if (v.isIntegralNumber() && (v.longValue() < s.path("minimum").asLong(Long.MIN_VALUE)
        || v.longValue() > s.path("maximum").asLong(Long.MAX_VALUE))) return path + ":bounds";
    if (v.isObject()) {
      if (v.size() < s.path("minProperties").asInt()) return path + ":minProperties";
      for (var k : s.path("required")) if (!v.has(k.asText())) return path + ":required";
      for (var entry : v.properties()) {
        String key = entry.getKey();
        if (s.has("propertyNames") && !matches(JSON.getNodeFactory().textNode(key), s.get("propertyNames")))
          return path + ":propertyNames";
        var rule = s.path("properties").get(key);
        if (rule == null) rule = s.get("additionalProperties");
        if (rule != null) {
          String error = violation(entry.getValue(), rule, path + "." + key);
          if (error != null) return error;
        }
      }
    }
    if (v.isArray()) {
      if (v.size() < s.path("minItems").asInt() || v.size() > s.path("maxItems").asInt(Integer.MAX_VALUE))
        return path + ":items";
      Set<JsonNode> seen = new HashSet<>();
      boolean found = false;
      for (int i = 0; i < v.size(); i++) {
        if (s.path("uniqueItems").asBoolean() && !seen.add(v.get(i))) return path + ":uniqueItems";
        if (s.has("items")) {
          String error = violation(v.get(i), s.get("items"), path + "[" + i + "]");
          if (error != null) return error;
        }
        if (s.has("contains") && matches(v.get(i), s.get("contains"))) found = true;
      }
      if (s.has("contains") && !found) return path + ":contains";
    }
    if (s.has("not") && matches(v, s.get("not"))) return path + ":not";
    for (String keyword : List.of("oneOf", "anyOf")) if (s.has(keyword)) {
      int count = 0;
      for (var option : s.get(keyword)) if (matches(v, option)) count++;
      if (count == 0 || count > 1 && keyword.equals("oneOf")) return path + ":" + keyword;
    }
    for (var rule : s.path("allOf")) {
      String error = violation(v, rule, path);
      if (error != null) return error;
    }
    if (s.has("if") && matches(v, s.get("if"))) return violation(v, s.get("then"), path);
    return null;
  }
}

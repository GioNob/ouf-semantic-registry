package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Only frozen local schemas are interpreted. No schema or reference comes from the caller. */
final class RowModelJson {
  private static final long MAX_INTEGER = (1L << 53) - 1;
  static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
      .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(128).build())
      .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
      .disable(JsonWriteFeature.WRITE_HEX_UPPER_CASE).build())
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
  static final String V2 = "ouf.row-model.v2";
  private static final JsonNode SCHEMA = schema("ouf.row-model.v1");
  private static final JsonNode BASIS = basis(SCHEMA);

  private static class Second {
    static final JsonNode ROOT = schema(V2);
    static final JsonNode MODEL = ROOT.at("/oneOf/1");
    static final JsonNode BASIS = basis(MODEL);
  }

  static final String CODELIST = "ouf.codelist.v1";
  private static class Codes {
    static final JsonNode ROOT = schema(CODELIST + "/" + V2 + ".codelist-v1");
    static final JsonNode MODEL = ROOT.at("/oneOf/1");
    static final JsonNode BASIS = basis(MODEL);
    static final Map<String,JsonNode> SHAPES = new HashMap<>();
    static {
      for (String kind : List.of("proposal","evidence","receipt","index","summary"))
        SHAPES.put(kind, schema(CODELIST + "/ouf.codelist." + kind + ".v1"));
    }
  }

  private static class Exchange {
    static final JsonNode ROOT = schema("exchange");
    static {
      // The frozen package names the first contract only. It stays beside the closed documents of the later ones.
      var definitions = (ObjectNode) ROOT.get("$defs");
      var first = definitions.get("readerProofs");
      var versions = definitions.putObject("readerProofs").putArray("oneOf");
      for (String id : CsvReaderProofs.CONTRACTS.keySet())
        versions.add(id.equals(CsvReaderProofs.PROOFS_V1) ? first : schema(id + "/transport"));
      admitLargeFiles(ROOT);
    }

    // The frozen files count up to 10000 rows. Observations are distinct values, not rows.
    private static void admitLargeFiles(JsonNode node) {
      for (var field : node.path("properties").properties())
        if (field.getKey().endsWith("Count") && !field.getKey().equals("observationCount")
            && field.getValue().path("maximum").asInt() == 10_000)
          ((ObjectNode) field.getValue()).put("maximum", RowModelLimits.CONTRACT.rows());
      node.forEach(Exchange::admitLargeFiles);
    }
  }

  static void exchange(JsonNode value, String kind) {
    var root = Exchange.ROOT;
    var rule = root.path("$defs").required(kind);
    require(violation(root, value, rule, "$") == null, "CODELIST_EXCHANGE_" + kind);
  }

  // Reuse only the common, closed transport envelope. Never rewrite a message or its digest.
  static void secondEnvelope(JsonNode value, String kind) {
    var root = Exchange.ROOT;
    var rule = (ObjectNode)root.path("$defs").required(kind).deepCopy();
    ((ObjectNode)rule.path("properties")).putObject("extensions").putArray("const").add(CodelistV2Contract.third(value) ? CodelistV2Contract.THIRD : CodelistV2Contract.PROFILE);
    require(violation(root, value, rule, "$") == null, "CODELIST_ENVELOPE");
  }

  static void validateCode(JsonNode value, String kind) {
    var shape = Codes.SHAPES.get(kind);
    require(violation(shape, value, shape, "$") == null, "CODELIST_SCHEMA");
  }

  static void validateCandidate(JsonNode candidate, JsonNode descriptor) {
    var root = Codes.ROOT;
    require(violation(root, candidate, root.at("/$defs/codelist"), "$") == null
        && violation(root, descriptor, root.at("/$defs/valueMap"), "$") == null, "CODELIST_CANDIDATE");
  }

  static boolean indexed(JsonNode leaf) { return leaf.path("codelist").has("rule"); }

  static boolean indexedV2(JsonNode leaf) {
    return CodelistV2Contract.RULE3.equals(leaf.at("/codelist/contract").textValue())
        || "ouf.codelist.rule.v2".equals(leaf.at("/codelist/contract").textValue());
  }

  static String codeProfile(JsonNode model) {
    for (var leaf : model.at("/plan/leaves")) if (indexedV2(leaf))
      return CodelistV2Contract.RULE3.equals(leaf.at("/codelist/contract").textValue())
          ? CodelistV2Contract.THIRD : CodelistV2Contract.PROFILE;
    return CODELIST;
  }

  static boolean codesV2(JsonNode model) {
    for (var leaf : model.at("/plan/leaves")) if (indexedV2(leaf)) return true;
    return false;
  }

  // The model keeps v1's evidenceRef alongside the closed published document.
  // Validate that document independently against the unmodified v2 schema.
  private static class SecondCodes {
    static final ObjectNode ROOT = Codes.ROOT.deepCopy();
    static {
      var properties = (ObjectNode) ROOT.at("/$defs/codelist/oneOf/1/properties");
      properties.putObject("contract").putArray("enum").add("ouf.codelist.rule.v2").add(CodelistV2Contract.RULE3);
      properties.putObject("rule").put("type","object");
    }
  }

  static boolean extended(JsonNode model) {
    for (var leaf : model.at("/plan/leaves")) if (indexed(leaf)) return true;
    return false;
  }

  static void validate(ObjectNode model, boolean local, boolean enabled) {
    if (!extended(model)) {
      validate(model, local);
      return;
    }
    require(enabled && V2.equals(model.path("contract").textValue()), "CODELIST_NEGOTIATION");
    checkGeometry(model);
    if (RowModelLocalKey.requested(model)) {
      require(local, "CSV_LOCAL_KEY_INVALID");
      RowModelLocalKey.check(model);
    }
    boolean second = codesV2(model);
    boolean third = CodelistV2Contract.THIRD.equals(codeProfile(model));
    if (second) for (var leaf : model.at("/plan/leaves")) if (indexed(leaf)) {
      require(indexedV2(leaf),"CODELIST_NEGOTIATION");
      var published = (ObjectNode)leaf.get("codelist").deepCopy();
      published.remove("evidenceRef");
      CodelistV2Contract.shape(published,"published",third);
    }
    require(violation(second ? SecondCodes.ROOT : Codes.ROOT, model, model.has("result") ? Codes.MODEL : Codes.BASIS, "$") == null,
        "CODELIST_MODEL");
    if (model.has("result"))
      require(model.at("/result/binding").equals(JSON.valueToTree(RowModelAssessmentService.binding(model))),
          "ROW_EXECUTION_PINS");
  }

  private static class CsvKey {
    static final JsonNode ROOT = schema(V2 + ".csv-key-128");
    static final JsonNode MODEL = ROOT.at("/oneOf/1");
    static final JsonNode BASIS = basis(MODEL);
  }

  private static JsonNode basis(JsonNode shape) {
    var basis = shape.deepCopy();
    var required = (com.fasterxml.jackson.databind.node.ArrayNode) basis.get("required");
    required.remove(strings(required).indexOf("result"));
    return basis;
  }

  static JsonNode schema(String name) {
    try (var in = RowModelJson.class.getResourceAsStream("/" + name + ".schema.json")) {
      return JSON.readTree(Objects.requireNonNull(in));
    } catch (IOException e) {
      throw new IllegalStateException("ROW_MODEL_SCHEMA", e);
    }
  }

  static void require(boolean valid, String code) {
    if (!valid) throw new IllegalArgumentException(code);
  }

  /** Like require, for what the author of the proposal can correct. */
  static void proposal(boolean valid, ProposalRefusal.Reason reason) {
    proposal(valid, reason.name(), reason);
  }

  static void proposal(boolean valid, String check, ProposalRefusal.Reason reason) {
    if (!valid) throw new ProposalRefusal(check, reason);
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

  private static void checkGeometry(JsonNode model) {
    for (var leaf : model.at("/plan/leaves")) if (RowGeometry.declared(leaf))
      require(geometryParameters(leaf.path("transformParams")), "SPATIAL_POLICY_INVALID");
  }

  static boolean geometryParameters(JsonNode params) {
    var shape = Second.ROOT.at("/$defs/leaf/properties/transformParams");
    // Java's $ also matches before a final line break. Require the complete EPSG token.
    return violation(Second.ROOT, params, shape, "$") == null
        && params.path("crs").asText().matches(shape.at("/properties/crs/pattern").asText());
  }

  static void validateV2(JsonNode value, String definition) {
    var root = Second.ROOT;
    String error = violation(root, value, root.path("$defs").get(definition), "$");
    if (error != null) throw new IllegalArgumentException(error);
  }

  // The shared grammar. The caller already applied it: a violation here is a defect between the modules.
  static void validateCsvShape(JsonNode root, JsonNode value, JsonNode shape) {
    require(violation(root, value, shape, "$") == null, "CSV_LOCAL_KEY_INVALID");
  }

  static void validate(ObjectNode model, boolean localKeyEnabled) {
    if (!localKeyEnabled || !V2.equals(model.path("contract").textValue()) || !RowModelLocalKey.requested(model)) {
      validate(model);
      return;
    }
    checkGeometry(model);
    // A malformed technical leaf takes precedence over a conflicting use elsewhere in the plan.
    require("CSV".equals(model.at("/source/mode").textValue())
        && "table:0".equals(model.at("/source/unitProfileRef/unitRef").textValue()), "CSV_LOCAL_KEY_INVALID");
    for (var leaf : model.at("/plan/leaves")) if (RowModelLocalKey.technical(leaf))
      proposal(violation(CsvKey.ROOT, leaf, CsvKey.ROOT.at("/$defs/leaf"), "$") == null,
          ProposalRefusal.Reason.CSV_LOCAL_KEY_INVALID);
    if (RowModelLocalKey.present(model.path("plan"))) RowModelLocalKey.check(model);
    validateCsvShape(CsvKey.ROOT, model, model.has("result") ? CsvKey.MODEL : CsvKey.BASIS);
    if (model.has("result"))
      require(model.at("/result/binding").equals(JSON.valueToTree(RowModelAssessmentService.binding(model))),
          "ROW_EXECUTION_PINS");
  }

  static void validate(ObjectNode model) {
    // Assessment accepts the pre-result basis too. Never synthesize observations or a prior result.
    var schema = model.has("result") ? SCHEMA : BASIS;
    boolean second = V2.equals(model.path("contract").textValue());
    if (second) checkGeometry(model);
    var shape = second ? (model.has("result") ? Second.MODEL : Second.BASIS) : schema;
    String error = violation(second ? Second.ROOT : SCHEMA, model, shape, "$");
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

  private static boolean matches(JsonNode root, JsonNode value, JsonNode schema) {
    return violation(root, value, schema, "$") == null;
  }

  // Keywords used by the document (referenceCase is a test-only wrapper).
  static String violation(JsonNode root, JsonNode v, JsonNode s, String path) {
    if (s.isBoolean()) return s.booleanValue() ? null : path + ":additionalProperties";
    if (s.has("$ref")) {
      String error = violation(root, v, root.at(s.get("$ref").textValue().substring(1)), path);
      if (error != null) return error;
    }
    var types = s.path("type");
    if (types.isTextual() && !type(v, types.textValue())
        || types.isArray() && strings(types).stream().noneMatch(t -> type(v, t))) return path + ":type";
    if (s.has("const") && !s.get("const").equals(v)
        && !(s.get("const").isIntegralNumber() && v.isIntegralNumber() && s.get("const").asLong() == v.asLong())) return path + ":const";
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
      for (var dependency : s.path("dependentRequired").properties())
        if (v.has(dependency.getKey())) for (var key : dependency.getValue())
          if (!v.has(key.asText())) return path + ":dependency";
      for (var k : s.path("required")) if (!v.has(k.asText())) return path + ":required";
      for (var entry : v.properties()) {
        String key = entry.getKey();
        if (s.has("propertyNames") && !matches(root, JSON.getNodeFactory().textNode(key), s.get("propertyNames")))
          return path + ":propertyNames";
        var rule = s.path("properties").get(key);
        boolean matched = false;
        for (var pattern : s.path("patternProperties").properties()) {
          if (!Pattern.compile(pattern.getKey(), Pattern.UNICODE_CHARACTER_CLASS).matcher(key).find()) continue;
          matched = true;
          String error = violation(root, entry.getValue(), pattern.getValue(), path + "." + key);
          if (error != null) return error;
        }
        if (rule == null && !matched) rule = s.get("additionalProperties");
        if (rule != null) {
          String error = violation(root, entry.getValue(), rule, path + "." + key);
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
          String error = violation(root, v.get(i), s.get("items"), path + "[" + i + "]");
          if (error != null) return error;
        }
        if (s.has("contains") && matches(root, v.get(i), s.get("contains"))) found = true;
      }
      if (s.has("contains") && !found) return path + ":contains";
    }
    if (s.has("not") && matches(root, v, s.get("not"))) return path + ":not";
    for (String keyword : List.of("oneOf", "anyOf")) if (s.has(keyword)) {
      int count = 0;
      for (var option : s.get(keyword)) if (matches(root, v, option)) count++;
      if (count == 0 || count > 1 && keyword.equals("oneOf")) return path + ":" + keyword;
    }
    for (var rule : s.path("allOf")) {
      String error = violation(root, v, rule, path);
      if (error != null) return error;
    }
    if (s.has("if") && matches(root, v, s.get("if"))) return violation(root, v, s.get("then"), path);
    return null;
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Only S crosses the owner boundary. Recompute the private column, including extrema, from ordered pages. */
record CsvReaderProofs(JsonNode transport, String digest) {
  static final String CONTRACT = "ouf.csv-reader-proofs.v1", RULES = "d129-assess-csv-typed-v1";
  // Only for receipts of a typed column whose declared range is a union. The others keep their version and key.
  static final String UNION_RULES = "d129-assess-csv-typed-v2";
  static final String INTEGER = "INTEGER_V1", DATE = "DATE_ISO_V1";
  static final String XSD = "http://www.w3.org/2001/XMLSchema#";
  static final String MISMATCH = "CSV_READER_PROOF_MISMATCH", BINDING = "CSV_READER_BINDING_MISMATCH";
  static final String CONTEXT = "SEM_ASSESS_TARGET_CONTEXT_MISMATCH";
  private static final Pattern WHOLE = Pattern.compile("[+-]?[0-9]+");
  private static final Pattern ISO = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

  static boolean reader(String id) { return INTEGER.equals(id) || DATE.equals(id); }

  private static int count(JsonNode object, String field, int max) {
    var n = object.path(field);
    require(n.isInt() && n.intValue() >= 0 && n.intValue() <= max, MISMATCH);
    return n.intValue();
  }

  static CsvReaderProofs from(JsonNode pin, RowModelLimits limits) {
    var marker = pin.path("typedColumns");
    var s = pin.path("readerProofs");
    require(marker.isObject() && marker.size() == 2 && CONTRACT.equals(marker.path("contract").textValue())
        && s.isObject() && s.size() == 6 && CONTRACT.equals(s.path("contract").textValue()), MISMATCH);
    require(canonical(s).getBytes(StandardCharsets.UTF_8).length <= 262144, "CSV_READER_LIMIT");
    var digest = hash(s);
    require(digest.equals(marker.path("proofHash").textValue()), MISMATCH);
    for (String key : List.of("fileHash","profileHash","unitProfileRef"))
      require(s.has(key) && s.get(key).equals(pin.get(key)), MISMATCH);
    var columns = s.path("columns");
    int rows = count(s, "rowCount", 10000);
    require(rows > 0 && columns.isArray(), MISMATCH);
    limits.check(rows, columns.size());
    int ordinal = 0;
    for (var c : columns) {
      int n = count(c, "nonNullCount", rows);
      require(c.isObject() && c.size() == 7 && count(c, "ordinal", 511) == ordinal++
          && c.path("columnHash").asText().matches("sha256:[0-9a-f]{64}")
          && count(c, "nullCount", rows) + count(c, "blankCount", rows) + n == rows, MISMATCH);
      int total = 0;
      for (String id : List.of(INTEGER, DATE)) {
        var proof = c.path(id);
        int valid = count(proof, "validCount", n);
        require(proof.isObject() && proof.size() == (id.equals(INTEGER) ? 5 : 2)
            && valid + count(proof, "invalidCount", n) == n, MISMATCH);
        if (id.equals(INTEGER)) for (String field : List.of("leadingZeroCount","outsideIntCount","overLimitCount"))
          count(proof, field, valid);
        total += valid;
      }
      require(total <= n, MISMATCH);
    }
    return new CsvReaderProofs(s, digest);
  }

  void checkSource(JsonNode source) {
    var observed = source.path("observed");
    var header = source.at("/projection/header");
    var columns = transport.get("columns");
    require(header.size() == columns.size() && observed.get("rowCount").equals(transport.get("rowCount")), MISMATCH);
    for (int i = 0; i < columns.size(); i++) {
      var field = header.get(i).asText();
      require(field.length() <= 256 && "string".equals(source.at("/projection/columns").path(field).path("type").asText())
          && columns.get(i).get("nullCount").equals(observed.path("columns").path(field).get("nullCount")), MISMATCH);
    }
  }

  static ObjectNode column(int ordinal, List<String> cells) {
    int empty = 0, blank = 0, integers = 0, dates = 0, zeros = 0, outside = 0, over = 0;
    BigInteger min = null, max = null;
    String first = null, last = null;
    for (String raw : cells) {
      if (raw == null || raw.isEmpty()) { empty++; continue; }
      String value = RowModelValues.trim(raw);
      if (value.isEmpty()) { blank++; continue; }
      if (WHOLE.matcher(value).matches()) {
        integers++;
        int i = value.startsWith("+") || value.startsWith("-") ? 1 : 0;
        if (value.length() - i > 256) over++;
        if (value.length() - i > 1 && value.charAt(i) == '0') zeros++;
        while (i < value.length() && value.charAt(i) == '0') i++;
        if (value.length() - i > 256) { outside++; continue; }
        var n = i == value.length() ? BigInteger.ZERO : new BigInteger(value.substring(i));
        if (value.startsWith("-")) n = n.negate();
        if (n.bitLength() > 31) outside++;
        min = min == null ? n : min.min(n);
        max = max == null ? n : max.max(n);
      } else if (ISO.matcher(value).matches() && RowModelValues.keyPart(value, DATE) != null) {
        dates++;
        if (first == null || value.compareTo(first) < 0) first = value;
        if (last == null || value.compareTo(last) > 0) last = value;
      }
    }
    int n = cells.size() - empty - blank;
    var c = JSON.createObjectNode().put("ordinal", ordinal).put("nullCount", empty)
        .put("blankCount", blank).put("nonNullCount", n);
    c.putObject(INTEGER).put("validCount", integers).put("invalidCount", n-integers)
        .put("overLimitCount", over).put("leadingZeroCount", zeros).put("outsideIntCount", outside)
        .put("min", over > 0 || min == null ? null : min.toString())
        .put("max", over > 0 || max == null ? null : max.toString());
    c.putObject(DATE).put("validCount", dates).put("invalidCount", n-dates).put("min", first).put("max", last);
    return c;
  }

  void verify(int ordinal, List<String> cells) {
    var c = column(ordinal, cells);
    String columnHash = hash(JSON.createArrayNode().add(CONTRACT).add(transport.get("profileHash")).add(c));
    for (String id : List.of(INTEGER, DATE)) ((ObjectNode)c.get(id)).remove(List.of("min","max"));
    require(c.put("columnHash", columnHash).equals(transport.path("columns").path(ordinal)), MISMATCH);
  }

  /**
   * The one datatype that the reader produces and every declaration admits, or null. Declarations are conjunctive,
   * the members of one declaration are alternatives. An alternative of unknown type leaves the whole range in doubt.
   */
  static String member(String reader, Collection<Set<String>> declarations) {
    for (String range : INTEGER.equals(reader) ? List.of(XSD+"integer",XSD+"int") : List.of(XSD+"date"))
      if (!declarations.isEmpty() && declarations.stream().allMatch(d -> d.contains(range)
          && d.stream().allMatch(CsvReaderProofs::known))) return range;
    return null;
  }

  private static boolean known(String range) {
    return range.equals(XSD+"int") || AssessmentRules.expectedLiteral(DataType.DATE, range, true) != DataType.UNKNOWN;
  }

  static String problem(JsonNode c, String reader, String range) {
    if (c.path("nonNullCount").intValue() == 0) return "VALUE_EVIDENCE_MISSING";
    var p = c.path(reader);
    if (p.path("invalidCount").intValue() != 0) return "TARGET_VALUES_INVALID";
    if (p.path("overLimitCount").intValue() != 0) return "CSV_READER_LIMIT";
    if (p.path("leadingZeroCount").intValue() != 0) return "CSV_READER_LEADING_ZERO";
    if (!Set.of(XSD+"int",XSD+"integer",XSD+"date").contains(range)) return "DATATYPE_RANGE_UNSUPPORTED";
    if (DATE.equals(reader) != range.equals(XSD+"date")) return "RANGE_TYPE_INCOMPATIBLE";
    if (range.equals(XSD+"int") && p.path("outsideIntCount").intValue() != 0) return "CSV_INT32_OUT_OF_RANGE";
    return null;
  }

  JsonNode check(Target target, TargetProfile profile) {
    var transform = target.transform();
    var c = transport.path("columns").path(target.ordinal());
    require(c.isObject() && transform.typed() && digest.equals(transform.args().path("proofHash").textValue())
        && profile.dataType() == (INTEGER.equals(transform.id()) ? DataType.INTEGER : DataType.DATE)
        && profile.ordinal().equals(target.ordinal()) && profile.subjectRef().equals(target.subjectRef())
        && profile.nonNullCount() == c.path("nonNullCount").longValue()
        && profile.invalidCount() == c.path(transform.id()).path("invalidCount").longValue(), CONTEXT);
    return c;
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/** Only S crosses the owner boundary. Recompute the private column, including extrema, from ordered pages. */
record CsvReaderProofs(JsonNode transport, String digest) {
  static final String PROOFS_V1 = "ouf.csv-reader-proofs.v1", PROOFS_V2 = "ouf.csv-reader-proofs.v2",
      PROOFS_V3 = "ouf.csv-reader-proofs.v3";
  static final String RULES = "d129-assess-csv-typed-v1";
  // Only for receipts of a typed column whose declared range is a union. The others keep their version and key.
  static final String UNION_RULES = "d129-assess-csv-typed-v2";
  static final String INTEGER = "INTEGER_V1", DATE = "DATE_ISO_V1";
  static final String XSD = "http://www.w3.org/2001/XMLSchema#";
  static final String MISMATCH = "CSV_READER_PROOF_MISMATCH", BINDING = "CSV_READER_BINDING_MISMATCH";
  static final String CONTEXT = "SEM_ASSESS_TARGET_CONTEXT_MISMATCH";
  private static final String AMBIGUOUS = "ambiguousCount";
  private static final Pattern DIGIT = Pattern.compile("[0-9]");

  /** The form a reader recognizes, the type it produces and its counters beyond validCount and invalidCount. */
  record Reader(DataType type, Pattern form, List<String> counters) {
    Reader(DataType type, String form, String... counters) { this(type, Pattern.compile(form), List.of(counters)); }
  }

  /** The readers of each contract. A practice keeps the contract it was opened with, named by its own document. */
  static final Map<String,Map<String,Reader>> CONTRACTS = contracts();

  private static Map<String,Map<String,Reader>> contracts() {
    var first = new LinkedHashMap<String,Reader>();
    first.put(INTEGER, new Reader(DataType.INTEGER, "[+-]?[0-9]+", "leadingZeroCount", "outsideIntCount", "overLimitCount"));
    first.put(DATE, new Reader(DataType.DATE, "[0-9]{4}-[0-9]{2}-[0-9]{2}"));
    var second = new LinkedHashMap<>(first);
    second.put("DATE_DMY_V1", new Reader(DataType.DATE, "[0-9]{2}/[0-9]{2}/[0-9]{4}", AMBIGUOUS));
    second.put("DATE_DMY_DASH_V1", new Reader(DataType.DATE, "[0-9]{2}-[0-9]{2}-[0-9]{4}", AMBIGUOUS));
    var contracts = new LinkedHashMap<String,Map<String,Reader>>();
    contracts.put(PROOFS_V1, Collections.unmodifiableMap(first));
    contracts.put(PROOFS_V2, Collections.unmodifiableMap(second));
    contracts.put(PROOFS_V3, contracts.get(PROOFS_V2));
    return Collections.unmodifiableMap(contracts);
  }

  /** The contracts that declare, column by column, whether a few unreadable cells may stay empty. */
  static boolean partial(String contract) { return PROOFS_V3.equals(contract); }

  /** When a column may be partial. Every practice keeps the rule it was opened with, inside its own document. */
  record PartialRule(int minReadablePerMille, int minValues) {
    /** The lowest bounds of the contract, for who sees the counts without the rule. */
    static final PartialRule LOWEST = new PartialRule(900, 1);

    static PartialRule from(JsonNode transport) {
      if (!partial(transport.path("contract").textValue())) return null;
      var node = transport.path("partialRule");
      require(node.isObject() && node.size() == 2, MISMATCH);
      var rule = new PartialRule(count(node, "minReadablePerMille", 1000), count(node, "minValues", 10000));
      require(rule.minReadablePerMille >= LOWEST.minReadablePerMille && rule.minValues >= LOWEST.minValues, MISMATCH);
      return rule;
    }

    /** The reader that the counts alone admit, or null. Then no invalid cell may be in another format. */
    String candidate(JsonNode c, Set<String> readers) {
      var found = readers.stream().filter(id -> c.path(id).path("validCount").intValue() > 0).toList();
      if (found.size() != 1) return null;
      var p = c.path(found.getFirst());
      int n = c.path("nonNullCount").intValue(), valid = p.path("validCount").intValue();
      for (String doubt : List.of(AMBIGUOUS, "leadingZeroCount", "overLimitCount")) if (p.path(doubt).intValue() != 0) return null;
      return valid < n && n >= minValues && valid*1000L >= (long) n*minReadablePerMille ? found.getFirst() : null;
    }
  }

  /**
   * An invalid cell that a person can still read: emptying it would lose what it says. In the form of a date reader
   * only a true day of year 0, a leap year like 2000. In any other form, one digit is enough.
   */
  private static boolean otherFormat(String value, String id, Reader reader) {
    if (!reader.form().matcher(value).matches()) return DIGIT.matcher(value).find();
    return reader.type() == DataType.DATE && value.contains("0000")
        && RowModelValues.keyPart(value.replace("0000", "2000"), id) != null;
  }

  /** The reader applies to the whole column. Before the third contract no column is partial. */
  static boolean applies(JsonNode c, String reader) {
    var p = c.path(reader);
    return c.path("nonNullCount").longValue() > 0 && (p.path("invalidCount").longValue() == 0
        || c.path("partial").booleanValue() && p.path("validCount").longValue() > 0);
  }

  static boolean reader(String id) { return CONTRACTS.values().stream().anyMatch(readers -> readers.containsKey(id)); }

  private static DataType type(String id) {
    return CONTRACTS.values().stream().map(readers -> readers.get(id)).filter(Objects::nonNull).findFirst().orElseThrow().type();
  }

  String contract() { return transport.path("contract").textValue(); }

  Map<String,Reader> readers() { return CONTRACTS.get(contract()); }

  private static int count(JsonNode object, String field, int max) {
    var n = object.path(field);
    require(n.isInt() && n.intValue() >= 0 && n.intValue() <= max, MISMATCH);
    return n.intValue();
  }

  /** Reconcile a published assessment with the private proof already held for compilation. */
  ObjectNode projection(String profileHash) {
    require(!reduced() && profileHash.matches("sha256:[a-f0-9]{64}"), MISMATCH);
    var result=JSON.createObjectNode().put("contract",contract()).put("profileHash",profileHash);
    var columns=result.putArray("columns");
    for (var c : transport.get("columns")) {
      var column=columns.addObject().put("ordinal",c.get("ordinal").intValue()).put("reader","IDENTITY");
      for (var id : readers().keySet()) {
        var proof=c.get(id);
        if (!applies(c,id) || proof.get("validCount").intValue()<=0) continue;
        if (INTEGER.equals(id)) {
          if (proof.get("overLimitCount").intValue()>0 || proof.get("leadingZeroCount").intValue()>0) continue;
          if (proof.get("outsideIntCount").intValue()>0) column.put("requiresBigInteger",true);
        }
        if (proof.has(AMBIGUOUS) && proof.get(AMBIGUOUS).intValue()>0) column.put("requiresConfirmation",true);
        column.put("reader",id).put("partial",c.path("partial").booleanValue());
      }
    }
    return result.put("columnCount",columns.size());
  }

  boolean reduced() { return transport.has("columnCount"); }

  /** Validates both the owner column and its ordinal-free projection in a search intent. */
  static String reading(JsonNode c, String contract, boolean ordinal) {
    var readers = CONTRACTS.get(contract);
    String id = c.path("reader").asText("");
    int size = ordinal ? 2 : 1;
    require(c.isObject() && readers != null, MISMATCH);
    if ("IDENTITY".equals(id)) {
      require(c.size() == size, MISMATCH);
      return null;
    }
    require(readers.containsKey(id) && c.path("partial").isBoolean()
        && (!c.get("partial").booleanValue() || partial(contract)), MISMATCH);
    if (c.has("requiresConfirmation")) {
      require(readers.get(id).counters().contains(AMBIGUOUS) && c.get("requiresConfirmation").booleanValue()
          && !c.get("partial").booleanValue(), MISMATCH);
      size++;
    }
    if (c.has("requiresBigInteger")) {
      require(INTEGER.equals(id) && c.get("requiresBigInteger").booleanValue(), MISMATCH);
      size++;
    }
    require(c.size() == size+1, MISMATCH);
    return id;
  }

  static CsvReaderProofs reduced(JsonNode pin, JsonNode s, RowModelLimits limits) {
    var marker=pin.path("typedColumns");
    require("PROFILE_VERIFIED".equals(pin.path("verification").textValue()) && !pin.has("fileHash")
        && !pin.has("rowCount") && marker.isObject() && marker.size()==2 && s.isObject() && s.size()==4
        && s.path("contract").isTextual() && s.get("contract").equals(marker.get("contract"))
        && s.path("profileHash").asText().matches("sha256:[0-9a-f]{64}")
        && s.get("profileHash").equals(pin.get("profileHash")), MISMATCH);
    var columns = s.path("columns");
    int width = count(s,"columnCount",512);
    require(columns.isArray() && width>0 && width==columns.size() && s.get("columnCount").equals(pin.get("columnCount"))
        && canonical(s).getBytes(StandardCharsets.UTF_8).length<=262144, MISMATCH);
    limits.checkWidth(width);
    String digest=hash(s);
    require(digest.equals(marker.path("proofHash").textValue()), MISMATCH);
    for (int i=0;i<width;i++) {
      var column=columns.get(i);
      require(count(column,"ordinal",511)==i, MISMATCH);
      reading(column,s.get("contract").textValue(),true);
    }
    return new CsvReaderProofs(s,digest);
  }

  static CsvReaderProofs from(JsonNode pin, RowModelLimits limits) {
    var marker = pin.path("typedColumns");
    var s = pin.path("readerProofs");
    if (pin.has("verification")) return reduced(pin,s,limits);
    var readers = CONTRACTS.get(s.path("contract").asText());
    boolean partial = partial(s.path("contract").textValue());
    require(marker.isObject() && marker.size() == 2 && readers != null && s.isObject() && s.size() == (partial ? 7 : 6)
        && s.get("contract").equals(marker.get("contract")), MISMATCH);
    require(canonical(s).getBytes(StandardCharsets.UTF_8).length <= 262144, "CSV_READER_LIMIT");
    var digest = hash(s);
    require(digest.equals(marker.path("proofHash").textValue()), MISMATCH);
    for (String key : List.of("fileHash","profileHash","unitProfileRef"))
      require(s.has(key) && s.get(key).equals(pin.get(key)), MISMATCH);
    var rule = PartialRule.from(s);
    var columns = s.path("columns");
    int rows = count(s, "rowCount", RowModelLimits.CONTRACT.rows());
    require(rows > 0 && columns.isArray(), MISMATCH);
    limits.check(rows, columns.size());
    int ordinal = 0;
    for (var c : columns) {
      int n = count(c, "nonNullCount", rows);
      require(c.isObject() && c.size() == (partial ? 6 : 5)+readers.size() && count(c, "ordinal", 511) == ordinal++
          && c.path("columnHash").asText().matches("sha256:[0-9a-f]{64}")
          && count(c, "nullCount", rows) + count(c, "blankCount", rows) + n == rows, MISMATCH);
      int total = 0;
      for (var entry : readers.entrySet()) {
        var proof = c.path(entry.getKey());
        var counters = entry.getValue().counters();
        int valid = count(proof, "validCount", n);
        require(proof.isObject() && proof.size() == 2+counters.size()
            && valid + count(proof, "invalidCount", n) == n, MISMATCH);
        for (String field : counters) count(proof, field, valid);
        total += valid;
      }
      require(total <= n, MISMATCH);
      // What the counts deny is refused here. The rest of the permission is recomputed from the cells.
      if (partial) require(c.path("partial").isBoolean()
          && (!c.get("partial").booleanValue() || rule.candidate(c, readers.keySet()) != null), MISMATCH);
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

  /** The private column of a contract without a rule. */
  static ObjectNode column(String contract, int ordinal, List<String> cells) { return column(contract, ordinal, cells, null); }

  static ObjectNode column(String contract, int ordinal, List<String> cells, PartialRule rule) {
    int empty = 0, blank = 0, integers = 0, zeros = 0, outside = 0, over = 0;
    BigInteger min = null, max = null;
    var readers = CONTRACTS.get(contract);
    var dates = new LinkedHashMap<String,List<LocalDate>>();
    readers.forEach((id, reader) -> { if (reader.type() == DataType.DATE) dates.put(id, new ArrayList<>()); });
    for (String raw : cells) {
      if (raw == null || raw.isEmpty()) { empty++; continue; }
      String value = RowModelValues.trim(raw);
      if (value.isEmpty()) { blank++; continue; }
      if (readers.get(INTEGER).form().matcher(value).matches()) {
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
      } else dates.forEach((id, found) -> {
        // The forms are disjoint. A proof counts the years 0001-9999, also for the reader that converts year 0000.
        if (readers.get(id).form().matcher(value).matches() && RowModelValues.keyPart(value, id) instanceof LocalDate date
            && date.getYear() > 0) found.add(date);
      });
    }
    int n = cells.size() - empty - blank;
    var c = JSON.createObjectNode().put("ordinal", ordinal).put("nullCount", empty)
        .put("blankCount", blank).put("nonNullCount", n);
    c.putObject(INTEGER).put("validCount", integers).put("invalidCount", n-integers)
        .put("overLimitCount", over).put("leadingZeroCount", zeros).put("outsideIntCount", outside)
        .put("min", over > 0 || min == null ? null : min.toString())
        .put("max", over > 0 || max == null ? null : max.toString());
    dates.forEach((id, found) -> {
      var proof = c.putObject(id).put("validCount", found.size()).put("invalidCount", n-found.size())
          .put("min", found.stream().min(Comparator.naturalOrder()).map(LocalDate::toString).orElse(null))
          .put("max", found.stream().max(Comparator.naturalOrder()).map(LocalDate::toString).orElse(null));
      // One reader applies to the whole column, so a single day after the 12th settles the order of all its dates.
      if (readers.get(id).counters().contains(AMBIGUOUS)) proof.put(AMBIGUOUS, found.stream().anyMatch(d -> d.getDayOfMonth() > 12) ? 0
          : (int) found.stream().filter(d -> d.getDayOfMonth() != d.getMonthValue()).count());
    });
    if (partial(contract)) {
      String id = rule.candidate(c, readers.keySet());
      c.put("partial", id != null && cells.stream().filter(Objects::nonNull).map(RowModelValues::trim)
          .noneMatch(value -> otherFormat(value, id, readers.get(id))));
    }
    return c;
  }

  /** The column as S carries it: its extrema are only in the hash. */
  static ObjectNode sealed(String contract, String profileHash, int ordinal, List<String> cells) {
    return sealed(contract, profileHash, ordinal, cells, null);
  }

  private static ObjectNode sealed(String contract, String profileHash, int ordinal, List<String> cells, PartialRule rule) {
    var c = column(contract, ordinal, cells, rule);
    String columnHash = hash(JSON.createArrayNode().add(contract).add(profileHash).add(c));
    for (String id : CONTRACTS.get(contract).keySet()) ((ObjectNode)c.get(id)).remove(List.of("min","max"));
    return c.put("columnHash", columnHash);
  }

  void verify(int ordinal, List<String> cells) {
    require(sealed(contract(), transport.path("profileHash").textValue(), ordinal, cells, PartialRule.from(transport))
        .equals(transport.path("columns").path(ordinal)), MISMATCH);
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
    if (c.has("reader")) {
      if (!reader.equals(c.path("reader").textValue())) return "TARGET_VALUES_INVALID";
      return rangeProblem(reader,range,c.path("requiresBigInteger").booleanValue());
    }
    if (c.path("nonNullCount").intValue() == 0) return "VALUE_EVIDENCE_MISSING";
    var p = c.path(reader);
    if (!applies(c, reader)) return "TARGET_VALUES_INVALID";
    if (p.path("overLimitCount").intValue() != 0) return "CSV_READER_LIMIT";
    if (p.path("leadingZeroCount").intValue() != 0) return "CSV_READER_LEADING_ZERO";
    return rangeProblem(reader,range,p.path("outsideIntCount").intValue()!=0);
  }

  private static String rangeProblem(String reader, String range, boolean outside) {
    if (!Set.of(XSD+"int",XSD+"integer",XSD+"date").contains(range)) return "DATATYPE_RANGE_UNSUPPORTED";
    if ((type(reader) == DataType.DATE) != range.equals(XSD+"date")) return "RANGE_TYPE_INCOMPATIBLE";
    if (range.equals(XSD+"int") && outside) return "CSV_INT32_OUT_OF_RANGE";
    return null;
  }

  JsonNode check(Target target, TargetProfile profile) {
    var transform = target.transform();
    var c = transport.path("columns").path(target.ordinal());
    var reader = CONTRACTS.getOrDefault(contract(), Map.of()).get(transform.id());
    require(c.isObject() && reader != null && transform.typed() && digest.equals(transform.args().path("proofHash").textValue())
        && profile.dataType() == reader.type()
        && profile.ordinal().equals(target.ordinal()) && profile.subjectRef().equals(target.subjectRef())
        && (reduced() ? profile.nonNullCount()==null && transform.id().equals(c.path("reader").textValue())
            : profile.nonNullCount()!=null && profile.nonNullCount() == c.path("nonNullCount").longValue()
              && profile.invalidCount() == c.path(transform.id()).path("invalidCount").longValue()), CONTEXT);
    return c;
  }
}

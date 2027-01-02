package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.application.TableDiscovery.DataType;
import java.net.URI;
import java.util.*;

import static it.comune.trieste.ouf.semantic.application.CsvReaderProofs.*;
import static it.comune.trieste.ouf.semantic.application.PublishedBatchSearch.*;

/** Closed v2 projection. No values or free-form context survive the owner boundary. */
public final class ColumnMeaning {
  private ColumnMeaning() {}
  public static final String CONTRACT = "ouf.semantic.published-batch.v2";
  public static final String VERSION = "D187-v1";
  enum Shape { UNCERTAIN, TEXT, INTEGER, CODE, DATE }
  record Intent(String id, String title, List<String> languages, DataType type, Shape shape, boolean outsideInt,
                String reader) {}
  public record Request(UUID publicationSetId, String rowClassRef, int maxDepth, int limitPerIntent,
                        List<Intent> intents, boolean includeTermDetails) {
    public Request(UUID publicationSetId, String rowClassRef, int maxDepth, int limitPerIntent, List<Intent> intents) {
      this(publicationSetId,rowClassRef,maxDepth,limitPerIntent,intents,false);
    }
  }
  public record Response(String contract, String ruleVersion, UUID publicationSetId, List<Result> results) {}
  public record Result(String intentId, String state, boolean hasMore, boolean complete, List<Hit> hits) {}
  public record Hit(String semanticId, String semanticVersion, UUID revisionId, List<String> path, String label,
                    int score, List<String> reasons, String reader,
                    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    Map<String,String> unit,
                    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    String vocabularyRef) {
    Hit(String semanticId, String semanticVersion, UUID revisionId, List<String> path, String label,
        int score, List<String> reasons, String reader) {
      this(semanticId,semanticVersion,revisionId,path,label,score,reasons,reader,null,null);
    }
  }

  static IllegalArgumentException invalid() { return new IllegalArgumentException("SEM_BATCH_ARGUMENTS_INVALID"); }

  private static void object(JsonNode node, int size) {
    // All keys are mandatory and accessed below, so cardinality also excludes extensions.
    if (!node.isObject() || node.size() != size) throw invalid();
  }

  private static long count(JsonNode node, String key, long max) {
    var value = node.path(key);
    if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0 || value.longValue() > max)
      throw invalid();
    return value.longValue();
  }

  private static String text(JsonNode node, String key, int max) {
    var value = node.path(key).textValue();
    if (!boundedText(value, max) || normalize(value).isEmpty()) throw invalid();
    return value;
  }

  static boolean iri(String value) {
    try { return boundedText(value, 2048) && URI.create(value).isAbsolute(); }
    catch (IllegalArgumentException malformed) { return false; }
  }

  public static Request parse(JsonNode args) {
    var details = args.path("includeTermDetails");
    if (!details.isMissingNode() && !details.isBoolean()) throw invalid();
    boolean reduced = !args.has("rowCount");
    object(args, (reduced ? 6 : 7) + (details.isMissingNode() ? 0 : 1));
    if (!CONTRACT.equals(args.path("contract").textValue())) throw invalid();
    String pin = text(args, "publicationSetId", 36);
    UUID set;
    try { set = UUID.fromString(pin); }
    catch (IllegalArgumentException malformed) { throw invalid(); }
    String root = text(args, "rowClassRef", 512);
    if (!set.toString().equals(pin) || !iri(root)) throw invalid();
    Long rows = reduced ? null : count(args, "rowCount", 9007199254740991L);
    int depth = (int) count(args, "maxDepth", 3), limit = (int) count(args, "limitPerIntent", 5);
    var items = args.path("intents");
    if (depth == 0 || limit == 0 || !items.isArray() || items.isEmpty() || items.size() > 8) throw invalid();
    var intents = new ArrayList<Intent>();
    var ids = new HashSet<String>();
    for (var item : items) {
      object(item, 5);
      String id = text(item, "intentId", 64);
      if (!id.matches("[A-Za-z0-9_-]+") || !ids.add(id) ||
          !"PROPERTY".equals(item.path("requestedArtifactType").textValue())) throw invalid();
      var langs = item.path("preferredLanguages");
      if (!langs.isArray() || langs.isEmpty() || langs.size() > 5) throw invalid();
      var selected = new LinkedHashSet<String>();
      for (var lang : langs)
        if (!isLanguage(lang.textValue()) || !selected.add(lang.textValue().toLowerCase(Locale.ROOT))) throw invalid();
      var summary = item.path("summary");
      object(summary, (reduced ? 1 : 3) + (summary.has("readers") ? 1 : 0));
      DataType type;
      try { type = DataType.valueOf(text(summary, "dataType", 8)); }
      catch (IllegalArgumentException malformed) { throw invalid(); }
      if (reduced) {
        if (type != DataType.STRING) throw invalid();
        var declared = summary.path("readers");
        String reader = declared.isMissingNode() ? null : reading(declared,PROOFS_V3,false);
        // IDENTITY can denote text, a code or a column of unknown shape.
        Shape shape = reader == null ? Shape.UNCERTAIN : INTEGER.equals(reader) ? Shape.INTEGER : Shape.DATE;
        intents.add(new Intent(id,text(item,"intent",256),List.copyOf(selected),type,shape,
            declared.path("requiresBigInteger").booleanValue(),reader));
        continue;
      }
      long available = rows - count(summary, "nullCount", rows);
      count(summary, "distinctCount", available);
      Shape shape = Shape.UNCERTAIN;
      boolean outside = false;
      String reader = null;
      if (summary.has("readers")) {
        if (rows > RowModelLimits.CONTRACT.rows()) throw invalid();
        var readers = summary.get("readers");
        // The size names the contract, and the keys of its readers are mandatory below.
        boolean partial = readers.has("partial");
        var contract = CONTRACTS.entrySet().stream().filter(c -> partial(c.getKey()) == partial
            && readers.size() == (partial ? 3 : 2)+c.getValue().size()).findFirst().orElseThrow(ColumnMeaning::invalid);
        var known = contract.getValue();
        if (partial && !readers.get("partial").isBoolean()) throw invalid();
        long n = count(readers, "nonNullCount", available);
        if (n + count(readers, "blankCount", available) != available) throw invalid();
        long total = 0;
        for (var entry : known.entrySet()) {
          var proof = readers.path(entry.getKey());
          var counters = entry.getValue().counters();
          object(proof, 2+counters.size());
          long valid = count(proof, "validCount", n);
          if (valid + count(proof, "invalidCount", n) != n) throw invalid();
          for (String counter : counters) count(proof, counter, valid);
          total += valid;
          if (applies(readers, entry.getKey())) reader = entry.getKey();
        }
        if (total > n || readers.path("partial").booleanValue()
            && PartialRule.LOWEST.candidate(readers, known.keySet()) == null) throw invalid();
        var integers = readers.get(INTEGER);
        outside = integers.get("outsideIntCount").longValue() > 0;
        if (INTEGER.equals(reader)) {
          shape = integers.get("leadingZeroCount").longValue() > 0 ? Shape.CODE
              : integers.get("overLimitCount").longValue() == 0 ? Shape.INTEGER : Shape.UNCERTAIN;
          if (shape != Shape.INTEGER) reader = null;
        } else if (reader != null) shape = Shape.DATE;
        // No cell is a whole number or a date: these are words, or codes that no measure tells from words.
        else if (n > 0 && total == 0) shape = Shape.TEXT;
      }
      intents.add(new Intent(id, text(item, "intent", 256), List.copyOf(selected), type, shape, outside, reader));
    }
    return new Request(set, root, depth, limit, List.copyOf(intents), details.booleanValue());
  }
}

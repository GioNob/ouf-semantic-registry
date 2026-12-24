package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Resolver.*;
import java.time.LocalDate;
import java.io.IOException;
import java.util.regex.Pattern;
import ouf.codelist.bounds.CellIndex;
import ouf.codelist.v3.*;
import ouf.codelist.v3.Projection.*;
import ouf.codelist.v3.RowIndex.Concept;

/** Only authenticated entries enter the projection. A cell beyond the search limits is only its own outcome. */
final class CodelistV3Resolver {
  private static final byte[] LISTS = lists();
  private static final G14.Tables TABLES = G14.tables(LISTS);
  private static byte[] lists() {
    try (var in = CodelistV3Resolver.class.getResourceAsStream("/contracts/g14.txt")) {
      return Objects.requireNonNull(in).readAllBytes();
    } catch (IOException failure) { throw new IllegalStateException("CODELIST_TABLES",failure); }
  }

  private final JsonNode rule;
  private final String dateField, fixed;
  private final Map<String,Entry> entries = new HashMap<>();
  private final CellIndex index;

  private static LocalDate day(String value) { return date(value) ? LocalDate.parse(value) : null; }

  private static Item item(Entry entry, boolean required) {
    var c = entry.item();
    var p = entry.period();
    var time = p.usable() || p.absent() && !required ? new RowIndex.Period(day(p.from()),day(p.until())) : null;
    return new Item(c.iri(),c.types(),c.branches(),c.levels(),c.notations(),c.identifiers(),c.labels(),c.parents(),time);
  }
  private static Filter filter(JsonNode r) {
    var route = new RowIndex.Route(r.get("field").asText(),RowIndex.Criterion.valueOf(r.get("criterion").asText()),
        texts(r.get("placeholders")));
    return new Filter(route,type(r.path("identifierType")),texts(r.at("/labelPolicy/languages")),
        texts(r.at("/labelPolicy/kinds")));
  }
  private static Target target(JsonNode t) {
    return new Target(t.get("rangeIri").asText(),t.get("branchIri").textValue(),t.get("level").textValue());
  }

  CodelistV3Resolver(JsonNode rule, List<Entry> values) {
    this.rule = rule;
    var validity = rule.get("validity");
    dateField = validity.path("field").textValue();
    fixed = validity.path(validity.has("date") ? "date" : "observedDate").textValue();
    var period = new RowIndex.Period(day(validity.get("from").textValue()),day(validity.get("until").textValue()));
    var optional = Set.copyOf(strings(rule.at("/combination/ignoreEmpty")));
    var filters = new ArrayList<Filter>();
    for (var r : rule.get("routes")) filters.add(filter(r));
    var routes = filters.stream().map(Filter::route).toList();
    boolean required = validity.get("requireInterval").asBoolean();
    var items = new ArrayList<Item>();
    for (var e : values) {
      entries.put(e.iri(),e);
      items.add(item(e,required));
    }
    index = new CellIndex(TABLES,LISTS,rule.get("field").asText(),routes,optional,period,
        Projection.project(target(rule.get("target")),filters,items));
  }

  // The intervals that CellIndex keeps ready.
  private static int intervals(List<Concept> concepts) {
    var cuts = new HashSet<LocalDate>();
    for (var c : concepts) if (c.period()!=null) {
      cuts.add(c.period().from());
      cuts.add(c.period().until());
    }
    return Math.min(cuts.size()+1,Math.clamp(12000/Math.max(1,concepts.size()),1,16));
  }
  private static final Pattern SPLIT = Pattern.compile("[^\\p{L}\\p{N}\\p{M}]+");
  // One posting list for each character and for each pair of adjacent ones.
  private static void grams(String text, Set<Long> grams) {
    long previous = -1;
    for (int i=0;i<text.length();i++) {
      long c = text.charAt(i);
      grams.add(c);
      if (previous>=0) grams.add(previous+1<<21|c);
      previous = c;
    }
  }
  /**
   * The most that an engine can take for one route of its rule: the projection, CellBounds and the ready RowIndexes
   * with their G14. The numbers are the sizes of their objects. CodelistV2MemoryTest compares them with the heap taken.
   */
  static long weight(JsonNode route, JsonNode target, List<Entry> entries) {
    var filter = filter(route);
    var concepts = Projection.project(target(target),List.of(filter),entries.stream().map(e -> item(e,false)).toList());
    // The map of the entries, the items and their periods.
    long fixed = (1<<18)+(52L+56+72)*concepts.size(), engine = 1<<16;
    boolean labels = filter.route().criterion()==RowIndex.Criterion.LABEL;
    var known = new HashSet<String>();
    var words = new HashSet<String>();
    var grams = new HashSet<Long>();
    var wordGrams = new HashSet<Long>();
    for (var c : concepts) {
      var values = c.keys().getOrDefault(0,List.of());
      fixed += 168+48+HeapWeight.list(values.size());
      var mine = new HashSet<String>();
      for (String value : values) {
        if (!labels) {
          fixed += 124;
          if (mine.add(value)) engine += 150;
          continue;
        }
        String key = value.toLowerCase(Locale.ROOT);
        var parts = SPLIT.split(key);
        long length = key.length();
        fixed += 240+5*length+180L*parts.length;
        if (!mine.add(key)) continue;
        engine += 230+32L*c.parents().size();
        if (!known.add(key)) continue;
        engine += 750+18*length+64L*parts.length;
        grams(key,grams);
        for (String word : parts) if (words.add(word)) {
          engine += 270+16L*word.length();
          grams(word,wordGrams);
        }
      }
    }
    engine += 80L*(grams.size()+wordGrams.size());
    return fixed+engine*intervals(concepts);
  }

  private String reference(Map<String,String> input) { return dateField==null ? fixed : input.get(dateField); }

  RowIndex.Outcome apply(Map<String,String> input) {
    String raw = reference(input);
    var date = day(raw);
    if (date==null) return new RowIndex.Outcome(new G14.Result(G14.Kind.NEGATIVE,null,
        raw==null || raw.isEmpty() ? G14.Reason.REFERENCE_DATE_MISSING : G14.Reason.REFERENCE_DATE_INVALID,
        List.of()),List.of());
    return index.resolve(input,date);
  }

  ObjectNode resolve(JsonNode originals) {
    shape(originals,"input",true);
    var fields = input(originals);
    var outcome = apply(fields);
    var result = outcome.result();
    var value = JSON.createObjectNode().put("contract","ouf.codelist.value.v3").put("ruleHash",hash(rule));
    for (String k : List.of("ruleId","ruleVersion","indexHash","revisionId","target","dependsOn"))
      value.set(k,rule.get(k));
    value.set("originals",originals);
    String date = reference(fields);
    value.put("referenceDate",day(date)==null ? null : date);
    value.put("class",result.kind().name()).put("reason",result.reason().name());
    value.set("routesUsed",JSON.valueToTree(outcome.routesUsed()));
    if (result.kind()==G14.Kind.DOUBT) value.set("alternatives",JSON.valueToTree(result.alternatives()));
    if (result.iri()!=null) {
      value.put("iri",result.iri());
      var policy = rule.get("identityPolicy");
      if (policy!=null) {
        String stable = identity(entries.get(result.iri()),policy);
        if (stable!=null) {
          value.put("stableIri",stable).set("stablePredicate",policy.get("predicate"));
          value.set("stableSource",policy.get("source"));
        }
      }
    }
    shape(value,"value",true);
    return value;
  }
}

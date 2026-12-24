package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.time.LocalDate;
import java.time.DateTimeException;
import ouf.codelist.v3.Projection.*;

final class CodelistV2Contract {
  static final String PROFILE = "ouf.codelist.v2";
  static final String THIRD = "ouf.codelist.v3";
  static final String RULE3 = "ouf.codelist.rule.v3";
  static final String RECEIPT3 = "ouf.codelist.receipt.v3";
  static final String MANIFEST3 = "ouf.codelist.manifest.v3";
  static final String PROPOSAL3 = "ouf.codelist.proposal.v3";

  private static class Third { static final JsonNode ROOT = schema("contracts/"+THIRD); }
  static JsonNode schemaFor(boolean third) { return third ? Third.ROOT : ROOT; }
  static boolean third(JsonNode message) { return THIRD.equals(message.at("/extensions/0").textValue()); }
  static boolean thirdManifest(JsonNode manifest) { return MANIFEST3.equals(manifest.path("contract").textValue()); }
  static boolean thirdRule(JsonNode rule) { return rule.has("engineHash"); }

  static final String VERSION = "CODELIST_VERSION_UNSUPPORTED";
  private static final JsonNode ROOT = schema(PROFILE);

  static void shape(JsonNode value, String kind) {
    shape(value,kind,false);
  }

  static void shape(JsonNode value, String kind, boolean third) {
    var root = schemaFor(third);
    require(value != null && violation(root, value, root.path("$defs").required(kind), "$") == null, "SCHEMA");
  }

  static void negotiate(JsonNode message, String stage, String pinned, boolean enabled) {
    negotiate(message,stage,pinned,enabled,false);
  }

  static void negotiate(JsonNode message, String stage, String pinned, boolean second, boolean third) {
    var root = schemaFor(third);
    if (!(violation(root, message, root.at("/$defs/negotiation"), "$") == null
        && stage.equals(message.path("stage").textValue())
        && message.at("/extensions/0").asText().equals(pinned)
        && (CODELIST.equals(pinned) || second && PROFILE.equals(pinned) || third && THIRD.equals(pinned)))) throw new RowModelRemote.UnsupportedProfile();
  }

  static boolean date(String value) {
    if (value == null || value.length() != 10) return false;
    try { return LocalDate.parse(value).toString().equals(value); }
    catch (DateTimeException invalid) { return false; }
  }

  static boolean inside(String date, String from, String until) {
    return (from == null || date.compareTo(from) >= 0) && (until == null || date.compareTo(until) < 0);
  }

  record Period(String from, String until, boolean usable, boolean absent) {}
  static final class Anomalies {
    int empty, invalid, multiple;

    Period period(JsonNode intervals) {
      int positive = 0, errors = 0;
      String start = null, end = null;
      for (var item : intervals) {
        String from = item.get("from").textValue(), until = item.get("until").textValue();
        if (from != null && !date(from) || until != null && !date(until)
            || from != null && until != null && from.compareTo(until) > 0) errors++;
        else if (from != null && from.equals(until)) empty++;
        else { positive++; start = from; end = until; }
      }
      invalid += errors;
      if (positive > 1) multiple++;
      return new Period(start, end, positive == 1 && errors == 0, intervals.isEmpty());
    }
  }

  record Entry(Item item, Period period, List<Identity> identities) {
    String iri() { return item.iri(); }
    boolean eligible(JsonNode target) {
      return item.types().contains(target.get("rangeIri").textValue())
          && (target.get("branchIri").isNull() || item.branches().contains(target.get("branchIri").textValue()))
          && (target.get("level").isNull() || item.levels().contains(target.get("level").textValue()));
    }
  }

  static void same(JsonNode a, JsonNode b, String... keys) {
    for (var k : keys) require(a.has(k) && a.get(k).equals(b.get(k)), "CODELIST_BINDING");
  }

  static void manifest(JsonNode manifest) {
    shape(manifest, "manifest",thirdManifest(manifest));
    var unsigned = ((ObjectNode)manifest).deepCopy();
    require(unsigned.remove("indexHash").asText().equals(hash(unsigned)), "CODELIST_INDEX_HASH");
  }

  static List<Entry> entries(JsonNode index) {
    var m = index.path("manifest");
    manifest(m);
    var pages = index.path("pages");
    var refs = m.get("pages");
    require(pages.isArray() && refs.size() == pages.size(), "CODELIST_INCOMPLETE");
    var snapshot = ((ObjectNode)m).deepCopy().retain("schemeIri","edition","revisionId");
    var concepts = snapshot.putArray("concepts");
    var stats = new Anomalies();
    var entries = new CodelistV2Entries();
    String previous = "";
    for (int i=0;i<pages.size();i++) {
      var page = pages.get(i);
      var ref = refs.get(i);
      shape(page,"page",thirdManifest(m));
      require(hash(page).equals(ref.get("pageHash").textValue()), "CODELIST_PAGE_HASH");
      same(page,m,"indexRef","revisionId","generation");
      int size = page.get("concepts").size();
      require(page.get("number").longValue() == i && ref.get("number").longValue() == i
          && ref.get("conceptCount").longValue() == size && (i+1 == pages.size() || size == 256),
          "CODELIST_INCOMPLETE");
      for (var c : page.get("concepts")) {
        String iri = c.get("iri").textValue();
        require(iri.compareTo(previous) > 0, "CODELIST_ORDER");
        previous = iri;
        concepts.add(c);
        stats.period(c.get("intervals"));
        entries.add(c);
      }
    }
    require(m.get("conceptCount").longValue() == concepts.size()
        && stats.empty == m.at("/anomalies/emptyIntervals").longValue()
        && stats.invalid == m.at("/anomalies/invalidIntervals").longValue()
        && stats.multiple == m.at("/anomalies/multiplePositive").longValue(), "CODELIST_INCOMPLETE");
    require(hash(snapshot).equals(m.get("snapshotHash").asText()), "CODELIST_SNAPSHOT_HASH");
    return entries.values;
  }

  static void validity(JsonNode validity, JsonNode context) {
    shape(validity,"validity");
    String from = validity.get("from").textValue(), until = validity.get("until").textValue();
    require(date(context.path("observedDate").textValue()), "CODELIST_PERIOD");
    proposal((from == null || date(from)) && (until == null || date(until))
        && (from == null || until == null || from.compareTo(until) < 0)
        && (!validity.has("date") || date(validity.get("date").asText())), ProposalRefusal.Reason.CODELIST_PERIOD);
    if (validity.has("observedDate")) same(validity,context,"sourceCurrent","observedDate");
  }

  static void rule(JsonNode rule, JsonNode context, JsonNode manifest) {
    shape(rule,"rule",thirdManifest(manifest));
    same(rule,manifest,"indexHash","snapshotHash","indexRef","revisionId","generation","publicationSetId","edition");
    same(rule.get("target"),manifest,"schemeIri");
    same(rule,context,"generation");
    require(rule.path("valueMapRef").asText().endsWith("@"+rule.path("publicationSetId").asText()), "CODELIST_MAP");
    var validity = rule.get("validity");
    validity(validity,context);
    var fields = new HashSet<String>();
    for (var route : rule.get("routes")) fields.add(route.get("field").asText());
    require(fields.remove(rule.get("field").asText())
        && fields.containsAll(strings(rule.at("/combination/ignoreEmpty")))
        && (!validity.has("field") || !validity.get("field").equals(rule.get("field"))
            && fields.add(validity.get("field").asText()))
        && fields.equals(new HashSet<>(strings(rule.get("dependsOn")))), "CODELIST_DEPENDENCY");
  }

  static Map<String,String> input(JsonNode input) {
    var fields = new HashMap<String,String>();
    for (var item : input) {
      String name = item.get("field").asText();
      require(!fields.containsKey(name), "CODELIST_DUPLICATE_FIELD");
      fields.put(name,item.get("original").textValue());
    }
    return fields;
  }

  record Observation(Map<String,String> fields, long frequency) {}
  static List<Observation> observations(JsonNode evidence) {
    return observations(evidence,false);
  }

  static List<Observation> observations(JsonNode evidence, boolean third) {
    shape(evidence,"evidence",third);
    var seen = new HashSet<Map<String,String>>();
    var values = new ArrayList<Observation>();
    long total = 0;
    for (var item : evidence.get("observations")) {
      long count = item.get("frequency").longValue();
      var fields = input(item.get("input"));
      if (third) fields.values().removeIf(Objects::isNull);
      require(count <= (1L<<53)-1-total && seen.add(fields), "CODELIST_EVIDENCE");
      total += count;
      values.add(new Observation(fields,count));
    }
    return values;
  }
}

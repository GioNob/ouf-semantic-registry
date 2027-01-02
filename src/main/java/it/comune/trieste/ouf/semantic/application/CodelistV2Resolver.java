package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import java.net.URI;
import java.text.Normalizer;
import java.util.regex.Pattern;
import ouf.codelist.v3.Projection.IdentifierType;

/** Interpreter for a frozen rule. Only a dated, unambiguous match can carry an identity. */
final class CodelistV2Resolver {
  private static final Pattern SPACE = Pattern.compile("\\p{IsWhite_Space}+");
  private static final List<String> PRECEDENCE = List.of("NOTATION","IDENTIFIER","LABEL");
  private static final List<String> ERRORS = List.of("FIELD_MISSING","NOT_FOUND","PLACEHOLDER",
      "INVALID_INTERVAL","OUT_OF_PERIOD");

  static String normalize(String text) {
    String value = SPACE.matcher(Normalizer.normalize(text, Normalizer.Form.NFC)).replaceAll(" ");
    var result = new StringBuilder();
    int start = value.startsWith(" ") ? 1 : 0, end = value.endsWith(" ") ? value.length()-1 : value.length();
    for (int i=start;i<end;) {
      int cp = value.codePointAt(i);
      result.appendCodePoint(Character.toLowerCase(cp));
      i += Character.charCount(cp);
    }
    return result.toString();
  }

  /** Also the values that are null, as the language of a label without one. */
  static List<String> texts(JsonNode array) {
    var items = new ArrayList<String>();
    for (var item : array) items.add(item.textValue());
    return items;
  }

  static IdentifierType type(JsonNode t) {
    return new IdentifierType(t.path("predicate").textValue(),t.path("value").textValue(),
        t.path("language").textValue(),t.path("datatype").textValue());
  }

  static final class Route {
    final JsonNode spec;
    final String field, criterion;
    final int priority;
    final Set<String> placeholders = new HashSet<>();
    Map<String,List<Entry>> keys = new HashMap<>();
    /** Bytes of heap of the keys. */
    long bytes;

    Route(JsonNode spec, List<Entry> entries) {
      this.spec = spec;
      field = spec.get("field").asText();
      criterion = spec.get("criterion").asText();
      priority = PRECEDENCE.indexOf(criterion);
      for (var p : spec.get("placeholders")) placeholders.add(key(p.asText()));
      var type = type(spec.path("identifierType"));
      List<String> languages = texts(spec.at("/labelPolicy/languages")), kinds = texts(spec.at("/labelPolicy/kinds"));
      for (var e : entries) {
        var c = e.item();
        switch (criterion) {
          case "NOTATION" -> { for (var v : c.notations()) add(v,e); }
          case "IDENTIFIER" -> { for (var v : c.identifiers()) if (v.type().equals(type)) add(v.value(),e); }
          case "LABEL" -> {
            for (var v : c.labels()) if (languages.contains(v.language()) && kinds.contains(v.kind())) add(v.value(),e);
          }
          default -> throw new IllegalArgumentException("SCHEMA");
        }
      }
    }

    private void add(String value, Entry e) {
      var list = keys.computeIfAbsent(key(value), k -> {
        bytes += 40+12+24+24+HeapWeight.text(k);
        return new ArrayList<>(1);
      });
      if (list.isEmpty() || list.getLast() != e) list.add(e);
      bytes += 8;
    }

    String key(String value) { return priority == 2 ? normalize(value) : value; }
  }

  record Outcome(String date, String reason, String failed, Entry entry, List<Integer> used) {}
  private final JsonNode rule;
  private final String ruleHash, fixed, dateField, from, until;
  private final List<Route> routes;
  private final Map<String,List<Integer>> groups = new LinkedHashMap<>();
  private final Set<String> ignore;
  private final boolean requireInterval;

  CodelistV2Resolver(JsonNode rule, List<Route> routes) {
    this.rule = rule;
    ruleHash = hash(rule);
    this.routes = routes;
    for (int i=0;i<routes.size();i++) groups.computeIfAbsent(routes.get(i).field,k -> new ArrayList<>()).add(i);
    ignore = new HashSet<>(strings(rule.at("/combination/ignoreEmpty")));
    var validity = rule.get("validity");
    fixed = validity.path(validity.has("date") ? "date" : "observedDate").textValue();
    dateField = validity.path("field").textValue();
    from = validity.get("from").textValue();
    until = validity.get("until").textValue();
    requireInterval = validity.get("requireInterval").booleanValue();
  }

  static CodelistV2Resolver checked(ObjectNode bundle) {
    var published = bundle.path("published");
    var receipt = bundle.path("receipt");
    var evidence = bundle.path("evidence");
    shape(published,"published");
    shape(receipt,"receipt");
    var rule = published.get("rule");
    require(hash(rule).equals(published.get("ruleHash").asText()), "CODELIST_RULE_HASH");
    require(hash(receipt).equals(published.at("/verification/receiptHash").asText()), "CODELIST_RECEIPT_HASH");
    var obs = observations(evidence);
    require(hash(evidence).equals(receipt.get("evidenceHash").asText()), "CODELIST_EVIDENCE");
    var entries = entries(bundle).stream().filter(e -> e.eligible(rule.get("target"))).toList();
    rule(rule,evidence.get("context"),bundle.get("manifest"));
    var routes = new ArrayList<Route>();
    for (var r : rule.get("routes")) routes.add(new Route(r,entries));
    var resolver = new CodelistV2Resolver(rule,routes);
    var counts = new Counts();
    for (var o : obs) counts.add(resolver.apply(o.fields()),o.frequency());
    var expected = counts.receipt(evidence,rule,published.at("/verification/assessmentRef").asText());
    require(canonical(expected).equals(canonical(receipt)), "CODELIST_RECEIPT");
    return resolver;
  }

  Outcome apply(Map<String,String> input) {
    String date = dateField == null ? fixed : input.get(dateField);
    if (date == null || date.isEmpty()) return new Outcome(null,"REFERENCE_DATE_MISSING",dateField,null,null);
    if (dateField != null && !date(date)) return new Outcome(null,"REFERENCE_DATE_INVALID",dateField,null,null);
    if (!inside(date,from,until)) return new Outcome(date,"RULE_OUT_OF_PERIOD",null,null,null);
    var proof = new ArrayList<Map<String,Integer>>();
    Map<String,Entry> intersection = null;
    for (var group : groups.entrySet()) {
      String name = group.getKey(), raw = input.get(name);
      if (raw == null || raw.isEmpty()) {
        if (ignore.contains(name)) continue;
        return new Outcome(date,"FIELD_MISSING",name,null,null);
      }
      var union = new HashMap<String,Entry>();
      var used = new HashMap<String,Integer>();
      int reason = 0;
      for (int i : group.getValue()) {
        var route = routes.get(i);
        String key = route.key(raw);
        if (key.isEmpty()) continue;
        if (route.placeholders.contains(key)) { reason = Math.max(reason,2); continue; }
        reason = Math.max(reason,1);
        for (var e : route.keys.getOrDefault(key,List.of())) {
          var p = e.period();
          if (!p.usable() && (!p.absent() || requireInterval)) { reason = Math.max(reason,3); continue; }
          if (!inside(date,p.from(),p.until())) { reason = 4; continue; }
          String iri = e.iri();
          union.put(iri,e);
          Integer prior = used.get(iri);
          if (prior == null || route.priority < routes.get(prior).priority) used.put(iri,i);
        }
      }
      if (union.isEmpty()) return new Outcome(date,ERRORS.get(reason),name,null,null);
      proof.add(used);
      if (intersection == null) intersection = union;
      else intersection.keySet().retainAll(union.keySet());
    }
    if (intersection == null || intersection.isEmpty()) return new Outcome(date,"CONFLICTING_EVIDENCE",null,null,null);
    if (intersection.size() > 1) return new Outcome(date,"AMBIGUOUS",null,null,null);
    var entry = intersection.values().iterator().next();
    var used = new ArrayList<Integer>();
    for (var field : proof) used.add(field.get(entry.iri()));
    return new Outcome(date,null,null,entry,used);
  }

  ObjectNode resolve(JsonNode originals) {
    shape(originals,"input");
    var match = apply(input(originals));
    var value = JSON.createObjectNode().put("contract","ouf.codelist.value.v2").put("ruleHash", ruleHash);
    for (String k : List.of("ruleId","ruleVersion","indexHash","revisionId","target","dependsOn"))
      value.set(k,rule.get(k));
    value.set("originals",originals);
    value.put("referenceDate",match.date());
    var used = value.putArray("routesUsed");
    if (match.reason() != null) {
      value.put("status","UNRESOLVED").put("reason",match.reason());
      if (match.failed() != null) value.put("failedField",match.failed());
    } else {
      value.put("status","RESOLVED").put("iri",match.entry().iri());
      for (int i : match.used()) {
        var r = routes.get(i);
        used.addObject().put("field",r.field).put("route",i).put("criterion",r.criterion);
      }
      var policy = rule.get("identityPolicy");
      if (policy!=null) {
        String stable = identity(match.entry(),policy);
        if (stable!=null) {
          value.put("stableIri",stable).set("stablePredicate",policy.get("predicate"));
          value.set("stableSource",policy.get("source"));
        }
      }
    }
    shape(value,"value");
    return value;
  }

  static String identity(Entry entry, JsonNode policy) {
    var direct = new HashSet<String>();
    for (var link : entry.identities()) if (link.source().equals(policy.get("source").textValue())
        && link.predicate().equals(policy.get("predicate").textValue())) direct.add(link.iri());
    if (direct.size() != 1) return null;
    try {
      String value = direct.iterator().next();
      URI iri = URI.create(value);
      if (iri.getHost()==null || iri.getRawUserInfo()!=null) return null;
      String origin = iri.getScheme()+"://"+iri.getRawAuthority();
      return origin.equals(policy.get("authority").asText()) ? value : null;
    } catch (IllegalArgumentException invalid) { return null; }
  }

  static final class Coverage {
    long total, matched, missing, ambiguous, conflicting, outside, notFound;
    void add(String reason, long n) {
      total += n;
      if (reason == null) matched += n;
      else switch (reason) {
        case "FIELD_MISSING" -> missing += n;
        case "NOT_FOUND" -> notFound += n;
        case "CONFLICTING_EVIDENCE" -> conflicting += n;
        case "AMBIGUOUS" -> ambiguous += n;
        case "OUT_OF_PERIOD", "RULE_OUT_OF_PERIOD" -> outside += n;
        default -> { }
      }
    }
    void add(ouf.codelist.v3.G14.Result result, long n) {
      total += n;
      if (result.kind()==ouf.codelist.v3.G14.Kind.POSITIVE) matched += n;
      else if (result.reason()==ouf.codelist.v3.G14.Reason.FIELD_MISSING) missing += n;
      else if (result.kind()==ouf.codelist.v3.G14.Kind.DOUBT) {
        if (result.reason()==ouf.codelist.v3.G14.Reason.CONFLICTING_EVIDENCE) conflicting += n;
        else ambiguous += n;
      }
    }
    ObjectNode json(boolean third) {
      if (third) return JSON.createObjectNode().put("total",total).put("positive",matched)
          .put("negative",total-missing-matched-ambiguous-conflicting)
          .put("doubt",ambiguous+conflicting).put("missing",missing);
      return json();
    }
    ObjectNode json() {
      return JSON.createObjectNode().put("total",total).put("matched",matched).put("missing",missing)
          .put("unmatched",total-missing-matched).put("ambiguous",ambiguous).put("conflicting",conflicting)
          .put("outOfPeriod",outside);
    }
  }

  static final class Counts {
    final Coverage distinct = new Coverage(), rows = new Coverage();
    long stableDistinct, stableRows;
    void add(Outcome outcome, long frequency) {
      distinct.add(outcome.reason(),1);
      rows.add(outcome.reason(),frequency);
    }
    String status() {
      return distinct.matched == 0 ? "INCOMPATIBLE"
          : distinct.matched + distinct.missing == distinct.total ? "VERIFIED" : "VERIFIED_PARTIAL";
    }
    ObjectNode receipt(JsonNode evidence, JsonNode rule, String assessment) {
      boolean third = thirdRule(rule);
      var result = ((ObjectNode)evidence.get("context")).deepCopy().put("contract",third ? RECEIPT3 : "ouf.codelist.receipt.v2")
          .put("assessmentRef",assessment).put("ruleHash",hash(rule)).put("evidenceHash",hash(evidence))
          .put("status",status());
      result.set("indexHash",rule.get("indexHash"));
      result.set("field",rule.get("field"));
      result.set("distinct",distinct.json(third));
      result.set("rows",rows.json(third));
      shape(result,"receipt",third);
      return result;
    }
  }
}

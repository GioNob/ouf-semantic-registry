package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import java.time.LocalDate;
import java.io.IOException;
import ouf.codelist.v3.*;
import ouf.codelist.v3.Projection.*;

/** Only authenticated entries enter the projection. A search visits adjacent dates together. */
final class CodelistV3Resolver {
  private static final G14.Tables TABLES = tables();
  private static G14.Tables tables() {
    try (var in = CodelistV3Resolver.class.getResourceAsStream("/contracts/g14.txt")) {
      return G14.tables(Objects.requireNonNull(in).readAllBytes());
    } catch (IOException failure) { throw new IllegalStateException("CODELIST_TABLES",failure); }
  }

  private final JsonNode rule;
  private final String dateField, fixed;
  private final Set<String> optional;
  private final RowIndex.Period bounds;
  private final List<RowIndex.Route> routes;
  private final List<RowIndex.Concept> concepts;
  private final Map<String,Entry> entries = new HashMap<>();
  private RowIndex index;

  private static LocalDate day(String value) { return date(value) ? LocalDate.parse(value) : null; }

  private static List<String> texts(JsonNode array) {
    var items = new ArrayList<String>();
    for (var item : array) items.add(item.textValue());
    return items;
  }

  private static IdentifierType type(JsonNode t) {
    return new IdentifierType(t.path("predicate").textValue(),t.path("value").textValue(),
        t.path("language").textValue(),t.path("datatype").textValue());
  }

  private static Item item(Entry entry, boolean required) {
    var c = entry.concept();
    var labels = new ArrayList<Label>();
    for (var l : c.get("labels"))
      labels.add(new Label(l.get("kind").asText(),l.get("language").textValue(),l.get("value").asText()));
    var ids = new ArrayList<Identifier>();
    for (var id : c.get("identifiers")) ids.add(new Identifier(type(id.get("identifierType")),id.get("value").asText()));
    var p = entry.period();
    var time = p.usable() || p.absent() && !required ? new RowIndex.Period(day(p.from()),day(p.until())) : null;
    return new Item(entry.iri(),texts(c.get("types")),texts(c.get("branches")),texts(c.get("levels")),
        texts(c.get("notations")),ids,labels,texts(c.path("parents")),time);
  }

  CodelistV3Resolver(JsonNode rule, List<Entry> values) {
    this.rule = rule;
    var validity = rule.get("validity");
    dateField = validity.path("field").textValue();
    fixed = validity.path(validity.has("date") ? "date" : "observedDate").textValue();
    bounds = new RowIndex.Period(day(validity.get("from").textValue()),day(validity.get("until").textValue()));
    optional = Set.copyOf(strings(rule.at("/combination/ignoreEmpty")));
    var filters = new ArrayList<Filter>();
    for (var r : rule.get("routes")) {
      var route = new RowIndex.Route(r.get("field").asText(),RowIndex.Criterion.valueOf(r.get("criterion").asText()),
          texts(r.get("placeholders")));
      filters.add(new Filter(route,type(r.path("identifierType")),texts(r.at("/labelPolicy/languages")),
          texts(r.at("/labelPolicy/kinds"))));
    }
    routes = filters.stream().map(Filter::route).toList();
    var t = rule.get("target");
    var target = new Target(t.get("rangeIri").asText(),t.get("branchIri").textValue(),t.get("level").textValue());
    boolean required = validity.get("requireInterval").asBoolean();
    var items = new ArrayList<Item>();
    for (var e : values) {
      entries.put(e.iri(),e);
      items.add(item(e,required));
    }
    concepts = Projection.project(target,filters,items);
  }

  private String reference(Map<String,String> input) { return dateField==null ? fixed : input.get(dateField); }

  RowIndex.Outcome apply(Map<String,String> input) {
    String raw = reference(input);
    var date = day(raw);
    if (date==null) return new RowIndex.Outcome(new G14.Result(G14.Kind.NEGATIVE,null,
        raw==null || raw.isEmpty() ? G14.Reason.REFERENCE_DATE_MISSING : G14.Reason.REFERENCE_DATE_INVALID,
        List.of()),List.of());
    if (index==null || !index.covers(date))
      index = new RowIndex(TABLES,rule.get("field").asText(),routes,optional,bounds,concepts,date);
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
        String stable = CodelistV2Resolver.identity(entries.get(result.iri()).concept(),policy);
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

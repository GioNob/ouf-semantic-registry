package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Resolver.*;

/** Search only the fields attested for this terminal property. No inferred joins. */
final class CodelistV2Verification {
  private record Candidate(ObjectNode rule, Counts counts, int first) {}
  private static final Comparator<Candidate> ORDER = Comparator
      .comparingLong((Candidate c) -> -c.counts.distinct.matched)
      .thenComparingLong(c -> -c.counts.rows.matched)
      .thenComparingLong(c -> c.counts.distinct.conflicting)
      .thenComparingLong(c -> c.counts.distinct.ambiguous)
      .thenComparingLong(c -> c.counts.rows.conflicting)
      .thenComparingLong(c -> c.counts.rows.ambiguous)
      .thenComparingInt(c -> c.rule.get("routes").size())
      .thenComparingInt(c -> c.rule.get("dependsOn").size())
      .thenComparingInt(Candidate::first)
      .thenComparing(c -> canonical(c.rule));

  private final JsonNode proposal;
  private final List<Observation> observations;
  private final String[] agreement;
  private final String[] confidenceKeys;
  private final Set<String> shortKeys = new HashSet<>();
  private final long start = System.nanoTime();
  private long work;
  private Candidate best, diagnostic;
  private Set<String> stable = Set.of();
  private ObjectNode policy;
  private boolean divergent;

  private CodelistV2Verification(JsonNode proposal, JsonNode evidence) {
    this.proposal = proposal;
    validate(proposal,evidence.get("context"));
    observations = observations(evidence);
    agreement = new String[observations.size()];
    confidenceKeys = new String[observations.size()];
    for (int i=0;i<observations.size();i++) {
      String raw = observations.get(i).fields().get(proposal.get("field").asText());
      String key = raw == null ? "" : normalize(raw);
      confidenceKeys[i] = key;
      if (!key.isEmpty() && key.codePointCount(0,key.length())<=4) shortKeys.add(key);
    }
  }

  static void validate(JsonNode p, JsonNode context) {
    shape(context,"context");
    shape(p.get("field"),"field");
    shape(p.get("target"),"target");
    shape(p.get("labelPolicy"),"labelPolicy");
    validity(p.path("validity"),context);
    require(p.size() == 7 && "ouf.codelist.proposal.v2".equals(p.path("contract").textValue())
        && p.path("fields").isArray() && p.get("fields").size() <= 32
        && p.path("ignoreEmpty").isArray(),"CODELIST_PROPOSAL");
    var fields = new HashSet<String>();
    for (var field : p.get("fields")) {
      shape(route(field,"NOTATION",null),"route");
      require(field.size() == 2 && fields.add(field.get("field").asText()),"CODELIST_PROPOSAL");
    }
    var ignore = strings(p.get("ignoreEmpty"));
    require(p.get("field").equals(p.at("/fields/0/field")) && fields.remove(p.get("field").asText())
        && fields.containsAll(ignore) && ignore.size() == new HashSet<>(ignore).size()
        && !fields.contains(p.at("/validity/field").textValue())
        && !p.get("field").equals(p.at("/validity/field")),"CODELIST_DEPENDENCY");
    for (var field : p.get("ignoreEmpty")) shape(field,"field");
  }

  static ObjectNode evaluate(JsonNode proposal, JsonNode evidence, List<ObjectNode> indexes, Runnable fence) {
    return evaluate(proposal,evidence,new CodelistV2Indexes.Selection(
        indexes.stream().map(CodelistV2Projection::checked).toList(),Map.of()),CodelistV2Identities.NONE,fence);
  }

  static ObjectNode evaluate(JsonNode proposal, JsonNode evidence, CodelistV2Indexes.Selection selection,
                             CodelistV2Identities identities, Runnable fence) {
    var search = new CodelistV2Verification(proposal,evidence);
    boolean proposed = false;
    for (var index : selection.ready()) {
      fence.run();
      var m = index.manifest();
      proposed |= proposal.at("/target/schemeIri").equals(m.get("schemeIri"));
      same(m,evidence.get("context"),"generation");
      search.policy = identities.policy(m.get("schemeIri").asText());
      index.compare(search);
    }
    fence.run();
    var result = search.result(evidence,proposed);
    if (!selection.degraded().isEmpty())
      ((ObjectNode)result.get("summary")).set("degraded",JSON.valueToTree(selection.degraded()));
    return result;
  }

  // Apply to both fresh evaluations and durable checkpoints before saving any proof.
  static void prepareResponse(ObjectNode result, JsonNode proposal, JsonNode evidence) {
    var summary = (ObjectNode)result.get("summary");
    if (result.has("published")) {
      try {
        CodelistV2Exchange.bounded(CodelistExchangeStore.envelope("evidence",
            result.at("/receipt/evidenceHash").asText(),evidence));
      } catch (RowModelRemote.TooLarge limit) {
        result.remove(List.of("published","receipt"));
        summary.put("status","ABSTAINED").put("reason","EVIDENCE_LIMIT").put("route","")
            .put("explanation","L’evidenza supera il limite di 2 MiB per lo scambio di artefatti.");
      }
    }
    long degraded = 0;
    for (var count : summary.path("degraded")) degraded += count.asLong();
    var missing = summary.path("notFound");
    var stable = summary.path("stableReference");
    String explanation = summary.path("explanation").asText();
    summary.put("explanation",explanation + (explanation.endsWith(".") ? " " : ". ")
        + "Vocabolari non verificabili (" + degraded + "). "
        + "Valori non trovati (distinti " + missing.path("distinct").asLong()
        + ", righe " + missing.path("rows").asLong() + ")."
        + (result.has("published") ? " Valori con riferimento stabile (distinti "
            + stable.path("distinct").asLong() + ", righe " + stable.path("rows").asLong() + ")." : ""));
    close(result,summary,proposal);
  }

  // The shared exchange names the column and never leaves the route blank. Without a rule nothing
  // is linked, so tentative matches must not be counted as such.
  private static void close(ObjectNode result, ObjectNode summary, JsonNode proposal) {
    summary.set("field",proposal.get("field"));
    if (!result.has("published")) {
      summary.put("route","Nessuna via pubblicata");
      for (String name : List.of("distinct","rows")) if (summary.path(name) instanceof ObjectNode counts) {
        counts.put("unmatched",counts.path("unmatched").asLong()+counts.path("matched").asLong()).put("matched",0);
      }
    }
    summary.retain("contract","field","status","reason","distinct","rows","route","meaning","explanation");
  }

  private static ObjectNode route(JsonNode field, String criterion, JsonNode detail) {
    var spec = JSON.createObjectNode().put("criterion",criterion);
    spec.set("field",field.get("field"));
    spec.set("placeholders",field.get("placeholders"));
    spec.putObject("normalization").put("algorithm",criterion.equals("LABEL") ? "NFC_SPACE_LOWER" : "LEXICAL")
        .put("version",1).put("unicodeVersion","15.0.0");
    if (detail != null) spec.set(criterion.equals("LABEL") ? "labelPolicy" : "identifierType",detail.deepCopy());
    return spec;
  }

  void compare(JsonNode m, List<Entry> all) {
    var target = proposal.get("target");
    var entries = all.stream().filter(e -> eligible(e.concept(),target)).toList();
    stable = new HashSet<>();
    if (policy!=null) for (var entry : entries)
      if (identity(entry.concept(),policy)!=null) stable.add(entry.iri());
    var identifiers = new TreeMap<String,JsonNode>();
    for (var e : entries) for (var id : e.concept().get("identifiers")) {
      var type = id.get("identifierType");
      identifiers.putIfAbsent(canonical(type),type);
    }
    var candidates = new ArrayList<Route>();
    for (var field : proposal.get("fields")) {
      var specs = new ArrayList<JsonNode>();
      specs.add(route(field,"NOTATION",null));
      for (var type : identifiers.values()) specs.add(route(field,"IDENTIFIER",type));
      specs.add(route(field,"LABEL",proposal.get("labelPolicy")));
      for (var spec : specs) {
        var route = new Route(spec,entries);
        // An empty dictionary cannot increase any intersection. Keep one for negative diagnostics.
        if (route.keys.isEmpty() && !candidates.isEmpty()) continue;
        candidates.add(route);
        require(candidates.size() <= 13, "CODELIST_SEARCH_LIMIT");
      }
    }
    int primary = (int)candidates.stream().filter(r -> r.field.equals(proposal.get("field").asText())).count();
    for (int mask=1;mask<(1<<candidates.size());mask++) {
      if ((mask & ((1<<primary)-1)) == 0) continue;
      var routes = new ArrayList<Route>();
      for (int i=0;i<candidates.size();i++) if ((mask & (1<<i)) != 0) routes.add(candidates.get(i));
      work += (long)routes.size()*observations.size();
      require(work <= 32_000_000L && System.nanoTime()-start < 120_000_000_000L,"CODELIST_SEARCH_LIMIT");
      score(ruleFor(m,routes),routes);
    }
  }

  private ObjectNode ruleFor(JsonNode m, List<Route> routes) {
    var rule = JSON.createObjectNode().put("ruleVersion",1).put("unmatchedPolicy","PENDING");
    for (String name : List.of("indexRef","indexHash","snapshotHash","publicationSetId","generation","revisionId","edition"))
      rule.set(name,m.get(name));
    var target = (ObjectNode)proposal.get("target").deepCopy();
    target.set("schemeIri",m.get("schemeIri"));
    rule.set("target",target);
    if (policy!=null) rule.set("identityPolicy",policy);
    rule.set("field",proposal.get("field"));
    rule.set("validity",proposal.get("validity"));
    var deps = new LinkedHashSet<String>();
    var specs = rule.putArray("routes");
    for (var r : routes) { specs.add(r.spec); deps.add(r.field); }
    deps.remove(proposal.get("field").asText());
    var ignore = rule.putObject("combination").put("sameField","UNION").put("acrossFields","INTERSECTION")
        .putArray("ignoreEmpty");
    for (var field : proposal.get("ignoreEmpty")) if (deps.contains(field.asText())) ignore.add(field);
    if (proposal.get("validity").has("field")) deps.add(proposal.at("/validity/field").asText());
    rule.set("dependsOn",JSON.valueToTree(deps));
    String id = hash(rule).substring(7);
    return rule.put("ruleId","urn:ouf:codelist:rule:"+id)
        .put("valueMapRef","urn:ouf:codelist:map:"+id+"@"+m.get("publicationSetId").asText());
  }

  private void score(ObjectNode rule, List<Route> routes) {
    var resolver = new CodelistV2Resolver(rule,routes);
    var counts = new Counts();
    var iris = new String[observations.size()];
    var codes = new HashSet<String>();
    var confirmed = new HashSet<String>();
    var longKeys = new HashSet<String>();
    var resolvedShort = new HashSet<String>();
    int index = 0;
    for (var obs : observations) {
      if ((index & 8191) == 0)
        require(System.nanoTime()-start < 120_000_000_000L,"CODELIST_SEARCH_LIMIT");
      var outcome = resolver.apply(obs.fields());
      counts.add(outcome,obs.frequency());
      if (outcome.entry() != null) {
        if (stable.contains(outcome.entry().iri())) {
          counts.stableDistinct++;
          counts.stableRows += obs.frequency();
        }
        String code = confidenceKeys[index];
        if (code.codePointCount(0,code.length())<=4) resolvedShort.add(code);
        else if (longKeys.size()<5) longKeys.add(code);
        if (codes.size() < 5) codes.add(code);
        if (outcome.used().size()>1 && confirmed.size()<2) {
          for (int used : outcome.used().subList(1,outcome.used().size())) {
            String other = normalize(obs.fields().get(routes.get(used).field));
            if (!other.isEmpty() && !other.equals(code)) confirmed.add(code);
          }
        }
        iris[index] = outcome.entry().iri();
      }
      index++;
    }
    var candidate = new Candidate(rule,counts,routes.getFirst().priority);
    if (diagnostic == null || ORDER.compare(candidate,diagnostic)<0) diagnostic = candidate;
    var d = counts.distinct;
    // Short strings collide across lists. Repetition, extra tuple fields and a LABEL alias
    // are not independent support. Normalize for confidence only, never for lexical lookup.
    if (d.matched == 0 || !resolvedShort.isEmpty() && longKeys.size()<5
        && (5*d.matched < 4*(d.total-d.missing) || 5*resolvedShort.size() < 4*shortKeys.size()
        || codes.size()<5 && confirmed.size()<2)) return;
    if (best == null || ORDER.compare(candidate,best)<0) best = candidate;
    // Compare all plausible pairs, even if the current winner does not resolve this tuple.
    for (int i=0;i<iris.length;i++) if (iris[i] != null) {
      if (agreement[i] != null && !agreement[i].equals(iris[i])) divergent = true;
      agreement[i] = iris[i];
    }
  }

  private ObjectNode result(JsonNode evidence, boolean proposed) {
    var result = JSON.createObjectNode();
    result.putArray("extensions").add(PROFILE);
    var summary = result.putObject("summary").put("contract","ouf.codelist.summary.v2");
    summary.put("meaning","Collegamento al concetto del vocabolario valido alla data di riferimento");
    var candidate = best == null ? diagnostic : best;
    var counts = candidate == null ? new Counts() : candidate.counts;
    if (candidate == null) for (var obs : observations) {
      counts.distinct.add("NOT_FOUND",1);
      counts.rows.add("NOT_FOUND",obs.frequency());
    }
    summary.set("distinct",counts.distinct.json());
    summary.set("rows",counts.rows.json());
    summary.putObject("notFound").put("distinct",counts.distinct.notFound).put("rows",counts.rows.notFound);
    String reason = !proposed || counts.distinct.matched == 0 ? "INCOMPATIBLE"
        : best == null ? "INSUFFICIENT_SUPPORT" : divergent ? "DIVERGENT_IRIS" : null;
    summary.putObject("stableReference").put("distinct",reason==null ? counts.stableDistinct : 0)
        .put("rows",reason==null ? counts.stableRows : 0);
    if (reason != null) {
      if (proposed && counts.distinct.matched == 0)
        result.set("receipt",counts.receipt(evidence,candidate.rule,UUID.randomUUID().toString()));
      summary.put("route","").put("status","ABSTAINED").put("reason",reason).put("explanation",switch (reason) {
        case "DIVERGENT_IRIS" -> "Più interpretazioni plausibili indicano concetti diversi";
        case "INSUFFICIENT_SUPPORT" -> "Pochi codici brevi distinti o copertura insufficiente";
        default -> "Nessuna corrispondenza compatibile con la proposta";
      });
      return result;
    }
    var rule = best.rule;
    var descriptions = new LinkedHashMap<String,Set<String>>();
    for (var r : rule.get("routes")) descriptions.computeIfAbsent(r.get("field").asText(), k -> new LinkedHashSet<>())
        .add(switch (r.get("criterion").asText()) {
          case "NOTATION" -> "codice principale";
          case "IDENTIFIER" -> "identificativo del tipo previsto";
          default -> "etichetta";
        });
    summary.put("status",counts.status()).put("route",String.join(" e ",descriptions.values().stream()
        .map(forms -> String.join(" o ",forms)).toList()));
    summary.put("explanation",counts.status().equals("VERIFIED")
        ? "Ogni tupla presente ha una corrispondenza univoca."
        : "Solo una parte delle tuple presenti ha una corrispondenza univoca.");
    var assessment = UUID.randomUUID().toString();
    var receipt = counts.receipt(evidence,rule,assessment);
    result.set("receipt",receipt);
    var published = result.putObject("published").put("contract","ouf.codelist.rule.v2").put("ruleHash",hash(rule));
    published.set("rule",rule);
    published.putObject("verification").put("assessmentRef",assessment).put("receiptHash",hash(receipt));
    shape(published,"published");
    return result;
  }
}

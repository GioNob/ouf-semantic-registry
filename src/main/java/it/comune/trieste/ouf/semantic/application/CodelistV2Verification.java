package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.function.LongConsumer;
import ouf.codelist.v3.G14;
import ouf.codelist.v3.Projection.IdentifierType;
import ouf.codelist.v3.RowIndex;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Resolver.*;

/** Search only the fields attested for this terminal property. No inferred joins. */
final class CodelistV2Verification {
  private record Candidate(ObjectNode rule, Counts counts, int first, boolean exact) {}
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

  interface Blocks {
    List<RowIndex.Outcome> read(String rule, int offset);
    void save(String rule, int offset, List<RowIndex.Outcome> outcomes);
    byte[] progress();
    /** Replaces every block and any earlier progress of this operation. Null starts from scratch. */
    void advance(byte[] progress);
  }
  /** All that a search keeps of the rules already compared. The chain proves which ones and in what order. */
  private record Progress(int compared, String chain, Choice firm, Choice weak, Candidate diagnostic) {}
  /** The best of the plausible rules, and whether any two of them read the same value differently. */
  private static final class Choice {
    private Candidate best;
    private String[] agreement;
    private boolean divergent;
    private Choice() {}
    private Choice(int size) { agreement = new String[size]; }
    private void add(Candidate candidate, String[] iris) {
      if (best == null || ORDER.compare(candidate,best)<0) best = candidate;
      // Compare all plausible pairs, even if the current winner does not resolve this tuple.
      for (int i=0;i<iris.length;i++) if (iris[i] != null) {
        if (agreement[i] != null && !agreement[i].equals(iris[i])) divergent = true;
        agreement[i] = iris[i];
      }
    }
  }
  private static final com.fasterxml.jackson.databind.ObjectMapper STATE = JSON.copy().setVisibility(
      com.fasterxml.jackson.annotation.PropertyAccessor.FIELD,
      com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY);
  private final boolean third;
  private final Blocks blocks;
  private final Runnable fence;
  private final JsonNode proposal;
  private final List<Observation> observations;
  private final String[] confidenceKeys;
  private final Set<String> shortKeys = new HashSet<>();
  private long start = System.nanoTime(), asked;
  private long work;
  private boolean advanced;

  // A durable search yields between blocks. Keep v2's hard work and time bounds for one attempt.
  private void checkTime() {
    long elapsed = System.nanoTime()-start;
    if (advanced && elapsed>=100_000_000_000L)
      throw new it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable(
          java.time.Duration.ZERO,"VERIFY_PROGRESS");
    require(elapsed<120_000_000_000L,"CODELIST_SEARCH_LIMIT");
  }
  /** Rules with their own support, and rules that only a person can confirm. The second never beat the first. */
  private Choice firm, weak;
  private Candidate diagnostic;
  private Set<String> stable = Set.of();
  private ObjectNode policy;
  private Progress saved;
  private int compared;
  private String chain = "";

  private CodelistV2Verification(JsonNode proposal, JsonNode evidence, Runnable fence, Blocks blocks) {
    this.fence = fence;
    this.blocks = blocks;
    third = PROPOSAL3.equals(proposal.path("contract").textValue());
    this.proposal = proposal;
    validate(proposal,evidence.get("context"));
    observations = observations(evidence,third);
    if (third && proposal.get("validity").has("field")) {
      var field = proposal.at("/validity/field").asText();
      observations.sort(Comparator.comparing(o -> o.fields().getOrDefault(field,"")));
    }
    firm = new Choice(observations.size());
    weak = new Choice(observations.size());
    confidenceKeys = new String[observations.size()];
    for (int i=0;i<observations.size();i++) {
      String raw = observations.get(i).fields().get(proposal.get("field").asText());
      String key = raw == null ? "" : normalize(raw);
      confidenceKeys[i] = key;
      if (!key.isEmpty() && key.codePointCount(0,key.length())<=4) shortKeys.add(key);
    }
  }

  static CodelistV2Verification of(JsonNode proposal, JsonNode evidence) {
    return new CodelistV2Verification(proposal,evidence,() -> {},null);
  }

  // Fewer offered columns make fewer combinations. The time spent, instead, says nothing about the proposal.
  private static void bounded(boolean valid) {
    RowModelJson.proposal(valid,"CODELIST_SEARCH_LIMIT",ProposalRefusal.Reason.ROW_SIZE);
  }

  static void validate(JsonNode p, JsonNode context) {
    boolean third = PROPOSAL3.equals(p.path("contract").textValue());
    if (third) shape(p,"proposal",true);
    shape(context,"context");
    shape(p.get("field"),"field");
    shape(p.get("target"),"target");
    shape(p.get("labelPolicy"),"labelPolicy");
    validity(p.path("validity"),context);
    require(p.size() == 7 && (third || "ouf.codelist.proposal.v2".equals(p.path("contract").textValue()))
        && p.path("fields").isArray() && p.get("fields").size() <= 32
        && p.path("ignoreEmpty").isArray(),"CODELIST_PROPOSAL");
    var fields = new HashSet<String>();
    for (var field : p.get("fields")) {
      shape(route(field,"NOTATION",null),"route");
      require(field.size() == 2,"CODELIST_PROPOSAL");
      proposal(fields.add(field.get("field").asText()),"CODELIST_PROPOSAL",ProposalRefusal.Reason.INPUT_DEPENDENCY);
    }
    var ignore = strings(p.get("ignoreEmpty"));
    proposal(p.get("field").equals(p.at("/fields/0/field")) && fields.remove(p.get("field").asText())
        && fields.containsAll(ignore) && ignore.size() == new HashSet<>(ignore).size()
        && !fields.contains(p.at("/validity/field").textValue())
        && !p.get("field").equals(p.at("/validity/field")),"CODELIST_DEPENDENCY",ProposalRefusal.Reason.INPUT_DEPENDENCY);
    for (var field : p.get("ignoreEmpty")) shape(field,"field");
  }

  static ObjectNode evaluate(JsonNode proposal, JsonNode evidence, List<ObjectNode> indexes, Runnable fence) {
    return evaluate(proposal,evidence,new CodelistV2Indexes.Selection(
        indexes.stream().map(CodelistV2Projection::checked).toList(),Map.of()),CodelistV2Identities.NONE,fence);
  }

  static ObjectNode evaluate(JsonNode proposal, JsonNode evidence, CodelistV2Indexes.Selection selection,
                             CodelistV2Identities identities, Runnable fence) {
    return evaluate(proposal,evidence,selection,identities,fence,null);
  }

  static ObjectNode evaluate(JsonNode proposal, JsonNode evidence, CodelistV2Indexes.Selection selection,
                             CodelistV2Identities identities, Runnable fence, Blocks blocks) {
    var search = new CodelistV2Verification(proposal,evidence,fence,blocks);
    boolean proposed = false;
    if (blocks!=null) search.restore();
    for (var index : selection.ready()) {
      fence.run();
      var m = index.manifest();
      proposed |= proposal.at("/target/schemeIri").equals(m.get("schemeIri"));
      same(m,evidence.get("context"),"generation");
      search.policy = identities.policy(m.get("schemeIri").asText());
      require(thirdManifest(m)==search.third,VERSION);
      search.asked = System.nanoTime();
      try { index.compare(search); }
      catch (IllegalArgumentException ex) {
        if (!search.third || !"G14_LIMIT".equals(ex.getMessage())) throw ex;
        var limited = JSON.createObjectNode();
        limited.putArray("extensions").add(THIRD);
        var summary = limited.putObject("summary").put("contract","ouf.codelist.summary.v3")
            .put("status","ABSTAINED").put("reason","G14_LIMIT").put("route","")
            .put("meaning","Nessun collegamento pubblicato").put("explanation","Limite di ricerca raggiunto.");
        // Never because of a cell: here the vocabulary exceeds the projection before any cell is read.
        // Every row stays in doubt.
        var counts = new Counts();
        for (var obs : search.observations) {
          counts.distinct.add("AMBIGUOUS",1);
          counts.rows.add("AMBIGUOUS",obs.frequency());
        }
        summary.set("distinct",counts.distinct.json(true));
        summary.set("rows",counts.rows.json(true));
        return limited;
      }
    }
    if (search.saved!=null) throw search.restart();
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
    // Without a rule nothing is linked: tentative matches must not be counted as such.
    if (!result.has("published")) for (String name : List.of("distinct","rows"))
      if (summary.path(name) instanceof ObjectNode counts) {
        String from = third(result) ? "positive" : "matched", to = third(result) ? "doubt" : "unmatched";
        counts.put(to,counts.path(to).asLong()+counts.path(from).asLong()).put(from,0);
      }
    long degraded = 0;
    for (var count : summary.path("degraded")) degraded += count.asLong();
    if (third(result)) {
      var d = summary.path("distinct");
      var r = summary.path("rows");
      String message = summary.path("explanation").asText();
      summary.put("explanation",message + (message.endsWith(".") ? "" : ".")
          + " Positivi, negativi, dubbi e mancanti tra le righe (" + totals(r)
          + ") e tra le combinazioni distinte (" + totals(d) + "). Vocabolari non verificabili (" + degraded + ").");
      close(result,summary,proposal);
      return;
    }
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

  // The shared exchange names the column and never leaves the route blank.
  private static void close(ObjectNode result, ObjectNode summary, JsonNode proposal) {
    summary.set("field",proposal.get("field"));
    if (!result.has("published")) summary.put("route","Nessuna via pubblicata");
    summary.retain("contract","field","status","reason","distinct","rows","route","meaning","explanation");
  }

  private static String totals(JsonNode counts) {
    return String.join(", ",List.of("positive","negative","doubt","missing").stream()
        .map(k -> counts.path(k).asText()).toList());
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

  /** One vocabulary ready for this search, with nothing of the search itself. */
  record Work(JsonNode manifest, List<Entry> entries, Set<String> stable, List<Route> candidates, int primary) {}

  private static JsonNode type(IdentifierType type) {
    var json = JSON.createObjectNode().put("predicate",type.predicate()).put("value",type.value());
    if (type.language()!=null) json.put("language",type.language());
    if (type.datatype()!=null) json.put("datatype",type.datatype());
    return json;
  }

  /** Asks for the room of the keys and of the largest engine: the rules of a search are compared one at a time. */
  Work prepare(JsonNode m, List<Entry> all, LongConsumer room) {
    var target = proposal.get("target");
    var entries = all.stream().filter(e -> e.eligible(target)).toList();
    long bytes = HeapWeight.list(entries.size());
    room.accept(bytes);
    var stable = new HashSet<String>();
    if (policy!=null) for (var entry : entries)
      if (identity(entry,policy)!=null) stable.add(entry.iri());
    bytes += 48L*stable.size();
    var types = new HashSet<IdentifierType>();
    for (var e : entries) for (var id : e.item().identifiers()) types.add(id.type());
    var identifiers = new TreeMap<String,JsonNode>();
    for (var one : types) identifiers.put(canonical(type(one)),type(one));
    var candidates = new ArrayList<Route>();
    var unused = new HashSet<Route>();
    for (var field : proposal.get("fields")) {
      var specs = new ArrayList<JsonNode>();
      specs.add(route(field,"NOTATION",null));
      for (var type : identifiers.values()) specs.add(route(field,"IDENTIFIER",type));
      specs.add(route(field,"LABEL",proposal.get("labelPolicy")));
      for (var spec : specs) {
        if (third) {
          boolean label = "LABEL".equals(spec.get("criterion").asText());
          ((ObjectNode)spec).put("comparison",label ? "G14" : "EXACT");
          if (label) ((ObjectNode)spec.get("normalization")).put("algorithm","G14");
        }
        var route = new Route(spec,entries);
        // An empty dictionary cannot increase any intersection. Keep one for negative diagnostics.
        boolean empty = route.keys.isEmpty();
        if (empty && !candidates.isEmpty()) continue;
        candidates.add(route);
        bounded(candidates.size() <= 13);
        if (empty) unused.add(route);
        // The engine of the third profile has its own keys.
        if (third) route.keys = Map.of();
        else room.accept(bytes += route.bytes);
      }
    }
    if (third && candidates.stream().anyMatch(r -> !unused.contains(r) && r.field.equals(proposal.get("field").asText())))
      candidates.removeAll(unused);
    if (third) for (var route : candidates) room.accept(bytes += CodelistV3Resolver.weight(route.spec,target,entries));
    int primary = (int)candidates.stream().filter(r -> r.field.equals(proposal.get("field").asText())).count();
    return new Work(m,entries,stable,candidates,primary);
  }

  void compare(Work ready) {
    // Waiting for the vocabulary is not time spent searching.
    start += System.nanoTime()-asked;
    var candidates = ready.candidates();
    int primary = ready.primary();
    stable = ready.stable();
    for (int mask=1;mask<(1<<candidates.size());mask++) {
      if ((mask & ((1<<primary)-1)) == 0) continue;
      var routes = new ArrayList<Route>();
      for (int i=0;i<candidates.size();i++) if ((mask & (1<<i)) != 0) routes.add(candidates.get(i));
      work += (long)routes.size()*observations.size();
      bounded(work <= 32_000_000L);
      checkTime();
      var rule = ruleFor(ready.manifest(),routes);
      if (blocks==null) score(rule,routes,ready.entries());
      else if (!replayed(rule)) {
        score(rule,routes,ready.entries());
        save();
        advanced = true;
        checkTime();
      }
    }
  }

  private void restore() {
    byte[] data = blocks.progress();
    if (data==null) return;
    try { saved = STATE.readValue(data,Progress.class); }
    catch (java.io.IOException otherVersion) { throw restart(); }
    if (saved.compared<1 || !fits(saved.firm) || !fits(saved.weak)) throw restart();
  }

  private boolean fits(Choice choice) {
    return choice!=null && choice.agreement!=null && choice.agreement.length==observations.size();
  }

  // Another version of the rules can leave a different prefix. Discard it and start again, never stop.
  private RuntimeException restart() {
    blocks.advance(null);
    return new it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable(
        java.time.Duration.ZERO,"VERIFY_PROGRESS");
  }

  private boolean replayed(ObjectNode rule) {
    chain = hash(JSON.createArrayNode().add(chain).add(hash(rule)));
    compared++;
    if (saved==null) return false;
    if (compared==saved.compared) {
      if (!chain.equals(saved.chain)) throw restart();
      firm = saved.firm;
      weak = saved.weak;
      diagnostic = saved.diagnostic;
      saved = null;
    }
    return true;
  }

  private void save() {
    try { blocks.advance(STATE.writeValueAsBytes(new Progress(compared,chain,firm,weak,diagnostic))); }
    catch (java.io.IOException invalid) { throw new IllegalArgumentException("CODELIST_CHECKPOINT"); }
  }

  private ObjectNode ruleFor(JsonNode m, List<Route> routes) {
    var rule = JSON.createObjectNode().put("ruleVersion",1).put("unmatchedPolicy","PENDING");
    if (third) {
      rule.put("unmatchedPolicy","CONTINUE");
      // A new rule always carries the current engine, the first of the accepted ones.
      var pins = schemaFor(true).at("/$defs/rule/properties");
      rule.set("engineHash",pins.at("/engineHash/enum/0"));
      rule.set("listsHash",pins.at("/listsHash/const"));
    }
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

  private void score(ObjectNode rule, List<Route> routes, List<Entry> entries) {
    var resolver = third ? null : new CodelistV2Resolver(rule,routes);
    CodelistV3Resolver engine = null;
    boolean exact = false;
    String digest = third ? hash(rule) : null;
    List<RowIndex.Outcome> block = null;
    final int size = 512;
    var counts = new Counts();
    var iris = new String[observations.size()];
    var codes = new HashSet<String>();
    var confirmed = new HashSet<String>();
    var longKeys = new HashSet<String>();
    var resolvedShort = new HashSet<String>();
    int index = 0;
    for (var obs : observations) {
      if ((index & 8191) == 0) checkTime();
      String iri;
      List<Integer> usedRoutes;
      if (third) {
        if (index%size==0) {
          fence.run();
          int end = Math.min(index+size,observations.size());
          block = blocks==null ? null : blocks.read(digest,index);
          if (block==null) {
            if (engine==null) engine = new CodelistV3Resolver(rule,entries);
            block = new ArrayList<>(end-index);
            for (int i=index;i<end;i++) block.add(engine.apply(observations.get(i).fields()));
            // The last block goes straight into the progress of the whole rule.
            if (blocks!=null && end<observations.size()) {
              blocks.save(digest,index,block);
              advanced = true;
            }
            if (blocks==null || end<observations.size()) checkTime();
          }
          require(block.size()==end-index,"CODELIST_CHECKPOINT");
        }
        var outcome = block.get(index%size);
        var result = outcome.result();
        counts.distinct.add(result,1);
        counts.rows.add(result,obs.frequency());
        iri = result.iri();
        exact |= result.kind()==G14.Kind.POSITIVE && result.reason()==G14.Reason.EXACT;
        usedRoutes = outcome.routesUsed().stream().map(RowIndex.Proof::route).toList();
      } else {
        var outcome = resolver.apply(obs.fields());
        counts.add(outcome,obs.frequency());
        iri = outcome.entry()==null ? null : outcome.entry().iri();
        usedRoutes = outcome.used();
      }
      if (iri != null) {
        if (stable.contains(iri)) {
          counts.stableDistinct++;
          counts.stableRows += obs.frequency();
        }
        String code = confidenceKeys[index];
        if (code.codePointCount(0,code.length())<=4) resolvedShort.add(code);
        else if (longKeys.size()<5) longKeys.add(code);
        if (codes.size() < 5) codes.add(code);
        if (usedRoutes.size()>1 && confirmed.size()<2) {
          for (int used : usedRoutes.subList(1,usedRoutes.size())) {
            String other = normalize(obs.fields().get(routes.get(used).field));
            if (!other.isEmpty() && !other.equals(code)) confirmed.add(code);
          }
        }
        iris[index] = iri;
      }
      index++;
    }
    var candidate = new Candidate(rule,counts,routes.getFirst().priority,exact);
    if (diagnostic == null || ORDER.compare(candidate,diagnostic)<0) diagnostic = candidate;
    var d = counts.distinct;
    if (third && !exact) return;
    // Short strings collide across lists. Repetition, extra tuple fields and a LABEL alias
    // are not independent support. Normalize for confidence only, never for lexical lookup.
    if (d.matched == 0 || !resolvedShort.isEmpty() && longKeys.size()<5
        && (5*d.matched < 4*(d.total-d.missing) || 5*resolvedShort.size() < 4*shortKeys.size()
        || codes.size()<5 && confirmed.size()<2)) {
      // With three classes a person confirms the meaning of every column. A few codes that cover the column
      // are worth the question: a regional file never has more than a handful of provinces.
      if (third && (covers(d) || covers(counts.rows))) weak.add(candidate,iris);
      return;
    }
    firm.add(candidate,iris);
  }

  private static boolean covers(CodelistV2Resolver.Coverage seen) {
    return seen.matched>0 && 5*seen.matched >= 4*(seen.total-seen.missing);
  }

  private ObjectNode result(JsonNode evidence, boolean proposed) {
    var result = JSON.createObjectNode();
    result.putArray("extensions").add(third ? THIRD : PROFILE);
    var summary = result.putObject("summary").put("contract",third ? "ouf.codelist.summary.v3" : "ouf.codelist.summary.v2");
    summary.put("meaning","Collegamento al concetto del vocabolario valido alla data di riferimento");
    var choice = firm.best == null ? weak : firm;
    var best = choice.best;
    var candidate = best == null ? diagnostic : best;
    var counts = candidate == null ? new Counts() : candidate.counts;
    if (candidate == null) for (var obs : observations) {
      counts.distinct.add("NOT_FOUND",1);
      counts.rows.add("NOT_FOUND",obs.frequency());
    }
    summary.set("distinct",counts.distinct.json(third));
    summary.set("rows",counts.rows.json(third));
    if (!third) summary.putObject("notFound").put("distinct",counts.distinct.notFound).put("rows",counts.rows.notFound);
    String reason = !proposed || counts.distinct.matched == 0 ? "INCOMPATIBLE"
        : best == null && third && !candidate.exact ? "NO_EXACT_MATCH"
        : best == null ? "INSUFFICIENT_SUPPORT" : choice.divergent ? "DIVERGENT_IRIS" : null;
    if (!third) summary.putObject("stableReference").put("distinct",reason==null ? counts.stableDistinct : 0)
        .put("rows",reason==null ? counts.stableRows : 0);
    if (reason != null) {
      if (proposed && counts.distinct.matched == 0)
        result.set("receipt",counts.receipt(evidence,candidate.rule,UUID.randomUUID().toString()));
      summary.put("route","").put("status","ABSTAINED").put("reason",reason).put("explanation",switch (reason) {
        case "NO_EXACT_MATCH" -> "La sola somiglianza non basta per scegliere il vocabolario. Manca una corrispondenza esatta.";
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
    if (third) summary.put("route","Vie di confronto ("+rule.get("routes").size()
        + "), campi confrontati ("+descriptions.size()+")");
    summary.put("explanation",counts.status().equals("VERIFIED")
        ? "Ogni tupla presente ha una corrispondenza univoca."
        : "Solo una parte delle tuple presenti ha una corrispondenza univoca.");
    if (choice == weak) summary.put("explanation","Pochi codici diversi, che potrebbero comparire anche in altri elenchi. "
        + "Verifica che l’elenco sia quello giusto.");
    var assessment = UUID.randomUUID().toString();
    var receipt = counts.receipt(evidence,rule,assessment);
    result.set("receipt",receipt);
    var published = result.putObject("published").put("contract",third ? RULE3 : "ouf.codelist.rule.v2").put("ruleHash",hash(rule));
    published.set("rule",rule);
    published.putObject("verification").put("assessmentRef",assessment).put("receiptHash",hash(receipt));
    shape(published,"published",third);
    return result;
  }
}

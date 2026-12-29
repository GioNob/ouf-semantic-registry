package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.RowClassMatcher.Match.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;

import it.comune.trieste.ouf.semantic.application.GovernanceService;
import it.comune.trieste.ouf.semantic.application.AssessmentRules;
import java.util.*;
import org.apache.jena.rdf.model.*;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.*;
import org.springframework.stereotype.Component;

/** Asserted terms and subclass paths from the verified local release. */
@Component
public class TableOntology {
  private final OntopiaMirrorProvider mirror;
  public OntopiaMirrorProvider mirror() { return mirror; }
  private final boolean live;
  public record Proof(UUID revision, ClassExpressions domain, ClassExpressions range,
                      Map<String,List<String>> derivation) {
    public boolean valid() {
      return revision != null && resolved(domain) && resolved(range) && derivation != null
          && derivation.values().stream().allMatch(steps -> steps != null && steps.stream().allMatch(Objects::nonNull));
    }
    private static boolean resolved(ClassExpressions role) {
      return role != null && role.problem() == null && role.named() != null && role.declarations() != null
          && role.declarations().stream().allMatch(group -> group != null && !group.isEmpty()
              && group.stream().allMatch(Objects::nonNull));
    }
    public boolean columnRule() { return unrestricted() || derivation.containsKey("intersection"); }
    public boolean unrestricted() {
      return ClassExpressions.NONE.equals(domain)
          && List.of("DOMAIN_UNRESTRICTED").equals(derivation.get("domain"));
    }
  }
  private final Map<String,Proof> proofs;
  private final boolean columnRules;
  private final Map<String,RowModelIndex.Retained> retained;
  private final Map<String,OntopiaIndex.Entry> classes;
  private final OntopiaIndex.Corpus classCorpus;
  private final Map<String, OntopiaIndex.Entry> properties;
  private final Map<String, OntopiaIndex.Entry> relationships;
  private final RowClassMatcher names;
  private final RowClassMatcher attributes;

  public TableOntology(OntopiaMirrorProvider mirror) {
    this(mirror, false);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public TableOntology(OntopiaMirrorProvider mirror,
      @org.springframework.beans.factory.annotation.Value("${ouf.semantic.row-model.live-catalog:false}") boolean live) {
    this(mirror, live, null);
  }

  public TableOntology(OntopiaMirrorProvider mirror, boolean live, Map<String,Proof> proofs) {
    this(mirror,live,proofs,null);
  }

  public TableOntology(OntopiaMirrorProvider mirror, boolean live, Map<String,Proof> proofs, RowModelIndex index) {
    this.retained = index == null ? Map.of() : index.retained();
    this.proofs = proofs;
    this.columnRules = proofs != null && proofs.values().stream().anyMatch(Proof::columnRule);
    this.mirror = mirror;
    this.live = live;
    this.properties = entries("PROPERTY");
    this.relationships = entries("RELATIONSHIP");
    classes = entries("CLASS");
    classCorpus = !retained.isEmpty() ? OntopiaIndex.Corpus.of(List.copyOf(new TreeMap<>(classes).values()))
        : mirror.tableIndex()==null ? null : mirror.tableIndex().corpus("CLASS");
    names = new RowClassMatcher(classes.values());
    var terms = new ArrayList<>(properties.values());
    terms.addAll(relationships.values());
    attributes = new RowClassMatcher(terms);
  }

  private Map<String, OntopiaIndex.Entry> entries(String kind) {
    var entries = new HashMap<String, OntopiaIndex.Entry>();
    var index = mirror.tableIndex();
    if (index != null) {
      var corpus = index.corpus(kind);
      if (corpus != null) for (var entry : corpus.terms())
        if (mirror.admits(entry.uri())) entries.put(entry.uri(), entry);
    }
    // Reserve the entire identity, including a conflicting projection of the opposite kind.
    retained.forEach((iri,kept) -> {
      entries.remove(iri);
      var entry = kept.entry();
      if (kind.equals(entry.definition().type().name())
          || "RELATIONSHIP".equals(kind) && entry.types().contains(OWL.ObjectProperty.getURI()))
        entries.put(iri,entry);
    });
    return Map.copyOf(entries);
  }

  public record Release(String ref, String sourceRef, String contentHash, String companionHash) {}
  public record Vocabularies(Set<String> schemes, boolean valid) {
    public static final Vocabularies ANY = new Vocabularies(Set.of(), true);
    private static final Set<String> PREDICATES = Set.of("controlledVocabulary", "hasControlledVocabulary", "inScheme");

    public static Vocabularies read(Resource term) {
      var schemes = new HashSet<String>();
      for (var statement : term.listProperties().toList()) {
        if (!PREDICATES.contains(Objects.toString(statement.getPredicate().getLocalName(), ""))) continue;
        if (!statement.getObject().isURIResource()) return new Vocabularies(Set.of(), false);
        schemes.add(statement.getResource().getURI());
      }
      return schemes.isEmpty() ? ANY : new Vocabularies(Set.copyOf(schemes), true);
    }

    public boolean allows(String scheme) {
      return valid && (schemes.isEmpty() || schemes.equals(Set.of(scheme)));
    }
  }

  public record Term(String iri, String type, Set<String> rdfTypes, ClassExpressions domain, ClassExpressions range,
                     Release release, Vocabularies vocabularies) {
    public Term(String iri, String type, Set<String> rdfTypes, ClassExpressions domain, ClassExpressions range,
                Release release) {
      this(iri, type, rdfTypes, domain, range, release, Vocabularies.ANY);
    }

    /** Named declarations only. A union is never one of these. */
    public Set<String> domains() { return domain.named(); }
    public Set<String> ranges() { return range.named(); }
    public boolean objectProperty() { return rdfTypes.contains(OWL.ObjectProperty.getURI()); }
  }

  public String generation() {
    if (mirror.tableIndex() == null) throw new GovernanceService.Conflict("SEM_DISCOVERY_MIRROR_UNAVAILABLE");
    return mirror.catalogIdentity();
  }

  public boolean hasClass(String ref) {
    return classes.containsKey(ref);
  }

  public boolean live() { return live; }

  public boolean discoveryDisabled() { return mirror.tableIndex() == null && !mirror.enabled(); }

  public Term property(String ref) {
    return property(ref, "PROPERTY");
  }

  public Term property(String ref, String type) {
    var entry = switch (type) {
      case "PROPERTY" -> properties.get(ref);
      case "RELATIONSHIP" -> relationships.get(ref);
      default -> null;
    };
    if (entry == null) return null;
    var kept = retained.get(ref);
    var release = kept == null
        ? new Release(mirror.tableRelease(), mirror.tableSource(entry), mirror.tableContentHash(entry), mirror.tableCompanionHash(entry))
        : new Release(kept.origin().manifest(), kept.revision().toString(), mirror.tableContentHash(entry), kept.origin().companionHash());
    return effective(new Term(ref, type, entry.types(), entry.domain(), entry.range(), release));
  }

  public boolean automatic() { return proofs != null; }
  public boolean columnRules() { return columnRules; }

  // Never apply mirror deductions to an unrelated local revision with the same IRI.
  public Proof proof(Term term) {
    var proof = proofs == null ? null : proofs.get(term.iri());
    var kept = retained.get(term.iri());
    if (kept != null && (proof == null || !kept.revision().equals(proof.revision())
        || !kept.revision().toString().equals(term.release().sourceRef()))) return null;
    return proof != null && (proof.revision().toString().equals(term.release().sourceRef())
        || mirror.tableRelease().equals(term.release().ref())) ? proof : null;
  }

  public Term effective(Term term) {
    var proof = proof(term);
    return proof == null ? term : new Term(term.iri(), term.type(), term.rdfTypes(),
        proof.domain(), proof.range(), term.release(), proof.columnRule() ? term.vocabularies() : Vocabularies.ANY);
  }

  // OWL object properties have two index entries. CSV always uses the PROPERTY projection.
  private OntopiaIndex.Entry csvEntry(String iri, String kind) {
    if (!mirror.admits(iri)) return null;
    return switch (kind) {
      case "CLASS" -> classes.get(iri);
      case "PROPERTY" -> properties.get(iri);
      default -> null;
    };
  }

  public it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate csvCandidate(String iri, String kind) {
    var entry = csvEntry(iri, kind);
    // A retained revision is usable only as a published member. Never mint a candidate for this mount.
    if (entry == null || retained.containsKey(iri)) throw new GovernanceService.Conflict("SEM_ASSESS_BINDING_STALE");
    return mirror.exact(entry);
  }

  /** Only called after a complete FIT proof. A partial path cannot authorize adoption. */
  public List<CsvTerm> csvTerms(String row, List<String> path, String valueClass) {
    return csvTerms(row, path, valueClass, null);
  }

  public List<CsvTerm> csvTerms(String row, List<String> path, String valueClass, Term published) {
    return csvTerms(row, path, valueClass, published, false);
  }

  public List<CsvTerm> csvTerms(String row, List<String> path, String valueClass, Term published, boolean conditional) {
    var terms = new LinkedHashMap<String,CsvTerm>();
    if (!append(terms, row, "CLASS", "ROW_CLASS")) return List.of();
    for (int i = 0; i < path.size(); i++) {
      String iri = path.get(i);
      boolean last = i == path.size() - 1;
      Term step;
      if (last && published != null) {
        // The validated revision is the source for an active terminal, including native terms.
        // No adoption is authorized by this entry and it needs no mirror definition.
        if (!iri.equals(published.iri()) || !"PROPERTY".equals(published.type())) return List.of();
        var prior = terms.putIfAbsent(iri, new CsvTerm(iri, "PROPERTY", "COLUMN", null));
        if (prior != null && !"PROPERTY".equals(prior.type())) return List.of();
        step = published;
      } else {
        if (!append(terms, iri, "PROPERTY", last ? "COLUMN" : "LINK")) return List.of();
        step = property(iri);
      }
      if (!last && !step.objectProperty()) return List.of();
      if (last && conditional) {
        if (!"COLUMN".equals(terms.get(iri).role())) return List.of();
        continue;
      }
      if (step.objectProperty()) for (String range : new TreeSet<>(step.ranges()))
        if (!OWL.Thing.getURI().equals(range) && !append(terms, range, "CLASS", "RANGE_CLASS")) return List.of();
    }
    if (valueClass != null && !append(terms, valueClass, "CLASS", "RANGE_CLASS")) return List.of();
    return List.copyOf(terms.values());
  }

  private boolean append(Map<String,CsvTerm> terms, String iri, String type, String role) {
    var entry = csvEntry(iri, type);
    if (entry == null) return false;
    var prior = terms.get(iri);
    if (prior != null) return prior.type().equals(type);
    if (terms.size() >= 512) return false;
    terms.put(iri, new CsvTerm(iri, type, role, definition(entry)));
    return true;
  }

  public static Term assertedTerm(Model model, String ref, String type, Release release) {
    var subject = model.getResource(ref);
    return new Term(ref, type, iris(objects(subject, RDF.type)), ClassExpressions.read(subject, RDFS.domain),
        ClassExpressions.read(subject, RDFS.range), release, Vocabularies.read(subject));
  }

  public static Set<String> assertedParents(Model model, String ref) {
    return iris(objects(model.getResource(ref), RDFS.subClassOf));
  }

  public String classRelease() { return mirror.tableRelease(); }

  public Set<String> classParents(String child) {
    return hasClass(child) ? classes.get(child).parents() : Set.of();
  }

  // Keep the conservative graph separate from subclass proofs and build it only on first use.
  private volatile FamilyHierarchy families;

  private FamilyHierarchy families() {
    var graph = families;
    if (graph != null) return graph;
    synchronized (this) {
      if (families == null) {
        var all = new HashMap<>(relationships);
        all.putAll(properties);
        families = new FamilyHierarchy(classes, all.values(), proofs);
      }
      return families;
    }
  }

  public List<String> familyRoots(String iri, String type, List<String> roots) {
    return familyRoots(iri, type, roots, null);
  }

  public boolean needsPublishedFamily(String iri, String type) {
    return switch (type) {
      case "CLASS" -> !hasClass(iri);
      case "PROPERTY" -> !properties.containsKey(iri);
      case "RELATIONSHIP" -> !relationships.containsKey(iri);
      default -> false;
    };
  }

  public List<String> familyRoots(String iri, String type, List<String> roots, FamilyHierarchy published) {
    if (!"CLASS".equals(type) && !"PROPERTY".equals(type) && !"RELATIONSHIP".equals(type)) return List.of();
    return families().reachable(iri, type, roots, published, !needsPublishedFamily(iri, type));
  }

  private static List<RDFNode> objects(Resource subject, Property predicate) {
    return subject.listProperties(predicate).toList().stream().map(Statement::getObject).toList();
  }
  private static Set<String> iris(List<RDFNode> nodes) {
    var result = new TreeSet<String>();
    for (var node : nodes) if (node.isURIResource()) result.add(node.asResource().getURI());
    return Collections.unmodifiableSet(result);
  }

  public record Triple(String subject, String predicate, String object, String release) {}

  /** Empty proof is reflexive (or owl:Thing). Null means this release does not establish subtyping. */
  public List<Triple> subclassProof(String child, String parent) {
    if (child.equals(parent) || OWL.Thing.getURI().equals(parent)) return List.of();
    record Path(String ref, List<Triple> proof) {}
    var seen = new HashSet<String>();
    var queue = new ArrayDeque<Path>();
    queue.add(new Path(child, List.of()));
    seen.add(child);
    while (!queue.isEmpty()) {
      var path = queue.removeFirst();
      if (!hasClass(path.ref())) continue;
      var entry = classes.get(path.ref());
      for (String ref : new TreeSet<>(entry.parents())) {
        if (!seen.add(ref)) continue;
        // Legacy receipts can end on an asserted leaf outside the mirror.
        if (live && (OWL.Thing.getURI().equals(ref) || !hasClass(ref))) continue;
        var proof = new ArrayList<>(path.proof());
        var kept = retained.get(path.ref());
        proof.add(new Triple(path.ref(), RDFS.subClassOf.getURI(), ref,
            kept == null ? mirror.tableRelease() : kept.origin().manifest()));
        if (ref.equals(parent)) return List.copyOf(proof);
        queue.addLast(new Path(ref, proof));
      }
    }
    return null;
  }

  public RowClasses rowClasses(RowClassesRequest request) {
    return rank(request, false);
  }

  public RowClasses historicalRowClasses(RowClassesRequest request) {
    return rank(request, true);
  }

  private Map<String, RowClassMatcher.Match> classMatches(String text, boolean historical) {
    return historical ? names.historical(text) : names.match(text);
  }

  private static final class Observations {
    final Map<String, List<Evidence>> exact = new HashMap<>();
    final Map<String, List<Evidence>> weak = new HashMap<>();

    void add(String iri, boolean scored, Evidence evidence) {
      var target = scored ? exact : weak;
      target.computeIfAbsent(iri, ignored -> new ArrayList<>()).add(evidence);
    }
  }

  private RowClasses rank(RowClassesRequest request, boolean historical) {
    generation();
    var corpus = classCorpus;
    if (corpus == null) return new RowClasses(List.of(), null);
    var columns = request.profileSummary().columns().stream().sorted(Comparator.comparing(Column::ordinal)).toList();
    var labels = new Observations();
    var wholeNames = new HashMap<String,Integer>();
    for (var column : columns) {
      if (historical && column.knownEmpty()) continue;
      // A whole-column match may compete for a place even when a spelling variant
      // is too weak to support a recommendation. Namespace and sector play no role.
      if (!historical && !column.knownEmpty())
        names.historical(column.name()).keySet().forEach(iri -> wholeNames.merge(iri,1,Integer::sum));
      classMatches(column.name(), historical).forEach((iri, match) -> {
        String code = historical || match == EXACT ? "COLUMN_CLASS_LABEL" : "COLUMN_CLASS_LABEL_CONTAINED";
        labels.add(iri, historical || match != WEAK, observation(code, column));
      });
    }
    var hinted = new HashSet<String>();
    var hintRank = new HashMap<String, Double>();
    var definitions = new HashMap<String, Evidence>();
    for (String hint : request.hints()) {
      var matches = names.match(hint);
      if (historical) {
        var historicalMatches = names.historical(hint);
        matches.forEach((iri, match) -> {
          if (match == EXACT) historicalMatches.put(iri, match);
        });
        matches = historicalMatches;
      }
      var named = names.named(hint);
      if (!named.isEmpty()) {
        matches = new HashMap<>();
        for (String iri : named) matches.put(iri, EXACT);
      }
      boolean uniqueContained = matches.values().stream().filter(match -> match == EXACT_CONTAINED).count() == 1;
      matches.forEach((iri, match) -> {
        boolean scored = historical || match != WEAK;
        boolean exact = match == EXACT;
        if (exact || uniqueContained && match == EXACT_CONTAINED) hintRank.merge(iri, exact ? 3.0 : 2.0, Math::max);
        if (scored && !hinted.add(iri)) return;
        labels.add(iri, scored, new Evidence("HINT_CLASS_LABEL", null,
            exact ? Map.of("hint", hint, "match", EXACT.name()) : Map.of("hint", hint)));
      });
      if (named.isEmpty()) {
        var intent = ItalianDiscoveryText.concepts(hint, 48);
        for (var entry : corpus.matching(intent)) {
          if (!mirror.admits(entry.uri())) continue;
          double match = DiscoveryLexicalRanking.definitionMatch(intent, entry.term(), corpus.weights());
          if (match == 0) continue;
          hintRank.merge(entry.uri(), match, Math::max);
          definitions.putIfAbsent(entry.uri(), new Evidence("HINT_CLASS_DEFINITION", null, Map.of()));
        }
      }
    }

    var specificDomains = new HashSet<String>();
    var domains = new Observations();
    var signals = historical ? historicalSignals(columns) : domainSignals(columns, domains, specificDomains);
    var ranked = new ArrayList<Ranked>();
    var extraNames = new TreeMap<String, Ranked>();
    var extraDomains = new TreeMap<String, Ranked>();
    for (var entry : corpus.terms()) {
      if (!mirror.admits(entry.uri())) continue;
      var evidence = new ArrayList<>(labels.exact.getOrDefault(entry.uri(), List.of()));
      var gaps = new ArrayList<String>();
      boolean named = !historical && !evidence.isEmpty();
      int score = evidence.stream().mapToInt(e -> e.code().equals("COLUMN_CLASS_LABEL") ? 2 : 1).sum();
      score = signals.score(entry.uri(), evidence, gaps, score);
      if (named) score = Math.max(1, score);
      // An incompatible range lowers the score, but the domain remains a proposal.
      var hit = new Ranked(entry, evidence, gaps, score, named);
      if (score > 0 || domains.exact.containsKey(entry.uri())) ranked.add(hit);
      else if (labels.weak.containsKey(entry.uri()) || definitions.containsKey(entry.uri())) extraNames.put(entry.uri(), hit);
      else if (domains.weak.containsKey(entry.uri())) extraDomains.put(entry.uri(), hit);
    }
    ranked.sort(Comparator.comparing(Ranked::named).thenComparingInt(Ranked::score).reversed()
        .thenComparing(hit -> hit.entry().uri()));
    String recommended = recommendation(ranked, historical, labels.exact, specificDomains);

    // Keep the relative order of scored classes. Offer additional names
    // before generic attributes, without re-sorting or breaking a tie.
    int position = recommended == null ? 0 : 1;
    while (position < ranked.size() && ranked.get(position).named()) position++;
    ranked.addAll(position, extraNames.values());
    ranked.addAll(extraDomains.values());
    // Reserve room for the person's description before carrying forward heading evidence.
    var byHint = ranked.stream().filter(hit -> hintRank.containsKey(hit.entry().uri()))
        .sorted(Comparator.comparingDouble((Ranked hit) -> hintRank.get(hit.entry().uri())).reversed()
            .thenComparing(hit -> hit.entry().uri())).limit(5).toList();
    if (!byHint.isEmpty() && !byHint.getFirst().entry().uri().equals(recommended)) recommended = null;
    var selected = new LinkedHashMap<String, RowClass>();
    for (var hit : byHint)
      selected.put(hit.entry().uri(), new RowClass(hit.entry().uri(), definition(hit.entry()), List.of(), List.of()));
    ranked.stream().filter(hit -> wholeNames.containsKey(hit.entry().uri()))
        .sorted(Comparator.comparingInt((Ranked hit) -> wholeNames.get(hit.entry().uri())).reversed()
            .thenComparing(hit -> hit.entry().uri()))
        .limit(5).forEach(hit -> {
          if (selected.size() < 5) selected.putIfAbsent(hit.entry().uri(),
              new RowClass(hit.entry().uri(), definition(hit.entry()), List.of(), List.of()));
        });
    for (var hit : ranked) {
      String iri = hit.entry().uri();
      if (selected.size() == 5 && !selected.containsKey(iri)) continue;
      var definition = selected.containsKey(iri) ? selected.get(iri).definition() : definition(hit.entry());
      if (definition.predicate().equals(RDF.type.getURI())) hit.gaps().add("CLASS_DESCRIPTION_MISSING");
      if (definitions.containsKey(iri)) hit.evidence().addFirst(definitions.get(iri));
      hit.evidence().addAll(labels.weak.getOrDefault(iri, List.of()));
      hit.evidence().addAll(domains.weak.getOrDefault(iri, List.of()));
      selected.put(iri, new RowClass(iri, definition, hit.evidence().stream().limit(12).toList(), List.copyOf(hit.gaps())));
    }
    return new RowClasses(List.copyOf(selected.values()), selected.containsKey(recommended) ? recommended : null);
  }

  private record Ranked(OntopiaIndex.Entry entry, List<Evidence> evidence, List<String> gaps, int score, boolean named) {}

  private static String recommendation(List<Ranked> ranked, boolean historical, Map<String, List<Evidence>> matches,
                                       Set<String> specificDomains) {
    String recommended = ranked.isEmpty() || ranked.getFirst().score() < 3
        || (ranked.size() > 1 && ranked.get(1).score() == ranked.getFirst().score()) ? null : ranked.getFirst().entry().uri();
    if (!historical && recommended != null) {
      // Shared attributes rank candidates but cannot by themselves identify a row.
      int names = matches.getOrDefault(recommended, List.of()).size();
      if (names == 0 && !specificDomains.contains(recommended)) recommended = null;
      // A single ambiguous heading may itself be an attribute of a competing class.
      if (names == 1 && matches.size() > 1) recommended = null;
    }
    return recommended;
  }

  @FunctionalInterface
  private interface Signals {
    int score(String iri, List<Evidence> evidence, List<String> gaps, int score);
  }

  private Signals domainSignals(List<Column> columns, Observations domains, Set<String> specificDomains) {
    for (var column : columns) {
      if (column.knownEmpty()) continue;
      var best = new HashMap<String, Evidence>();
      var weak = new HashMap<String, Evidence>();
      var matches = attributes.match(column.name());
      for (String iri : new TreeSet<>(matches.keySet())) {
        var hit = properties.getOrDefault(iri, relationships.get(iri));
        // A union does not identify one class, so it is no evidence for any of its members.
        if (hit.unsupportedDomain() || hit.domains().size() != 1) continue;
        String domain = hit.domains().iterator().next();
        if (OWL.Thing.getURI().equals(domain) || !hasClass(domain)) continue;
        var evidence = observation(compatibility(hit, column), column, Map.of("propertyIri", iri,"domain",domain));
        if (matches.get(iri) == WEAK) weak.putIfAbsent(domain, evidence);
        else best.merge(domain, evidence, (a, b) -> weight(b) > weight(a) ? b : a);
      }
      best.forEach((domain, evidence) -> {
        domains.add(domain, true, evidence);
        if (best.size() == 1 && weight(evidence) > 0) specificDomains.add(domain);
      });
      weak.keySet().removeAll(best.keySet());
      weak.forEach((domain, evidence) -> domains.add(domain, false, evidence));
    }
    return (iri, evidence, gaps, score) -> {
      var covered = domains.exact.getOrDefault(iri, List.of());
      for (var signal : covered) {
        evidence.add(signal);
        score += weight(signal);
        if (weight(signal) < 0 && !gaps.contains(signal.code())) gaps.add(signal.code());
      }
      if (!covered.isEmpty() && covered.size() < columns.size()) gaps.add("PARTIAL_COLUMN_COVERAGE");
      return score;
    };
  }

  // Preserve the pre-v2 D-129 ranking only for requests without dynamic negotiation.
  private static Signals historicalSignals(List<Column> columns) {
    final String SCHOOL = OntopiaSnapshot.ONTO + "School/";
    var referenceCode = columns.stream().filter(TableOntology::institutionReference)
        .filter(c -> columnKey(c).contains("codice")).findFirst();
    var referenceName = columns.stream().filter(TableOntology::institutionReference)
        .filter(c -> c.dataType() == DataType.STRING)
        .filter(c -> {
          String name = columnKey(c);
          return name.equals("istitutoriferimento") || name.equals("istitutodiriferimento")
              || name.contains("denominazione") || name.contains("nome");
        }).findFirst();
    var siteFlags = columns.stream().filter(c -> !c.knownEmpty() && c.dataType() == DataType.BOOLEAN)
        .filter(c -> {
          var words = ItalianDiscoveryText.tokens(c.name());
          return words.stream().anyMatch(w -> w.startsWith("sede") || w.startsWith("plesso") || w.startsWith("indicazionesede"));
        }).limit(2).toList();
    var localCode = columns.stream().filter(c -> !c.knownEmpty())
        .filter(c -> Set.of("codice_meccanografico", "codicescuola", "codice_scuola", "codiceistituto")
            .contains(c.name().toLowerCase(Locale.ROOT))).findFirst();

    return (iri, evidence, gaps, score) -> {
      boolean site = Set.of(SCHOOL + "Sede", SCHOOL + "Plesso", SCHOOL + "PlessoScolastico").contains(iri);
      boolean institution = (SCHOOL + "IstituzioneScolastica").equals(iri);
      if ((site || institution) && (referenceCode.isPresent() || referenceName.isPresent() || !siteFlags.isEmpty()
          || localCode.isPresent())) {
        referenceCode.ifPresent(c -> evidence.add(observation("REFERENCE_INSTITUTION_CODE", c)));
        referenceName.ifPresent(c -> evidence.add(observation("REFERENCE_INSTITUTION_NAME", c)));
        siteFlags.forEach(c -> evidence.add(observation("SITE_FLAG", c)));
        localCode.ifPresent(c -> evidence.add(observation("ROW_SCHOOL_CODE", c)));
        if (site) {
          score += (referenceCode.isPresent() ? 3 : 0) + (referenceName.isPresent() ? 2 : 0) + 2 * siteFlags.size();
          if (siteFlags.isEmpty()) gaps.add("SITE_FLAG_MISSING");
          if (referenceCode.isEmpty() || referenceName.isEmpty()) gaps.add("REFERENCE_INSTITUTION_INCOMPLETE");
        } else {
          score += (localCode.isPresent() ? 1 : 0) + (referenceCode.isPresent() ? 2 : 0)
              + (referenceName.isPresent() ? 1 : 0);
          if (referenceCode.isPresent() || referenceName.isPresent() || !siteFlags.isEmpty())
            gaps.add("ROW_IDENTITY_DISTINCT_FROM_REFERENCE_INSTITUTION_UNRESOLVED");
        }
        score = Math.max(1, score);
      }
      return score;
    };
  }

  private static String columnKey(Column column) {
    return String.join("", ItalianDiscoveryText.tokens(column.name()));
  }

  private static boolean institutionReference(Column column) {
    String name = columnKey(column);
    return !column.knownEmpty() && name.contains("riferimento")
        && (name.contains("istitut") || name.contains("circolo"));
  }

  private String compatibility(OntopiaIndex.Entry entry, Column column) {
    if (entry.unsupportedRange() || entry.term().ranges().isEmpty() || column.dataType() == DataType.UNKNOWN)
      return "DOMAIN_ONLY";
    if (entry.types().contains(OWL.ObjectProperty.getURI()))
      return column.dataType() == DataType.IRI ? "DOMAIN_COMPATIBLE" : "OBJECT_RESOLUTION_REQUIRED";
    for (String range : entry.term().ranges()) {
      var expected = AssessmentRules.expectedLiteral(column.dataType(), range, live);
      if (expected == DataType.UNKNOWN) return "DOMAIN_ONLY";
      if (!AssessmentRules.acceptsLiteral(column.dataType(), expected))
        return "RANGE_TYPE_INCOMPATIBLE";
    }
    return "DOMAIN_COMPATIBLE";
  }

  private static int weight(Evidence signal) {
    return switch (signal.code()) {
      case "DOMAIN_COMPATIBLE" -> 2;
      case "RANGE_TYPE_INCOMPATIBLE" -> -2;
      default -> 1;
    };
  }

  private static Evidence observation(String code, Column column) {
    return observation(code, column, Map.of("name",column.name()));
  }

  private static Evidence observation(String code, Column column, Map<String,String> facts) {
    var details = new HashMap<String,Object>(facts);
    details.put("dataType",column.dataType());
    if (column.nonNullCount()!=null) details.put("nonNullCount",column.nonNullCount());
    return new Evidence(code,column.ordinal(),details);
  }

  private Definition definition(OntopiaIndex.Entry entry) {
    var model = ModelFactory.createDefaultModel();
    try {
      RDFParser.fromString(entry.definition().rdf()).lang(Lang.NTRIPLES).parse(model);
      var subject = model.getResource(entry.uri());
      var historical = retained.containsKey(entry.uri()) ? null : mirror.historicalLabel(entry);
      for (var predicate : List.of(SKOS.definition, RDFS.comment, DCTerms.description, DC.description,
          SKOS.prefLabel, RDFS.label, DCTerms.title, DC.title, SKOS.altLabel)) {
        var quote = objects(subject, predicate).stream().filter(RDFNode::isLiteral).map(RDFNode::asLiteral)
            .filter(value -> !value.getLexicalForm().isBlank())
            .min(Comparator.comparingInt(TableOntology::languagePriority).thenComparing(Literal::getLexicalForm)
                .thenComparing(Literal::getLanguage));
        if (historical != null && predicate.getURI().equals(historical.predicate()))
          return new Definition(historical.value(), predicate.getURI(),
              historical.sourceRef(), mirror.tableRelease(), historical.fileSha256());
        if (quote.isPresent()) return citation(entry, predicate, quote.get().getLexicalForm());
      }
      return citation(entry, RDF.type, entry.definition().type() == OntopiaSnapshot.Kind.CLASS
          ? (subject.hasProperty(RDF.type, OWL.Class) ? OWL.Class.getURI() : RDFS.Class.getURI())
          : new TreeSet<>(entry.types()).first());
    } finally {
      model.close();
    }
  }

  private Definition citation(OntopiaIndex.Entry entry, Property predicate, String value) {
    var kept = retained.get(entry.uri());
    if (kept != null) return new Definition(value,predicate.getURI(),kept.origin().source(),
        kept.origin().manifest(),kept.origin().fileHash());
    return new Definition(value, predicate.getURI(), mirror.tableSource(entry), mirror.tableRelease(), entry.definition().fileSha256());
  }

  private static int languagePriority(Literal literal) {
    return switch (literal.getLanguage().toLowerCase(Locale.ROOT).split("-", 2)[0]) {
      case "it" -> 0;
      case "en" -> 1;
      case "" -> 2;
      default -> 3;
    };
  }
}

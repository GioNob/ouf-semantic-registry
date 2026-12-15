package it.comune.trieste.ouf.semantic.adapters.discovery;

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
  private final Map<String, OntopiaIndex.Entry> properties;
  private final Map<String, OntopiaIndex.Entry> relationships;
  private final Map<String, List<ClassLabel>> classLabels = new HashMap<>();

  public TableOntology(OntopiaMirrorProvider mirror) {
    this.mirror = mirror;
    this.properties = entries("PROPERTY");
    this.relationships = entries("RELATIONSHIP");
    for (var entry : entries("CLASS").values()) {
      for (var label : entry.term().labels()) {
        var words = OntopiaKeywords.words(label.text(), italian(label.language()));
        if (words.isEmpty()) continue;
        var forms = words.stream().map(word -> forms(word, label.language())).toList();
        var phrase = new ClassLabel(entry.uri(), words.stream().map(ItalianDiscoveryText::stripAccents).toList(), forms);
        for (int i = 0; i < words.size(); i++) {
          for (String first : forms.get(i))
            classLabels.computeIfAbsent(first, ignored -> new ArrayList<>()).add(phrase);
          if (!DiscoveryStopWords.WORDS.contains(words.get(i))) break;
        }
      }
    }
  }

  private enum Match { INFLECTED, CONTAINED, EXACT }

  private record ClassLabel(String iri, List<String> literal, List<Set<String>> forms) {
    Match match(List<String> column, int start) {
      int at = start;
      boolean inflected = false;
      for (int i = 0; i < literal.size(); i++) {
        if (at == column.size() || !literal.get(i).equals(column.get(at))) {
          if (DiscoveryStopWords.WORDS.contains(literal.get(i))) continue;
          if (at == column.size() || !forms.get(i).contains(column.get(at))) return null;
          inflected = true;
        }
        at++;
      }
      if (at == start) return null;
      if (inflected) return Match.INFLECTED;
      return start == 0 && at == column.size() ? Match.EXACT : Match.CONTAINED;
    }
  }

  private static boolean italian(String language) {
    return language.equals("it") || language.equals("und");
  }

  private static Set<String> forms(String spelling, String language) {
    String word = ItalianDiscoveryText.stripAccents(spelling);
    var forms = new HashSet<String>();
    forms.add(word);
    if (word.length() < 3) return forms;
    String root = word.substring(0, word.length() - 1);
    // Keep literal matching accent-insensitive, but a stressed final vowel is invariable.
    if (italian(language) && spelling.charAt(spelling.length() - 1) == word.charAt(word.length() - 1))
      italianForms(word, root, forms);
    if (language.equals("en") || language.equals("und")) {
      if (word.endsWith("ies")) forms.add(word.substring(0, word.length() - 3) + "y");
      if (word.endsWith("y")) forms.add(root + "ies");
      if (word.endsWith("s") && !word.endsWith("ss")) forms.add(root);
      if (word.matches(".*(ss|ch|sh|x|z)es")) forms.add(word.substring(0, word.length() - 2));
      forms.add(word + (word.matches(".*(s|ch|sh|x|z)") ? "es" : "s"));
    }
    return forms;
  }

  // One step only. Without stress or a lexicon both hard and soft -co/-go plurals
  // are possible, and a plural in -i can have several singulars.
  private static void italianForms(String word, String root, Set<String> forms) {
    switch (word.charAt(word.length() - 1)) {
      case 'a' -> forms.add(root + (root.endsWith("c") || root.endsWith("g") ? "he" : "e"));
      case 'o' -> {
        if (root.endsWith("c") || root.endsWith("g")) forms.add(root + "hi");
        // Includes -cio/-ci and -gio/-gi. Never double the unstressed i.
        forms.add(root.endsWith("i") ? root : root + "i");
      }
      case 'e' -> {
        if (word.endsWith("che") || word.endsWith("ghe"))
          forms.add(root.substring(0, root.length() - 1) + "a");
        else {
          if (!root.endsWith("c") && !root.endsWith("g")) forms.add(root + "a");
          forms.add(root + "i");
        }
      }
      case 'i' -> {
        if (word.endsWith("ii")) return;
        forms.add(word + "o");
        if (word.endsWith("chi") || word.endsWith("ghi"))
          forms.add(root.substring(0, root.length() - 1) + "o");
        else {
          forms.add(root + "o");
          forms.add(root + "e");
        }
      }
    }
  }

  private Map<String, OntopiaIndex.Entry> entries(String kind) {
    var entries = new HashMap<String, OntopiaIndex.Entry>();
    var index = mirror.tableIndex();
    if (index != null) {
      var corpus = index.corpus(kind);
      if (corpus != null) for (var entry : corpus.terms())
        if (mirror.admits(entry.uri())) entries.put(entry.uri(), entry);
    }
    return Map.copyOf(entries);
  }

  public record Release(String ref, String sourceRef, String contentHash, String companionHash) {}
  public record Term(String iri, String type, Set<String> rdfTypes, Set<String> domains, Set<String> ranges,
                     boolean unsupportedDomain, boolean unsupportedRange, Release release) {
    public boolean objectProperty() { return rdfTypes.contains(OWL.ObjectProperty.getURI()); }
  }

  public String generation() {
    if (mirror.tableIndex() == null) throw new GovernanceService.Conflict("SEM_DISCOVERY_MIRROR_UNAVAILABLE");
    return mirror.checkpointIdentity();
  }

  public boolean hasClass(String ref) {
    return mirror.admits(ref) && mirror.tableIndex().classEntry(ref) != null;
  }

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
    return new Term(ref, entry.definition().type().name(), entry.types(), entry.domains(), entry.term().ranges(),
        entry.unsupportedDomain(), entry.unsupportedRange(), new Release(mirror.tableRelease(), mirror.tableSource(entry),
        mirror.tableContentHash(entry), mirror.tableCompanionHash(entry)));
  }

  public static Term assertedTerm(Model model, String ref, String type, Release release) {
    var subject = model.getResource(ref);
    var domains = objects(subject, RDFS.domain);
    var ranges = objects(subject, RDFS.range);
    return new Term(ref, type, iris(objects(subject, RDF.type)), iris(domains), iris(ranges),
        domains.stream().anyMatch(node -> !node.isURIResource()),
        ranges.stream().anyMatch(node -> !node.isURIResource()), release);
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
      var entry = mirror.tableIndex().classEntry(path.ref());
      for (String ref : new TreeSet<>(entry.parents())) {
        if (!seen.add(ref)) continue;
        var proof = new ArrayList<>(path.proof());
        proof.add(new Triple(path.ref(), RDFS.subClassOf.getURI(), ref, mirror.tableRelease()));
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

  private Map<String, Match> classMatches(OntopiaIndex.Corpus corpus, String name, boolean historical) {
    var codes = new HashMap<String, Match>();
    if (!historical) {
      var words = ItalianDiscoveryText.tokens(name);
      for (int i = 0; i < words.size(); i++) {
        for (var label : classLabels.getOrDefault(words.get(i), List.of())) {
          var match = label.match(words, i);
          if (match != null) codes.merge(label.iri(), match, (a, b) -> a.compareTo(b) >= 0 ? a : b);
        }
      }
    }
    // A concept search may also match a stem. It must not upgrade an inflection.
    for (var hit : exact(corpus, name)) {
      if (!mirror.admits(hit.uri()) || codes.containsKey(hit.uri())) continue;
      if (historical || literalConceptMatch(hit, name)) codes.put(hit.uri(), Match.EXACT);
      else if (hit.term().localName().equals(ItalianDiscoveryText.concepts(name, 16)))
        codes.put(hit.uri(), Match.INFLECTED);
    }
    return codes;
  }

  private RowClasses rank(RowClassesRequest request, boolean historical) {
    generation();
    var corpus = mirror.tableIndex().corpus("CLASS");
    if (corpus == null) return new RowClasses(List.of(), null);
    var columns = request.profileSummary().columns().stream().sorted(Comparator.comparing(Column::ordinal)).toList();
    var matches = new HashMap<String, List<Evidence>>();
    var proposals = new HashMap<String, List<Evidence>>();
    for (var column : columns) {
      if (historical && column.nonNullCount() == 0) continue;
      classMatches(corpus, column.name(), historical).forEach((iri, match) -> {
        String code = match == Match.EXACT ? "COLUMN_CLASS_LABEL" : "COLUMN_CLASS_LABEL_CONTAINED";
        var target = match == Match.INFLECTED ? proposals : matches;
        target.computeIfAbsent(iri, ignored -> new ArrayList<>()).add(observation(code, column));
      });
    }
    var hinted = new HashSet<String>();
    for (String hint : request.hints()) for (var hit : exact(corpus, hint)) {
      if (!mirror.admits(hit.uri())) continue;
      var target = historical || literalConceptMatch(hit, hint) ? matches : proposals;
      if (target == matches && !hinted.add(hit.uri())) continue;
      target.computeIfAbsent(hit.uri(), ignored -> new ArrayList<>())
          .add(new Evidence("HINT_CLASS_LABEL", null, Map.of("hint", hint)));
    }

    var specificDomains = new HashSet<String>();
    var signals = historical ? historicalSignals(columns) : domainSignals(columns, specificDomains);
    record Ranked(OntopiaIndex.Entry entry, List<Evidence> evidence, List<String> gaps, int score, boolean named) {}
    var ranked = new ArrayList<Ranked>();
    for (var entry : corpus.terms()) {
      if (!mirror.admits(entry.uri())) continue;
      var evidence = new ArrayList<>(matches.getOrDefault(entry.uri(), List.of()));
      var gaps = new ArrayList<String>();
      boolean named = !historical && !evidence.isEmpty();
      int score = evidence.stream().mapToInt(e -> e.code().equals("COLUMN_CLASS_LABEL") ? 2 : 1).sum();
      score = signals.score(entry.uri(), evidence, gaps, score);
      if (named) score = Math.max(1, score);
      if (score <= 0 && !proposals.containsKey(entry.uri())) continue;
      evidence.addAll(proposals.getOrDefault(entry.uri(), List.of()));
      ranked.add(new Ranked(entry, evidence.stream().limit(12).toList(), gaps, score, named));
    }
    // Compute the recommendation independently of proposal-only matches.
    ranked.sort(Comparator.comparing(Ranked::named).thenComparingInt(Ranked::score).reversed()
        .thenComparing(hit -> hit.entry().uri()));
    String recommended = ranked.isEmpty() || ranked.getFirst().score() < 3
        || (ranked.size() > 1 && ranked.get(1).score() == ranked.getFirst().score()) ? null : ranked.getFirst().entry().uri();
    if (!historical && recommended != null) {
      // Shared attributes rank candidates but cannot by themselves identify a row.
      int names = matches.getOrDefault(recommended, List.of()).size();
      if (names == 0 && !specificDomains.contains(recommended)) recommended = null;
      // A single ambiguous heading may itself be an attribute of a competing class.
      if (names == 1 && matches.size() > 1) recommended = null;
    }
    // Keep proposed classes in the bounded shortlist without displacing a recommendation.
    if (!proposals.isEmpty()) {
      String winner = recommended;
      ranked.sort(Comparator.comparingInt((Ranked hit) -> hit.entry().uri().equals(winner) ? 0
          : hit.named() || proposals.containsKey(hit.entry().uri()) ? 1 : 2));
    }
    var candidates = ranked.stream().limit(5).map(hit -> {
      var definition = definition(hit.entry());
      if (definition.predicate().equals(RDF.type.getURI())) hit.gaps().add("CLASS_DESCRIPTION_MISSING");
      return new RowClass(hit.entry().uri(), definition, hit.evidence(), List.copyOf(hit.gaps()));
    }).toList();
    return new RowClasses(candidates, recommended);
  }

  @FunctionalInterface
  private interface Signals {
    int score(String iri, List<Evidence> evidence, List<String> gaps, int score);
  }

  private Signals domainSignals(List<Column> columns, Set<String> specificDomains) {
    // Each observed column counts once per domain, even for synonymous properties.
    var domains = new HashMap<String, Map<Integer, Evidence>>();
    for (var column : columns) {
      if (column.nonNullCount() == 0) continue;
      var owners = new HashSet<String>();
      for (String kind : List.of("PROPERTY", "RELATIONSHIP")) {
        var terms = mirror.tableIndex().corpus(kind);
        if (terms == null) continue;
        for (var hit : exact(terms, column.name()).stream().sorted(Comparator.comparing(OntopiaIndex.Entry::uri)).toList()) {
          if (!mirror.admits(hit.uri()) || hit.unsupportedDomain() || hit.domains().size() != 1
              || !literalConceptMatch(hit, column.name())) continue;
          String domain = hit.domains().iterator().next();
          if (OWL.Thing.getURI().equals(domain) || !hasClass(domain)) continue;
          owners.add(domain);
          String code = compatibility(hit, column);
          var evidence = new Evidence(code, column.ordinal(), Map.of("propertyIri", hit.uri(), "domain", domain,
              "dataType", column.dataType(), "nonNullCount", column.nonNullCount()));
          domains.computeIfAbsent(domain, ignored -> new TreeMap<>()).merge(column.ordinal(), evidence,
              (left, right) -> weight(left) >= weight(right) ? left : right);
        }
      }
      if (owners.size() == 1) {
        String domain = owners.iterator().next();
        if (weight(domains.get(domain).get(column.ordinal())) > 0) specificDomains.add(domain);
      }
    }
    return (iri, evidence, gaps, score) -> {
      var covered = domains.getOrDefault(iri, Map.of());
      for (var signal : covered.values()) {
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
    var siteFlags = columns.stream().filter(c -> c.nonNullCount() > 0 && c.dataType() == DataType.BOOLEAN)
        .filter(c -> {
          var words = ItalianDiscoveryText.tokens(c.name());
          return words.stream().anyMatch(w -> w.startsWith("sede") || w.startsWith("plesso") || w.startsWith("indicazionesede"));
        }).limit(2).toList();
    var localCode = columns.stream().filter(c -> c.nonNullCount() > 0)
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
    return column.nonNullCount() > 0 && name.contains("riferimento")
        && (name.contains("istitut") || name.contains("circolo"));
  }

  private static String compatibility(OntopiaIndex.Entry entry, Column column) {
    if (entry.unsupportedRange() || entry.term().ranges().isEmpty() || column.dataType() == DataType.UNKNOWN)
      return "DOMAIN_ONLY";
    if (entry.types().contains(OWL.ObjectProperty.getURI()))
      return column.dataType() == DataType.IRI ? "DOMAIN_COMPATIBLE" : "OBJECT_RESOLUTION_REQUIRED";
    for (String range : entry.term().ranges()) {
      var expected = AssessmentRules.literalType(range);
      if (expected == DataType.UNKNOWN) return "DOMAIN_ONLY";
      if (column.dataType() != expected && !(column.dataType() == DataType.INTEGER && expected == DataType.DECIMAL))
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

  private static boolean literalConceptMatch(OntopiaIndex.Entry hit, String text) {
    var words = ItalianDiscoveryText.literalConcepts(text);
    return ItalianDiscoveryText.literalConcepts(hit.localName()).equals(words)
        || hit.term().labels().stream().anyMatch(label -> ItalianDiscoveryText.literalConcepts(label.text()).equals(words));
  }

  private static List<OntopiaIndex.Entry> exact(OntopiaIndex.Corpus corpus, String text) {
    var tokens = ItalianDiscoveryText.concepts(text, 16);
    if (tokens.isEmpty()) return List.of();
    return corpus.matching(tokens).stream().filter(entry -> entry.term().localName().equals(tokens)
        || entry.term().labels().stream().anyMatch(label -> label.tokens().equals(tokens))).toList();
  }

  private static Evidence observation(String code, Column column) {
    return new Evidence(code, column.ordinal(), Map.of("name", column.name(), "dataType", column.dataType(),
        "nonNullCount", column.nonNullCount()));
  }

  private Definition definition(OntopiaIndex.Entry entry) {
    var model = ModelFactory.createDefaultModel();
    try {
      RDFParser.fromString(entry.definition().rdf()).lang(Lang.NTRIPLES).parse(model);
      var subject = model.getResource(entry.uri());
      for (var predicate : List.of(SKOS.definition, RDFS.comment, DCTerms.description, DC.description,
          SKOS.prefLabel, RDFS.label, DCTerms.title, DC.title, SKOS.altLabel)) {
        var quote = objects(subject, predicate).stream().filter(RDFNode::isLiteral).map(RDFNode::asLiteral)
            .filter(value -> !value.getLexicalForm().isBlank())
            .min(Comparator.comparingInt(TableOntology::languagePriority).thenComparing(Literal::getLexicalForm)
                .thenComparing(Literal::getLanguage));
        if (quote.isPresent()) return citation(entry, predicate, quote.get().getLexicalForm());
      }
      return citation(entry, RDF.type, subject.hasProperty(RDF.type, OWL.Class) ? OWL.Class.getURI() : RDFS.Class.getURI());
    } finally {
      model.close();
    }
  }

  private Definition citation(OntopiaIndex.Entry entry, Property predicate, String value) {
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

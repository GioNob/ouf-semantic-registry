package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshot.Kind.*;

import it.comune.trieste.ouf.semantic.domain.ItalianTermLabel;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ForkJoinPool;
import org.apache.jena.graph.Triple;
import org.apache.jena.rdf.model.*;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.*;

/** Search projection of the hash-verified N-Triples already stored in snapshot format 1. */
final class OntopiaIndex {
  private static final java.util.regex.Pattern EXPLICIT_ALIAS = java.util.regex.Pattern.compile(
      "(?iu)(?:anche (?:dett[oaie]|chiamat[oaie]|not[oaie] come)|sinonimo di)\\s+" +
      "[\"\\u00ab\\u201c]([^\"\\u00bb\\u201d]{1,160})[\"\\u00bb\\u201d]");

  record Entry(OntopiaSnapshot.Definition definition, DiscoveryLexicalRanking.Term term, String localName, String italianLabel,
               Set<String> parents, ClassExpressions domain, ClassExpressions range, Set<String> schemes,
               Set<String> types, Set<String> values, List<String> versions) {
    String uri() { return definition.uri(); }
    Set<String> domains() { return domain.named(); }
    boolean unsupportedDomain() { return domain.anonymous(); }
    boolean unsupportedRange() { return range.anonymous(); }
    String domainGap(boolean unions) {
      if (definition.type() != PROPERTY && definition.type() != RELATIONSHIP) return null;
      var declarations = domain.declarations(unions);
      if (declarations == null) return "DOMAIN_EXPRESSION_UNRESOLVED";
      return declarations.isEmpty() ? "DOMAIN_EVIDENCE_MISSING" : null;
    }
  }
  record Corpus(List<Entry> terms, DiscoveryLexicalRanking.Corpus weights, Map<String, List<Entry>> postings) {
    static Corpus of(List<Entry> entries) {
      var index = new HashMap<String, List<Entry>>();
      var counts = new HashMap<String, Integer>();
      for (var entry : entries) {
        var tokens = entry.term().vocabulary();
        for (String token : tokens) counts.merge(token, 1, Integer::sum);
        entry.term().commentForms().forEach(tokens::addAll);
        for (String token : tokens) index.computeIfAbsent(token, ignored -> new ArrayList<>()).add(entry);
      }
      index.replaceAll((token, hits) -> List.copyOf(hits));
      return new Corpus(List.copyOf(entries), DiscoveryLexicalRanking.Corpus.fromCounts(entries.size(), counts),
          Map.copyOf(index));
    }

    Set<Entry> matching(Set<String> intent) {
      var matches = new LinkedHashSet<Entry>();
      for (String token : intent) matches.addAll(postings.getOrDefault(token, List.of()));
      return matches;
    }
  }

  private final Map<String, Corpus> corpora;
  private final Map<String, Set<String>> subclasses;
  private final Map<String, Entry> classes;
  private final Map<String, Set<String>> valuesByRange;
  private final Set<String> iris;
  private final Set<String> unreadable = new HashSet<>();
  private final Set<String> unreadableTerms = new HashSet<>();
  boolean unreadable(String iri) { return unreadableTerms.contains(iri); }
  boolean incomplete(String file) { return unreadable.contains(file); }
  final String sha256;

  OntopiaIndex(OntopiaSnapshot.Verified snapshot) { this(snapshot, Map.of()); }

  OntopiaIndex(OntopiaSnapshot.Verified snapshot,
      Map<OntopiaSnapshot.Key, OntopiaHistoricalLabels.Assertion> historical) {
    var kinds = new EnumMap<OntopiaSnapshot.Kind, List<Entry>>(OntopiaSnapshot.Kind.class);
    var children = new TreeMap<String, Set<String>>();
    var classEntries = new TreeMap<String, Entry>();
    var rangeValues = new HashMap<String, Set<String>>();
    long start = System.nanoTime();
    var definitions = snapshot.definitions();
    var metadata = new Metadata();
    for (int i = 0; i < definitions.size(); i++) {
      var definition = definitions.get(i);
      String next = i + 1 < definitions.size() ? definitions.get(i + 1).ontologyRdf() : null;
      var key = new OntopiaSnapshot.Key(definition.uri(), definition.type());
      Entry entry;
      try { entry = project(definition, historical.get(key), metadata, next); }
      catch (org.apache.jena.riot.RiotException malformed) {
        unreadable.add(definition.sourceFile());
        unreadableTerms.add(definition.uri());
        org.slf4j.LoggerFactory.getLogger(OntopiaIndex.class).warn(
            "mirror term excluded position={} cause=ONTOPIA_TERM_RDF_INVALID",i);
        continue;
      }
      kinds.computeIfAbsent(definition.type(), ignored -> new ArrayList<>()).add(entry);
      if (definition.type() == CLASS) {
        classEntries.put(entry.uri(), entry);
        for (String parent : entry.parents()) children.computeIfAbsent(parent, ignored -> new TreeSet<>()).add(entry.uri());
      }
      if (definition.type() == CONCEPT) {
        for (String range : entry.types()) rangeValues.computeIfAbsent(range, ignored -> new HashSet<>()).addAll(entry.values());
        for (String scheme : entry.schemes()) rangeValues.computeIfAbsent(scheme, ignored -> new HashSet<>()).addAll(entry.values());
      }
    }
    long projectedAt = System.nanoTime();
    corpora = buildCorpora(kinds);
    classes = Map.copyOf(classEntries);
    subclasses = Map.copyOf(children);
    valuesByRange = Map.copyOf(rangeValues);
    iris = snapshot.definitions().stream().map(OntopiaSnapshot.Definition::uri)
        .collect(java.util.stream.Collectors.toUnmodifiableSet());
    // Keep the admitted structural projection and candidate companion pinned to v2.
    // Class recall and display labels do not change the asserted RDF or catalog generation.
    sha256 = OntopiaSnapshot.sha256(("ontopia-index-v2\n" + snapshot.manifest().artifactSha256())
        .getBytes(StandardCharsets.UTF_8));
    org.slf4j.LoggerFactory.getLogger(OntopiaIndex.class).debug("definitions={} rdfAndTermsMs={} indexesMs={}",
        definitions.size(), (projectedAt-start)/1000000, (System.nanoTime()-projectedAt)/1000000);
  }

  Corpus corpus(String type) { return corpora.get(type); }
  boolean contains(String iri) { return iris.contains(iri); }
  Entry classEntry(String iri) { return classes.get(iri); }
  Set<String> subclasses(String uri) { return Set.copyOf(subclasses.getOrDefault(uri, Set.of())); }

  String resolve(String rowClass, java.util.function.Predicate<String> admitted) {
    if (classes.containsKey(rowClass) && admitted.test(rowClass)) return rowClass;
    return resolve(ItalianDiscoveryText.concepts(rowClass), admitted);
  }

  private String resolve(Set<String> wanted, java.util.function.Predicate<String> admitted) {
    if (wanted.isEmpty()) return null;
    var corpus = corpus(CLASS.name());
    if (corpus == null) return null;
    var found = corpus.matching(wanted).stream().filter(entry -> admitted.test(entry.uri()))
        .filter(entry -> entry.term().localName().equals(wanted)
            || entry.term().labels().stream().anyMatch(label -> label.tokens().equals(wanted))).limit(2).toList();
    return found.size() == 1 ? found.getFirst().uri() : null;
  }

  record Subject(String uri, Set<String> property, Profile profile) {}

  // Only a unique admitted class may explain a suffix. Never infer a new link from the text.
  Subject split(Set<String> intent, Profile row, java.util.function.Predicate<String> admitted, boolean unions) {
    var ordered = List.copyOf(intent);
    for (int i = 1; i < ordered.size(); i++) {
      String uri = resolve(Set.copyOf(ordered.subList(i, ordered.size())), admitted);
      if (uri == null || OWL.Thing.getURI().equals(uri)) continue;
      if (row != null && !row.inherited().contains(uri)
          && row.relatedByLink().stream().noneMatch(link -> link.contains(uri))) continue;
      var direct = Set.of(uri, OWL.Thing.getURI());
      return new Subject(uri, Set.copyOf(ordered.subList(0, i)),
          new Profile(direct, ancestors(direct), List.of(), unions));
    }
    return null;
  }

  record Profile(Set<String> direct, Set<String> inherited, List<Set<String>> relatedByLink, boolean unions) {
    int hop(Entry entry) {
      var domain = entry.domain().declarations(unions);
      if (domain == null || domain.isEmpty()) return 0;
      if (satisfies(direct, domain)) return 1;
      if (satisfies(inherited, domain)) return 2;
      return relatedByLink.stream().anyMatch(classes -> satisfies(classes, domain)) ? 3 : 0;
    }
  }

  private static boolean satisfies(Set<String> classes, List<Set<String>> declarations) {
    return declarations.stream().noneMatch(members -> Collections.disjoint(members, classes));
  }

  Profile profile(String rowClass, java.util.function.Predicate<String> admitted, boolean unions) {
    var direct = Set.of(rowClass, OWL.Thing.getURI());
    var inherited = ancestors(direct);
    var relatedByLink = new ArrayList<Set<String>>();
    var properties = corpus(PROPERTY.name());
    if (properties != null) for (var entry : properties.terms()) {
      var domain = entry.domain().declarations(unions);
      if (domain == null || domain.isEmpty() || !satisfies(inherited, domain)
          || !entry.types().contains(OWL.ObjectProperty.getURI()) || !admitted.test(entry.uri())) continue;
      var ranges = new HashSet<>(entry.term().ranges());
      ranges.removeIf(range -> OWL.Thing.getURI().equals(range) || !admitted.test(range));
      if (!ranges.isEmpty()) {
        ranges.add(OWL.Thing.getURI());
        relatedByLink.add(ancestors(ranges));
      }
    }
    return new Profile(direct, inherited, List.copyOf(relatedByLink), unions);
  }

  private Set<String> ancestors(Set<String> start) {
    var seen = new HashSet<>(start);
    var pending = new ArrayDeque<>(start);
    while (!pending.isEmpty()) {
      var entry = classes.get(pending.removeFirst());
      if (entry != null) for (String parent : entry.parents()) if (seen.add(parent)) pending.addLast(parent);
    }
    return seen;
  }

  double sampleCoverage(Entry entry, List<String> samples) {
    if (samples.isEmpty()) return 0;
    long covered = samples.stream().map(OntopiaIndex::valueKey)
        .filter(sample -> entry.values().contains(sample) || entry.term().ranges().stream()
            .anyMatch(range -> valuesByRange.getOrDefault(range, Set.of()).contains(sample))).count();
    return covered / (double) samples.size();
  }

  private static String valueKey(String value) { return String.join(" ", ItalianDiscoveryText.tokens(value)); }

  // Concurrent RDF parsers increased peak memory. Only overlap independent posting lists,
  // keeping each list in snapshot order and joining before the index can be published.
  static Map<String, Corpus> buildCorpora(Map<OntopiaSnapshot.Kind, List<Entry>> kinds) {
    var result = new HashMap<String, Corpus>();
    var large = kinds.entrySet().stream().filter(e -> e.getValue().size() >= 512).toList();
    if (large.size() < 2 || Runtime.getRuntime().availableProcessors() == 1) {
      kinds.forEach((kind, entries) -> result.put(kind.name(), Corpus.of(entries)));
    } else try (var pool = new ForkJoinPool(1)) {
      var largest = Collections.max(large, Comparator.comparingInt(e -> e.getValue().size()));
      var task = pool.submit(() -> Corpus.of(largest.getValue()));
      try {
        kinds.forEach((kind, entries) -> {
          if (kind != largest.getKey()) result.put(kind.name(), Corpus.of(entries));
        });
      } catch (RuntimeException | Error primary) {
        try {
          task.join();
        } catch (RuntimeException | Error secondary) {
          if (secondary != primary) primary.addSuppressed(secondary);
        }
        throw primary;
      }
      result.put(largest.getKey().name(), task.join());
    }
    return Map.copyOf(result);
  }

  // Only replay identical ground triples. Blank nodes must retain a fresh parser scope.
  private static final class Metadata {
    private String previous;
    private List<Triple> triples;

    void add(Model model, String text, String next) {
      if (text == null) return;
      if (!text.equals(previous)) {
        if (!text.equals(next)) {
          parse(model, text);
          return;
        }
        var parsed = ModelFactory.createDefaultModel();
        try {
          parse(parsed, text);
          triples = parsed.getGraph().find().toList();
          previous = triples.stream().allMatch(t -> t.getSubject().isURI()
              && (t.getObject().isURI() || t.getObject().isLiteral())) ? text : null;
        } finally {
          parsed.close();
        }
      }
      triples.forEach(model.getGraph()::add);
    }
  }

  static Entry published(String iri, String kind, String rdf) {
    return published(iri,kind,rdf,null);
  }

  static Entry published(String iri, String kind, String rdf, String label) {
    var definition = new OntopiaSnapshot.Definition(iri, OntopiaSnapshot.Kind.valueOf(kind),
        label == null ? Map.of() : Map.of("it",List.of(label)), Map.of(),
        null, null, null, rdf, null);
    return project(definition, null, new Metadata(), null);
  }

  private static Entry project(OntopiaSnapshot.Definition definition, OntopiaHistoricalLabels.Assertion historical,
      Metadata metadata, String next) {
    var model = ModelFactory.createDefaultModel();
    try {
      parse(model, definition.rdf());
      var subject = model.getResource(definition.uri());
      String italian = ItalianTermLabel.select(subject, definition.type().name());
      metadata.add(model, definition.ontologyRdf(), next);
      var labels = new ArrayList<DiscoveryLexicalRanking.Label>();
      new TreeMap<>(definition.labels()).forEach((lang, texts) ->
          texts.forEach(text -> labels.add(new DiscoveryLexicalRanking.Label(text, lang))));
      if (italian == null && historical != null)
        labels.add(new DiscoveryLexicalRanking.Label(historical.value(), "it"));
      String localName = ItalianDiscoveryText.localName(definition.uri());
      var comments = new TreeSet<String>();
      var forms = new HashSet<Set<String>>();
      definition.comments().forEach((lang, values) -> values.forEach(text -> {
        var words = ItalianDiscoveryText.concepts(text);
        comments.addAll(words);
        // Keep definitions separate: a union of unrelated sentences is not an alias.
        if (lang.equals("it")) {
          if (words.size() >= 2 && words.size() <= 16) forms.add(words);
          var quoted = EXPLICIT_ALIAS.matcher(text);
          while (quoted.find()) {
            var phrase = ItalianDiscoveryText.concepts(quoted.group(1));
            if (!phrase.isEmpty() && phrase.size() <= 16) forms.add(phrase);
          }
        }
      }));
      var term = new DiscoveryLexicalRanking.Term(List.copyOf(labels), ItalianDiscoveryText.concepts(localName),
          Collections.unmodifiableSet(comments), iris(subject, RDFS.range), Set.copyOf(forms));
      var schemes = new TreeSet<>(iris(subject, SKOS.inScheme));
      schemes.addAll(iris(subject, SKOS.topConceptOf));
      var versions = new TreeSet<String>();
      if (definition.type() == VOCABULARY) {
        versions.addAll(strings(subject, OWL.versionInfo));
        versions.addAll(iris(subject, OWL2.versionIRI));
      }
      if (versions.isEmpty() && definition.ontology() != null) {
        var owner = model.getResource(definition.ontology());
        versions.addAll(strings(owner, OWL.versionInfo));
        versions.addAll(iris(owner, model.createProperty(OWL.NS + "versionIRI")));
      }
      var values = new TreeSet<String>();
      if (definition.type() == CONCEPT) {
        labels.forEach(label -> values.add(valueKey(label.text())));
        strings(subject, SKOS.notation).forEach(notation -> values.add(valueKey(notation)));
      }
      return new Entry(definition, term, localName, italian, iris(subject, RDFS.subClassOf),
          ClassExpressions.read(subject, RDFS.domain), ClassExpressions.read(subject, RDFS.range),
          Set.copyOf(schemes), iris(subject, RDF.type), Set.copyOf(values), List.copyOf(versions));
    } finally {
      model.close();
    }
  }

  private static Set<String> iris(Resource subject, Property property) {
    return subject.listProperties(property).toList().stream().map(Statement::getObject).filter(RDFNode::isURIResource)
        .map(node -> node.asResource().getURI()).collect(java.util.stream.Collectors.toUnmodifiableSet());
  }

  private static List<String> strings(Resource subject, Property property) {
    return subject.listProperties(property).toList().stream().map(Statement::getObject).filter(RDFNode::isLiteral)
        .map(node -> node.asLiteral().getLexicalForm()).toList();
  }

  private static void parse(Model model, String triples) {
    RDFParser.fromString(triples).lang(Lang.NTRIPLES)
        .errorHandler(org.apache.jena.riot.system.ErrorHandlerFactory.errorHandlerNoLogging).parse(model);
  }
}

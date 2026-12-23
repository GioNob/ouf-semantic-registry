package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.application.CodelistIndexStore;
import it.comune.trieste.ouf.semantic.application.CodelistIndexStore.Direct;
import java.util.*;
import java.util.function.Predicate;
import org.apache.jena.rdf.model.*;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.*;

/** One admitted mirror. Only the membership directory survives eviction of a projection. */
public final class CodelistValues {
  public record Label(String kind, String language, String text) {}
  public record LinkedFact(String subject, String predicate, String lexical, String language, String datatype) {}
  @FunctionalInterface
  public interface LinkedFacts {
    // The local closure belongs to this release. No external lookup or identifier-type inference.
    List<LinkedFact> read(String iri, String definition);
  }
  public record Member(String iri, List<String> types, List<String> notations, List<Label> labels,
                       List<String> broader, List<String> issues, List<LinkedFact> linked) {
    public Member {
      types = List.copyOf(types);
      notations = List.copyOf(notations);
      labels = List.copyOf(labels);
      broader = List.copyOf(broader);
      issues = List.copyOf(issues);
      linked = linked.stream().distinct().sorted(LINK_ORDER).toList();
    }

    RowModelIndex.Tokens tokens() {
      return new RowModelIndex.Tokens(Set.copyOf(notations),
          Set.copyOf(labels.stream().map(Label::text).toList()));
    }
  }

  private static final Comparator<String> OPTIONAL = Comparator.nullsFirst(Comparator.naturalOrder());
  private static final Comparator<LinkedFact> LINK_ORDER = Comparator.comparing(LinkedFact::subject)
      .thenComparing(LinkedFact::predicate).thenComparing(LinkedFact::lexical)
      .thenComparing(LinkedFact::language,OPTIONAL).thenComparing(LinkedFact::datatype,OPTIONAL);

  private static final class Group {
    final List<OntopiaIndex.Entry> entries = new ArrayList<>();
    final Set<List<String>> types = new HashSet<>();
    String hash;
  }
  private final SortedMap<String,Group> groups = new TreeMap<>();
  private final Map<String,String> quarantine;
  private final Map<String,OntopiaIndex.Entry> concepts, vocabularies;
  private final LinkedFacts linked;
  private final Cache cache;

  CodelistValues(Map<String,OntopiaIndex.Entry> schemes, Map<String,OntopiaIndex.Entry> concepts,
      Predicate<OntopiaIndex.Entry> deprecated, LinkedFacts linked, long budget) {
    this.concepts = concepts;
    this.vocabularies = schemes;
    this.linked = linked;
    cache = new Cache(budget);
    var excluded = new TreeMap<String,String>();
    schemes.keySet().forEach(iri -> groups.put(iri,new Group()));
    for (var entry : concepts.values()) {
      if (deprecated.test(entry)) {
        excluded.put(entry.uri(),"IRI_DEPRECATED");
        continue;
      }
      boolean admitted = false;
      for (String id : entry.schemes()) {
        var group = groups.get(id);
        if (group == null || deprecated.test(schemes.get(id))) continue;
        group.entries.add(entry);
        group.types.add(entry.types().stream().sorted().toList());
        admitted = true;
      }
      if (!admitted) excluded.put(entry.uri(),entry.schemes().isEmpty() ? "MEMBERSHIP_MISSING" : "VOCABULARY_UNRESOLVED");
    }
    quarantine = Collections.unmodifiableMap(excluded);
  }

  public List<String> schemes() { return List.copyOf(groups.keySet()); }
  Set<List<String>> types(String scheme) { return Collections.unmodifiableSet(groups.get(scheme).types); }
  public Map<String,String> quarantine() { return quarantine; }

  public Direct scheme(String iri) {
    var group = groups.get(iri);
    if (group == null) throw new RowModelIndex.Violation("VOCABULARY_UNRESOLVED",iri);
    // Single flight per schema. Never parse RDF or compute hashes under the shared LRU lock.
    synchronized (group) {
      var hit = cache.get(group.hash);
      if (hit != null) return hit;
      var result = project(iri,group,false);
      if (group.hash != null && !group.hash.equals(result.hash()))
        throw new RowModelIndex.Violation("INDEX_DRIFT",iri);
      group.hash = result.hash();
      return cache.admit(result);
    }
  }

  public String edition(String scheme, String fallback) {
    return vocabularies.get(scheme).versions().stream().filter(v -> !v.isBlank()).findFirst().orElse(fallback);
  }

  OntopiaIndex.Entry entry(String iri) { return concepts.get(iri); }

  // Distinguish an absent language from an explicit und tag without changing the v1 cache or its pins.
  Direct directV2(String scheme) { return project(scheme,groups.get(scheme),true); }

  // V3 only. Decode historical members from this release without reading active members again.
  Direct historical(Direct active, Predicate<OntopiaIndex.Entry> ended) {
    String scheme = active.manifest().schemeIri();
    var rows = new TreeMap<String,Member>();
    quarantine.forEach((iri,reason) -> {
      if (!"IRI_DEPRECATED".equals(reason)) return;
      var entry = concepts.get(iri);
      if (entry.schemes().contains(scheme) && ended.test(entry)) rows.put(iri,read(entry,true));
    });
    if (rows.isEmpty()) return active;
    for (var member : active.members()) rows.put(member.iri(),member);
    CodelistHierarchy.classify(rows,concepts.keySet());
    return CodelistIndexStore.direct(scheme,List.copyOf(rows.values()));
  }

  private Direct project(String scheme, Group group, boolean v2) {
    var rows = new TreeMap<String,Member>();
    for (var entry : group.entries) rows.put(entry.uri(),read(entry,v2));
    CodelistHierarchy.classify(rows,concepts.keySet());
    return CodelistIndexStore.direct(scheme,List.copyOf(rows.values()));
  }

  private Member read(OntopiaIndex.Entry entry, boolean v2) {
    var model = ModelFactory.createDefaultModel();
    try {
      String rdf = entry.definition().rdf();
      RDFParser.fromString(rdf).lang(Lang.NTRIPLES).parse(model);
      var term = model.getResource(entry.uri());
      var labels = new ArrayList<Label>();
      for (var predicate : List.of(SKOS.prefLabel, SKOS.altLabel, RDFS.label)) {
        String kind = predicate.equals(SKOS.prefLabel) ? "PREF" : predicate.equals(SKOS.altLabel) ? "ALT" : "RDFS";
        var ordered = new TreeMap<String,TreeSet<String>>();
        term.listProperties(predicate).forEachRemaining(statement -> {
          if (!statement.getObject().isLiteral()) throw new RowModelIndex.Violation("TERM_UNRESOLVED",entry.uri());
          var literal = statement.getLiteral();
          String language = literal.getLanguage();
          ordered.computeIfAbsent(v2 ? language.toLowerCase(Locale.ROOT) : language.isEmpty() ? "und" : language, k -> new TreeSet<>())
              .add(literal.getLexicalForm());
        });
        ordered.forEach((language,texts) -> texts.forEach(text -> labels.add(new Label(kind,language.isEmpty() ? null : language,text))));
      }
      var broader = new TreeSet<String>();
      var issues = new TreeSet<String>();
      term.listProperties(SKOS.broader).forEachRemaining(statement -> {
        if (statement.getObject().isURIResource()) broader.add(statement.getResource().getURI());
        else issues.add("BROADER_UNRESOLVED");
      });
      return new Member(entry.uri(),entry.types().stream().sorted().toList(),
          RowModelOntology.values(term,SKOS.notation,true).stream().sorted().toList(),labels,
          List.copyOf(broader),List.copyOf(issues),linked.read(entry.uri(),rdf));
    } finally { model.close(); }
  }

  /** Byte accounting uses the exact canonical UTF-8 payload including its manifest, not JVM heap estimates. */
  static final class Cache {
    private final long limit;
    private long bytes;
    private final LinkedHashMap<String,Direct> data = new LinkedHashMap<>(16,0.75f,true);
    Cache(long limit) {
      if (limit < 0) throw new IllegalArgumentException("INDEX_CACHE_LIMIT");
      this.limit = limit;
    }
    synchronized Direct get(String hash) { return data.get(hash); }
    synchronized Direct admit(Direct value) {
      var existing = data.get(value.hash());
      if (existing != null) return existing;
      if (value.bytes() > limit) return value;
      while (bytes > limit - value.bytes()) bytes -= data.pollFirstEntry().getValue().bytes();
      data.put(value.hash(),value);
      bytes += value.bytes();
      return value;
    }
  }
}

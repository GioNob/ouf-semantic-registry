package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.*;

/** Read-only view over the admitted portion of one verified mirror. No remote fallback. */
public final class RowModelIndex {
  private final Map<String, Map<String, OntopiaIndex.Entry>> terms = new HashMap<>();
  private final Map<OntopiaIndex.Entry, Boolean> deprecated = new ConcurrentHashMap<>();
  private final String generation;

  public RowModelIndex(OntopiaMirrorProvider mirror) {
    var index = mirror.tableIndex();
    generation = mirror.checkpointIdentity();
    if (index == null || generation == null) throw new IllegalStateException("SEM_DISCOVERY_MIRROR_UNAVAILABLE");
    for (String kind : List.of("CLASS", "PROPERTY", "CONCEPT", "VOCABULARY")) {
      var entries = new HashMap<String, OntopiaIndex.Entry>();
      var corpus = index.corpus(kind);
      if (corpus != null) for (var entry : corpus.terms())
        if (mirror.admits(entry.uri())) entries.put(entry.uri(), entry);
      terms.put(kind, entries);
    }
  }

  public String generation() { return generation; }

  private static boolean deprecated(OntopiaIndex.Entry entry) {
    if (entry.types().contains(OWL.DeprecatedClass.getURI())
        || entry.types().contains(OWL.DeprecatedProperty.getURI())) return true;
    var model = ModelFactory.createDefaultModel();
    try {
      RDFParser.fromString(entry.definition().rdf()).lang(Lang.NTRIPLES).parse(model);
      return model.getResource(entry.uri()).listProperties(OWL2.deprecated).toList().stream()
          .anyMatch(s -> !s.getObject().isLiteral()
              || !Set.of("false", "0").contains(s.getLiteral().getLexicalForm()));
    } finally {
      model.close();
    }
  }

  public static final class Violation extends RuntimeException {
    public final String code;
    public Violation(String code, String counterexample) {
      super(counterexample);
      this.code = code;
    }
  }

  private OntopiaIndex.Entry active(String kind, String iri) {
    var entry = terms.get(kind).get(iri);
    if (entry == null) throw new Violation(kind + "_UNRESOLVED", iri);
    if (deprecated.computeIfAbsent(entry, RowModelIndex::deprecated)) throw new Violation("IRI_DEPRECATED", iri);
    return entry;
  }

  public void checkClass(String iri) { active("CLASS", iri); }

  private boolean subtype(String child, String parent) {
    if (OWL.Thing.getURI().equals(parent)) return true;
    if (child.equals(parent)) return true;
    var queue = new ArrayDeque<String>();
    var seen = new HashSet<String>();
    queue.add(child);
    while (!queue.isEmpty()) {
      String current = queue.removeFirst();
      var entry = terms.get("CLASS").get(current);
      if (entry == null || !seen.add(current) || deprecated.computeIfAbsent(entry, RowModelIndex::deprecated)) continue;
      if (entry.parents().contains(parent)) return true;
      queue.addAll(entry.parents());
    }
    return false;
  }

  public void recordClass(String group, String root) {
    checkClass(group);
    if (!subtype(group, root)) throw new Violation("RECORD_CLASS_INCOMPATIBLE", group);
  }

  private void fits(Set<String> types, Set<String> constraints, String code) {
    for (String constraint : new TreeSet<>(constraints)) {
      if (!OWL.Thing.getURI().equals(constraint) && !SKOS.Concept.getURI().equals(constraint)) checkClass(constraint);
      if (types.stream().noneMatch(type -> subtype(type, constraint))) throw new Violation(code, constraint);
    }
  }

  private OntopiaIndex.Entry property(String iri, boolean object) {
    var property = active("PROPERTY", iri);
    if (object != property.types().contains(OWL.ObjectProperty.getURI())
        || object == property.types().contains(OWL.DatatypeProperty.getURI()))
      throw new Violation("PROPERTY_KIND_INCOMPATIBLE", iri);
    if (property.unsupportedDomain() || property.domains().isEmpty()) throw new Violation("DOMAIN_UNRESOLVED", iri);
    if (property.unsupportedRange() || property.term().ranges().isEmpty()) throw new Violation("RANGE_UNRESOLVED", iri);
    return property;
  }

  private void link(String iri, String owner, Set<String> target, boolean inverse) {
    var property = property(iri, true);
    fits(inverse ? target : Set.of(owner), property.domains(), "DOMAIN_NOT_ESTABLISHED");
    fits(inverse ? Set.of(owner) : target, property.term().ranges(), "RANGE_NOT_ESTABLISHED");
  }

  public void step(String iri, String owner, String target, boolean inverse) {
    checkClass(target);
    link(iri, owner, Set.of(target), inverse);
  }

  public Set<String> literal(String iri, String owner, boolean inverse) {
    if (inverse) throw new Violation("INVERSE_LITERAL", iri);
    var property = property(iri, false);
    fits(Set.of(owner), property.domains(), "DOMAIN_NOT_ESTABLISHED");
    return property.term().ranges();
  }

  public void concept(String iri, String owner, boolean inverse, String scheme, String concept) {
    active("VOCABULARY", scheme);
    var entry = active("CONCEPT", concept);
    if (!entry.schemes().contains(scheme)) throw new Violation("CONCEPT_SCHEME", concept);
    link(iri, owner, entry.types(), inverse);
  }
}

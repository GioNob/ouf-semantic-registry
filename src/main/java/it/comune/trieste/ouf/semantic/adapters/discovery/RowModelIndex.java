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
  private final RowModelOntology ontology;

  private RowModelIndex(RowModelIndex base, Map<String, TableOntology.Proof> proofs) {
    terms.putAll(base.terms);
    generation = base.generation;
    ontology = new RowModelOntology(proofs);
  }

  public RowModelIndex forV2() { return new RowModelIndex(this, null); }
  public RowModelIndex forV2(Map<String, TableOntology.Proof> proofs) { return new RowModelIndex(this, proofs); }

  public RowModelIndex(OntopiaMirrorProvider mirror) {
    ontology = null;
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

  public void checkClass(String iri) {
    active("CLASS", iri);
    if (ontology != null) consistent(Set.of(iri));
  }

  private void consistent(Set<String> types) {
    var queue = new ArrayDeque<>(types);
    var classes = new HashSet<String>();
    while (!queue.isEmpty()) {
      var type = queue.removeFirst();
      if (!terms.get("CLASS").containsKey(type) || !classes.add(type)) continue;
      queue.addAll(active("CLASS", type).parents());
    }
    for (var type : classes)
      if (!Collections.disjoint(ontology.facts(active("CLASS", type)).disjoint(), classes))
        throw new Violation("DISJOINT_CLASSES", type);
  }

  private void expressions(Set<String> types, List<Set<String>> groups, String code) {
    expressions(types, groups, code, false);
  }

  private void expressions(Set<String> types, List<Set<String>> groups, String code, boolean constantDomain) {
    if (!constantDomain) consistent(types);
    for (var alternatives : groups) {
      boolean compatible = false;
      for (String constraint : alternatives) {
        if (constantDomain && types.contains(constraint)) {
          compatible = true;
          continue;
        }
        if (!OWL.Thing.getURI().equals(constraint) && !SKOS.Concept.getURI().equals(constraint)) checkClass(constraint);
        if (constantDomain ? OWL.Thing.getURI().equals(constraint)
            : types.stream().anyMatch(type -> subtype(type, constraint))) compatible = true;
      }
      if (!compatible) throw new Violation(code, alternatives.iterator().next());
    }
  }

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
    if (ontology != null) {
      var facts = ontology.facts(property);
      if (facts.domains().isEmpty()) throw new Violation("DOMAIN_UNRESOLVED", iri);
      if (facts.ranges().isEmpty()) throw new Violation("RANGE_UNRESOLVED", iri);
      return property;
    }
    if (property.unsupportedDomain() || property.domains().isEmpty()) throw new Violation("DOMAIN_UNRESOLVED", iri);
    if (property.unsupportedRange() || property.term().ranges().isEmpty()) throw new Violation("RANGE_UNRESOLVED", iri);
    return property;
  }

  public record Subject(String iri, boolean constant) {}

  private void link(String iri, Subject owner, Set<String> target, boolean inverse) {
    var property = property(iri, true);
    var subject = Set.of(owner.iri());
    if (ontology != null) {
      var facts = ontology.facts(property);
      expressions(inverse ? target : subject, facts.domains(), "DOMAIN_NOT_ESTABLISHED", !inverse && owner.constant());
      expressions(inverse ? subject : target, facts.ranges(), "RANGE_NOT_ESTABLISHED");
      return;
    }
    fits(inverse ? target : subject, property.domains(), "DOMAIN_NOT_ESTABLISHED");
    fits(inverse ? subject : target, property.term().ranges(), "RANGE_NOT_ESTABLISHED");
  }

  public void step(String iri, String owner, String target, boolean inverse) {
    checkClass(target);
    link(iri, new Subject(owner, false), Set.of(target), inverse);
  }

  public List<Set<String>> literalGroups(String iri, Subject owner, boolean inverse) {
    if (ontology == null || !ontology.automatic())
      return literal(iri, owner, inverse).stream().map(Set::of).toList();
    if (inverse) throw new Violation("INVERSE_LITERAL", iri);
    var facts = ontology.facts(property(iri, false));
    expressions(Set.of(owner.iri()), facts.domains(), "DOMAIN_NOT_ESTABLISHED", owner.constant());
    return facts.ranges();
  }

  public Set<String> literal(String iri, Subject owner, boolean inverse) {
    if (inverse) throw new Violation("INVERSE_LITERAL", iri);
    var property = property(iri, false);
    if (ontology != null) {
      var facts = ontology.facts(property);
      expressions(Set.of(owner.iri()), facts.domains(), "DOMAIN_NOT_ESTABLISHED", owner.constant());
      var ranges = new TreeSet<String>();
      for (var group : facts.ranges()) {
        if (group.size() != 1) throw new Violation("RANGE_UNRESOLVED", iri);
        ranges.addAll(group);
      }
      return ranges;
    }
    fits(Set.of(owner.iri()), property.domains(), "DOMAIN_NOT_ESTABLISHED");
    return property.term().ranges();
  }

  public void nativeConcept(String iri, Subject owner) {
    var facts = ontology.facts(property(iri, true));
    if (!facts.vocabularies().isEmpty() || facts.ranges().stream().noneMatch(r -> r.contains(SKOS.Concept.getURI())))
      throw new Violation("NATIVE_LIST_RANGE", iri);
    link(iri, owner, Set.of(SKOS.Concept.getURI()), false);
  }

  public record Tokens(Set<String> notations, Set<String> labels) {}

  /** Inspect the entire branch, including concepts omitted by the proposed map. */
  public Map<String, Tokens> vocabulary(String iri, String range, String scheme, String branch) {
    var facts = ontology.facts(property(iri, true));
    active("VOCABULARY", scheme);
    if (!facts.vocabularies().isEmpty() && !facts.vocabularies().equals(Set.of(scheme)))
      throw new Violation("VOCABULARY_CONSTRAINT", iri);
    if (!range.equals(SKOS.Concept.getURI())) checkClass(range);
    expressions(Set.of(range), facts.ranges(), "RANGE_NOT_ESTABLISHED");
    if (range.equals(OWL.Thing.getURI())) throw new Violation("RANGE_UNSPECIFIC", iri);
    var members = new HashMap<String, Tokens>();
    for (var entry : terms.get("CONCEPT").values()) {
      if (!entry.schemes().contains(scheme) || deprecated.computeIfAbsent(entry, RowModelIndex::deprecated)) continue;
      if (entry.types().stream().noneMatch(t -> subtype(t, range))) continue;
      if (!scheme.equals(branch) && !inBranch(entry, scheme, branch)) continue;
      consistent(entry.types());
      var tokens = ontology.facts(entry);
      members.put(entry.uri(), new Tokens(tokens.notations(), tokens.labels()));
    }
    return members;
  }

  private boolean inBranch(OntopiaIndex.Entry entry, String scheme, String branch) {
    var queue = new ArrayDeque<String>();
    var seen = new HashSet<String>();
    queue.add(entry.uri());
    while (!queue.isEmpty()) {
      var iri = queue.removeFirst();
      if (!seen.add(iri)) continue;
      var node = active("CONCEPT", iri);
      if (!node.schemes().contains(scheme)) continue;
      if (iri.equals(branch)) return true;
      queue.addAll(ontology.facts(node).broader());
    }
    return false;
  }

  public void concept(String iri, Subject owner, boolean inverse, String scheme, String concept) {
    active("VOCABULARY", scheme);
    var entry = active("CONCEPT", concept);
    if (!entry.schemes().contains(scheme)) throw new Violation("CONCEPT_SCHEME", concept);
    link(iri, owner, entry.types(), inverse);
  }
}

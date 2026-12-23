package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.nio.charset.StandardCharsets;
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
    generation = mirror.catalogIdentity();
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
    if (!facts.vocabularies().schemes().isEmpty() || facts.ranges().stream().noneMatch(r -> r.contains(SKOS.Concept.getURI())))
      throw new Violation("NATIVE_LIST_RANGE", iri);
    link(iri, owner, Set.of(SKOS.Concept.getURI()), false);
  }

  public record Tokens(Set<String> notations, Set<String> labels) {}

  public record Scheme(String rangeIri, String schemeIri, String label) {
    private static final Comparator<String> UTF8 = (a, b) ->
        Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    public static final Comparator<Scheme> ORDER = Comparator.comparing(Scheme::schemeIri, UTF8)
        .thenComparing(Scheme::rangeIri, UTF8);
  }

  private OntopiaIndex.Entry scheme(String iri, RowModelOntology.Facts facts, String scheme) {
    var entry = active("VOCABULARY", scheme);
    if (!facts.vocabularies().allows(scheme))
      throw new Violation("VOCABULARY_CONSTRAINT", iri);
    return entry;
  }

  private void range(String iri, RowModelOntology.Facts facts, String range) {
    if (!range.equals(SKOS.Concept.getURI())) checkClass(range);
    expressions(Set.of(range), facts.ranges(), "RANGE_NOT_ESTABLISHED");
    if (range.equals(OWL.Thing.getURI())) throw new Violation("RANGE_UNSPECIFIC", iri);
  }

  private Tokens member(OntopiaIndex.Entry entry, String range, String scheme, String branch) {
    if (!entry.schemes().contains(scheme) || deprecated.computeIfAbsent(entry, RowModelIndex::deprecated)
        || entry.types().stream().noneMatch(t -> subtype(t, range))
        || !scheme.equals(branch) && !branches(entry.uri(), scheme).contains(branch)) return null;
    consistent(entry.types());
    var tokens = ontology.facts(entry);
    return new Tokens(tokens.notations(), tokens.labels());
  }

  /** Inspect the entire branch, including concepts omitted by the proposed map. */
  public Map<String, Tokens> vocabulary(String iri, String range, String scheme, String branch) {
    var facts = ontology.facts(property(iri, true));
    scheme(iri, facts, scheme);
    range(iri, facts, range);
    var members = new HashMap<String, Tokens>();
    for (var entry : terms.get("CONCEPT").values()) {
      var tokens = member(entry, range, scheme, branch);
      if (tokens != null) members.put(entry.uri(), tokens);
    }
    return members;
  }

  private static String label(OntopiaIndex.Entry entry) {
    String value = entry.italianLabel();
    if (value == null) value = entry.term().labels().stream().map(l -> l.text())
        .filter(text -> !text.isBlank()).findFirst().orElse(entry.uri());
    return value.substring(0, value.offsetByCodePoints(0, Math.min(256, value.codePointCount(0, value.length()))));
  }

  /** One pass over memberships. A late violation invalidates the entire pair, just as in vocabulary. */
  public List<Scheme> schemes(String iri) {
    RowModelOntology.Facts facts;
    try {
      facts = ontology.facts(property(iri, true));
    } catch (Violation unavailable) { return List.of(); }
    var ranges = new TreeSet<String>();
    for (var group : facts.ranges()) ranges.addAll(group);
    ranges.removeIf(candidate -> {
      try { range(iri, facts, candidate); return false; }
      catch (Violation incompatible) { return true; }
    });
    if (ranges.isEmpty()) return List.of();
    var labels = new HashMap<String, Optional<String>>();
    var found = new HashSet<Scheme>();
    var invalid = new HashSet<Scheme>();
    var visited = new HashMap<String, SortedSet<String>>();
    for (var entry : terms.get("CONCEPT").values()) for (String id : entry.schemes()) {
      var name = labels.computeIfAbsent(id, key -> {
        try { return Optional.of(label(scheme(iri, facts, key))); }
        catch (Violation incompatible) { return Optional.empty(); }
      });
      if (name.isEmpty()) continue;
      for (String range : ranges) {
        var pair = new Scheme(range, id, name.get());
        if (invalid.contains(pair)) continue;
        try {
          if (member(entry, range, id, id) == null) continue;
          // An index needs the whole hierarchy: offer only what the builder can use.
          hierarchy(entry.uri(), id, visited.computeIfAbsent(id, key -> new TreeSet<>()));
          found.add(pair);
        } catch (Violation incompatible) {
          invalid.add(pair);
          found.remove(pair);
        }
      }
    }
    return found.stream().sorted(Scheme.ORDER).toList();
  }

  /** Check the proposed release coordinates before binding. The builder proves non-empty membership. */
  public String edition(String iri, String range, String scheme, String fallback) {
    var facts = ontology.facts(property(iri, true));
    var entry = scheme(iri, facts, scheme);
    if (facts.ranges().stream().noneMatch(group -> group.contains(range)))
      throw new Violation("RANGE_NOT_ESTABLISHED", iri);
    range(iri, facts, range);
    return entry.versions().stream().filter(v -> !v.isBlank()).findFirst().orElse(fallback);
  }

  public void controlled(String property, Subject owner, String range) {
    link(property, owner, Set.of(range), false);
  }

  public CodelistIndexBuilder builder(String iri, String range, String scheme, String branch) {
    var members = vocabulary(iri, range, scheme, branch);
    if (members.isEmpty()) throw new Violation("VOCABULARY_EMPTY", scheme);
    var visited = new TreeSet<String>();
    members.keySet().forEach(key -> hierarchy(key, scheme, visited));
    return new CodelistIndexBuilder(new TreeSet<>(members.keySet()), key -> active("CONCEPT", key),
        ontology, key -> branches(key, scheme));
  }

  private SortedSet<String> branches(String root, String scheme) {
    var result = new TreeSet<String>();
    hierarchy(root, scheme, result);
    result.add(scheme);
    return result;
  }

  // Follow only active paths in this mirror. A shared ancestor is valid, a back edge is not.
  // Nodes already in result are proven: sharing it across roots visits each edge once.
  private void hierarchy(String root, String scheme, SortedSet<String> result) {
    record Visit(String iri, boolean leaving) {}
    var pending = new ArrayDeque<Visit>();
    var path = new HashSet<String>();
    pending.push(new Visit(root, false));
    while (!pending.isEmpty()) {
      var visit = pending.pop();
      var iri = visit.iri();
      if (visit.leaving()) {
        path.remove(iri);
        result.add(iri);
        continue;
      }
      if (result.contains(iri)) continue;
      var node = terms.get("CONCEPT").get(iri);
      if (node == null) throw new Violation("CONCEPT_UNRESOLVED", iri);
      if (!node.schemes().contains(scheme) || deprecated.computeIfAbsent(node, RowModelIndex::deprecated)) continue;
      if (!path.add(iri)) throw new Violation("CONCEPT_CYCLE", iri);
      pending.push(new Visit(iri, true));
      for (var parent : ontology.facts(node).broader()) pending.push(new Visit(parent, false));
    }
  }

  public void concept(String iri, Subject owner, boolean inverse, String scheme, String concept) {
    active("VOCABULARY", scheme);
    var entry = active("CONCEPT", concept);
    if (!entry.schemes().contains(scheme)) throw new Violation("CONCEPT_SCHEME", concept);
    link(iri, owner, entry.types(), inverse);
  }
}

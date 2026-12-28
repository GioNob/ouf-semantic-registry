package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.adapters.discovery.CodelistValues.Member;
import it.comune.trieste.ouf.semantic.application.CodelistIndexStore.Direct;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.*;

/** Read-only view over the admitted portion of one verified mirror and its exact live publication. No remote fallback. */
public final class RowModelIndex {
  private final Map<String, Map<String, OntopiaIndex.Entry>> terms = new HashMap<>();
  private final Map<OntopiaIndex.Entry, Boolean> deprecated = new ConcurrentHashMap<>();
  private final String generation;
  private final RowModelOntology ontology;

  /** N-Triples for a published term, or the canonical definition digest for a VALUE_MAP. */
  public record Published(String iri, String kind, UUID revision, String version, String content) {}
  private final Map<String,Published> publication;
  private final Map<String,OntopiaIndex.Entry> local;
  private final CodelistValues localValues;
  private final RowModelIndex mirrorIndex;

  public int publishedCount() { return publication.size(); }

  public UUID revision(String iri) {
    var term = publication.get(iri);
    return term == null ? null : term.revision();
  }

  public boolean valueMap(String iri, String revision, String digest) {
    var term = publication.get(iri);
    return term != null && "VALUE_MAP".equals(term.kind()) && term.revision().toString().equals(revision)
        && term.content().equals(digest);
  }

  public boolean enumeration(String property) {
    var term = local.get(property);
    return term != null && !term.schemes().isEmpty() && "PROPERTY".equals(publication.get(property).kind());
  }

  public CodelistValues vocabularyValues(String property) {
    return enumeration(property) ? localValues : values();
  }
  private final CodelistValues.LinkedFacts linked;
  private volatile CodelistValues values;

  public CodelistValues values() {
    if (mirrorIndex != this) return mirrorIndex.values();
    var current = values;
    if (current != null) return current;
    synchronized (this) {
      if (values == null) values = new CodelistValues(terms.get("VOCABULARY"),terms.get("CONCEPT"),
          entry -> deprecated.computeIfAbsent(entry,RowModelIndex::deprecated),linked,64L * 1024 * 1024);
      return values;
    }
  }

  private RowModelIndex(RowModelIndex base, List<Published> rows) {
    mirrorIndex = base.mirrorIndex;
    linked = base.linked;
    terms.putAll(mirrorIndex.terms);
    generation = base.generation;
    ontology = null;
    publication = new HashMap<>();
    local = new HashMap<>();
    var schemes = new HashMap<String,OntopiaIndex.Entry>();
    var concepts = new HashMap<String,OntopiaIndex.Entry>();
    for (var row : rows) {
      if ("PROPERTY".equals(row.kind()) && terms.get("PROPERTY").containsKey(row.iri()))
        throw new IllegalStateException("SEM_BATCH_CATALOG_INVALID");
      if (publication.put(row.iri(),row)!=null) throw new IllegalStateException("SEM_BATCH_CATALOG_INVALID");
      if ("VALUE_MAP".equals(row.kind())) continue;
      var entry = OntopiaIndex.published(row.iri(),row.kind(),row.content());
      local.put(row.iri(),entry);
      if ("VOCABULARY".equals(row.kind())) schemes.put(row.iri(),entry);
      if ("CONCEPT".equals(row.kind())) concepts.put(row.iri(),entry);
    }
    localValues = new CodelistValues(schemes,concepts,
        entry -> deprecated.computeIfAbsent(entry,RowModelIndex::deprecated),linked,64L * 1024 * 1024);
  }

  public RowModelIndex forV2() { return forV2(null); }
  public RowModelIndex forV2(Map<String, TableOntology.Proof> proofs) {
    return new RowModelIndex(this, proofs);
  }
  public RowModelIndex published(List<Published> rows) {
    return new RowModelIndex(this, rows);
  }
  private RowModelIndex(RowModelIndex base, Map<String, TableOntology.Proof> proofs) {
    mirrorIndex = base.mirrorIndex;
    linked = base.linked;
    terms.putAll(base.terms);
    generation = base.generation;
    ontology = new RowModelOntology(proofs);
    publication = base.publication;
    local = base.local;
    localValues = base.localValues;
  }

  public RowModelIndex(OntopiaMirrorProvider mirror) {
    this(mirror, (iri, rdf) -> List.of());
  }

  public RowModelIndex(OntopiaMirrorProvider mirror, CodelistValues.LinkedFacts linked) {
    this.mirrorIndex = this;
    this.localValues = null;
    publication = Map.of();
    local = Map.of();
    this.linked = Objects.requireNonNull(linked);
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
    return active(kind,iri,false);
  }

  private OntopiaIndex.Entry active(String kind, String iri, boolean publishedOnly) {
    var entry = publishedOnly ? null : terms.get(kind).get(iri);
    if (entry == null && (publishedOnly || "PROPERTY".equals(kind)) && local.containsKey(iri)
        && publication.get(iri).kind().equals(kind)) entry = local.get(iri);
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
      if (facts.domains().isEmpty() && (object || !ontology.unrestricted(iri)))
        throw new Violation("DOMAIN_UNRESOLVED", iri);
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

  /** The rules of the automatic publication, which alone admit unions of datatypes and text in an address range. */
  public boolean automatic() { return ontology != null && ontology.automatic(); }

  public List<Set<String>> literalGroups(String iri, Subject owner, boolean inverse) {
    if (!automatic())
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
    var entry = active("VOCABULARY", scheme, enumeration(iri));
    if (!facts.vocabularies().allows(scheme))
      throw new Violation("VOCABULARY_CONSTRAINT", iri);
    return entry;
  }

  private void range(String iri, RowModelOntology.Facts facts, String range) {
    if (!range.equals(SKOS.Concept.getURI())) checkClass(range);
    expressions(Set.of(range), facts.ranges(), "RANGE_NOT_ESTABLISHED");
    if (range.equals(OWL.Thing.getURI())) throw new Violation("RANGE_UNSPECIFIC", iri);
  }

  private Direct compatible(String iri, String range, String scheme) {
    var facts = ontology.facts(property(iri, true));
    scheme(iri, facts, scheme);
    range(iri, facts, range);
    return vocabularyValues(iri).scheme(scheme);
  }

  private boolean matches(List<String> types, String range) {
    return types.stream().anyMatch(t -> subtype(t, range));
  }

  private List<Member> select(Direct source, String range, String branch) {
    var inBranch = CodelistHierarchy.inBranch(source,branch);
    var result = new ArrayList<Member>();
    var checked = new HashSet<List<String>>();
    for (var entry : source.members()) {
      if (!matches(entry.types(),range) || !inBranch.test(entry.iri())) continue;
      if (checked.add(entry.types())) consistent(Set.copyOf(entry.types()));
      result.add(entry);
    }
    return result;
  }

  /** Inspect the entire branch, including concepts omitted by the proposed map. */
  public Map<String, Tokens> vocabulary(String iri, String range, String scheme, String branch) {
    var members = new HashMap<String, Tokens>();
    for (var entry : select(compatible(iri,range,scheme),range,branch)) members.put(entry.iri(),entry.tokens());
    return members;
  }

  private static String label(OntopiaIndex.Entry entry) {
    String value = entry.italianLabel();
    if (value == null) value = entry.term().labels().stream().map(l -> l.text())
        .filter(text -> !text.isBlank()).findFirst().orElse(entry.uri());
    return value.substring(0, value.offsetByCodePoints(0, Math.min(256, value.codePointCount(0, value.length()))));
  }

  /** Validate all applicable type combinations, independently of hierarchy and value observations. */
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
    var found = new ArrayList<Scheme>();
    var ids = facts.vocabularies().schemes();
    for (var id : ids.isEmpty() ? values().schemes() : ids) {
      String name;
      try { name = label(scheme(iri, facts, id)); }
      catch (Violation unavailable) { continue; }
      for (String range : ranges) {
        try {
          boolean compatible = false;
          for (var types : vocabularyValues(iri).types(id)) {
            if (!matches(types,range)) continue;
            consistent(Set.copyOf(types));
            compatible = true;
          }
          if (compatible) found.add(new Scheme(range,id,name));
        } catch (Violation incompatible) { /* Another scheme/range can still be proven. */ }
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
    return enumeration(iri) ? publication.get(scheme).version()
        : entry.versions().stream().filter(v -> !v.isBlank()).findFirst().orElse(fallback);
  }

  public void controlled(String property, Subject owner, String range) {
    link(property, owner, Set.of(range), false);
  }

  public CodelistIndexBuilder builder(String iri, String range, String scheme, String branch) {
    var source = compatible(iri,range,scheme);
    var members = select(source,range,branch);
    if (members.isEmpty()) throw new Violation("VOCABULARY_EMPTY", scheme);
    return new CodelistIndexBuilder(source, members, key -> active("CONCEPT", key, enumeration(iri)));
  }

  public void concept(String iri, Subject owner, boolean inverse, String scheme, String concept) {
    boolean published = enumeration(iri);
    active("VOCABULARY", scheme, published);
    if (published && !local.get(iri).schemes().contains(scheme))
      throw new Violation("VOCABULARY_CONSTRAINT", iri);
    var entry = active("CONCEPT", concept, published);
    if (!entry.schemes().contains(scheme)) throw new Violation("CONCEPT_SCHEME", concept);
    link(iri, owner, entry.types(), inverse);
  }
}

package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.adapters.discovery.CodelistValues.Member;
import it.comune.trieste.ouf.semantic.application.CodelistIndexStore.Direct;
import it.comune.trieste.ouf.semantic.application.CatalogTerm;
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

  /** Present only for an automatic revision retained from an older release. */
  public record Origin(String manifest, String source, String fileHash, String companionHash, String label) {}
  /** N-Triples for a published term, or the canonical definition for a VALUE_MAP. */
  public record Published(String iri, String kind, UUID revision, String version, String content, Origin origin) {
    public Published(String iri, String kind, UUID revision, String version, String content) {
      this(iri,kind,revision,version,content,null);
    }
  }
  record Retained(OntopiaIndex.Entry entry, UUID revision, Origin origin) {}
  private final Map<String,Retained> retained;
  Map<String,Retained> retained() { return retained; }
  private final Map<String,Published> publication;
  private final Map<String,OntopiaIndex.Entry> local;
  private final CodelistValues localValues;
  private final RowModelIndex mirrorIndex;

  // Count every source row for the withdrawal fence, even if its projection is unusable.
  private final int publishedCount;
  private final Set<String> reserved;
  private final Map<String,String> conflicts;
  public int publishedCount() { return publishedCount; }
  public Map<String,String> conflicts() { return conflicts; }

  private String conflict(Published row, OntopiaIndex.Entry entry) {
    var other = terms.get("PROPERTY").get(row.iri());
    if (terms.get("CLASS").containsKey(row.iri()) && !"CLASS".equals(row.kind())
        || other != null && !"PROPERTY".equals(row.kind())) return "PUBLISHED_KIND_CONFLICT";
    if (other != null) {
      if (entry.types().contains(OWL.DatatypeProperty.getURI()) != other.types().contains(OWL.DatatypeProperty.getURI())
          || entry.types().contains(OWL.ObjectProperty.getURI()) != other.types().contains(OWL.ObjectProperty.getURI()))
        return "PUBLISHED_PROPERTY_CONFLICT";
      if (entry.types().contains(OWL.DatatypeProperty.getURI()) && !entry.range().equals(other.range()))
        return "PUBLISHED_DATATYPE_CONFLICT";
    }
    return other != null || terms.get("CLASS").containsKey(row.iri()) ? "PUBLISHED_IDENTITY" : null;
  }

  public UUID revision(String iri) {
    var term = publication.get(iri);
    return term == null ? null : term.revision();
  }

  public boolean enumeration(String property) {
    var term = local.get(property);
    return term != null && !retained.containsKey(property) && !term.schemes().isEmpty()
        && "PROPERTY".equals(publication.get(property).kind());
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
    publishedCount = rows.size();
    reserved = new HashSet<>();
    var collisions = new TreeMap<String,String>();
    var kept = new HashMap<String,Retained>();
    // D-180 carries independent publications forward. Only membership can replace one.
    // Equal copies collapse. Two different rows claiming the same pin have no proven winner.
    var unique = new TreeMap<String,Published>();
    for (var row : rows) {
      if (row.iri() == null) {
        CatalogTerm.exclude(row.revision(),"SEM_TERM_IDENTITY_INVALID");
        continue;
      }
      if (reserved.add(row.iri())) unique.put(row.iri(),row);
      else if (!row.equals(unique.get(row.iri()))) {
        unique.remove(row.iri());
        CatalogTerm.exclude(row.revision(),"SEM_TERM_AMBIGUOUS_PUBLICATION");
      }
    }
    for (var row : unique.values()) {
      if (!CatalogTerm.valid(row.iri(),row.revision(),row.version()) || row.kind()==null
          || !("VALUE_MAP".equals(row.kind()) || terms.containsKey(row.kind()))) {
        CatalogTerm.exclude(row.revision(),"SEM_TERM_IDENTITY_INVALID");
        continue;
      }
      if (row.content()==null || row.content().isBlank()) {
        CatalogTerm.exclude(row.revision(),"SEM_TERM_CONTENT_INVALID");
        continue;
      }
      if ("VALUE_MAP".equals(row.kind())) {
        publication.put(row.iri(),row);
        continue;
      }
      OntopiaIndex.Entry entry;
      try { entry = OntopiaIndex.published(row.iri(),row.kind(),row.content(),
          row.origin()==null ? null : row.origin().label()); }
      catch (org.apache.jena.riot.RiotException malformed) {
        CatalogTerm.exclude(row.revision(),"SEM_TERM_RDF_INVALID");
        continue;
      }
      if (!describes(row.kind(),entry.types()) && !(row.origin()!=null && "PROPERTY".equals(row.kind())
          && entry.types().contains(OWL.AnnotationProperty.getURI()))) {
        CatalogTerm.exclude(row.revision(),"SEM_TERM_RDF_INVALID");
        continue;
      }
      if (row.origin()!=null) kept.put(row.iri(),new Retained(entry,row.revision(),row.origin()));
      String conflict = row.origin()==null ? conflict(row,entry) : null;
      if (conflict != null) collisions.put(row.iri(),conflict);
      publication.put(row.iri(),row);
      local.put(row.iri(),entry);
      if ("VOCABULARY".equals(row.kind())) schemes.put(row.iri(),entry);
      if ("CONCEPT".equals(row.kind())) concepts.put(row.iri(),entry);
    }
    retained = Map.copyOf(kept);
    conflicts = Map.copyOf(collisions);
    if (!conflicts.isEmpty()) {
      var counts = new TreeMap<String,Integer>();
      conflicts.values().forEach(code -> counts.merge(code,1,Integer::sum));
      org.slf4j.LoggerFactory.getLogger(RowModelIndex.class).info(
          "catalog source=PUBLISHED shadowed=ONTOPIA conflicts={}",counts);
    }
    localValues = new CodelistValues(schemes,concepts,
        entry -> deprecated.computeIfAbsent(entry,RowModelIndex::deprecated),linked,64L * 1024 * 1024);
  }

  private static boolean describes(String kind, Set<String> types) {
    return switch (kind) {
      case "CLASS" -> types.contains(OWL.Class.getURI()) || types.contains(RDFS.Class.getURI());
      case "PROPERTY" -> types.contains(RDF.Property.getURI()) || types.contains(OWL.DatatypeProperty.getURI())
          || types.contains(OWL.ObjectProperty.getURI());
      case "VOCABULARY" -> types.contains(SKOS.ConceptScheme.getURI());
      case "CONCEPT" -> types.contains(SKOS.Concept.getURI());
      default -> false;
    };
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
    publishedCount = base.publishedCount;
    reserved = base.reserved;
    retained = base.retained;
    conflicts = base.conflicts;
    if (proofs != null && !reserved.isEmpty()) {
      proofs = new HashMap<>(proofs);
      proofs.entrySet().removeIf(e -> reserved.contains(e.getKey()) &&
          (!retained.containsKey(e.getKey()) || !retained.get(e.getKey()).revision().equals(e.getValue().revision())));
    }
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
    publishedCount = 0;
    reserved = Set.of();
    retained = Map.of();
    conflicts = Map.of();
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

  private OntopiaIndex.Entry entry(String kind, String iri, boolean publishedOnly) {
    // Resolve the identity before its kind. A shadowed mirror property cannot survive as a second answer.
    boolean schema = "PROPERTY".equals(kind) || "CLASS".equals(kind);
    if (publishedOnly || schema && reserved.contains(iri)) {
      var row = publication.get(iri);
      return row != null && kind.equals(row.kind()) ? local.get(iri) : null;
    }
    if (schema && terms.get("CLASS").containsKey(iri) && terms.get("PROPERTY").containsKey(iri)) return null;
    return terms.get(kind).get(iri);
  }

  private OntopiaIndex.Entry active(String kind, String iri, boolean publishedOnly) {
    var entry = entry(kind,iri,publishedOnly);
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
      if (entry("CLASS",type,false) == null || !classes.add(type)) continue;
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
      var entry = entry("CLASS",current,false);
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

  public static boolean propertyKind(Set<String> types,boolean object) {
    return object==types.contains(OWL.ObjectProperty.getURI())
        && object!=types.contains(OWL.DatatypeProperty.getURI());
  }

  private OntopiaIndex.Entry property(String iri, boolean object) {
    var property = active("PROPERTY", iri);
    if (!propertyKind(property.types(),object))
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

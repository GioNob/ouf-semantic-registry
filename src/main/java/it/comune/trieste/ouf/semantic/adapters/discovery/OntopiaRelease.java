package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate;
import java.util.*;
import org.apache.jena.rdf.model.*;
import org.apache.jena.riot.*;
import org.apache.jena.vocabulary.*;

/** Finite graph of named property axioms from the admitted ontology files only. */
public final class OntopiaRelease {
  private OntopiaRelease() {}

  public record Item(Candidate candidate, String sourceFile, String fileHash, String namespace, String name,
                     long statements, ClassExpressions domain, ClassExpressions range,
                     Map<String,List<String>> derivation, String reason, String copiedLabel) {}
  private record Edge(String target, boolean inverse, String assertion) {}
  private record Role(String iri, boolean range) {}
  private record Source(OntopiaIndex.Entry entry, String namespace, String name, long count, String reason,
                        ClassExpressions domain, ClassExpressions range, boolean incomplete) {}

  public static List<String> namespaces(OntopiaMirrorProperties config) {
    var values = config.namespacePrefixes().stream().filter(p -> p.startsWith(OntopiaSnapshot.ONTO))
        .sorted().distinct().toList();
    if (values.isEmpty()) throw new IllegalArgumentException("ONTOPIA_NAMESPACE_REQUIRED");
    return values;
  }

  public static String commit(OntopiaMirrorProperties config, String hash) throws java.io.IOException {
    try (var file = java.nio.file.Files.newInputStream(config.snapshotDirectory().resolve(OntopiaSnapshot.MANIFEST))) {
      var bytes = file.readNBytes(OntopiaSnapshot.MAX_MANIFEST_BYTES + 1);
      if (bytes.length > OntopiaSnapshot.MAX_MANIFEST_BYTES || !hash.equals(OntopiaSnapshot.sha256(bytes)))
        throw new IllegalStateException("ONTOPIA_PIN_CHANGED");
      return OntopiaSnapshot.JSON.readValue(bytes, OntopiaSnapshot.Manifest.class).commit();
    }
  }

  public static String pin(OntopiaMirrorProvider mirror) {
    if (mirror == null || !mirror.enabled() || mirror.tableIndex() == null || mirror.checkpointIdentity() == null)
      throw new IllegalStateException("ONTOPIA_NOT_VERIFIED");
    return mirror.tableRelease();
  }

  // The builder aborts on parse failure and explicitly lists skipped files. A missing
  // index row is insufficient evidence: consult the verified pre-projection definitions.
  public static Set<String> defined(OntopiaMirrorProvider mirror) {
    var iris = new HashSet<String>();
    for (var definition : mirror.snapshot().definitions())
      if (definition.uri().startsWith(OntopiaSnapshot.ONTO)) iris.add(definition.uri());
    var unclassified = mirror.snapshot().manifest().unclassifiedSubjects();
    if (unclassified != null) iris.addAll(unclassified);
    return iris;
  }

  public static boolean unreadable(OntopiaMirrorProvider mirror) {
    // An empty but readable ontology may prove the removal of its last term.
    // Unrelated vocabulary errors must not turn it into a broken release.
    var manifest = mirror.snapshot().manifest();
    return manifest.files().keySet().stream().noneMatch(path -> path.startsWith("Ontologie/")
        && !manifest.excludedFiles().containsKey(path))
        || mirror.snapshot().definitions().stream().anyMatch(d -> d.sourceFile().startsWith("Ontologie/")
            && mirror.admits(d.uri()) && unreadable(mirror,d.uri()));
  }

  public static boolean unreadable(OntopiaMirrorProvider mirror, String iri) {
    return mirror.tableIndex().unreadable(iri);
  }

  public static boolean removalProven(OntopiaMirrorProvider mirror, String file, String oldHash,
      String iri, Item replacement, Set<String> defined) {
    if (file == null || oldHash == null || mirror.tableIndex().incomplete(file)) return false;
    var manifest = mirror.snapshot().manifest();
    var hash = manifest.files().get(file);
    if (hash == null || hash.equals(oldHash) || manifest.excludedFiles().containsKey(file)) return false;
    return replacement == null ? manifest.unclassifiedSubjects() != null && !defined.contains(iri)
        : file.equals(replacement.sourceFile()) && "DEPRECATED".equals(replacement.reason());
  }

  /** Only explicit named assertions can supply an inverse or a property equivalence. */
  public static Set<String> namedAssertions(Resource subject,Property predicate) {
    var values=new TreeSet<String>();
    for (var statement:subject.listProperties(predicate).toList()) {
      if (!statement.getObject().isURIResource()) return Set.of();
      values.add(statement.getResource().getURI());
    }
    return Set.copyOf(values);
  }

  public static Map<String,Item> prepare(OntopiaMirrorProvider mirror) {
    return prepare(mirror, false);
  }

  public static Map<String,Item> prepare(OntopiaMirrorProvider mirror, boolean columns) {
    pin(mirror);
    var sources = new TreeMap<String,Source>();
    var graph = new TreeMap<String,List<Edge>>();
    for (String kind : List.of("CLASS", "PROPERTY", "RELATIONSHIP")) {
      var corpus = mirror.tableIndex().corpus(kind);
      if (corpus == null) continue;
      for (var entry : corpus.terms()) {
        String iri = entry.uri();
        if (!iri.startsWith(OntopiaSnapshot.ONTO) || !mirror.admits(iri)
            || !entry.definition().sourceFile().startsWith("Ontologie/")) continue;
        var prior = sources.get(iri);
        if (prior != null) {
          // PROPERTY and RELATIONSHIP are two projections of the same object property.
          if (!kind.equals("RELATIONSHIP") || prior.entry.definition().type() != OntopiaSnapshot.Kind.PROPERTY)
            sources.put(iri,new Source(prior.entry,prior.namespace,prior.name,prior.count,
                "ONTOPIA_AMBIGUOUS_IDENTITY",prior.domain,prior.range,true));
          continue;
        }
        var model = ModelFactory.createDefaultModel();
        try {
          RDFParser.fromString(entry.definition().rdf()).lang(Lang.NTRIPLES).parse(model);
          var subject = model.getResource(iri);
          if (subject.hasProperty(RDF.type, SKOS.Concept) || subject.hasProperty(RDF.type, SKOS.ConceptScheme))
            continue;
          boolean typed = subject.hasProperty(RDF.type, OWL.DeprecatedClass)
              || subject.hasProperty(RDF.type, OWL.DeprecatedProperty);
          var flags = subject.listProperties(OWL2.deprecated).toList();
          boolean positive = flags.stream().allMatch(s -> flag(s,true));
          boolean negative = flags.stream().allMatch(s -> flag(s,false));
          boolean ambiguous = !positive && (typed || !negative)
              || subject.hasProperty(RDF.type, OWL.ObjectProperty) && subject.hasProperty(RDF.type, OWL.DatatypeProperty);
          boolean deprecated = typed || !flags.isEmpty() && positive;
          boolean incomplete = false;
          if (!deprecated && !ambiguous && !kind.equals("CLASS")) {
            for (var predicate : List.of(OWL.inverseOf, RDFS.subPropertyOf)) {
              for (var statement : subject.listProperties(predicate).toList()) {
                if (!statement.getObject().isURIResource()) { incomplete = true; continue; }
                String other = statement.getResource().getURI();
                boolean inverse = predicate.equals(OWL.inverseOf);
                String assertion = iri + " " + predicate.getURI() + " " + other;
                graph.computeIfAbsent(iri, k -> new ArrayList<>()).add(new Edge(other, inverse, assertion));
                if (inverse) graph.computeIfAbsent(other, k -> new ArrayList<>()).add(new Edge(iri, true, assertion));
              }
            }
          }
          sources.put(iri, new Source(entry, subject.getNameSpace(), subject.getLocalName(), model.size(),
              ambiguous ? "ONTOPIA_AMBIGUOUS_IDENTITY" : deprecated ? "DEPRECATED" : null,
              columns ? ClassExpressions.read(subject, RDFS.domain, true) : entry.domain(),
              columns ? ClassExpressions.read(subject, RDFS.range, true) : entry.range(), incomplete));
        } finally { model.close(); }
      }
    }
    graph.values().forEach(edges -> edges.sort(Comparator.comparing(Edge::assertion)));
    var plan = new TreeMap<String,Item>();
    sources.forEach((iri, source) -> {
      var entry = source.entry;
      var domain = entry.domain();
      var range = entry.range();
      var proof = new TreeMap<String,List<String>>();
      String reason = source.reason;
      if (reason == null && entry.definition().type() != OntopiaSnapshot.Kind.CLASS) {
        domain = resolve(new Role(iri, false), sources, graph, proof, columns);
        range = resolve(new Role(iri, true), sources, graph, proof, columns);
        boolean unrestricted = columns && ClassExpressions.NONE.equals(domain)
            && entry.types().contains(OWL.DatatypeProperty.getURI())
            && !entry.types().contains(OWL.ObjectProperty.getURI());
        if (unrestricted) {
          proof.put("domain", List.of("DOMAIN_UNRESTRICTED"));
          // A declared datatype property can only have literal values. Never infer a concrete datatype.
          if (ClassExpressions.NONE.equals(range)) {
            range = ClassExpressions.named(Set.of(RDFS.Literal.getURI()));
            proof.put("range", List.of(iri + " " + RDF.type.getURI() + " " + OWL.DatatypeProperty.getURI()));
          }
        }
        if (domain.problem() != null) reason = "DOMAIN_EXPRESSION_UNRESOLVED";
        else if (domain.declarations().isEmpty() && !unrestricted) reason = "DOMAIN_MISSING";
        else if (range.problem() != null) reason = "RANGE_EXPRESSION_UNRESOLVED";
        else if (range.declarations().isEmpty()) reason = "RANGE_MISSING";
      }
      plan.put(iri, new Item(mirror.exact(entry), entry.definition().sourceFile(), entry.definition().fileSha256(), source.namespace,
          source.name, source.count, domain, range, Collections.unmodifiableMap(proof), reason,
          OntopiaMirrorProvider.copiedLabel(entry)));
    });
    return Collections.unmodifiableMap(plan);
  }

  private static boolean flag(Statement statement, boolean expected) {
    try {
      return statement.getObject().isLiteral() && Boolean.valueOf(expected).equals(statement.getLiteral().getValue());
    } catch (org.apache.jena.datatypes.DatatypeFormatException invalid) {
      return false;
    }
  }

  // Never complete a partially understood expression. Conjoin independent declarations,
  // keep union members together and visit each (property,role) at most once.
  private static ClassExpressions resolve(Role root, Map<String,Source> sources, Map<String,List<Edge>> graph,
                                          Map<String,List<String>> proof, boolean columns) {
    var queue = new ArrayDeque<Role>();
    var seen = new HashSet<Role>();
    var names = new TreeSet<String>();
    var groups = new TreeMap<String,Set<String>>();
    var evidence = new TreeSet<String>();
    boolean union = false;
    boolean incomplete = false;
    queue.add(root);
    while (!queue.isEmpty()) {
      var role = queue.removeFirst();
      if (!seen.add(role)) continue;
      var source = sources.get(role.iri);
      var value = role.range ? source.range : source.domain;
      if (value.problem() != null) return value;
      if (!value.declarations().isEmpty()) {
        if (!(role.range ? source.entry.range() : source.entry.domain()).equals(value)) {
          proof.put("intersection", List.of(OWL.intersectionOf.getURI()));
          evidence.add(role.iri + " " + OWL.intersectionOf.getURI());
          if (role.equals(root)) proof.put(root.range ? "range" : "domain", List.copyOf(evidence));
        }
        if (role.equals(root)) return value;
        names.addAll(value.named());
        union |= value.union();
        for (var group : value.declarations()) groups.put(String.join(" ", group), group);
        evidence.add(role.iri + " " + (role.range ? RDFS.range : RDFS.domain).getURI());
        continue;
      }
      incomplete |= source.incomplete;
      for (var edge : graph.getOrDefault(role.iri, List.of())) {
        var target = sources.get(edge.target);
        if (target == null || target.reason != null || target.entry.definition().type() == OntopiaSnapshot.Kind.CLASS) {
          incomplete = true;
          continue;
        }
        var next = new Role(edge.target, role.range ^ edge.inverse);
        if (!seen.contains(next)) {
          evidence.add(edge.assertion);
          queue.add(next);
        }
      }
    }
    if (columns && incomplete)
      return new ClassExpressions(Set.of(), true, null, "DERIVATION_UNRESOLVED");
    if (groups.isEmpty()) return ClassExpressions.NONE;
    proof.put(root.range ? "range" : "domain", List.copyOf(evidence));
    return new ClassExpressions(Collections.unmodifiableSet(names), union, List.copyOf(groups.values()), null);
  }
}

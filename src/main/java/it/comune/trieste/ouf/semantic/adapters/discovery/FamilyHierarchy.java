package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.apache.jena.rdf.model.*;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.*;

/** Possible membership only. A request's published assertions never mutate the cached mirror. */
public final class FamilyHierarchy {
  private enum Side { CLASS, DOMAIN, RANGE }
  private record Node(String iri, Side side) {}
  private final Map<Node, Set<Node>> edges = new HashMap<>();
  private final Set<String> localClasses;

  public FamilyHierarchy() { localClasses = Set.of(); }

  FamilyHierarchy(Map<String, OntopiaIndex.Entry> classes, Collection<OntopiaIndex.Entry> properties,
                  Map<String, TableOntology.Proof> proofs) {
    localClasses = Set.copyOf(classes.keySet());
    classes.values().forEach(entry -> read(entry, subject -> add(subject, "CLASS")));
    properties.forEach(entry -> {
      read(entry, subject -> add(subject, "PROPERTY"));
      var proof = proofs == null ? null : proofs.get(entry.uri());
      if (proof != null) {
        addProof(entry.uri(), Side.DOMAIN, proof.domain());
        addProof(entry.uri(), Side.RANGE, proof.range());
      }
    });
  }

  private void addProof(String iri, Side side, ClassExpressions expression) {
    classes(iri, side, expression.named());
    if (expression.declarations() != null)
      expression.declarations().forEach(names -> classes(iri, side, names));
  }

  private void link(Node from, Node to) {
    edges.computeIfAbsent(from, ignored -> new HashSet<>()).add(to);
  }

  private void classes(String iri, Side side, Collection<String> names) {
    for (String name : names) link(new Node(iri, side), new Node(name, Side.CLASS));
  }

  public void addNative(String iri, String type, JsonNode definition) {
    if ("CLASS".equals(type)) {
      references(iri, Side.CLASS, definition.path("superClassRefs"));
    } else {
      references(iri, Side.DOMAIN, definition.path("domainRefs"));
      references(iri, Side.RANGE, definition.path("rangeRefs"));
    }
  }

  private void references(String iri, Side side, JsonNode refs) {
    if (!refs.isArray()) return;
    for (var ref : refs) if (ref.isTextual() && !ref.textValue().isBlank())
      link(new Node(iri, side), new Node(ref.textValue(), Side.CLASS));
  }

  public void add(Resource subject, String type) {
    String iri = subject.getURI();
    if ("CLASS".equals(type)) {
      var names = new HashSet<String>();
      collect(subject, RDFS.subClassOf, names);
      collect(subject, OWL.equivalentClass, names);
      members(subject, names, true);
      classes(iri, Side.CLASS, names);
      var reverse = new HashSet<String>();
      members(subject, reverse, false);
      subject.listProperties(OWL.equivalentClass).forEachRemaining(statement -> {
        if (statement.getObject().isURIResource()) reverse.add(statement.getResource().getURI());
        else if (statement.getObject().isAnon()) members(statement.getResource(), reverse, false);
      });
      for (String member : reverse) link(new Node(member, Side.CLASS), new Node(iri, Side.CLASS));
      return;
    }
    for (var side : List.of(Side.DOMAIN, Side.RANGE)) {
      var names = new HashSet<String>();
      collect(subject, side == Side.DOMAIN ? RDFS.domain : RDFS.range, names);
      classes(iri, side, names);
      var from = new Node(iri, side);
      for (var predicate : List.of(RDFS.subPropertyOf, OWL.equivalentProperty, OWL.inverseOf)) {
        var target = predicate.equals(OWL.inverseOf) ? (side == Side.DOMAIN ? Side.RANGE : Side.DOMAIN) : side;
        subject.listProperties(predicate).forEachRemaining(statement -> {
          if (!statement.getObject().isURIResource()) return;
          var to = new Node(statement.getResource().getURI(), target);
          link(from, to);
          if (!predicate.equals(RDFS.subPropertyOf)) link(to, from);
        });
      }
    }
  }

  List<String> reachable(String iri, String type, List<String> roots, FamilyHierarchy published, boolean local) {
    var seen = new HashSet<Node>();
    var queue = new ArrayDeque<Node>();
    boolean isClass = "CLASS".equals(type);
    if (isClass) queue.add(new Node(iri, Side.CLASS));
    else {
      queue.add(new Node(iri, Side.DOMAIN));
      queue.add(new Node(iri, Side.RANGE));
    }
    if (!local && (published == null || queue.stream().noneMatch(published.edges::containsKey))) return roots;
    boolean evidence = local;
    while (!queue.isEmpty()) {
      var node = queue.removeFirst();
      if (!seen.add(node)) continue;
      if (node.side() == Side.CLASS && (!isClass || !node.iri().equals(iri))) evidence = true;
      queue.addAll(edges.getOrDefault(node, Set.of()));
      if (published != null) {
        for (var next : published.edges.getOrDefault(node, Set.of())) {
          // A published reference to an unresolved class cannot exclude any requested root.
          if (next.side() == Side.CLASS && !localClasses.contains(next.iri())
              && !roots.contains(next.iri()) && !published.edges.containsKey(next)) return roots;
          queue.addLast(next);
        }
      }
    }
    if (!evidence) return roots;
    return roots.stream().filter(root -> seen.contains(new Node(root, Side.CLASS))).toList();
  }

  private static void read(OntopiaIndex.Entry entry, java.util.function.Consumer<Resource> visit) {
    var model = ModelFactory.createDefaultModel();
    try {
      RDFParser.fromString(entry.definition().rdf()).lang(Lang.NTRIPLES).parse(model);
      visit.accept(model.getResource(entry.uri()));
    } finally {
      model.close();
    }
  }

  private static void collect(Resource subject, Property predicate, Set<String> names) {
    subject.listProperties(predicate).forEachRemaining(statement -> {
      var value = statement.getObject();
      if (value.isURIResource()) names.add(value.asResource().getURI());
      else if (value.isAnon()) members(value.asResource(), names, true);
    });
  }

  // Walk nested expressions and RDF lists iteratively, including shared or cyclic blank nodes.
  private static void members(Resource expression, Set<String> names, boolean intersections) {
    var pending = new ArrayDeque<Resource>();
    var seen = new HashSet<Resource>();
    pending.add(expression);
    while (!pending.isEmpty()) {
      var current = pending.removeFirst();
      if (!seen.add(current)) continue;
      for (var edge : List.of(OWL.unionOf, OWL2.disjointUnionOf, OWL.intersectionOf, RDF.rest, RDF.first)) {
        if (!intersections && edge.equals(OWL.intersectionOf)) continue;
        current.listProperties(edge).forEachRemaining(statement -> {
          var node = statement.getObject();
          if (edge.equals(RDF.first) && node.isURIResource()) names.add(node.asResource().getURI());
          else if (node.isResource() && !RDF.nil.equals(node)) pending.add(node.asResource());
        });
      }
    }
  }
}

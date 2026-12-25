package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.util.*;
import org.apache.jena.rdf.model.*;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.*;

/** Possible family membership in one mirror. These edges must never justify an assessment. */
final class FamilyHierarchy {
  private final Map<String, Set<String>> parents = new HashMap<>();

  FamilyHierarchy(Map<String, OntopiaIndex.Entry> classes) {
    classes.forEach((iri, entry) -> parents.put(iri, new HashSet<>(entry.parents())));
    classes.forEach((iri, entry) -> read(entry, subject -> {
      var edges = parents.get(iri);
      collect(subject, RDFS.subClassOf, edges);
      collect(subject, OWL.equivalentClass, edges);
      members(subject, edges);
      // Only a named equivalence is reversible. A member of a union is not its equivalent.
      subject.listProperties(OWL.equivalentClass).forEachRemaining(statement -> {
        if (statement.getObject().isURIResource()) {
          var reverse = parents.get(statement.getResource().getURI());
          if (reverse != null) reverse.add(iri);
        }
      });
    }));
  }

  List<String> reachable(Set<String> seeds, List<String> roots) {
    var seen = new HashSet<String>();
    var queue = new ArrayDeque<>(seeds);
    while (!queue.isEmpty()) {
      var iri = queue.removeFirst();
      if (parents.containsKey(iri) && seen.add(iri)) queue.addAll(parents.get(iri));
    }
    return roots.stream().filter(seen::contains).toList();
  }

  static void propertyClasses(OntopiaIndex.Entry entry, Set<String> seeds) {
    read(entry, subject -> {
      collect(subject, RDFS.domain, seeds);
      collect(subject, RDFS.range, seeds);
    });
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
      else if (value.isAnon()) members(value.asResource(), names);
    });
  }

  // Walk nested expressions and RDF lists iteratively, including shared or cyclic blank nodes.
  private static void members(Resource expression, Set<String> names) {
    var pending = new ArrayDeque<Resource>();
    var seen = new HashSet<Resource>();
    pending.add(expression);
    while (!pending.isEmpty()) {
      var current = pending.removeFirst();
      if (!seen.add(current)) continue;
      for (var edge : List.of(OWL.unionOf, OWL.intersectionOf, RDF.rest, RDF.first)) {
        current.listProperties(edge).forEachRemaining(statement -> {
          var node = statement.getObject();
          if (edge.equals(RDF.first) && node.isURIResource()) names.add(node.asResource().getURI());
          else if (node.isResource() && !RDF.nil.equals(node)) pending.add(node.asResource());
        });
      }
    }
  }
}

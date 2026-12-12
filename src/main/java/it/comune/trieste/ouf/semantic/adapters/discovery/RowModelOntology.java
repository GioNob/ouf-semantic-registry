package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Violation;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.jena.rdf.model.*;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.*;

/** Immutable projections of admitted definitions. Separate lists are conjunctive, members are alternatives. */
final class RowModelOntology {
  record Facts(List<Set<String>> domains, List<Set<String>> ranges, Set<String> disjoint,
               Set<String> notations, Set<String> labels, Set<String> broader, Set<String> vocabularies) {}
  private final Map<OntopiaIndex.Entry, Facts> cache = new ConcurrentHashMap<>();

  Facts facts(OntopiaIndex.Entry entry) { return cache.computeIfAbsent(entry, RowModelOntology::parse); }

  private static Facts parse(OntopiaIndex.Entry entry) {
    var model = ModelFactory.createDefaultModel();
    try {
      RDFParser.fromString(entry.definition().rdf()).lang(Lang.NTRIPLES).parse(model);
      var term = model.getResource(entry.uri());
      var labels = new HashSet<String>();
      for (var predicate : List.of(SKOS.prefLabel, SKOS.altLabel, RDFS.label))
        labels.addAll(values(term, predicate, true));
      var vocabularies = new HashSet<String>();
      term.listProperties().forEachRemaining(statement -> {
        if (Set.of("controlledVocabulary", "hasControlledVocabulary", "inScheme")
            .contains(Objects.toString(statement.getPredicate().getLocalName(), ""))) {
          if (!statement.getObject().isURIResource()) throw new Violation("VOCABULARY_UNRESOLVED", entry.uri());
          vocabularies.add(statement.getResource().getURI());
        }
      });
      return new Facts(expressions(term, RDFS.domain), expressions(term, RDFS.range),
          values(term, OWL.disjointWith, false), values(term, SKOS.notation, true), Set.copyOf(labels),
          values(term, SKOS.broader, false), Set.copyOf(vocabularies));
    } finally {
      model.close();
    }
  }

  private static Set<String> values(Resource term, Property predicate, boolean literal) {
    var result = new HashSet<String>();
    term.listProperties(predicate).forEachRemaining(s -> {
      if (literal && s.getObject().isLiteral()) result.add(s.getLiteral().getLexicalForm());
      else if (!literal && s.getObject().isURIResource()) result.add(s.getResource().getURI());
      else throw new Violation("TERM_UNRESOLVED", term.getURI());
    });
    return Set.copyOf(result);
  }

  private static Resource one(Resource node, Property predicate, String iri) {
    var values = node.listProperties(predicate).toList();
    if (values.size() != 1 || !values.getFirst().getObject().isResource())
      throw new Violation("UNION_UNRESOLVED", iri);
    return values.getFirst().getResource();
  }

  private static List<Set<String>> expressions(Resource term, Property predicate) {
    var result = new ArrayList<Set<String>>();
    for (var statement : term.listProperties(predicate).toList()) {
      if (statement.getObject().isURIResource()) {
        result.add(Set.of(statement.getResource().getURI()));
        continue;
      }
      String iri = term.getURI();
      if (!statement.getObject().isAnon()) throw new Violation("UNION_UNRESOLVED", iri);
      var expression = statement.getResource();
      if (expression.listProperties().toList().stream().anyMatch(s ->
          !s.getPredicate().equals(OWL.unionOf) && !s.getPredicate().equals(RDF.type)))
        throw new Violation("UNION_UNRESOLVED", iri);
      var list = one(expression, OWL.unionOf, iri);
      var seen = new HashSet<Resource>();
      var alternatives = new TreeSet<String>();
      while (!list.equals(RDF.nil)) {
        if (!seen.add(list)) throw new Violation("UNION_CYCLE", iri);
        var member = one(list, RDF.first, iri);
        if (!member.isURIResource()) throw new Violation("UNION_UNRESOLVED", iri);
        alternatives.add(member.getURI());
        list = one(list, RDF.rest, iri);
      }
      if (alternatives.isEmpty()) throw new Violation("UNION_UNRESOLVED", iri);
      result.add(Collections.unmodifiableSet(alternatives));
    }
    return List.copyOf(result);
  }
}

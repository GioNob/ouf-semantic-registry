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

  private final Map<String,TableOntology.Proof> proofs;
  RowModelOntology(Map<String,TableOntology.Proof> proofs) { this.proofs = proofs; }
  boolean automatic() { return proofs != null; }

  Facts facts(OntopiaIndex.Entry entry) { return cache.computeIfAbsent(entry, this::parse); }

  private Facts parse(OntopiaIndex.Entry entry) {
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
      var proof = proofs == null ? null : proofs.get(entry.uri());
      return new Facts(declarations(proof == null ? entry.domain() : proof.domain(), entry.uri()),
          declarations(proof == null ? entry.range() : proof.range(), entry.uri()),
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

  private static List<Set<String>> declarations(ClassExpressions role, String iri) {
    if (role.problem() != null) throw new Violation(role.problem(), iri);
    return role.declarations();
  }
}

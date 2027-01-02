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
               TableOntology.Vocabularies vocabularies) {}
  private final Map<OntopiaIndex.Entry, Facts> cache = new ConcurrentHashMap<>();

  private final Map<String,TableOntology.Proof> proofs;
  RowModelOntology(Map<String,TableOntology.Proof> proofs) { this.proofs = proofs; }
  boolean automatic() { return proofs != null; }
  boolean unrestricted(String iri) {
    var proof = proofs == null ? null : proofs.get(iri);
    return proof != null && proof.unrestricted();
  }

  Facts facts(OntopiaIndex.Entry entry) { return cache.computeIfAbsent(entry, this::parse); }

  private Facts parse(OntopiaIndex.Entry entry) {
    var model = ModelFactory.createDefaultModel();
    try {
      RDFParser.fromString(entry.definition().rdf()).lang(Lang.NTRIPLES).parse(model);
      var term = model.getResource(entry.uri());
      // Preserve the v1 shape checks on properties and classes. Concept edges are diagnosed separately.
      for (var predicate : List.of(SKOS.prefLabel, SKOS.altLabel, RDFS.label, SKOS.notation))
        values(term, predicate, true);
      values(term, SKOS.broader, false);
      var vocabularies = TableOntology.Vocabularies.read(term);
      if (!vocabularies.valid()) throw new Violation("VOCABULARY_UNRESOLVED", entry.uri());
      var proof = proofs == null ? null : proofs.get(entry.uri());
      return new Facts(declarations(proof == null ? entry.domain() : proof.domain(), entry.uri()),
          declarations(proof == null ? entry.range() : proof.range(), entry.uri()),
          values(term, OWL.disjointWith, false), vocabularies);
    } finally {
      model.close();
    }
  }

  // Additional predicates are supplied by the release owner. Never guess validity from local names.
  static void project(OntopiaIndex.Entry entry, com.fasterxml.jackson.databind.node.ObjectNode concept,
      String level, String from, String until) {
    var model = ModelFactory.createDefaultModel();
    try {
      RDFParser.fromString(entry.definition().rdf()).lang(Lang.NTRIPLES).parse(model);
      var term = model.getResource(entry.uri());
      var levels = concept.putArray("levels");
      if (level != null) new TreeSet<>(values(term, model.getProperty(level), true)).forEach(levels::add);
      var validity = concept.putObject("validity");
      for (String side : List.of("from", "until")) {
        String predicate = side.equals("from") ? from : until;
        if (predicate == null) continue;
        var dates = values(term, model.getProperty(predicate), true);
        if (dates.size() > 1) throw new Violation("VALIDITY_AMBIGUOUS", entry.uri());
        dates.forEach(date -> validity.put(side, date));
      }
    } finally { model.close(); }
  }

  static Set<String> values(Resource term, Property predicate, boolean literal) {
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

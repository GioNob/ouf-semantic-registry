package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.function.Function;

/** Ordered, release-local projection. Page boundaries never depend on observed codes. */
public final class CodelistIndexBuilder {
  private final List<String> members;
  private final Function<String,OntopiaIndex.Entry> active;
  private final RowModelOntology ontology;
  private final Function<String,SortedSet<String>> branches;

  CodelistIndexBuilder(SortedSet<String> members, Function<String,OntopiaIndex.Entry> active,
      RowModelOntology ontology, Function<String,SortedSet<String>> branches) {
    this.members = List.copyOf(members);
    this.active = active;
    this.ontology = ontology;
    this.branches = branches;
  }

  public int size() { return members.size(); }

  public ArrayNode page(int first, int end, String level, String from, String until) {
    var page = JsonNodeFactory.instance.arrayNode();
    for (String iri : members.subList(first, end)) {
      var entry = active.apply(iri);
      var concept = page.addObject().put("iri", iri);
      var notations = concept.putArray("notations");
      new TreeSet<>(ontology.facts(entry).notations()).forEach(notations::add);
      branches.apply(iri).forEach(concept.putArray("branches")::add);
      RowModelOntology.project(entry, concept, level, from, until);
    }
    return page;
  }
}

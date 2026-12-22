package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.function.Function;

/** Ordered, release-local projection. Page boundaries never depend on observed codes. */
public final class CodelistIndexBuilder {
  private final List<String> members;
  private final Function<String,OntopiaIndex.Entry> active;
  private final RowModelOntology ontology;
  private final String scheme;

  CodelistIndexBuilder(SortedSet<String> members, Function<String,OntopiaIndex.Entry> active,
      RowModelOntology ontology, String scheme) {
    this.members = List.copyOf(members);
    this.active = active;
    this.ontology = ontology;
    this.scheme = scheme;
  }

  public int size() { return members.size(); }

  public ArrayNode page(int first, int end, String level, String from, String until) {
    var page = JsonNodeFactory.instance.arrayNode();
    for (String iri : members.subList(first, end)) {
      var entry = active.apply(iri);
      var concept = page.addObject().put("iri", iri);
      var notations = concept.putArray("notations");
      new TreeSet<>(ontology.facts(entry).notations()).forEach(notations::add);
      var branches = new TreeSet<String>();
      var pending = new ArrayDeque<String>();
      pending.add(iri);
      while (!pending.isEmpty()) {
        String id = pending.remove();
        if (branches.contains(id)) continue;
        var parent = active.apply(id);
        if (!parent.schemes().contains(scheme)) continue;
        branches.add(id);
        pending.addAll(ontology.facts(parent).broader());
      }
      branches.add(scheme);
      branches.forEach(concept.putArray("branches")::add);
      RowModelOntology.project(entry, concept, level, from, until);
    }
    return page;
  }
}

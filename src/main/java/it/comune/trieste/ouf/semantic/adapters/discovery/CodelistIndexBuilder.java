package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.CodelistValues.Member;
import it.comune.trieste.ouf.semantic.application.CodelistIndexStore.Direct;
import java.util.*;
import java.util.function.Function;

/** Property-specific v1 view. The mirror data and its digest belong to the schema. */
public final class CodelistIndexBuilder {
  private final Direct source;
  private final List<Member> members;
  private final Function<String,OntopiaIndex.Entry> active;

  CodelistIndexBuilder(Direct source, List<Member> members, Function<String,OntopiaIndex.Entry> active) {
    this.source = source;
    this.members = List.copyOf(members);
    this.active = active;
  }

  public Direct source() { return source; }
  public int size() { return members.size(); }

  public ArrayNode page(int first, int end, String level, String from, String until) {
    var page = JsonNodeFactory.instance.arrayNode();
    for (var member : members.subList(first, end)) {
      var concept = page.addObject().put("iri", member.iri());
      member.notations().forEach(concept.putArray("notations")::add);
      CodelistHierarchy.branches(source, member).forEach(concept.putArray("branches")::add);
      var labels = concept.putArray("labels");
      for (var label : member.labels()) if (!label.kind().equals("RDFS"))
        labels.addObject().put("kind",label.kind()).put("language",label.language()).put("text",label.text());
      String effectiveLevel = member.issues().isEmpty() ? level : null;
      concept.putArray("levels");
      concept.putObject("validity");
      if (effectiveLevel != null || from != null || until != null)
        RowModelOntology.project(active.apply(member.iri()), concept, effectiveLevel, from, until);
    }
    return page;
  }
}

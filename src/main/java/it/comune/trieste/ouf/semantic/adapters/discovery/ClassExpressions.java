package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.util.*;
import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.*;

/**
 * The only reader of rdfs:domain and rdfs:range declarations. Declarations are conjunctive, the
 * members of one declaration are alternatives. Only a named class or a flat union of named classes
 * is understood: anything else leaves the whole role unresolved, never partially satisfied.
 *
 * @param named declarations that name a resource, for consumers that do not read unions
 * @param anonymous whether at least one declaration is not a named resource
 * @param declarations every declaration in a stable order, or null when one is unresolved
 * @param problem the reason declarations is null
 */
public record ClassExpressions(Set<String> named, boolean anonymous, List<Set<String>> declarations, String problem) {
  public static final ClassExpressions NONE = named(Set.of());

  public static ClassExpressions named(Set<String> refs) {
    var sorted = new TreeSet<>(refs);
    return new ClassExpressions(Collections.unmodifiableSet(sorted), false,
        sorted.stream().map(Set::of).toList(), null);
  }

  /** Historical consumers pass false: an anonymous declaration then leaves the role unresolved. */
  public List<Set<String>> declarations(boolean unions) { return anonymous && !unions ? null : declarations; }

  /** The role can be read only by consumers that accept unions. */
  public boolean union() { return anonymous && declarations != null; }

  /** True if this declaration is an asserted named resource, false if it comes from a union. */
  public boolean names(Set<String> declaration) {
    return declaration.size() == 1 && named.containsAll(declaration);
  }

  static ClassExpressions read(Resource term, Property predicate) {
    return read(term, predicate, false);
  }

  // The new publication profile expands a flat intersection into separate obligations.
  static ClassExpressions read(Resource term, Property predicate, boolean intersections) {
    if (!term.hasProperty(predicate)) return NONE;
    var named = new TreeSet<String>();
    var declarations = new TreeMap<String, Set<String>>();
    boolean anonymous = false;
    String problem = null;
    for (var statement : term.listProperties(predicate).toList()) {
      var object = statement.getObject();
      if (object.isURIResource()) {
        String iri = object.asResource().getURI();
        named.add(iri);
        declarations.put(iri, Set.of(iri));
        continue;
      }
      try {
        if (intersections && object.isAnon() && object.asResource().hasProperty(OWL.intersectionOf)) {
          for (String member : members(object, OWL.intersectionOf)) {
            named.add(member);
            declarations.put(member, Set.of(member));
          }
          continue;
        }
        anonymous = true;
        var members = members(object, OWL.unionOf);
        // A space cannot occur in an IRI, so distinct unions have distinct keys.
        declarations.put(String.join(" ", members), members);
      } catch (Unresolved unresolved) {
        anonymous = true;
        // Keep the same reason whatever the statement order.
        if (problem == null || unresolved.getMessage().compareTo(problem) < 0) problem = unresolved.getMessage();
      }
    }
    return new ClassExpressions(Collections.unmodifiableSet(named), anonymous,
        problem == null ? List.copyOf(declarations.values()) : null, problem);
  }

  private static final class Unresolved extends RuntimeException {
    Unresolved(String code) { super(code, null, false, false); }
  }

  private static Set<String> members(RDFNode node, Property operator) {
    if (!node.isAnon()) throw new Unresolved("UNION_UNRESOLVED");
    var expression = node.asResource();
    if (expression.listProperties().toList().stream().anyMatch(s ->
        !s.getPredicate().equals(operator) && !s.getPredicate().equals(RDF.type)))
      throw new Unresolved("UNION_UNRESOLVED");
    var list = one(expression, operator);
    var seen = new HashSet<Resource>();
    var members = new TreeSet<String>();
    while (!list.equals(RDF.nil)) {
      if (!seen.add(list)) throw new Unresolved("UNION_CYCLE");
      var member = one(list, RDF.first);
      if (!member.isURIResource()) throw new Unresolved("UNION_UNRESOLVED");
      members.add(member.getURI());
      list = one(list, RDF.rest);
    }
    if (members.isEmpty()) throw new Unresolved("UNION_UNRESOLVED");
    return Collections.unmodifiableSet(members);
  }

  private static Resource one(Resource node, Property predicate) {
    var values = node.listProperties(predicate).toList();
    if (values.size() != 1 || !values.getFirst().getObject().isResource()) throw new Unresolved("UNION_UNRESOLVED");
    return values.getFirst().getResource();
  }
}

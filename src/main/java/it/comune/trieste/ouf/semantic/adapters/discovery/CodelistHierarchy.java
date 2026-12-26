package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.adapters.discovery.CodelistValues.Member;
import it.comune.trieste.ouf.semantic.application.CodelistIndexStore.Direct;
import java.util.*;

/** Diagnose the active subgraph without materializing its transitive closure. */
final class CodelistHierarchy {
  private record Visit(String iri, boolean leaving) {}

  static void classify(Map<String,Member> rows, Set<String> known) {
    var children = new HashMap<String,List<String>>();
    var issues = new HashMap<String,SortedSet<String>>();
    for (var member : rows.values()) {
      var problems = new TreeSet<>(member.issues());
      for (String parent : member.broader()) {
        if (rows.containsKey(parent)) children.computeIfAbsent(parent,key -> new ArrayList<>()).add(member.iri());
        // Deprecated and other-scheme concepts have always terminated only that edge in v1.
        else if (!known.contains(parent)) problems.add("CONCEPT_UNRESOLVED");
      }
      if (!problems.isEmpty()) issues.put(member.iri(),problems);
    }
    // Kosaraju, both traversals iterative, so deep chains and diamonds need no recursion or path enumeration.
    var order = new ArrayDeque<String>();
    var visited = new HashSet<String>();
    var stack = new ArrayDeque<Visit>();
    for (String start : rows.keySet()) {
      stack.push(new Visit(start,false));
      while (!stack.isEmpty()) {
        var node = stack.pop();
        String id = node.iri();
        if (node.leaving()) order.push(id);
        else if (visited.add(id)) {
          stack.push(new Visit(id,true));
          for (String parent : rows.get(id).broader()) if (rows.containsKey(parent)) stack.push(new Visit(parent,false));
        }
      }
    }
    var pending = new ArrayDeque<String>();
    while (!order.isEmpty()) {
      String start = order.pop();
      if (!visited.remove(start)) continue;
      var component = new ArrayList<String>();
      pending.push(start);
      while (!pending.isEmpty()) {
        String id = pending.pop();
        component.add(id);
        for (String child : children.getOrDefault(id,List.of())) if (visited.remove(child)) pending.push(child);
      }
      if (component.size() > 1 || rows.get(start).broader().contains(start))
        for (String id : component) issues.computeIfAbsent(id,key -> new TreeSet<>()).add("CONCEPT_CYCLE");
    }

    pending.addAll(issues.keySet());
    while (!pending.isEmpty()) {
      String id = pending.removeFirst();
      for (String child : children.getOrDefault(id,List.of())) {
        var target = issues.computeIfAbsent(child,key -> new TreeSet<>());
        boolean changed = false;
        for (String reason : issues.get(id)) {
          if (reason.equals("CONCEPT_CYCLE")) {
            if (!target.contains(reason)) changed |= target.add("ANCESTOR_CYCLE");
          } else changed |= target.add(reason);
        }
        if (changed) pending.addLast(child);
      }
    }
    issues.forEach((iri,reasons) -> {
      var row = rows.get(iri);
      rows.put(iri,new Member(iri,row.types(),row.notations(),row.labels(),row.broader(),List.copyOf(reasons),row.linked()));
    });
  }

  static java.util.function.Predicate<String> inBranch(Direct source, String branch) {
    String scheme = source.manifest().schemeIri();
    if (scheme.equals(branch)) return iri -> true;
    var root = source.member(branch);
    if (root == null || root.issues().contains("CONCEPT_CYCLE")) return iri -> false;
    var children = new HashMap<String,List<Member>>();
    for (var member : source.members())
      for (String parent : member.broader())
        children.computeIfAbsent(parent, key -> new ArrayList<>()).add(member);
    var found = new HashSet<String>();
    var pending = new ArrayDeque<String>();
    found.add(branch);
    pending.add(branch);
    while (!pending.isEmpty()) {
      for (var child : children.getOrDefault(pending.removeFirst(), List.of())) {
        boolean cyclic = child.issues().contains("CONCEPT_CYCLE");
        // The upward walk stops at the scheme, which is already in its visited set.
        if (!cyclic && scheme.equals(child.iri())) continue;
        // A cyclic concept may reach this branch itself, but cannot prove membership for descendants.
        if (found.add(child.iri()) && !cyclic) pending.addLast(child.iri());
      }
    }
    return found::contains;
  }

  static SortedSet<String> branches(Direct source, Member root) {
    var result = new TreeSet<String>();
    result.add(source.manifest().schemeIri());
    var pending = new ArrayDeque<Member>();
    pending.push(root);
    while (!pending.isEmpty()) {
      var member = pending.pop();
      // Only the root can itself be cyclic. Still admit its independently proven outgoing paths.
      if (!member.issues().contains("CONCEPT_CYCLE") && !result.add(member.iri())) continue;
      for (String parent : member.broader()) {
        var node = source.member(parent);
        if (node != null && !node.issues().contains("CONCEPT_CYCLE")) pending.push(node);
      }
    }
    return result;
  }
}

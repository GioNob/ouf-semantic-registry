package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import java.util.*;
import ouf.codelist.v3.Projection.*;

/**
 * What the rules read of the concepts of one vocabulary, not its pages: equal parts are one object.
 * Counts the bytes of heap of what it keeps.
 */
final class CodelistV2Entries {
  private final Map<Object,Object> known = new HashMap<>();
  private final Anomalies stats = new Anomalies();
  final List<Entry> values = new ArrayList<>();
  long bytes;

  static List<Entry> of(Iterable<JsonNode> concepts) {
    var entries = new CodelistV2Entries();
    concepts.forEach(entries::add);
    return entries.values;
  }

  @SuppressWarnings("unchecked")
  private <T> T one(T value, long weight) {
    var prior = known.putIfAbsent(value,value);
    if (prior!=null) return (T)prior;
    bytes += weight;
    return value;
  }
  private String text(JsonNode value) {
    String s = value.textValue();
    return s==null ? null : one(s,HeapWeight.text(s));
  }
  private List<String> texts(JsonNode array) {
    var all = new ArrayList<String>();
    for (var item : array) all.add(text(item));
    return one(List.copyOf(all),HeapWeight.list(all.size()));
  }

  void add(JsonNode c) {
    var labels = new ArrayList<Label>();
    for (var l : c.get("labels")) labels.add(new Label(text(l.get("kind")),text(l.get("language")),text(l.get("value"))));
    var ids = new ArrayList<Identifier>();
    for (var id : c.get("identifiers")) {
      var t = id.get("identifierType");
      var type = new IdentifierType(text(t.path("predicate")),text(t.path("value")),text(t.path("language")),text(t.path("datatype")));
      ids.add(new Identifier(one(type,32),text(id.get("value"))));
    }
    var links = new ArrayList<Identity>();
    for (var l : c.get("identities")) links.add(new Identity(text(l.get("predicate")),text(l.get("source")),text(l.get("iri"))));
    // The engine puts the period, which depends on the rule.
    var item = new Item(text(c.get("iri")),texts(c.get("types")),texts(c.get("branches")),texts(c.get("levels")),
        texts(c.get("notations")),List.copyOf(ids),List.copyOf(labels),texts(c.path("parents")),null);
    var p = stats.period(c.get("intervals"));
    values.add(new Entry(item,one(new Period(p.from()==null ? null : one(p.from(),HeapWeight.text(p.from())),
        p.until()==null ? null : one(p.until(),HeapWeight.text(p.until())),p.usable(),p.absent()),32),List.copyOf(links)));
    bytes += 8+24+56+24L*(ids.size()+labels.size()+links.size())
        + HeapWeight.list(ids.size())+HeapWeight.list(labels.size())+HeapWeight.list(links.size());
  }
}

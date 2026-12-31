package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ReferenceDefinitionV1.arguments;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.ClassExpressions;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;

/** One authenticated projection of a single published snapshot. No source or sample data. */
public final class ReferenceCandidates {
  public static final int LIMIT=1<<20;
  public record Link(String property,String relation,String targetType) {}
  public record Query(String recordType,List<String> properties,List<Link> links,String targetType,
                      List<String> key,String cursor) {}
  enum Evidence { APPROVED_PATH, PROPERTY_IDENTITY, APPROVED_EQUIVALENCE, QUALIFIED_LABEL, HUMAN_MAPPING }
  enum Direction { OUTBOUND, INBOUND }
  enum State { ACTIVE, PROPOSABLE }
  record Fact(String iri, String kind, JsonNode labels, ClassExpressions domain, ClassExpressions range,
              String inverse, Set<String> equivalents, Integer maxOut, Integer maxIn,
              String origin, ReferenceDefinitionV1 active) {}
  private record Match(String property,Evidence evidence) {}
  private record Relation(String iri,String domain,String range) {}
  private record Item(Evidence evidence,String relation,Direction direction,List<String> from,List<String> to,
                      String target,String id,ObjectNode document) {}
  private static final Comparator<Item> ORDER=Comparator.comparing(Item::evidence).thenComparing(Item::relation)
      .thenComparing(Item::direction).thenComparing(i->String.join("\n",i.from()))
      .thenComparing(i->String.join("\n",i.to())).thenComparing(Item::target).thenComparing(Item::id);

  private static String iri(JsonNode n) {
    if (!ReferenceDefinitionV1.iri(n.textValue())) throw arguments();
    return n.textValue();
  }

  private static List<String> iris(JsonNode array,int min,int max) {
    if (!array.isArray() || array.size()<min || array.size()>max) throw arguments();
    var values=new LinkedHashSet<String>();
    for (var n:array) if (!values.add(iri(n))) throw arguments();
    return List.copyOf(values);
  }

  public static Query parse(ObjectNode doc) {
    if (doc.size()!=7 || !"ReferenceCandidatesV1".equals(doc.path("contract").textValue())) throw arguments();
    String record=iri(doc.path("recordType"));
    var properties=iris(doc.path("properties"),1,512);
    String target=doc.path("targetType").isNull()?null:iri(doc.path("targetType"));
    var key=iris(doc.path("key"),target==null?0:1,target==null?0:16);
    var raw=doc.path("links");
    if (!raw.isArray() || raw.size()>512) throw arguments();
    var links=new ArrayList<Link>();
    for (var l:raw) {
      if (!l.isObject() || l.size()!=3) throw arguments();
      var link=new Link(iri(l.path("property")),iri(l.path("relation")),iri(l.path("targetType")));
      if (!properties.contains(link.property())) throw arguments();
      links.add(link);
    }
    var cursor=doc.path("cursor");
    if (!cursor.isNull() && !PublishedBatchSearch.boundedText(cursor.textValue(),512)) throw arguments();
    return new Query(record,properties,List.copyOf(links),target,key,cursor.textValue());
  }

  private final Query query;
  private ColumnLexicon.Generics generics;
  void generics(ColumnLexicon.Generics configured) { this.generics=configured; }
  private final Map<String,Fact> terms=new HashMap<>();
  private final Map<Relation,List<Fact>> active=new HashMap<>();
  private final Map<String,Map<String,Integer>> hierarchy=new HashMap<>();
  private final List<Fact> relations=new ArrayList<>();
  private final Set<Link> links;

  ReferenceCandidates(Query query) {
    this.query=query;
    links=Set.copyOf(query.links());
  }

  void ancestors(String type,Map<String,Integer> parents) { hierarchy.put(type,parents); }

  void add(Fact fact) {
    if (fact==null) return;
    if (fact.active()!=null) {
      var doc=fact.active().definition();
      var identity=new Relation(fact.iri(),doc.get("domain").asText(),doc.get("range").asText());
      active.computeIfAbsent(identity,k->new ArrayList<>()).add(fact);
    } else if ("RELATIONSHIP".equals(fact.kind())) relations.add(fact);
    else terms.put(fact.iri(),fact);
  }

  private boolean fits(String type, ClassExpressions expression) {
    return fits(type,expression,hierarchy.getOrDefault(type,Map.of()));
  }

  static boolean fits(String type, ClassExpressions expression,Map<String,Integer> ancestors) {
    var groups=expression.declarations();
    if (groups==null || groups.isEmpty()) return false;
    return groups.stream().allMatch(g->g.contains(type) || !Collections.disjoint(g,ancestors.keySet()));
  }

  private static boolean label(String text) {
    return PublishedBatchSearch.boundedText(text,160) && !text.isBlank()
        && text.codePoints().noneMatch(Character::isISOControl) && Normalizer.isNormalized(text,Normalizer.Form.NFC);
  }

  private static List<String> words(String value) {
    return Arrays.stream(value.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{M}\\p{N}]+"))
        .filter(w->!w.isEmpty()).sorted().toList();
  }

  private static boolean qualified(Fact source,Fact target,Fact key) {
    for (var entry:source.labels().properties()) {
      String lang=entry.getKey(), text=entry.getValue().textValue();
      String type=target.labels().path(lang).textValue(), part=key.labels().path(lang).textValue();
      if (!lang.isBlank() && label(text) && label(type) && label(part)
          && type.codePoints().anyMatch(Character::isLetter) && part.codePoints().anyMatch(Character::isLetter)
          && words(text).equals(words(type+" "+part))) return true;
    }
    return false;
  }

  private boolean isClass(String iri) {
    return terms.containsKey(iri) && "CLASS".equals(terms.get(iri).kind());
  }

  private List<Match> matches(Fact relation,String target,String component) {
    var key=terms.get(component);
    if (key==null || !"PROPERTY".equals(key.kind()) || !fits(target,key.domain())
        || generics!=null && generics.role(component)!=null) return List.of();
    var matches=new ArrayList<Match>();
    for (var iri:query.properties()) {
      var source=terms.get(iri);
      if (source==null || !"PROPERTY".equals(source.kind()) || generics!=null && generics.role(iri)!=null) continue;
      if (!source.range().named().isEmpty() && !key.range().named().isEmpty()
          && Collections.disjoint(source.range().named(),key.range().named())) continue;
      boolean path=links.contains(new Link(iri,relation.iri(),target));
      boolean same=component.equals(iri);
      boolean equivalent=source.equivalents().contains(component) || key.equivalents().contains(iri);
      boolean terminal=path && (same || equivalent) && fits(target,source.domain());
      if (!terminal && !fits(query.recordType(),source.domain())) continue;
      if (query.targetType()==null && !terminal) continue;
      if (!same && !equivalent && !qualified(source,terms.get(target),key)) {
        // A caller-supplied link alone cannot promote a type match to an approved path.
        if (!source.range().named().isEmpty() && !key.range().named().isEmpty())
          matches.add(new Match(iri,Evidence.HUMAN_MAPPING));
        continue;
      }
      matches.add(new Match(iri,path?Evidence.APPROVED_PATH:same?Evidence.PROPERTY_IDENTITY:
          equivalent?Evidence.APPROVED_EQUIVALENCE:Evidence.QUALIFIED_LABEL));
    }
    return matches;
  }

  private void collect(Fact fact,String target,Direction direction,List<String> key,Set<Item> items) {
    if (!isClass(target) || !label(fact.labels().path("it").textValue())) return;
    String domain=direction==Direction.OUTBOUND?query.recordType():target;
    String range=direction==Direction.OUTBOUND?target:query.recordType();
    var profiles=new ArrayList<String>();
    if (fact.active()!=null) {
      var definition=fact.active().definition();
      if (!domain.equals(definition.get("domain").textValue()) || !range.equals(definition.get("range").textValue())) return;
      for (var p:definition.get("profiles"))
        if (p.path("modes").size()==key.size()) profiles.add(p.get("id").textValue());
      if (profiles.isEmpty()) return;
    } else {
      if (active.containsKey(new Relation(fact.iri(),domain,range))
          || !fits(domain,fact.domain()) || !fits(range,fact.range())) return;
      profiles.add("p1");
    }
    var choices=new ArrayList<List<Match>>();
    for (String part:key) {
      var available=matches(fact,target,part);
      if (available.isEmpty()) return;
      choices.add(available);
    }
    var doc=JSON.createObjectNode().put("relation",fact.iri()).put("inverse",fact.inverse())
        .put("label",fact.labels().get("it").textValue()).put("direction",direction.name()).put("targetType",target);
    doc.set("profileIds",JSON.valueToTree(profiles));
    doc.set("to",JSON.valueToTree(key));
    if (fact.active()==null) {
      doc.put("state",State.PROPOSABLE.name()).putNull("definitionId").putNull("definitionVersion").putNull("definitionHash");
      var draft=doc.putObject("draft").put("contract",ReferenceDefinitionV1.CONTRACT).put("origin",fact.origin())
          .put("iri",fact.iri()).put("inverseIri",fact.inverse()).put("domain",domain).put("range",range)
          .put("maxOut",fact.maxOut()).put("maxIn",fact.maxIn());
      var profile=draft.putArray("profiles").addObject().put("id","p1").put("precise",false);
      profile.putArray("context");
      profile.putArray("aliases");
      profile.set("modes",JSON.valueToTree(Collections.nCopies(key.size(),"identico")));
    } else {
      var value=fact.active();
      doc.put("state",State.ACTIVE.name()).put("definitionId",value.definition().get("definitionId").asText())
          .put("definitionVersion",value.definition().get("version").intValue())
          .put("definitionHash",value.definitionHash()).putNull("draft");
    }
    compose(choices,new ArrayList<>(),Evidence.APPROVED_PATH,doc,direction,key,items);
  }

  private int visits;
  private void compose(List<List<Match>> choices,List<String> from,Evidence proof,ObjectNode doc,
                       Direction direction,List<String> key,Set<Item> items) {
    // Refuse ambiguous explosions explicitly. A truncated enumeration must never look unique.
    if (++visits>65536 || items.size()>4096)
      throw new ReferenceDefinitionV1.Invalid("REFERENCE_COMPONENT_INVALID","Restringere le componenti della ricerca.");
    if (from.size()==choices.size()) {
      var value=doc.deepCopy().put("evidence",proof.name());
      value.set("from",JSON.valueToTree(from));
      items.add(new Item(proof,doc.get("relation").asText(),direction,List.copyOf(from),key,
          doc.get("targetType").asText(),doc.get("definitionId").asText(""),value));
      return;
    }
    for (var option:choices.get(from.size())) if (!from.contains(option.property())) {
      from.add(option.property());
      compose(choices,from,proof.compareTo(option.evidence())>=0?proof:option.evidence(),doc,direction,key,items);
      from.removeLast();
    }
  }

  private void collect(Fact fact,Set<Item> items) {
    for (var direction:Direction.values()) {
      if (query.targetType()!=null) collect(fact,query.targetType(),direction,query.key(),items);
      else for (var link:links) if (link.relation().equals(fact.iri()))
        collect(fact,link.targetType(),direction,List.of(link.property()),items);
    }
  }

  ObjectNode page(String scope) {
    visits=0;
    var items=new TreeSet<>(ORDER);
    if (isClass(query.recordType())) {
      active.values().forEach(list->list.forEach(f->collect(f,items)));
      relations.forEach(f->collect(f,items));
    }
    var all=JSON.createArrayNode();
    items.forEach(item->all.add(item.document()));
    String catalog=hash(all);
    var binding=JSON.createArrayNode().add(scope).add(catalog);
    ObjectNode request=JSON.valueToTree(query);
    request.remove("cursor");
    binding.add(request);
    String prefix=hash(binding);
    int start=0;
    if (query.cursor()!=null) {
      for (int i=1;i<all.size();i++) if (cursor(prefix,i).equals(query.cursor())) { start=i; break; }
      if (start==0) throw new ReferenceDefinitionV1.Invalid("REFERENCE_CURSOR_STALE","Ripartire dalla prima pagina.");
    }
    var page=JSON.createObjectNode().put("contract","ReferenceCandidatesPageV1").put("catalogHash",catalog);
    var rows=page.putArray("items");
    int bytes=256;
    for (int i=start;i<all.size();i++) {
      var item=all.get(i);
      bytes+=canonical(item).getBytes(StandardCharsets.UTF_8).length+1;
      if (rows.size()==50 || bytes>LIMIT) return page.put("nextCursor",cursor(prefix,i));
      rows.add(item);
    }
    return page.putNull("nextCursor");
  }

  private static String cursor(String prefix,int position) {
    return SemanticReadService.definitionSha256(prefix+"|"+position);
  }
}

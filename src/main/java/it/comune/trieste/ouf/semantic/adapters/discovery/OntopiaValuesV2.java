package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaClosure.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshot.JSON;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.application.CodelistIndexStore.Direct;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;

/** Private join table for a single verified generation. Only profile edges and their operands survive the scan. */
public final class OntopiaValuesV2 {
  private record Row(Id id, List<Fact> facts, boolean incomplete) {}
  private final Map<Id,Row> rows = new LinkedHashMap<>();
  private final CodelistValues values;
  private final String commit;

  private OntopiaValuesV2(OntopiaMirrorProvider mirror, CodelistValues values) {
    this.values = values;
    commit = mirror.snapshot().manifest().commit();
  }

  public static String profile(OntopiaMirrorProvider mirror) {
    return mirror.snapshot().closure().profileSha256();
  }

  public static OntopiaValuesV2 read(OntopiaMirrorProvider mirror, CodelistValues values) throws IOException {
    var staging = new OntopiaValuesV2(mirror,values);
    OntopiaClosure.stage(mirror.snapshotDirectory(),mirror.snapshot(),node -> {
      if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
      var c = node.content();
      var facts = c.facts().stream().filter(f -> switch (f.role()) {
        case IDENTIFIER, INTERVAL, REFERENCE, VALUE, DECLARATION, START, END -> true;
        default -> false;
      }).toList();
      boolean incomplete = c.issues().stream().anyMatch(i -> switch (i.cause()) {
        case FACT_LIMIT, BYTE_LIMIT, CYCLE, DEPTH_LIMIT -> true;
        case MALFORMED -> facts.stream().anyMatch(f -> f.role()!=Role.REFERENCE && f.predicate().equals(i.predicate()));
        default -> false;
      });
      if (incomplete || !facts.isEmpty()) staging.rows.put(c.id(),new Row(c.id(),facts,incomplete));
    });
    return staging;
  }

  // Bounded chunks allow a different worker to resume without reopening the admitted closure.
  public void checkpoint(Consumer<byte[]> save) throws IOException {
    var chunk = new ArrayList<Row>();
    for (var row : rows.values()) {
      chunk.add(row);
      if (chunk.size()==128) {
        save.accept(JSON.writeValueAsBytes(chunk));
        chunk.clear();
      }
    }
    if (!chunk.isEmpty()) save.accept(JSON.writeValueAsBytes(chunk));
  }

  public static OntopiaValuesV2 restore(OntopiaMirrorProvider mirror, CodelistValues values,
      Iterable<byte[]> chunks) throws IOException {
    var staged = new OntopiaValuesV2(mirror,values);
    for (var chunk : chunks) for (var row : JSON.readValue(chunk,Row[].class))
      if (staged.rows.put(row.id(),row)!=null) throw new IOException("CHECKPOINT_DUPLICATE");
    return staged;
  }

  public Iterable<JsonNode> concepts(String scheme, String level) {
    return concepts(values.directV2(scheme),level,false);
  }

  public Direct active(String scheme) { return values.directV2(scheme); }

  public Iterable<JsonNode> concepts(Direct active, String level, boolean third) {
    var direct = third ? values.historical(active,this::ended) : active;
    return () -> direct.members().stream().<JsonNode>map(m -> {
      var item = concept(direct,m,level);
      if (third) {
        var parents = item.putArray("parents");
        if (!m.issues().contains("CONCEPT_CYCLE")) for (String id : m.broader()) {
          var parent = direct.member(id);
          if (parent!=null && !parent.issues().contains("CONCEPT_CYCLE")) parents.add(id);
        }
      }
      return item;
    }).iterator();
  }

  // Deprecation alone is not a date. Never turn an undated retired entry into an active one.
  private boolean ended(OntopiaIndex.Entry entry) {
    String version = OntopiaSnapshotBuilder.sourceVersion(entry.definition().sourceFile());
    var root = rows.get(new Id(version,entry.uri()));
    if (root==null) return false;
    for (var link : root.facts()) if (link.role()==Role.INTERVAL) {
      var interval = rows.get(new Id(version,link.target()));
      if (interval!=null && interval.facts().stream().anyMatch(f -> f.role()==Role.END && f.lexical()!=null))
        return true;
    }
    return false;
  }

  private ObjectNode concept(Direct direct, CodelistValues.Member member, String level) {
    if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
    var entry = values.entry(member.iri());
    String version = OntopiaSnapshotBuilder.sourceVersion(entry.definition().sourceFile());
    var item = description(direct,member,entry,level);
    var ids = new LinkedHashSet<ObjectNode>();
    var refs = new LinkedHashSet<ObjectNode>();
    var periods = item.putArray("intervals");
    var root = rows.get(new Id(version,member.iri()));
    try {
      if (root!=null) projectLinks(version,root,refs,ids,periods);
    } catch (InvalidLink defect) {
      ids.clear();
      refs.clear();
      periods.removeAll().addObject().put("from","INVALID").putNull("until");
    }
    ids.forEach(item.putArray("identifiers")::add);
    refs.forEach(item.putArray("identities")::add);
    return item;
  }

  public static Iterable<JsonNode> published(Direct direct, boolean third) {
    return () -> direct.members().stream().<JsonNode>map(member -> {
      var item = description(direct,member,null,null);
      item.putArray("identifiers");
      item.putArray("identities");
      item.putArray("intervals");
      if (third) member.broader().forEach(item.putArray("parents")::add);
      return item;
    }).iterator();
  }

  private static ObjectNode description(Direct direct, CodelistValues.Member member, OntopiaIndex.Entry entry, String level) {
    var item = JSON.createObjectNode().put("iri",member.iri());
    member.types().forEach(item.putArray("types")::add);
    member.notations().forEach(item.putArray("notations")::add);
    var branches = item.putArray("branches");
    item.putArray("levels");
    if (member.issues().isEmpty()) {
      CodelistHierarchy.branches(direct,member).forEach(branches::add);
      if (level!=null) {
        RowModelOntology.project(entry,item,level,null,null);
        item.remove("validity");
      }
    } else branches.add(direct.manifest().schemeIri());
    var labels = item.putArray("labels");
    for (var label : member.labels()) if (!label.kind().equals("RDFS"))
      labels.addObject().put("kind",label.kind()).put("language",label.language()).put("value",label.text());

    return item;
  }

  private static final class InvalidLink extends RuntimeException {}

  private void projectLinks(String version, Row root, Set<ObjectNode> refs, Set<ObjectNode> ids,
      ArrayNode periods) {
    var visited = new HashSet<Id>();
    if (root.incomplete()) throw new InvalidLink();
    for (var link : root.facts()) {
      if (link.role()==Role.REFERENCE && link.target()!=null && !link.target().startsWith("_:")) {
        refs.add(JSON.createObjectNode().put("predicate",link.predicate())
            .put("source",OntopiaSnapshot.sourceLocation(null,commit,link.sourceFile())).put("iri",link.target()));
      }
      if (link.role()!=Role.INTERVAL && link.role()!=Role.IDENTIFIER) continue;
      var id = new Id(version,link.target());
      var child = rows.get(id);
      if (child==null || child.incomplete()) throw new InvalidLink();
      if (link.role()==Role.IDENTIFIER) identifiers(child,ids);
      else if (visited.add(id)) {
        String start = endpoint(child,Role.START), end = endpoint(child,Role.END);
        if (start==null && end==null) throw new InvalidLink();
        if (periods.size()>=256 || "".equals(start) || "".equals(end)) throw new InvalidLink();
        periods.addObject().put("from",start).put("until",end);
      }
    }
  }

  private static String endpoint(Row child, Role role) {
    String value = null;
    for (var f : child.facts()) if (f.role()==role) {
      if (f.lexical()==null || value!=null && !value.equals(f.lexical()))
        throw new InvalidLink();
      value = f.lexical();
    }
    return value;
  }

  private static void identifiers(Row child, Set<ObjectNode> ids) {
    var types = new LinkedHashSet<ObjectNode>();
    var literals = new TreeSet<String>();
    for (var f : child.facts()) {
      if (f.role()==Role.VALUE && f.lexical()!=null) literals.add(f.lexical());
      if (f.role()!=Role.DECLARATION || f.lexical()==null) continue;
      var type = JSON.createObjectNode().put("predicate",f.predicate()).put("value",f.lexical());
      if (f.language()!=null && !f.language().isEmpty()) type.put("language",f.language().toLowerCase(Locale.ROOT));
      else if (f.datatype()!=null) type.put("datatype",f.datatype());
      types.add(type);
    }
    if (types.isEmpty() || literals.isEmpty() || literals.contains("")
        || types.stream().anyMatch(t -> t.get("value").asText().isEmpty())) throw new InvalidLink();
    for (var type : types) for (String value : literals) {
      ids.add(JSON.createObjectNode().put("value",value).set("identifierType",type));
      if (ids.size()>256) throw new InvalidLink();
    }
  }
}

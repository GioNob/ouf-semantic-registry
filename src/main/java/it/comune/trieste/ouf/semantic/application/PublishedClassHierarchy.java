package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Search projection of the current published classes and the already loaded mirror. */
final class PublishedClassHierarchy {
  private static final String CLASSES = """
      where a.artifact_type='CLASS' and r.lifecycle_status='ACTIVE' and
      """ + SemanticReadService.CURRENT_PUBLISHED;
  private record Version(List<UUID> classes, TableOntology mirror) {}
  private static final String MANIFEST = "https://w3id.org/ouf/semantic/provenance#manifestSha256";
  private record Parents(String child, Set<String> parents, String source) {}

  private final JdbcClient db;
  private final ObjectMapper json;
  private final PublishedRdfSnapshot rdf = new PublishedRdfSnapshot();
  // Retain direct edges only. Neither paths nor large releases occupy the cache.
  private static final int MAX_WEIGHT = 100_000;
  private final LinkedHashMap<Version,Graph> recent = new LinkedHashMap<>(4, .75f, true);
  private long weight;

  PublishedClassHierarchy(JdbcClient db, ObjectMapper json) {
    this.db = db;
    this.json = json;
  }

  Graph current(TableOntology mirror) {
    // Lifecycle can remove an active class without creating a publication set.
    // The exact active revision IDs identify the class graph in both cases.
    var versions = db.sql("select r.revision_id " + SemanticReadService.SEARCH_JOINS + CLASSES
        + " order by r.revision_id").query(UUID.class).list();
    var version = new Version(List.copyOf(versions), mirror);
    synchronized (recent) {
      var cached = recent.get(version);
      if (cached != null) return cached;
    }

    // The caller uses the same database snapshot for the version, class edges and results.
    var published = versions.isEmpty() ? List.<Parents>of() : db.sql("""
        select a.semantic_id, r.definition_json definition,r.revision_id,o.provider_id,s.ontology_rdf,
          s.ontology_sha256,coalesce(s.adoption_source->>'sourceLocation',o.source_url) source_url
        """ + PublishedReferences.FIELDS + " " + SemanticReadService.SEARCH_JOINS + PublishedReferences.JOIN + """
        left join ouf_sem.immutable_semantic_snapshot s on s.snapshot_id=rdf.snapshot_id
        left join ouf_sem.external_semantic_origin o on o.origin_id=s.origin_id and o.artifact_id=a.artifact_id
        """ + CLASSES)
        .query(this::parents).list();
    var graph = build(mirror, published, versions.size());
    if (graph.weight() > MAX_WEIGHT) return graph;
    synchronized (recent) {
      var cached = recent.putIfAbsent(version, graph);
      if (cached != null) return cached;
      weight += graph.weight();
      while (recent.size() > 4 || weight > MAX_WEIGHT)
        weight -= recent.pollFirstEntry().getValue().weight();
    }
    return graph;
  }

  private Parents parents(ResultSet row, int position) throws SQLException {
    var child = row.getString("semantic_id");
    var source = source(row);
    var hash = row.getString("rdf_hash");
    if (hash != null) {
      var model = rdf.verifiedModel(row.getBytes("rdf_bytes"), row.getString("rdf_media"), hash);
      try { return new Parents(child, TableOntology.assertedParents(model, child), source); }
      finally { model.close(); }
    }
    try {
      var parentRefs = new HashSet<String>();
      var refs = json.readTree(row.getString("definition")).path("superClassRefs");
      if (refs.isArray()) {
        for (var ref : refs) if (ref.isTextual() && !ref.textValue().isBlank()) parentRefs.add(ref.textValue());
      }
      return new Parents(child, parentRefs, source);
    } catch (JsonProcessingException invalid) {
      throw new IllegalStateException("SEM_READ_JSON_INVALID");
    }
  }

  private String source(ResultSet row) throws SQLException {
    String provider = row.getString("provider_id");
    if (provider == null) return "published";
    var bytes = row.getBytes("ontology_rdf");
    var url = row.getString("source_url");
    if ("ONTOPIA_MIRROR".equals(provider) && bytes != null && url != null) {
      var model = rdf.verifiedModel(bytes,"application/n-triples",row.getString("ontology_sha256"));
      try {
        var assertions = model.listObjectsOfProperty(model.getResource(url),model.createProperty(MANIFEST)).toList();
        if (assertions.size() == 1 && assertions.getFirst().isLiteral()) {
          var release = assertions.getFirst().asLiteral().getLexicalForm();
          if (release.matches("[a-f0-9]{64}")) return release;
        }
      } finally { model.close(); }
    }
    return "revision:" + row.getString("revision_id");
  }

  private static Graph build(TableOntology mirror, List<Parents> published, int revisions) {
    var sources = new HashMap<String,Map<String,Set<String>>>();
    if (mirror != null) sources.put(mirror.classRelease(),new HashMap<>(mirror.classParents()));
    for (var term : published) {
      var graph = sources.computeIfAbsent(term.source(), ignored -> new HashMap<>());
      graph.merge(term.child(),term.parents(),(left,right) -> {
        var union = new HashSet<>(left);
        union.addAll(right);
        return union;
      });
    }
    long weight = revisions;
    for (var edges : sources.values())
      for (var parents : edges.values()) weight += 1L + parents.size();
    return new Graph(List.copyOf(sources.values()),weight);
  }

  record Graph(List<Map<String,Set<String>>> sources, long weight) {
    Map<String,Integer> get(String child) {
      var distances = new HashMap<String,Integer>();
      for (var edges : sources) {
        if (!edges.containsKey(child)) continue;
        var seen = new HashMap<String,Integer>();
        var pending = new ArrayDeque<String>();
        pending.add(child);
        seen.put(child,0);
        while (!pending.isEmpty()) {
          var current = pending.removeFirst();
          int distance = seen.get(current);
          distances.merge(current,distance,Math::min);
          for (String parent : edges.getOrDefault(current, Set.of()))
            if (seen.putIfAbsent(parent,distance+1) == null) pending.addLast(parent);
        }
      }
      return Map.copyOf(distances);
    }
  }
}

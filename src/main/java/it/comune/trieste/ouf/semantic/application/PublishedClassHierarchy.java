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
  private static final String MANIFEST = "https://w3id.org/ouf/semantic/provenance#manifestSha256";
  private record Parents(String child, Set<String> parents, String source) {
    long weight() {
      long size=1L+child.length()+source.length();
      for(String parent:parents)size+=1L+parent.length();
      return size;
    }
  }

  private final JdbcClient db;
  private final ObjectMapper json;
  private final PublishedRdfSnapshot rdf = new PublishedRdfSnapshot();
  // Retain direct edges only. Neither paths nor large releases occupy the cache.
  private static final int MAX_WEIGHT = 100_000;
  private final LinkedHashMap<UUID,Parents> recent = new LinkedHashMap<>(4, .75f, true);
  private long weight;

  private final java.util.function.BiPredicate<UUID,UUID> authorized;

  PublishedClassHierarchy(JdbcClient db, ObjectMapper json) {
    this(db,json,null);
  }

  PublishedClassHierarchy(JdbcClient db,ObjectMapper json,java.util.function.BiPredicate<UUID,UUID> authorized) {
    this.authorized=authorized;
    this.db = db;
    this.json = json;
  }

  Graph current(TableOntology mirror) {
    return new Graph(mirror);
  }

  // Check lifecycle and publication in the caller's snapshot. Only the direct
  // edges of immutable revisions can be reused across snapshots.
  private Map<String,Parents> load(List<String> children) {
    var ids=authorized==null
        ? db.sql("select r.revision_id " + SemanticReadService.SEARCH_JOINS + CLASSES
            + " and a.semantic_id in (:children)").param("children",children).query(UUID.class).list()
        : db.sql("""
            select artifact_id,revision_id from ouf_sem.reference_discovery
            where artifact_type='CLASS' and semantic_id in (:children)
            """).param("children",children).query().listOfRows().stream()
            .filter(r->authorized.test((UUID)r.get("artifact_id"),(UUID)r.get("revision_id")))
            .map(r->(UUID)r.get("revision_id")).toList();
    var result=new HashMap<String,Parents>();
    var missing=new ArrayList<UUID>();
    synchronized(recent){
      for(var id:ids){
        var cached=recent.get(id);
        if(cached==null)missing.add(id);
        else result.put(cached.child(),cached);
      }
    }
    if(!missing.isEmpty()){
      db.sql("""
        select a.semantic_id, r.definition_json definition,r.revision_id,o.provider_id,s.ontology_rdf,
          s.ontology_sha256,coalesce(s.adoption_source->>'sourceLocation',o.source_url) source_url
        """ + PublishedReferences.FIELDS + " " + SemanticReadService.SEARCH_JOINS + PublishedReferences.JOIN + """
        left join ouf_sem.immutable_semantic_snapshot s on s.snapshot_id=rdf.snapshot_id
        left join ouf_sem.external_semantic_origin o on o.origin_id=s.origin_id and o.artifact_id=a.artifact_id
        """ + CLASSES + " and r.revision_id in (:ids)")
          .param("ids",missing).query((org.springframework.jdbc.core.RowCallbackHandler)row->{
            Parents edges;
            try { edges=parents(row); }
            catch (RuntimeException failure) {
              CatalogTerm.malformed(row.getObject("revision_id",UUID.class),failure);
              return;
            }
            result.put(edges.child(),edges);
            remember(row.getObject("revision_id",UUID.class),edges);
          });
    }
    return result;
  }

  private void remember(UUID id,Parents edges) {
    long size=edges.weight();
    if(size>MAX_WEIGHT)return;
    synchronized(recent){
      if(recent.putIfAbsent(id,edges)!=null)return;
      weight+=size;
      while(weight>MAX_WEIGHT)weight-=recent.pollFirstEntry().getValue().weight();
    }
  }

  private Parents parents(ResultSet row) throws SQLException {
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

  final class Graph {
    private final TableOntology mirror;
    Graph(TableOntology mirror){this.mirror=mirror;}

    Map<String,Integer> get(String child) {
      var first=load(List.of(child)).get(child);
      var sources=new HashSet<String>();
      if(first!=null)sources.add(first.source());
      if(mirror!=null && mirror.hasClass(child))sources.add(mirror.classRelease());
      var distances=new HashMap<String,Integer>();
      // Each walk belongs to a single release, even at shared IRIs.
      for(var source:sources){
        boolean local=mirror!=null && source.equals(mirror.classRelease());
        var seen=new HashMap<String,Integer>();
        var pending=new ArrayDeque<String>();
        pending.add(child);
        seen.put(child,0);
        while(!pending.isEmpty()){
          var batch=lookAhead(pending,seen,local);
          var published=batch.contains(child) ? Map.<String,Parents>of() : load(List.copyOf(batch));
          while(!pending.isEmpty() && batch.contains(pending.getFirst())){
            var current=pending.removeFirst();
            int distance=seen.get(current);
            var entry=current.equals(child)?first:published.get(current);
            if (authorized!=null && entry==null) continue;
            distances.merge(current,distance,Math::min);
            if(entry!=null && source.equals(entry.source()))
              enqueue(entry.parents(),distance,seen,pending);
            if(local)enqueue(mirror.classParents(current),distance,seen,pending);
          }
        }
      }
      return Map.copyOf(distances);
    }

    // A long mirror path is already indexed locally. Batch its publication
    // checks without changing the order of the breadth-first traversal.
    private Set<String> lookAhead(Deque<String> pending,Map<String,Integer> seen,boolean local){
      if(seen.size()==1)return Set.of(pending.getFirst());
      var batch=new LinkedHashSet<String>();
      for(String id:pending){
        batch.add(id);
        if(batch.size()==64)return batch;
      }
      if(local){
        var queue=new ArrayDeque<>(batch);
        while(!queue.isEmpty()){
          for(var parent:mirror.classParents(queue.removeFirst())){
            if(!seen.containsKey(parent) && batch.add(parent))queue.addLast(parent);
            if(batch.size()==64)return batch;
          }
        }
      }
      return batch;
    }

    private void enqueue(Set<String> parents,int distance,Map<String,Integer> seen,Deque<String> pending){
      for(String parent:parents)
        if(seen.putIfAbsent(parent,distance+1)==null)pending.addLast(parent);
    }
  }
}

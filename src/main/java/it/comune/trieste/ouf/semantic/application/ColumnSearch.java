package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;

/** The index never captures a principal or reuses another visibility projection. */
@Service
@ConditionalOnProperty(name="ouf.semantic.column-meaning-enabled",havingValue="true")
public class ColumnSearch implements AutoCloseable {
  private static final String ACTIVE = """
      from ouf_sem.semantic_publication_member m
      join ouf_sem.semantic_publication_set s using(publication_set_id)
      join ouf_sem.artifact_revision r using(revision_id)
      join ouf_sem.artifact_active_revision ar using(artifact_id,revision_id)
      join ouf_sem.semantic_artifact a on a.artifact_id=r.artifact_id and a.semantic_id=m.semantic_id
      """;
  private static final String FILTER = """
      where m.publication_set_id=? and s.status='PUBLISHED' and a.retired_at is null
        and r.lifecycle_status='ACTIVE' and a.artifact_type in ('CLASS','PROPERTY')
      """;
  private static final String SOURCES = """
      select a.semantic_id,a.artifact_type,r.revision_id,r.semantic_version,r.label_json,
             r.definition_json,rdf.content_bytes,rdf.media_type,rdf.content_hash,
             case when o.proof<>'{}'::jsonb then o.proof || jsonb_build_object('revision',r.revision_id) end proof
      """ + ACTIVE + PublishedReferences.JOIN + """
      left join ouf_sem.ontopia_revision o on o.revision_id=r.revision_id
      """ + FILTER;
  record Key(UUID set, Map<String,UUID> revisions) {}
  private static final class Job {
    volatile ColumnIndex ready;
    volatile Instant next = Instant.EPOCH;
    volatile boolean invalid;
    int failures;
  }

  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final RowModelCatalog catalog;
  private final ColumnLexicon.Generics generics;
  private final ScheduledExecutorService builder = Executors.newSingleThreadScheduledExecutor(
      Thread.ofPlatform().daemon().name("semantic-columns").factory());
  private final Map<Key,Job> recent = new LinkedHashMap<>(4,.75f,true);

  public ColumnSearch(JdbcTemplate db, ObjectMapper json, Optional<RowModelCatalog> catalog,
      @Value("${ouf.semantic.column-meaning.name}") String name,
      @Value("${ouf.semantic.column-meaning.identifier}") String identifier) {
    this.db = db;
    this.json = json;
    this.catalog = catalog.orElse(null);
    this.generics = new ColumnLexicon.Generics(name,identifier);
  }

  private void current(UUID set) {
    if (catalog==null || !catalog.live()) throw new RowModelCatalog.Temporary();
    if (!catalog.snapshot().view().catalog().publicationSetId().equals(set)) throw new RowModelRemote.Stale();
  }

  Key key(UUID set, Predicate<UUID> visible) {
    var authorized = new HashMap<String,UUID>();
    db.query("select a.artifact_id,a.semantic_id,r.revision_id " + ACTIVE + FILTER,(RowCallbackHandler) row -> {
      if (visible.test(row.getObject(1,UUID.class)))
        authorized.put(row.getString(2),row.getObject(3,UUID.class));
    },set);
    return new Key(set,Map.copyOf(authorized));
  }

  public ColumnMeaning.Response search(ColumnMeaning.Request request, Predicate<UUID> visible) {
    var set = request.publicationSetId();
    current(set);
    var key = key(set,visible);
    if (!key.revisions.containsKey(request.rowClassRef())) {
      current(set);
      throw ColumnMeaning.invalid();
    }
    var index = acquire(key);
    var result = index.search(request);
    if (!key.equals(key(set,visible))) throw new RowModelRemote.Stale();
    current(set);
    return result;
  }

  synchronized ColumnIndex acquire(Key key) {
    var job = recent.get(key);
    if (job==null) {
      if (recent.size()>=4) {
        var victim = recent.entrySet().stream().filter(e -> e.getValue().ready!=null
            || e.getValue().invalid || !e.getKey().set.equals(key.set)).findFirst();
        if (victim.isEmpty()) throw new RowModelCatalog.Temporary();
        recent.remove(victim.get().getKey());
      }
      var newJob = new Job();
      recent.put(key,newJob);
      builder.execute(() -> build(key,newJob));
      throw new RowModelCatalog.Temporary();
    }
    if (job.invalid) throw new IllegalStateException("SEM_BATCH_CATALOG_INVALID");
    if (job.ready==null) throw new RowModelCatalog.Temporary(job.next);
    return job.ready;
  }

  private void build(Key key, Job job) {
    synchronized (this) { if (recent.get(key)!=job) return; }
    try {
      current(key.set);
      var index = load(key);
      current(key.set);
      job.ready = index;
    } catch (RowModelRemote.Stale stale) {
      synchronized (this) { recent.remove(key,job); }
    } catch (RuntimeException failure) {
      if (!(failure instanceof RowModelCatalog.Temporary) && !RowModelFailure.transientDatabase(failure)) {
        job.invalid = true;
        return;
      }
      job.failures = Math.min(job.failures+1,RowModelFailure.DELAYS.length);
      var delay = RowModelFailure.backoff(job.failures);
      if (failure instanceof RowModelCatalog.Temporary wait && wait.retrySeconds()>delay.toSeconds())
        delay = java.time.Duration.ofSeconds(wait.retrySeconds());
      job.next = Instant.now().plus(delay);
      builder.schedule(() -> build(key,job),delay.toMillis(),TimeUnit.MILLISECONDS);
    }
  }

  ColumnIndex load(Key key) {
    var terms = new HashMap<String,ColumnIndex.Term>();
    var snapshots = new PublishedRdfSnapshot();
    var codec = new RdfInterchangeCodec(new SafeRdfParser());
    var seen = new HashSet<String>();
    db.query(SOURCES,(RowCallbackHandler) row -> {
      String iri = row.getString("semantic_id");
      UUID revision = row.getObject("revision_id",UUID.class);
      if (!revision.equals(key.revisions.get(iri))) return;
      seen.add(iri);
      String type = row.getString("artifact_type");
      String proof = row.getString("proof");
      String hash = row.getString("content_hash");
      try {
        var model = hash==null ? codec.nativeView(iri,type,null,null,json.readTree(row.getString("definition_json")))
            : snapshots.verifiedModel(row.getBytes("content_bytes"),row.getString("media_type"),hash);
        try {
          var term = ColumnIndex.project(iri,revision,row.getString("semantic_version"),type,
              json.readValue(row.getString("label_json"),new TypeReference<Map<String,String>>(){}),model,
              proof==null ? null : json.readValue(proof,TableOntology.Proof.class),key.revisions.keySet());
          if (term!=null) terms.put(iri,term);
        } finally { model.close(); }
      } catch (java.io.IOException malformed) { throw new IllegalStateException("SEM_BATCH_CATALOG_INVALID"); }
    },key.set);
    if (!seen.equals(key.revisions.keySet())) throw new RowModelRemote.Stale();
    return new ColumnIndex(terms,generics);
  }

  @Override public synchronized void close() {
    recent.clear();
    builder.shutdownNow();
  }
}

package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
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
  static final String ACTIVE = """
      from ouf_sem.semantic_publication_member m
      join ouf_sem.semantic_publication_set s using(publication_set_id)
      join ouf_sem.artifact_revision r using(revision_id)
      join ouf_sem.artifact_active_revision ar using(artifact_id,revision_id)
      join ouf_sem.semantic_artifact a on a.artifact_id=r.artifact_id and a.semantic_id=m.semantic_id
      """;
  static final String FILTER = """
      where m.publication_set_id=? and s.status='PUBLISHED' and a.retired_at is null
        and r.lifecycle_status='ACTIVE'
      """;
  private static final String COLUMNS = FILTER + " and a.artifact_type in ('CLASS','PROPERTY')";
  private static final String SOURCES = """
      select a.semantic_id,a.artifact_type,r.revision_id,r.semantic_version,r.label_json,
             r.definition_json,rdf.content_bytes,rdf.media_type,rdf.content_hash,
             case when o.proof<>'{}'::jsonb then o.proof || jsonb_build_object('revision',r.revision_id) end proof
      """ + ACTIVE + PublishedReferences.JOIN + """
      left join ouf_sem.ontopia_revision o on o.revision_id=r.revision_id
      """ + COLUMNS;
  record Key(UUID set, String generation, Map<String,UUID> revisions, int publishedCount) {
    Key(UUID set, String generation, Map<String,UUID> revisions) { this(set,generation,revisions,0); }
  }
  /** Queued or building until ready. A failure of any kind only pauses it until next. */
  private static final class Job {
    volatile ColumnIndex ready;
    Instant next = Instant.EPOCH;
    boolean paused;
    int failures;
    Future<?> task;
  }
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ColumnSearch.class);

  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final RowModelCatalog catalog;
  private final ColumnLexicon.Generics generics;
  private final boolean vocabularies;
  private final ScheduledThreadPoolExecutor builder = new ScheduledThreadPoolExecutor(1,
      Thread.ofPlatform().daemon().name("semantic-columns").factory());
  private final Map<Key,Job> recent = new LinkedHashMap<>(4,.75f,true);

  public ColumnSearch(JdbcTemplate db, ObjectMapper json, Optional<RowModelCatalog> catalog,
      @Value("${ouf.semantic.column-meaning.name}") String name,
      @Value("${ouf.semantic.column-meaning.identifier}") String identifier,
      @Value("${ouf.semantic.row-model.codelist-v1-enabled:false}") boolean vocabularies) {
    this.db = db;
    this.json = json;
    this.catalog = catalog.orElse(null);
    this.generics = new ColumnLexicon.Generics(name,identifier);
    this.vocabularies = vocabularies;
    builder.setRemoveOnCancelPolicy(true);
  }

  private void current(UUID set) {
    if (catalog==null || !catalog.live()) throw new RowModelCatalog.Temporary();
    if (!catalog.snapshot().view().catalog().publicationSetId().equals(set)) throw new RowModelRemote.Stale();
  }

  Key key(UUID set, Predicate<UUID> visible) {
    var authorized = new HashMap<String,UUID>();
    db.query("select a.artifact_id,a.semantic_id,r.revision_id " + ACTIVE + COLUMNS,(RowCallbackHandler) row -> {
      if (visible.test(row.getObject(1,UUID.class)))
        authorized.put(row.getString(2),row.getObject(3,UUID.class));
    },set);
    var release = catalog.snapshot();
    return new Key(set,release.view().generation(),Map.copyOf(authorized),
        release.evaluator()==null ? 0 : release.evaluator().second().publishedCount());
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
      // The caller has just checked the publication: the indexes of any other one are garbage.
      for (var old : List.copyOf(recent.keySet())) if (!old.set.equals(key.set) || !old.generation.equals(key.generation)) evict(old);
      job = new Job();
      if (recent.size()>=4) {
        var victim = recent.entrySet().stream().filter(e -> e.getValue().ready!=null || e.getValue().paused).findFirst();
        if (victim.isEmpty()) throw new RowModelCatalog.Temporary();
        var old = evict(victim.get().getKey());
        // The pace belongs to the slot, or many projections would rebuild without a pause.
        if (old.ready==null) {
          job.failures = old.failures;
          job.next = old.next;
          job.paused = true;
        }
      }
      schedule(key,job);
      recent.put(key,job);
    } else if (job.task.isDone() && job.ready==null) pause(key,job,Duration.ZERO); // not even the pause was recorded
    if (job.ready==null) throw new RowModelCatalog.Temporary(job.next);
    return job.ready;
  }

  private Job evict(Key key) {
    var job = recent.remove(key);
    job.task.cancel(false);
    return job;
  }

  private void schedule(Key key, Job job) {
    long delay = Math.max(0,Duration.between(Instant.now(),job.next).toMillis());
    job.task = builder.schedule(() -> build(key,job),delay,TimeUnit.MILLISECONDS);
  }

  private synchronized void pause(Key key, Job job, Duration hint) {
    if (recent.get(key)!=job) return;
    job.failures = Math.min(job.failures+1,RowModelFailure.DELAYS.length);
    var delay = RowModelFailure.backoff(job.failures);
    job.next = Instant.now().plus(hint.compareTo(delay)>0 ? hint : delay);
    job.paused = true;
    schedule(key,job);
  }

  private void build(Key key, Job job) {
    synchronized (this) {
      if (recent.get(key)!=job) return;
      job.paused = false;
    }
    try {
      current(key.set);
      var index = load(key);
      current(key.set);
      job.ready = index;
    } catch (RowModelRemote.Stale stale) {
      synchronized (this) { recent.remove(key,job); }
    } catch (Throwable failure) {
      // Nobody restarts the service (D-155). Unreadable data and an exhausted heap are tried again too.
      pause(key,job,failure instanceof RowModelCatalog.Temporary wait
          ? Duration.ofSeconds(wait.retrySeconds()) : Duration.ZERO);
      log.warn("column index not ready cause={} temporary={}",RowModelFailure.code(failure),
          failure instanceof RowModelCatalog.Unavailable || RowModelFailure.temporaryDatabase(failure));
    }
  }

  // The same proof that later offers the vocabulary to the verification of the values.
  private Function<String,List<RowModelIndex.Scheme>> schemes(Key key) {
    if (!vocabularies) return property -> List.of();
    var release = catalog.snapshot();
    if (!release.view().generation().equals(key.generation)) throw new RowModelRemote.Stale();
    if (release.evaluator()==null) throw new RowModelCatalog.Temporary();
    return release.evaluator().second()::schemes;
  }

  ColumnIndex load(Key key) {
    var schemes = schemes(key);
    var terms = new HashMap<String,ColumnIndex.Term>();
    var snapshots = new PublishedRdfSnapshot();
    var codec = new RdfInterchangeCodec(new SafeRdfParser());
    var seen = new HashSet<String>();
    db.query(SOURCES,(RowCallbackHandler) row -> {
      String iri = row.getString("semantic_id");
      UUID revision = row.getObject("revision_id",UUID.class);
      // Only the active, authorized member can supply this IRI. An invalid projection still
      // counts as observed for the fence, but cannot be replaced with a mirror candidate.
      if (revision == null || !revision.equals(key.revisions.get(iri)) || !seen.add(iri)) return;
      String type = row.getString("artifact_type");
      String proof = row.getString("proof");
      String hash = row.getString("content_hash");
      try {
        var model = hash==null ? codec.nativeView(iri,type,null,null,json.readTree(row.getString("definition_json")))
            : snapshots.verifiedModel(row.getBytes("content_bytes"),row.getString("media_type"),hash);
        try {
          var term = ColumnIndex.project(iri,revision,row.getString("semantic_version"),type,
              json.readValue(row.getString("label_json"),new TypeReference<Map<String,String>>(){}),model,
              proof==null ? null : json.readValue(proof,TableOntology.Proof.class),key.revisions.keySet(),schemes);
          if (term!=null) terms.put(iri,term);
        } finally { model.close(); }
      } catch (java.io.IOException malformed) {
        CatalogTerm.exclude(revision,"SEM_READ_JSON_INVALID");
      } catch (RuntimeException failure) {
        CatalogTerm.malformed(revision,failure);
      }
    },key.set);
    if (!seen.equals(key.revisions.keySet())) throw new RowModelRemote.Stale();
    return new ColumnIndex(terms,generics);
  }

  @Override public synchronized void close() {
    recent.clear();
    builder.shutdownNow();
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.io.IOException;
import java.security.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** One single-flight lease per admitted generation. No catalog transaction spans parsing or indexing. */
final class CodelistV2Worker {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final String tenant;
  private final RowModelNegotiation config;

  CodelistV2Worker(JdbcTemplate db, TransactionTemplate tx, String tenant, RowModelNegotiation config) {
    this.db = db;
    this.tx = tx;
    this.tenant = tenant;
    this.config = config;
  }

  /** set: the publication in use. national: the one that brought the national copy, whose lists do not change until the next. */
  private record Release(UUID set, UUID national, String generation, String catalog,
                         OntopiaPublication publisher, OntopiaMirrorProvider provider, RowModelIndex index) {}
  private record Ticket(UUID id, UUID token, int attempt, String checkpoint, int chunks) {}
  private record Scheme(UUID id, String iri, boolean third) {}

  // A later local publication has its own catalog: the national release is found by its copy, the set is the current one.
  private Release admitted(RowModelCatalog.Release ready) {
    if (ready==null || ready.live()==null || ready.live().publisher==null) return null;
    String mirror = ready.installed().mirrorManifestSha256();
    if (!mirror.equals(OntopiaRelease.pin(ready.evaluator().mirror()))) return null;
    return db.query("""
        select r.publication_set_id,o.catalog_hash from ouf_sem.ontopia_release r
        join ouf_sem.semantic_publication_set p using(publication_set_id)
        join ouf_sem.row_model_live_catalog l using(publication_set_id)
        join ouf_sem.row_model_catalog_outbox o on o.tenant_id=l.tenant_id and o.epoch=l.epoch
        where l.tenant_id=? and r.manifest_sha256=? and l.mirror_hash=r.manifest_sha256
          and p.status='PUBLISHED' and o.generation=? and o.publication_set_id=r.publication_set_id
          and not exists(select from ouf_sem.ontopia_release newer
              join ouf_sem.semantic_publication_set n using(publication_set_id) where n.publication_no>p.publication_no)
        order by l.epoch limit 1
        """,rs -> rs.next() ? new Release(ready.view().catalog().publicationSetId(),rs.getObject(1,UUID.class),CodelistEvidenceReader.generation(ready.view()),
            rs.getString(2),ready.live().publisher,ready.evaluator().mirror(),ready.evaluator().second()) : null,
        tenant,mirror,ready.view().generation());
  }

  private SortedMap<String,SortedSet<String>> levels(Release r) {
    var levels = new TreeMap<String,SortedSet<String>>();
    if (config.vocabularies()!=null) for (var v : config.vocabularies())
      if (r.catalog.equals(v.catalogHash()) && r.index.generation().equals(v.generation()) && v.levelPredicate()!=null)
        levels.computeIfAbsent(v.schemeIri(),ignored -> new TreeSet<>()).add(v.levelPredicate());
    return levels;
  }

  private Ticket claim(Release r, String profile) {
    UUID token = UUID.randomUUID();
    return tx.execute(status -> {
      db.execute("set local lock_timeout='3s'");
      // A replica still on the earlier catalog must not retire the work of the others.
      if (!Boolean.TRUE.equals(db.queryForObject("""
          select (select publication_set_id from ouf_sem.row_model_catalog_outbox
                  where tenant_id=? order by epoch desc limit 1)=?
          """,Boolean.class,tenant,r.set))) return null;
      // Serialize replacement with lease renewal. A retired token cannot write
      // any further checkpoints, pages or publication decisions.
      // Republishing unchanged content keeps the generation: the earlier publication
      // releases it here, otherwise the new one would never obtain an index.
      db.update("""
          update ouf_sem.codelist_v2_run set is_current=false,serving=(state='DONE'),token=null,
            state=case when state='DONE' then state else 'BLOCKED' end,
            reason=case when state='DONE' then null else 'PROFILE_CHANGED' end
          where tenant_id=? and is_current and (publication_set_id<>? and generation=?
            or publication_set_id=? and (profile_hash<>? or generation<>? or includes_v3<>?))
          """,tenant,r.set,r.generation,r.set,profile,r.generation,config.codelistV3Enabled());
      db.update("""
          insert into ouf_sem.codelist_v2_run(tenant_id,generation,publication_set_id,profile_hash,includes_v3,serving)
          select ?,?,?,?,?,not exists(select from ouf_sem.codelist_v2_run
            where tenant_id=? and publication_set_id=? and serving)
          where not exists(select from ouf_sem.codelist_v2_run
            where tenant_id=? and publication_set_id=? and is_current)
          on conflict do nothing
          """,tenant,r.generation,r.set,profile,config.codelistV3Enabled(),tenant,r.set,tenant,r.set);
      return db.query("""
          update ouf_sem.codelist_v2_run set token=?,state='BUILDING',attempts=attempts+1,
            next_at=clock_timestamp()+interval '5 minutes'
          where tenant_id=? and generation=? and publication_set_id=? and is_current and profile_hash=? and includes_v3=?
            and (state='BLOCKED' or state<>'DONE' and next_at<=clock_timestamp())
          returning id,attempts,checkpoint_hash,chunks
          """,rs -> rs.next() ? new Ticket(rs.getObject(1,UUID.class),token,
              (int)Math.min(rs.getLong(2),Integer.MAX_VALUE),rs.getString(3),rs.getInt(4)) : null,
          token,tenant,r.generation,r.set,profile,config.codelistV3Enabled());
    });
  }

  private static void running() {
    if (Thread.currentThread().isInterrupted()) throw new CancellationException();
  }

  private void renew(Ticket ticket) {
    running();
    if (db.update("""
        update ouf_sem.codelist_v2_run set next_at=clock_timestamp()+interval '5 minutes'
        where id=? and token=? and next_at>clock_timestamp()
        """,ticket.id,ticket.token)!=1) throw new CancellationException();
  }

  private void fence(Release r, Ticket ticket) {
    running();
    r.publisher.checkFrame();
    db.query("select ouf_sem.lock_publication()",rs -> {});
    if (!Boolean.TRUE.equals(db.queryForObject("""
        select (select publication_set_id from ouf_sem.ontopia_release join ouf_sem.semantic_publication_set
                using(publication_set_id) order by publication_no desc limit 1)=?
          and (select generation=? and publication_set_id=? from ouf_sem.row_model_catalog_outbox
               where tenant_id=? order by epoch desc limit 1)
        """,Boolean.class,r.national,r.index.generation(),r.set,tenant)))
      throw new ArtifactService.Conflict(DiscoveryFrame.DENIED);
    renew(ticket);
  }

  private static MessageDigest digest() {
    try { return MessageDigest.getInstance("SHA-256"); }
    catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }

  private OntopiaValuesV2 links(Release r, Ticket ticket, CodelistValues values) throws IOException {
    var digest = digest();
    if (ticket.checkpoint!=null) {
      Iterable<byte[]> chunks = () -> IntStream.range(0,ticket.chunks).mapToObj(i -> {
        running();
        byte[] bytes = db.queryForObject("""
            select content from ouf_sem.codelist_v2_checkpoint where run_id=? and ordinal=?
            """,byte[].class,ticket.id,i);
        digest.update(bytes);
        return bytes;
      }).iterator();
      try {
        var restored = OntopiaValuesV2.restore(r.provider,values,chunks);
        if (ticket.checkpoint.equals(HexFormat.of().formatHex(digest.digest()))) return restored;
      } catch (IOException | org.springframework.dao.EmptyResultDataAccessException invalid) {
        // A missing or unreadable chunk invalidates the whole staging copy.
      }
      tx.executeWithoutResult(status -> {
        renew(ticket);
        db.update("delete from ouf_sem.codelist_v2_checkpoint where run_id=?",ticket.id);
        db.update("update ouf_sem.codelist_v2_run set checkpoint_hash=null,chunks=null where id=?",ticket.id);
        pause(ticket,"CLOSURE_INVALID");
      });
      return null;
    }
    var projection = OntopiaValuesV2.read(r.provider,values);
    renew(ticket);
    int[] count = {0};
    projection.checkpoint(bytes -> {
      running();
      digest.update(bytes);
      if (db.update("""
          insert into ouf_sem.codelist_v2_checkpoint(run_id,ordinal,content)
          select id,?,? from ouf_sem.codelist_v2_run
          where id=? and token=? and next_at>clock_timestamp() for share
          on conflict (run_id,ordinal) do update set content=excluded.content
          """,count[0]++,bytes,ticket.id,ticket.token)!=1) throw new CancellationException();
    });
    if (db.update("""
        update ouf_sem.codelist_v2_run set checkpoint_hash=?,chunks=?
        where id=? and token=? and next_at>clock_timestamp()
        """,HexFormat.of().formatHex(digest.digest()),count[0],ticket.id,ticket.token)!=1)
      throw new CancellationException();
    return projection;
  }

  void advance(RowModelCatalog.Release ready) {
    var r = admitted(ready);
    if (r==null) return;
    var levels = levels(r);
    String profile = hash(JSON.createObjectNode().put("version",2).put("closure",OntopiaValuesV2.profile(r.provider))
        .set("levels",JSON.valueToTree(levels)));
    var ticket = claim(r,profile);
    if (ticket==null) {
      new CodelistV2Store(db,tenant).recheck(r.generation,r.publisher::checkFrame);
      return;
    }
    try {
      r.publisher.checkFrame();
      var values = r.index.values();
      var schemes = values.schemes();
      if (ticket.checkpoint==null && !schemes.isEmpty()) tx.executeWithoutResult(status -> {
        renew(ticket);
        db.batchUpdate("""
            insert into ouf_sem.codelist_v2_scheme(run_id,scheme,scheme_hash,format_version)
            select ?,?,?,n from generate_series(2,?) n
            on conflict do nothing
            """,schemes,128,(ps,scheme) -> {
          ps.setObject(1,ticket.id);
          ps.setString(2,scheme);
          ps.setString(3,SemanticReadService.definitionSha256(scheme));
          ps.setInt(4,config.codelistV3Enabled() ? 3 : 2);
        });
      });
      var pending = db.query("""
          select id,scheme,format_version from ouf_sem.codelist_v2_scheme
          where run_id=? and state='BUILDING' order by scheme,format_version
          """,(rs,i) -> new Scheme(rs.getObject(1,UUID.class),rs.getString(2),rs.getInt(3)==3),ticket.id);
      pending.removeIf(scheme -> carried(r,ticket,scheme,profile));
      if (!pending.isEmpty()) {
        var links = links(r,ticket,values);
        if (links==null) return; // Invalid checkpoint discarded, retry already scheduled.
        CodelistIndexStore.Direct active = null;
        for (var scheme : pending) {
          renew(ticket);
          if (active==null || !scheme.iri.equals(active.manifest().schemeIri())) {
            try { active = links.active(scheme.iri); }
            catch (RuntimeException error) { degrade(r,ticket,scheme,degradation(error)); continue; }
          }
          build(r,ticket,scheme,values,links,profile,levels.getOrDefault(scheme.iri,Collections.emptySortedSet()),active);
        }
      }
      tx.executeWithoutResult(status -> {
        db.execute("set local lock_timeout='3s'");
        fence(r,ticket);
        db.update("delete from ouf_sem.codelist_v2_checkpoint where run_id=?",ticket.id);
        db.update("""
            update ouf_sem.codelist_v2_run set serving=false
            where tenant_id=? and publication_set_id=? and serving and id<>?
            """,tenant,r.set,ticket.id);
        require(db.update("""
            update ouf_sem.codelist_v2_run set state='DONE',serving=true,reason=null,token=null,checkpoint_hash=null,chunks=null
            where id=? and token=? and (select count(*) from ouf_sem.codelist_v2_scheme
              where run_id=? and state<>'BUILDING')=?
            """,ticket.id,ticket.token,ticket.id,schemes.size()*(config.codelistV3Enabled() ? 2 : 1))==1,"INDEX_COUNT");
      });
    } catch (IOException failure) {
      pause(ticket,failure instanceof OntopiaClosureIntegrity ? "CLOSURE_INVALID" : "SOURCE_UNAVAILABLE");
    } catch (ArtifactService.Conflict draining) { pause(ticket,"ADMISSION_CHANGED"); }
    catch (CancellationException stopped) { pause(ticket,"INTERRUPTED"); }
    catch (RuntimeException | Error error) {
      pause(ticket,RowModelFailure.database(error) ? "STORAGE_UNAVAILABLE" : "BUILD_FAILED");
    }
  }

  private void pause(Ticket ticket, String reason) {
    db.update("""
        update ouf_sem.codelist_v2_run set token=null,reason=?,state='PAUSED',
          next_at=clock_timestamp()+interval '1 millisecond' *
            case when ? or attempts>=128 or started_at<=now()-interval '24 hours' then ? else ? end
        where id=? and token=? and next_at>clock_timestamp()
        """,reason,"CLOSURE_INVALID".equals(reason),RowModelFailure.backoff(5).toMillis(),
        RowModelFailure.backoff(ticket.attempt).toMillis(),ticket.id,ticket.token);
  }

  static String degradation(RuntimeException error) {
    if (error instanceof RowModelRemote.TooLarge) return "LIMIT";
    if (RowModelFailure.database(error)
        || !(error instanceof IllegalArgumentException || error instanceof RowModelIndex.Violation)) throw error;
    return switch (Objects.toString(error.getMessage(),"")) {
      case "LINK_UNRESOLVED","IDENTIFIER_UNRESOLVED","CLOSURE_INCOMPLETE" -> "INCOMPLETE_LINK";
      case "INTERVAL_UNRESOLVED","INTERVAL_AMBIGUOUS" -> "INVALID_INTERVAL";
      default -> "INVALID_PROJECTION";
    };
  }

  private JsonNode key(Release r, Scheme scheme) {
    return JSON.createArrayNode().add(scheme.iri).add(r.catalog).add(r.index.generation());
  }

  private String ref(Release r, Scheme scheme, String profile) {
    return (scheme.third ? "urn:ouf:codelist:index:v3:" : "urn:ouf:codelist:index:v2:")
        +hash(((com.fasterxml.jackson.databind.node.ArrayNode)key(r,scheme)).add(profile).add(r.set.toString()));
  }

  /** A local publication leaves the national lists as they are. Seal the verified concepts again, without the sources. */
  private boolean carried(Release r, Ticket ticket, Scheme scheme, String profile) {
    renew(ticket);
    var earlier = new CodelistV2Store(db,tenant).earlier(r.national,r.set,scheme.iri,r.generation,profile,
        ref(r,scheme,profile),scheme.third);
    if (earlier==null) return false;
    if (earlier.index()==null) degrade(r,ticket,scheme,earlier.reason());
    else save(r,ticket,scheme,earlier.index());
    return true;
  }

  private void build(Release r, Ticket ticket, Scheme scheme, CodelistValues values,
                     OntopiaValuesV2 links, String profile, SortedSet<String> levels, CodelistIndexStore.Direct active) {
    CodelistV2Index index;
    try {
      require(levels.size()<=1,"LEVEL_AMBIGUOUS");
      String revision = UUID.nameUUIDFromBytes(canonical(key(r,scheme)).getBytes(UTF_8)).toString();
      var pins = new CodelistV2Index.Pins(ref(r,scheme,profile),revision,r.generation,r.set.toString(),scheme.iri,
          values.edition(scheme.iri,revision),profile);
      index = CodelistV2Index.build(pins,links.concepts(active,levels.isEmpty() ? null : levels.first(),scheme.third),scheme.third);
    } catch (RuntimeException error) {
      degrade(r,ticket,scheme,degradation(error));
      return;
    }
    if (index.pages().isEmpty()) { degrade(r,ticket,scheme,"EMPTY"); return; }
    save(r,ticket,scheme,index);
  }

  private void save(Release r, Ticket ticket, Scheme scheme, CodelistV2Index index) {
    var manifest = canonical(index.manifest()).getBytes(UTF_8);
    var pages = index.pages().stream().map(p -> canonical(p).getBytes(UTF_8)).toList();
    tx.executeWithoutResult(status -> {
      db.execute("set local lock_timeout='3s'");
      renew(ticket);
      db.batchUpdate("""
          insert into ouf_sem.codelist_v2_page(scheme_id,ordinal,content) values (?,?,?)
          """,IntStream.range(0,pages.size()).boxed().toList(),32,(ps,i) -> {
        ps.setObject(1,scheme.id);
        ps.setInt(2,i);
        ps.setBytes(3,pages.get(i));
      });
      fence(r,ticket);
      require(db.update("""
          update ouf_sem.codelist_v2_scheme set state='READY',manifest=?,index_hash=?
          where id=? and run_id=? and state='BUILDING' and
            (select count(*) from ouf_sem.codelist_v2_page where scheme_id=?)=?
          """,manifest,index.manifest().path("indexHash").textValue(),scheme.id,ticket.id,scheme.id,pages.size())==1,
          "INDEX_COUNT");
    });
  }

  private void degrade(Release r, Ticket ticket, Scheme scheme, String reason) {
    tx.executeWithoutResult(status -> {
      db.execute("set local lock_timeout='3s'");
      fence(r,ticket);
      require(db.update("""
          update ouf_sem.codelist_v2_scheme set state='DEGRADED',reason=?
          where id=? and run_id=? and state='BUILDING'
          """,reason,scheme.id,ticket.id)==1,"INDEX_DRIFT");
    });
  }
}

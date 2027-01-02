package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import it.comune.trieste.ouf.semantic.application.CodelistV2Contract.Entry;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Tenant-bound local access for the v2 reader. Never fall back to another generation.
 * The selection only reads the manifests. A page is read alone, and the concepts are lent by CodelistMemory
 * while a search compares them.
 */
public final class CodelistV2Store implements CodelistV2Indexes {
  private static final org.slf4j.Logger log = LoggerFactory.getLogger(CodelistV2Store.class);
  private final JdbcTemplate db;
  private final String tenant;
  private final RowModelCatalog catalog;
  final CodelistMemory memory;
  private record Key(UUID id, String digest) {}
  private record WorkKey(Key vocabulary, Object search) {}
  private record Vocabulary(List<Entry> entries, long bytes) {}

  CodelistV2Store(JdbcTemplate db, String tenant) {
    this(db,tenant,null,0);
  }

  CodelistV2Store(JdbcTemplate db, String tenant, RowModelCatalog catalog, long capacity) {
    this(db,tenant,catalog,capacity,.4);
  }

  /** Bytes of heap: at most this fraction of it, and capacity only lowers the limit. */
  CodelistV2Store(JdbcTemplate db, String tenant, RowModelCatalog catalog, long capacity, double fraction) {
    require(capacity>=0,"INDEX_CACHE_BYTES");
    require(fraction>0 && fraction<1,"INDEX_HEAP_FRACTION");
    this.db = db;
    this.tenant = tenant;
    this.catalog = catalog;
    // A loan lasts for a whole comparison and is not asked again, so nothing has to stay for a turn.
    memory = new CodelistMemory(() -> Math.min(capacity,(long)(Runtime.getRuntime().maxMemory()*fraction)),Duration.ZERO);
  }

  private record Header(UUID id, UUID set, String digest, byte[] metadata) {}
  private record Validated(Header row, ObjectNode manifest) {}
  private record State(String run, String profile, String scheme, String state, String reason, Header row) {}

  @Override public List<ObjectNode> compatible(String tenant, RowModelCatalog.View view, String property, String range) {
    return select(tenant,view,property,range).ready().stream().map(one -> {
      if (one instanceof CodelistV2Projection.Document document) return document.content().deepCopy();
      var index = checked(((Sealed)one).header());
      var document = JSON.createObjectNode();
      document.set("manifest",index.manifest());
      index.pages().forEach(document.putArray("pages")::add);
      return document;
    }).toList();
  }

  @Override public Selection select(String tenant, RowModelCatalog.View view, String property, String range) {
    return select(tenant,view,property,range,false);
  }

  @Override public Selection select(String tenant, RowModelCatalog.View view, String property, String range, boolean third) {
    if (!this.tenant.equals(tenant)) throw new SecurityException();
    if (catalog==null) throw new RowModelRemote.Stale();
    var release = catalog.snapshot();
    if (!view.equals(release.view())) throw new RowModelRemote.Stale();
    var set = view.catalog().publicationSetId();
    var pin = CodelistEvidenceReader.generation(view);
    var allowed = release.live().vocabularies(set,property);
    var schemes = release.evaluator().second().schemes(property).stream()
        .filter(s -> range.equals(s.rangeIri()) && allowed.allows(s.schemeIri()))
        .map(RowModelIndex.Scheme::schemeIri).distinct().toList();
    if (schemes.isEmpty()) {
      if (release!=catalog.snapshot()) throw new RowModelRemote.Stale();
      return new Selection(List.of(),Map.of());
    }

    // A local enum has one explicit scheme in this publication. It is not a mirror-worker run.
    var index = release.evaluator().second();
    if (schemes.size()==1 && index.enumeration(property) && index.revision(schemes.getFirst())!=null) {
      var projection = release.evaluator().localVocabulary(view,property,range,schemes.getFirst(),third);
      if (release!=catalog.snapshot()) throw new RowModelRemote.Stale();
      return new Selection(List.of(projection),Map.of());
    }

    // A worker can have claimed the generation without inserting its scheme rows yet.
    var headers = new NamedParameterJdbcTemplate(db).query("""
        select r.state,r.profile_hash,s.scheme,s.state,s.reason,s.id,s.index_hash,s.manifest
        from ouf_sem.codelist_v2_run r left join ouf_sem.codelist_v2_scheme s
          on s.run_id=r.id and s.format_version=:format and s.scheme in (:schemes)
        where r.tenant_id=:tenant and r.generation=:pin and r.publication_set_id=:set and r.serving
          and (:format=2 or r.includes_v3)
        order by s.scheme
        """,Map.of("tenant",tenant,"pin",pin,"set",set,"schemes",schemes,"format",third ? 3 : 2),
        (rs,i) -> new State(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
            new Header(rs.getObject(6,UUID.class),set,rs.getString(7),rs.getBytes(8))));
    if (headers.isEmpty()) throw new RowModelCatalog.Temporary();
    var run = headers.getFirst().run();
    if ("BLOCKED".equals(run)) throw new RowModelRemote.Stale();
    if (headers.size()!=schemes.size() || headers.stream().anyMatch(h -> h.state()==null || "BUILDING".equals(h.state()))) {
      require(!"DONE".equals(run),"INDEX_INCOMPLETE");
      throw new RowModelCatalog.Temporary();
    }
    var degraded = new TreeMap<String,Long>();
    var ready = new ArrayList<Validated>();
    for (var h : headers) {
      if ("DEGRADED".equals(h.state())) degraded.merge(h.reason(),1L,Long::sum);
      else {
        require("READY".equals(h.state()),"INDEX_STATE");
        ready.add(validate(h.row(),h.scheme(),pin,h.profile()));
      }
    }
    if (release!=catalog.snapshot()) throw new RowModelRemote.Stale();
    return new Selection(ready.stream().<CodelistV2Projection>map(Sealed::new).toList(),Map.copyOf(degraded));
  }

  static CodelistV2Projection localVocabulary(RowModelCatalog.View view, RowModelIndex index,
                                               String property, String range, String scheme, boolean third) {
    var revision = index.revision(scheme).toString();
    var edition = index.edition(property,range,scheme,revision);
    var profile = hash(JSON.createArrayNode().add("OUF_SKOS").add(1).add(third));
    String set = view.catalog().publicationSetId().toString();
    var key = JSON.createArrayNode().add(scheme).add(view.catalog().hash()).add(revision).add(profile).add(set);
    var ref = (third ? "urn:ouf:codelist:index:v3:" : "urn:ouf:codelist:index:v2:")+hash(key);
    var pins = new CodelistV2Index.Pins(ref,revision,CodelistEvidenceReader.generation(view),set,scheme,edition,profile);
    var direct = index.vocabularyValues(property).scheme(scheme);
    return CodelistV2Projection.verified(CodelistV2Index.build(pins,
        it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaValuesV2.published(direct,third),third));
  }

  @Override public SemanticReadService.ReleaseTerm vocabulary(RowModelCatalog.View view, String scheme) {
    var set = view.catalog().publicationSetId();
    var pin = CodelistEvidenceReader.generation(view);
    var rows = db.query("""
        select s.id,s.index_hash,s.manifest,s.state,r.state
        from ouf_sem.codelist_v2_run r left join ouf_sem.codelist_v2_scheme s on s.run_id=r.id and s.scheme=?
        where r.tenant_id=? and r.publication_set_id=? and r.generation=? and r.serving
        order by s.id
        """,(rs,i) -> new State(rs.getString(5),null,scheme,rs.getString(4),null,
            new Header(rs.getObject(1,UUID.class),set,rs.getString(2),rs.getBytes(3))),scheme,tenant,set,pin);
    for (var row : rows) if ("READY".equals(row.state())) {
      var pins = CodelistV2Index.Pins.from(validate(row.row(),scheme,pin,null).manifest());
      return new SemanticReadService.ReleaseTerm(scheme,pins.edition(),UUID.fromString(pins.revisionId()),set,"VOCABULARY");
    }
    // The worker has not finished: the caller waits instead of losing the vocabulary.
    if (rows.isEmpty() || rows.stream().anyMatch(r -> "BUILDING".equals(r.state())
        || r.state()==null && !"DONE".equals(r.run()) && !"BLOCKED".equals(r.run()))) throw new RowModelCatalog.Temporary();
    return null;
  }

  private record Published(Header row, String scheme, String generation, String policy) {}

  /**
   * The published vocabularies among these revisions, named by the national copy. A name is only an aid for the
   * reader: without the copy or the index the vocabulary is left out and the other terms are still returned.
   */
  List<SemanticReadService.PublishedTerm> published(List<UUID> revisions) {
    if (catalog==null || revisions.isEmpty()) return List.of();
    try {
      // One manifest for each vocabulary, never its pages. Older publications stay readable for open practices.
      var rows = new NamedParameterJdbcTemplate(db).query("""
          with editions as materialized (
            select distinct on (o.publication_set_id) r.id,r.generation,r.publication_set_id,o.policy_ref,p.publication_no
            from ouf_sem.codelist_v2_run r
            join ouf_sem.semantic_publication_set p using(publication_set_id)
            cross join lateral (select n.publication_set_id,n.policy_ref from ouf_sem.ontopia_release n
              join ouf_sem.semantic_publication_set s using(publication_set_id)
              where s.publication_no<=p.publication_no order by s.publication_no desc limit 1) o
            where r.tenant_id=:tenant and r.serving and p.status='PUBLISHED'
            order by o.publication_set_id,p.publication_no
          ), recent as materialized (select * from editions order by publication_no desc limit 32)
          select s.id,r.publication_set_id,s.index_hash,s.manifest,s.scheme,r.generation,r.policy_ref
          from recent r join ouf_sem.codelist_v2_scheme s on s.run_id=r.id
          where s.state='READY' and convert_from(s.manifest,'UTF8')::jsonb->>'revisionId' in (:revisions)
          """,Map.of("tenant",tenant,"revisions",revisions.stream().map(UUID::toString).toList()),
          (rs,i) -> new Published(new Header(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),
              rs.getString(3),rs.getBytes(4)),rs.getString(5),rs.getString(6),rs.getString(7)));
      if (rows.isEmpty()) return List.of();
      var mirror = catalog.snapshot().evaluator().mirror();
      var terms = new LinkedHashMap<UUID,SemanticReadService.PublishedTerm>();
      for (var row : rows) {
        try {
          var pins = CodelistV2Index.Pins.from(validate(row.row(),row.scheme(),row.generation(),null).manifest());
          var revision = UUID.fromString(pins.revisionId());
          if (terms.containsKey(revision)) continue; // The same vocabulary sealed in the other format.
          var term = named(mirror.vocabulary(row.scheme()),revision,pins,row);
          if (term!=null) terms.put(revision,term);
        } catch (IllegalArgumentException | SafeRdfParser.UnsafeRdf corrupt) { /* Leave out only this vocabulary. */ }
      }
      return List.copyOf(terms.values());
    } catch (RowModelCatalog.Unavailable | DataAccessException unavailable) {
      log.warn("vocabulary names not available cause={}",unavailable.getClass().getSimpleName());
      return List.of();
    }
  }

  private static SemanticReadService.PublishedTerm named(OntopiaMirrorProvider.Vocabulary vocabulary, UUID revision,
      CodelistV2Index.Pins pins, Published row) {
    if (vocabulary==null) return null;
    var copy = vocabulary.copy();
    CandidateAdoptionService.Metadata metadata;
    var companion = copy.ontologyProvenance();
    var model = new PublishedRdfSnapshot().verifiedModel(copy.content(),copy.mediaType(),
        OntopiaPublication.digest(copy.content()));
    var subject = model.getResource(row.scheme());
    try {
      metadata = CandidateAdoptionService.metadata(subject,companion,OntopiaPublication.digest(companion));
    } catch (GovernanceService.Conflict ambiguous) {
      // Several declared publishers: show the authority of the publication instead of choosing one.
      metadata = new CandidateAdoptionService.Metadata(null,null,CandidateAdoptionService.descriptions(subject));
    } finally { model.close(); }
    String license = metadata.license();
    return new SemanticReadService.PublishedTerm(revision,row.scheme(),"VOCABULARY",pins.edition(),
        new SemanticReadService.LocalizedText(vocabulary.title(),copy.labels().get("en")),
        new SemanticReadService.LocalizedText(metadata.descriptions().get("it"),metadata.descriptions().get("en")),
        metadata.publisher()==null ? row.policy() : metadata.publisher(),license,license==null ? "licenza mancante" : null,
        row.row().set(),"ACTIVE");
  }

  private ObjectNode page(Header row, int ordinal) {
    var found = db.query("""
        select content from ouf_sem.codelist_v2_page where scheme_id=? and ordinal=?
        """,(rs,i) -> read(rs.getBytes(1)),row.id(),ordinal);
    require(found.size()==1,"INDEX_PAGE");
    return found.getFirst();
  }

  // One page in memory at a time. The concepts are good only when the whole seal has been compared.
  private void scan(Validated header, Consumer<JsonNode> concepts, Runnable pageRead) {
    int pages = header.manifest().get("pages").size();
    CodelistV2Index.verify(header.manifest(),() -> new Iterator<>() {
      private int next;
      @Override public boolean hasNext() {
        if (next>0) pageRead.run();
        return next<pages;
      }
      @Override public ObjectNode next() { return page(header.row(),next++); }
    },concepts);
  }

  private Vocabulary load(Validated header, CodelistMemory.Charge charge) {
    var entries = new CodelistV2Entries();
    long total = header.manifest().get("conceptCount").longValue();
    long[] expected = {0};
    try {
      scan(header,entries::add,() -> {
        if (entries.bytes>expected[0])
          charge.expect(expected[0] = entries.bytes/Math.max(1,entries.values.size())*total/20*21);
        charge.upTo(entries.bytes);
      });
    } catch (IllegalArgumentException damaged) {
      // The seal was good when it was published and nobody can correct it now. It has just left the ready ones:
      // the next attempt compares the others and counts this one as not verifiable.
      corrupt(header.row());
      throw new RowModelCatalog.Temporary();
    }
    return new Vocabulary(List.copyOf(entries.values),entries.bytes);
  }

  private final class Sealed implements CodelistV2Projection {
    private final Validated header;
    private Sealed(Validated header) { this.header = header; }
    private Validated header() { return header; }

    @Override public ObjectNode manifest() { return header.manifest().deepCopy(); }

    @Override public ObjectNode page(int ordinal) {
      var pins = header.manifest().get("pages");
      require(ordinal>=0 && ordinal<pins.size(),"INDEX_REQUEST");
      try {
        // The manifest is already verified, and its digest of the page names the whole content.
        var page = CodelistV2Store.this.page(header.row(),ordinal);
        require(hash(page).equals(pins.get(ordinal).get("pageHash").textValue()),"INDEX_PAGE");
        return page;
      } catch (IllegalArgumentException bad) {
        corrupt(header.row());
        throw bad;
      }
    }

    @Override public void compare(CodelistV2Verification search) {
      var key = new Key(header.row().id(),header.row().digest());
      // The work keeps the concepts even when the vocabulary leaves: it is charged for them too.
      memory.<CodelistV2Verification.Work,Object>use(new WorkKey(key,new Object()),charge ->
          memory.<Vocabulary,CodelistV2Verification.Work>use(key,own -> load(header,own),vocabulary ->
              search.prepare(manifest(),vocabulary.entries(),bytes -> charge.upTo(vocabulary.bytes()+bytes))),
          work -> {
            search.compare(work);
            return null;
          });
      // Another search can ask for the vocabulary, nobody for this work: it leaves first.
      memory.get(key);
    }
  }

  @Override public CodelistV2Projection pinned(String tenant, RowModelCatalog.View view, JsonNode rule, boolean third) {
    if (!this.tenant.equals(tenant)) throw new SecurityException();
    var set = UUID.fromString(rule.get("publicationSetId").asText());
    var pin = CodelistEvidenceReader.generation(view);
    var scheme = rule.at("/target/schemeIri").asText();
    // A completed run keeps serving its own publication after a local change retires its build lease.
    record Stored(Header row, String profile) {}
    var rows = db.query("""
        select s.id,s.index_hash,s.manifest,r.profile_hash
        from ouf_sem.codelist_v2_run r join ouf_sem.codelist_v2_scheme s on s.run_id=r.id
        where r.tenant_id=? and r.publication_set_id=? and r.generation=? and r.serving and r.state<>'BLOCKED'
          and s.scheme=? and s.format_version=? and (s.format_version=2 or r.includes_v3)
          and s.state='READY' and s.index_hash=?
        """,(rs,i) -> new Stored(new Header(rs.getObject(1,UUID.class),set,rs.getString(2),rs.getBytes(3)),rs.getString(4)),
        tenant,set,pin,scheme,third ? 3 : 2,rule.get("indexHash").asText());
    if (rows.size()==1) {
      var stored = rows.getFirst();
      return new Sealed(validate(stored.row(),scheme,pin,stored.profile()));
    }
    if (rows.isEmpty() && set.equals(view.catalog().publicationSetId()) && catalog!=null
        && catalog.snapshot().evaluator().second().enumeration(rule.at("/target/propertyIri").asText()))
      return CodelistV2Indexes.super.pinned(tenant,view,rule,third);
    throw new RowModelRemote.Stale();
  }

  public CodelistV2Index index(String scheme, String generation) {
    return index(scheme,generation,false);
  }

  CodelistV2Index index(String scheme, String generation, boolean third) {
    String pin = generation.matches("[a-f0-9]{64}") ? "sha256:"+generation : generation;
    var matches = db.query("""
        select s.id,r.publication_set_id,s.index_hash,s.manifest
        from ouf_sem.codelist_v2_run r join ouf_sem.codelist_v2_scheme s on s.run_id=r.id
          join ouf_sem.semantic_publication_set p using(publication_set_id)
        where r.tenant_id=? and r.generation=? and r.serving and s.scheme=? and s.format_version=? and s.state='READY'
        order by p.publication_no desc limit 1
        """,(rs,i) -> new Header(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),
            rs.getString(3),rs.getBytes(4)),tenant,pin,scheme,third ? 3 : 2);
    require(matches.size()==1,"INDEX_UNAVAILABLE");
    // Explicit audit of a historical generation always re-reads the persisted bytes.
    var header = validate(matches.getFirst(),scheme,pin,null);
    require(third==CodelistV2Contract.thirdManifest(header.manifest()),"INDEX_DRIFT");
    return checked(header);
  }

  /** What an earlier publication holds for the same national copy, sealed again for this one. */
  record Earlier(String reason, CodelistV2Index index) {}

  Earlier earlier(UUID national, UUID set, String scheme, String generation, String profile, String ref, boolean third) {
    record Found(String state, String reason, Header row) {}
    var found = db.query("""
        select s.state,s.reason,s.id,r.publication_set_id,s.index_hash,s.manifest
        from ouf_sem.codelist_v2_run r join ouf_sem.codelist_v2_scheme s on s.run_id=r.id
          join ouf_sem.semantic_publication_set p using(publication_set_id)
        where r.tenant_id=? and r.generation=? and r.profile_hash=? and r.publication_set_id<>?
          and p.publication_no>=(select publication_no from ouf_sem.semantic_publication_set where publication_set_id=?)
          and s.scheme=? and s.format_version=?
          and (s.state='READY' or s.state='DEGRADED' and s.reason is distinct from 'INTEGRITY')
        order by s.state='READY' desc,p.publication_no desc limit 1
        """,(rs,i) -> new Found(rs.getString(1),rs.getString(2),new Header(rs.getObject(3,UUID.class),
            rs.getObject(4,UUID.class),rs.getString(5),rs.getBytes(6))),
        tenant,generation,profile,set,national,scheme,third ? 3 : 2);
    if (found.isEmpty()) return null;
    if ("DEGRADED".equals(found.getFirst().state())) return new Earlier(found.getFirst().reason(),null);
    try {
      var header = validate(found.getFirst().row(),scheme,generation,profile);
      var concepts = new ArrayList<JsonNode>();
      scan(header,concepts::add,() -> {});
      var old = CodelistV2Index.Pins.from(header.manifest());
      return new Earlier(null,CodelistV2Index.build(new CodelistV2Index.Pins(ref,old.revisionId(),generation,
          set.toString(),scheme,old.edition(),profile),concepts,third));
    } catch (IllegalArgumentException damaged) {
      return null; // The national copy is still there: build it again from the source.
    }
  }

  // A quarantined seal may have been restored. Reserve its next check before
  // reading bytes, then compare the reservation again before restoring access.
  void recheck(String generation, Runnable frame) {
    record Probe(Header header, String scheme, String profile, java.sql.Timestamp next) {}
    var due = db.query("""
        with candidate as (
          select s.id,r.profile_hash,r.publication_set_id from ouf_sem.codelist_v2_scheme s
          join ouf_sem.codelist_v2_run r on r.id=s.run_id
          where r.tenant_id=? and r.generation=? and r.serving
            and s.reason='INTEGRITY' and s.retry_at<=clock_timestamp()
          order by s.retry_at,s.id limit 1 for update of s skip locked
        )
        update ouf_sem.codelist_v2_scheme s
        set retry_at=clock_timestamp()+interval '1 millisecond' * ?
        from candidate c where s.id=c.id
        returning s.id,s.index_hash,s.manifest,s.scheme,c.profile_hash,s.retry_at,c.publication_set_id
        """,(rs,i) -> new Probe(new Header(rs.getObject(1,UUID.class),rs.getObject(7,UUID.class),rs.getString(2),rs.getBytes(3)),
            rs.getString(4),rs.getString(5),rs.getTimestamp(6)),tenant,generation,RowModelFailure.backoff(5).toMillis());
    for (var probe : due) {
      try { scan(validate(probe.header(),probe.scheme(),generation,probe.profile()),concept -> {},() -> {}); }
      catch (IllegalArgumentException corrupt) { continue; }
      frame.run();
      db.update("""
          update ouf_sem.codelist_v2_scheme s set state='READY',reason=null,retry_at=null
          from ouf_sem.codelist_v2_run r where r.id=s.run_id and r.serving and s.id=?
            and s.reason='INTEGRITY' and s.index_hash=? and s.retry_at=? and s.retry_at>clock_timestamp()
          """,probe.header().id(),probe.header().digest(),probe.next());
    }
  }

  private void corrupt(Header row) {
    db.update("""
        update ouf_sem.codelist_v2_scheme set state='DEGRADED',reason='INTEGRITY',
          retry_at=clock_timestamp()+interval '1 millisecond' * ?
        where id=? and state='READY' and index_hash=?
        """,RowModelFailure.backoff(5).toMillis(),row.id(),row.digest());
  }

  private Validated validate(Header row, String scheme, String pin, String profile) {
    try {
      var manifest = read(row.metadata());
      CodelistV2Contract.manifest(manifest);
      var pins = CodelistV2Index.Pins.from(manifest);
      require(scheme.equals(pins.schemeIri()) && pin.equals(pins.generation())
          && (profile==null || profile.equals(pins.extractionProfileHash()))
          && row.set().toString().equals(pins.publicationSetId())
          && row.digest().equals(manifest.path("indexHash").textValue()), "INDEX_DRIFT");
      return new Validated(row,manifest);
    } catch (IllegalArgumentException bad) {
      corrupt(row);
      throw bad;
    }
  }

  private CodelistV2Index checked(Validated header) {
    var row = header.row();
    var manifest = header.manifest();
    try {
      var pages = db.query("""
          select ordinal,content from ouf_sem.codelist_v2_page where scheme_id=? order by ordinal
          """,(rs,i) -> {
            require(rs.getInt(1)==i,"INDEX_PAGE");
            return read(rs.getBytes(2));
          },row.id());
      var result = new CodelistV2Index(manifest,List.copyOf(pages));
      result.verify(CodelistV2Index.Pins.from(manifest));
      return result;
    } catch (IllegalArgumentException bad) {
      corrupt(row);
      throw bad;
    }
  }

  static Map<String,Object> status(JdbcTemplate db, String tenant, UUID set) {
    return status(db,tenant,set,false);
  }

  static Map<String,Object> status(JdbcTemplate db, String tenant, UUID set, boolean third) {
    var counts = new TreeMap<String,Object>();
    var reasons = new TreeMap<String,Long>();
    counts.put("ready",0L);
    counts.put("building",0L);
    counts.put("degraded",0L);
    counts.put("reasons",reasons);
    counts.put("state","PENDING");
    db.query("""
        select r.state,r.reason,r.attempts,r.state in ('BUILDING','PAUSED') and
               (r.reason is not distinct from 'CLOSURE_INVALID' or r.attempts>=128 or r.started_at<=now()-interval '24 hours'),
               s.state,s.reason,count(s.id)
        from ouf_sem.codelist_v2_run r left join ouf_sem.codelist_v2_scheme s on s.run_id=r.id and s.format_version=?
          cross join (select cast(? as uuid) id) p
        where r.tenant_id=? and r.is_current and (not ? or r.includes_v3)
          and r.generation=coalesce((select o.generation from ouf_sem.codelist_v2_run o
              where o.tenant_id=r.tenant_id and o.publication_set_id=p.id order by o.is_current desc limit 1),
            (select 'sha256:'||o.generation from ouf_sem.row_model_catalog_outbox o
              where o.tenant_id=r.tenant_id order by o.epoch desc limit 1))
        group by r.id,s.state,s.reason
        """,rs -> {
          counts.put("state",rs.getString(1));
          if (rs.getString(2)!=null) counts.put("reason",rs.getString(2));
          counts.put("attempts",rs.getLong(3));
          counts.put("incidentOpen",rs.getBoolean(4) || Boolean.TRUE.equals(counts.get("incidentOpen"))
              || "INTEGRITY".equals(rs.getString(6)));
          if (rs.getString(5)==null) return;
          boolean blocked = "BLOCKED".equals(rs.getString(1)) && "BUILDING".equals(rs.getString(5));
          String state = blocked ? "degraded" : rs.getString(5).toLowerCase(Locale.ROOT);
          counts.merge(state,rs.getLong(7),(old,n) -> (Long)old+(Long)n);
          String reason = rs.getString(blocked ? 2 : 6);
          if (reason!=null) reasons.merge(reason,rs.getLong(7),Long::sum);
        },third ? 3 : 2,set,tenant,third);
    return counts;
  }
}

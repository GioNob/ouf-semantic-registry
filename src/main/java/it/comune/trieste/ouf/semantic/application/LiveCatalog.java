package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelCatalog.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology.Vocabularies;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Only the existing loader admits a release. Intermediate publications may coalesce between polls. */
final class LiveCatalog {
  private final JdbcTemplate db;
  private final String tenant;

  final OntopiaPublication publisher;

  LiveCatalog(JdbcTemplate db, String tenant) { this(db, tenant, null); }

  LiveCatalog(JdbcTemplate db, String tenant, OntopiaPublication publisher) {
    this.publisher = publisher;
    this.db = db;
    this.tenant = tenant;
  }

  private static final String PUBLISHED = ColumnSearch.ACTIVE + PublishedReferences.JOIN + """
        left join ouf_sem.ontopia_revision o on o.revision_id=r.revision_id
        left join ouf_sem.ontopia_release origin on origin.publication_set_id=o.publication_set_id
        """ + ColumnSearch.FILTER + """
          and ((a.artifact_type in ('CLASS','PROPERTY') and (o.revision_id is null or r.revision_id in (%s)))
               or a.artifact_type in ('VOCABULARY','CONCEPT','VALUE_MAP'))
        """;
  // A later municipal publication can carry these exact members forward.
  private static final String ADMITTED = PUBLISHED.formatted("""
      select revision_id from ouf_sem.ontopia_result where outcome='RETAINED' and publication_set_id=(
        select publication_set_id from ouf_sem.ontopia_release join ouf_sem.semantic_publication_set using(publication_set_id)
        where status='PUBLISHED' and publication_no <= (
          select publication_no from ouf_sem.semantic_publication_set where publication_set_id=?)
        order by publication_no desc limit 1)
      """);

  // Within an immutable set an active revision can only leave. V8 does not create another set.
  boolean withdrawn(UUID set, int count) {
    return db.queryForObject("select count(*)"+ADMITTED,Long.class,set,set) < count;
  }

  List<RowModelIndex.Published> published(UUID set) {
    return published(set,ADMITTED,set);
  }

  List<RowModelIndex.Published> preparing(UUID set, java.util.Set<UUID> retained) {
    var rows = published(set,PUBLISHED.formatted("select value::uuid from jsonb_array_elements_text(?::jsonb)"),
        JSON.valueToTree(retained).toString());
    if (rows.stream().filter(row -> row.origin()!=null).count()!=retained.size()) throw new Temporary();
    return rows;
  }

  private List<RowModelIndex.Published> published(UUID set, String filter, Object selection) {
    var codec = new RdfInterchangeCodec(new SafeRdfParser());
    return db.query("""
        select a.semantic_id,a.artifact_type,r.revision_id,r.semantic_version,r.label_json,r.definition_json,
               rdf.content_bytes,rdf.media_type,rdf.content_hash,origin.manifest_sha256,
               r.definition_json #>> '{adoptionProvenance,sourceLocation}',
               r.definition_json #>> '{adoptionProvenance,fileSha256}',o.companion_sha256,r.label_json->>'it'
        """ + filter, (row,i) -> {
          String iri = row.getString(1), kind = row.getString(2);
          var revision = row.getObject(3,UUID.class);
          String version = row.getString(4);
          if (row.getString(10)!=null) {
            byte[] rdf = row.getBytes(7);
            PublishedRdfSnapshot.verifyHash(rdf,row.getString(9));
            var origin = new RowModelIndex.Origin(row.getString(10),row.getString(11),row.getString(12),
                row.getString(13),row.getString(14));
            return new RowModelIndex.Published(iri,kind,revision,version,new String(rdf,UTF_8),origin);
          }
          try {
            if ("VALUE_MAP".equals(kind))
              return new RowModelIndex.Published(iri,kind,revision,version,canonical(read(row.getBytes(6))));
            var model = row.getString(9)==null
                ? codec.nativeView(iri,kind,read(row.getBytes(5)),null,read(row.getBytes(6)))
                : new PublishedRdfSnapshot().verifiedModel(row.getBytes(7),row.getString(8),row.getString(9));
            try {
              return new RowModelIndex.Published(iri,kind,revision,version,
                  new String(codec.serialize(model,"application/n-triples"),UTF_8));
            } finally { model.close(); }
          } catch (RuntimeException failure) {
            CatalogTerm.malformed(revision,failure);
            // Keep the reservation and withdrawal count. No fallback to a different definition.
            return new RowModelIndex.Published(iri,kind,revision,version,null);
          }
        }, set,selection);
  }

  // The live manifest pins the set, while the immutable revision owns the RDF.
  Vocabularies vocabularies(UUID set, String property) {
    return db.query("""
        select s.content_bytes,s.media_type,s.content_hash
        from ouf_sem.semantic_publication_member m
        join ouf_sem.revision_rdf_snapshot s using (revision_id)
        where m.publication_set_id=? and m.semantic_id=?
        """, rs -> {
          if (!rs.next()) return Vocabularies.ANY;
          var model = new PublishedRdfSnapshot().verifiedModel(rs.getBytes(1), rs.getString(2), rs.getString(3));
          try {
            if (rs.next()) throw new Unavailable();
            return Vocabularies.read(model.getResource(property));
          } finally { model.close(); }
        }, set, property);
  }

  record Previous(long epoch, long baseEpoch, String baseHash, String mirror, UUID set, long number, String hash) {
    Previous(long epoch, long baseEpoch, String baseHash, String mirror, UUID set, long number) {
      this(epoch,baseEpoch,baseHash,mirror,set,number,null);
    }
  }
  record Head(UUID set, long number, Previous previous, boolean pending) {
    Head(UUID set, long number, Previous previous) { this(set, number, previous, false); }

    // Onboarding compares the event to /catalog before acknowledging even a replay. Keep serving its exact
    // release while the first attempts run, for 30 minutes at most, including across restart, so that frequent publications cannot
    // starve it. Then go on: the event of the next release has the whole effect of this one (RowModelOutbox).
    // A release admitted from the installed file has no publication set to hold.
    UUID target() { return set != null && pending && previous != null && previous.set() != null ? previous.set() : set; }
  }
  record Manifest(Pins pins, byte[] bytes) {}

  Head latest() {
    return db.query("""
        select p.publication_set_id,p.publication_no,o.epoch,coalesce(l.base_epoch,o.epoch),
               coalesce(l.base_hash,o.catalog_hash),l.mirror_hash,
               l.publication_set_id,prior.publication_no,o.state in ('READY','CLAIMED') and o.attempts<?
                 and o.created_at>now()-interval '30 minutes',o.state,
               exists(select from ouf_sem.row_model_live_catalog history where history.tenant_id=o.tenant_id),o.catalog_hash
        from (values (1)) anchor
        left join (select publication_set_id,publication_no from ouf_sem.semantic_publication_set
              where status='PUBLISHED' order by publication_no desc limit 1) p on true
        left join (select tenant_id,epoch,state,attempts,created_at,catalog_hash from ouf_sem.row_model_catalog_outbox
                   where tenant_id=? order by epoch desc limit 1) o on true
        left join ouf_sem.row_model_live_catalog l using(tenant_id,epoch)
        left join ouf_sem.semantic_publication_set prior on prior.publication_set_id=l.publication_set_id
        """, rs -> {
          if (!rs.next()) throw new Unavailable();
          if (rs.getObject(1) == null && (publisher == null || rs.getObject(7) != null || rs.getBoolean(11))) {
            if (rs.getObject(3) == null || "BASELINE".equals(rs.getString(10))
                && rs.getObject(7) == null && !rs.getBoolean(11)) throw new Temporary();
            throw new Unavailable();
          }
          return new Head(rs.getObject(1, UUID.class), rs.getLong(2), rs.getObject(3) == null ? null :
              new Previous(rs.getLong(3), rs.getLong(4), rs.getString(5), rs.getString(6),
                  rs.getObject(7, UUID.class), rs.getLong(8),rs.getString(12)), rs.getBoolean(9));
        }, RowModelFailure.DELAYS.length, tenant);
  }

  static com.fasterxml.jackson.databind.node.ArrayNode maps(UUID set, List<RowModelIndex.Published> rows) {
    var maps = JSON.createArrayNode();
    rows.stream().filter(row -> "VALUE_MAP".equals(row.kind()) && row.content()!=null
            && CatalogTerm.valid(row.iri(),row.revision(),row.version()))
        .sorted(java.util.Comparator.comparing(RowModelIndex.Published::iri)).forEach(row -> {
          com.fasterxml.jackson.databind.node.ObjectNode definition;
          try { definition = read(row.content().getBytes(UTF_8)); }
          catch (IllegalArgumentException invalid) { CatalogTerm.malformed(row.revision(),invalid); return; }
          if (!definition.path("targetVocabulary").isTextual() || !definition.path("entries").isArray()) {
            CatalogTerm.exclude(row.revision(),"SEM_TERM_VALUE_MAP_INVALID");
            return;
          }
          maps.addObject().put("valueMapRef",row.iri()+"@"+set).put("revisionId",row.revision().toString())
              .put("targetVocabulary",definition.required("targetVocabulary").asText())
              .put("definitionSha256",SemanticReadService.definitionSha256(row.content()))
              .set("definition",definition);
        });
    return maps;
  }

  static Manifest derive(Pins installed, byte[] bytes, Head head) {
    return derive(installed,bytes,head,List.of());
  }

  static Manifest derive(Pins installed, byte[] bytes, Head head, List<RowModelIndex.Published> rows) {
    var prior = head.previous();
    long epoch = installed.epoch();
    if (prior != null) {
      if (installed.epoch() < prior.baseEpoch() || head.number() < prior.number()) throw new Unavailable();
      boolean sameBase = installed.epoch() == prior.baseEpoch();
      if (sameBase && (!installed.catalogHash().equals(prior.baseHash())
          || prior.set() != null && !installed.mirrorManifestSha256().equals(prior.mirror()))) throw new Unavailable();
      epoch = sameBase && java.util.Objects.equals(head.target(), prior.set()) ? prior.epoch()
          : Math.max(epoch, Math.incrementExact(prior.epoch()));
    }
    // No set exists yet. The installed bytes are the baseline, never a synthetic V37 release.
    if (head.target() == null) {
      if (epoch != installed.epoch()) throw new Unavailable();
      return new Manifest(installed, bytes);
    }
    var data = read(bytes);
    var original = data.path("publicationSetId").asText();
    if (!UUID.fromString(original).toString().equals(original)) throw new Unavailable();
    data.put("publicationSetId", head.target().toString());
    if (!data.path("valueMaps").isArray()) throw new Unavailable();
    data.set("valueMaps",maps(head.target(),rows));
    var manifest = canonical(data).getBytes(UTF_8);
    if (manifest.length > RowModelRemote.LIMIT) throw new Unavailable();
    var digest = hash(data);
    // V8 can withdraw a map without changing the publication set.
    if (prior != null && epoch == prior.epoch() && prior.hash() != null && !digest.equals(prior.hash()))
      epoch = Math.incrementExact(epoch);
    return new Manifest(new Pins(epoch, digest, installed.mirrorManifestSha256()), manifest);
  }

  // Called inside attempts.publish, before outbox admission. Same lock as V26, no index work here.
  void fence(Head expected) {
    db.query("select ouf_sem.lock_publication()", rs -> {});
    if (!expected.equals(latest())) throw new Temporary();
  }

  void recordRelease(Release release) {
    var base = release.installed();
    db.update("""
        insert into ouf_sem.row_model_live_catalog
          (tenant_id,epoch,base_epoch,base_hash,mirror_hash,publication_set_id,manifest)
        values (?,?,?,?,?,?,?) on conflict (tenant_id,epoch) do nothing
        """, tenant, release.pins().epoch(), base.epoch(), base.catalogHash(), base.mirrorManifestSha256(),
        release.view().catalog().publicationSetId(), new String(release.manifest(), UTF_8));
    if (!java.util.Arrays.equals(release.manifest(), admitted(base, release.revision()))) throw new Unavailable();
  }

  byte[] admitted(Pins base, Revision revision) {
    return db.query("""
        select manifest from ouf_sem.row_model_live_catalog
        where tenant_id=? and epoch=? and base_epoch=? and base_hash=? and mirror_hash=? and publication_set_id=?
        """, rs -> {
          if (!rs.next()) throw new Temporary();
          return rs.getString(1).getBytes(UTF_8);
        }, tenant, revision.epoch(), base.epoch(), base.catalogHash(), base.mirrorManifestSha256(),
        revision.view().catalog().publicationSetId());
  }
}

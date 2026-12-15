package it.comune.trieste.ouf.semantic.application;

import java.util.UUID;
import org.apache.jena.vocabulary.RDFS;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Historical adoptions have no live attestation. Their asserted domains are search evidence only. */
@Component
@ConditionalOnProperty(name = "ouf.semantic.row-model.live-catalog", havingValue = "true")
final class MirrorDomainProjection implements SmartInitializingSingleton {
  private final JdbcTemplate db;

  MirrorDomainProjection(JdbcTemplate db) { this.db = db; }

  @Override public void afterSingletonsInstantiated() { rebuild(); }

  void rebuild() {
    // Immutable inputs, one bounded model at a time. Concurrent replicas derive identical rows.
    var ids = db.queryForList("""
        select b.snapshot_id from ouf_sem.revision_adoption b
        join ouf_sem.artifact_revision r using(revision_id)
        join ouf_sem.semantic_artifact a using(artifact_id)
        join ouf_sem.immutable_semantic_snapshot s using(snapshot_id)
        join ouf_sem.external_semantic_origin o on o.origin_id=s.origin_id and o.artifact_id=a.artifact_id
        where a.origin_kind='EXTERNAL' and a.artifact_type in ('PROPERTY','RELATIONSHIP')
          and o.provider_id='ONTOPIA_MIRROR' and o.canonical_uri=a.semantic_id
          and s.media_type='application/n-triples'
          and not exists(select from ouf_sem.live_mirror_adoption p where p.revision_id=b.revision_id)
        order by b.snapshot_id
        """, UUID.class);
    for (var id : ids) {
      var row = db.queryForMap("""
          select o.canonical_uri,s.content_bytes,s.content_hash,s.media_type,s.ontology_rdf,s.ontology_sha256
          from ouf_sem.immutable_semantic_snapshot s join ouf_sem.external_semantic_origin o using(origin_id)
          where s.snapshot_id=?
          """, id);
      if (row.get("ontology_rdf") instanceof byte[] companion)
        PublishedRdfSnapshot.verifyHash(companion, (String) row.get("ontology_sha256"));
      var model = new PublishedRdfSnapshot().verifiedModel((byte[]) row.get("content_bytes"),
          (String) row.get("media_type"), (String) row.get("content_hash"));
      String[] domains;
      try {
        var subject = model.getResource((String) row.get("canonical_uri"));
        domains = CandidateAdoptionService.assertedNames(subject, RDFS.domain).toArray(String[]::new);
      } finally { model.close(); }
      db.update("""
          insert into ouf_sem.mirror_domain_projection as p(snapshot_id,domains) values (?,?)
          on conflict (snapshot_id) do update set domains=excluded.domains
          where p.domains is distinct from excluded.domains
          """, id, domains);
    }
  }
}

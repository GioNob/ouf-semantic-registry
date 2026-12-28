package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.domain.ItalianTermLabel;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Rules of this image, evaluated under the revision fence before a new validation or publication. */
@Component
class TermGovernanceRules {
  static final String WITHDRAWN_NAMESPACE = "urn:ouf:withdrawn:";

  enum Issue {
    MIRROR_IRI("SEMANTIC_MIRROR_ADOPTION_REQUIRED", "semanticId",
        "IRI presente in OntoPiA. Usare semantic.discovery.adopt.", "semantic.discovery.adopt"),
    ITALIAN_LABEL("SEMANTIC_ITALIAN_LABEL_REQUIRED", "label.it", "Etichetta italiana obbligatoria", null),
    ADOPTION_LABEL("SEMANTIC_ADOPTION_LABEL_MISMATCH", "label.it",
        "Etichetta italiana diversa da quella verificata per il termine adottato.", "semantic.discovery.adopt"),
    SUPERSEDED_ADOPTION("SEMANTIC_ADOPTION_SUPERSEDED", "semanticId",
        "Bozza sostituita da una revisione di adozione successiva.", "semantic.discovery.adopt"),
    WITHDRAWN_DRAFT("SEMANTIC_NATIVE_DRAFT_WITHDRAWN", "semanticId",
        "Bozza nativa ritirata per l’adozione del termine OntoPiA.", "semantic.discovery.adopt");

    final String code, path, message, capability;
    Issue(String code, String path, String message, String capability) {
      this.code = code;
      this.path = path;
      this.message = message;
      this.capability = capability;
    }
  }

  private final JdbcClient db;
  private final ObjectMapper json;
  private final OntopiaMirrorProvider mirror;

  TermGovernanceRules(JdbcClient db, ObjectMapper json, OntopiaMirrorProvider mirror) {
    this.db = db;
    this.json = json;
    this.mirror = mirror;
  }

  static void requireUnreserved(OntopiaMirrorProvider mirror, String iri) {
    if (mirror != null && mirror.containsIri(iri))
      throw new PreWriteRejection(Issue.MIRROR_IRI);
  }

  Issue validate(UUID revision) {
    return check(List.of(revision), false);
  }

  private Issue check(List<UUID> revisions, boolean publishing) {
    if (revisions.isEmpty()) return null;
    var targets = db.sql("""
        select a.semantic_id,a.artifact_type,a.origin_kind,a.namespace,a.retired_at,r.label_json::text labels,
          o.provider_id,s.content_hash,s.content_bytes,s.media_type,s.ontology_sha256,
          coalesce(s.adoption_source->>'sourceLocation',o.source_url) source_url,
          (select e.detail_json->>'value' from ouf_sem.audit_event e
            where e.event_type='SEMANTIC_ADOPTION_LABEL_RESOLVED' and e.resource_type='REVISION'
              and e.resource_id=r.revision_id::text and jsonb_exists(e.detail_json,'sourceRef')
            order by e.occurred_at desc,e.event_id desc limit 1) historical_label,
          exists(select from ouf_sem.audit_event e where e.event_type='SEMANTIC_ADOPTION_SUPERSEDED'
            and e.resource_type='REVISION' and e.resource_id=r.revision_id::text) superseded
        from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id)
        left join ouf_sem.revision_adoption b on b.revision_id=r.revision_id
        left join ouf_sem.immutable_semantic_snapshot s on s.snapshot_id=b.snapshot_id
        left join ouf_sem.external_semantic_origin o on o.origin_id=s.origin_id and o.artifact_id=a.artifact_id
        where r.revision_id in (:revisions) and (r.lifecycle_status='UNDER_REVIEW' or
          r.lifecycle_status='DRAFT' and not :publishing)
        order by r.revision_id for update of r
        """).param("revisions", revisions).param("publishing", publishing).query().listOfRows();
    for (var target : targets) {
      var issue = check(target);
      if (issue != null) return issue;
    }
    return null;
  }

  private Issue check(Map<String,Object> row) {
    if (row.get("retired_at") != null && WITHDRAWN_NAMESPACE.equals(row.get("namespace"))) return Issue.WITHDRAWN_DRAFT;
    if (Boolean.TRUE.equals(row.get("superseded"))) return Issue.SUPERSEDED_ADOPTION;
    String iri = (String) row.get("semantic_id");
    if (mirror != null && java.util.Set.of("OUF","IMPORTED").contains(row.get("origin_kind")) && mirror.containsIri(iri))
      return Issue.MIRROR_IRI;
    try {
      var labels = json.readTree((String) row.get("labels"));
      if (!ItalianTermLabel.present(labels)) return Issue.ITALIAN_LABEL;
      if (!OntopiaMirrorProvider.ID.equals(row.get("provider_id"))) return null;
      String kind = (String) row.get("artifact_type");
      String hash = (String) row.get("content_hash");
      var model = new PublishedRdfSnapshot().verifiedModel((byte[]) row.get("content_bytes"),(String) row.get("media_type"),hash);
      String expected;
      try { expected = ItalianTermLabel.select(model.getResource(iri),kind); }
      finally { model.close(); }
      if (expected == null && mirror != null) {
        var historical = mirror.historicalLabel(iri,kind,(String) row.get("source_url"),hash,(String) row.get("ontology_sha256"));
        if (historical != null) expected = historical.value();
      }
      if (expected == null) expected = (String) row.get("historical_label");
      return labels.path("it").textValue().equals(expected) ? null : Issue.ADOPTION_LABEL;
    } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
      throw new IllegalStateException("SEMANTIC_LABELS_INVALID", error);
    }
  }

  // Only exclude this conflict from rollback at boundaries that have not written yet.
  static final class PreWriteRejection extends GovernanceService.Conflict {
    PreWriteRejection(Issue issue) { super(issue.code, issue.capability); }
  }

  void requirePublishable(List<UUID> revisions) {
    var issue = check(revisions, true);
    if (issue != null) throw new PreWriteRejection(issue);
  }
}

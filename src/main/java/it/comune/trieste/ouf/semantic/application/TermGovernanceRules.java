package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.domain.ItalianTermLabel;
import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec;
import org.apache.jena.vocabulary.RDF;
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
    VOCABULARY("SEMANTIC_VOCABULARY_INVALID", "definition.vocabularyRef",
        "Il vocabolario e le sue voci devono essere pubblicati o approvati insieme.", null),
    UNIT("SEMANTIC_UNIT_INVALID", "definition.unit", "Unità di misura non valida per la proprietà.", null),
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

  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private ReferenceRevisions references;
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

  static void checkDefinition(String kind, JsonNode definition) {
    if (definition.has("unit")) {
      var unit = definition.get("unit");
      String datatype = definition.path("datatype").asText();
      if (!"PROPERTY".equals(kind) || !unit.isObject() || unit.size()!=(unit.has("iri") ? 2 : 1)
          || !PublishedBatchSearch.boundedText(unit.path("label").textValue(),128) || unit.path("label").asText().isBlank()
          || unit.has("iri") && !ColumnMeaning.iri(unit.path("iri").textValue())
          || !java.util.Set.of(CsvReaderProofs.XSD+"integer", CsvReaderProofs.XSD+"int",
              CsvReaderProofs.XSD+"decimal").contains(datatype))
        throw new IllegalArgumentException(Issue.UNIT.code);
    }
    if ("PROPERTY".equals(kind) && definition.has("vocabularyRef")
        && (definition.has("datatype") || !definition.path("rangeRefs").isEmpty()
            || !ColumnMeaning.iri(definition.path("vocabularyRef").textValue())))
      throw new IllegalArgumentException(Issue.VOCABULARY.code);
    if ("CONCEPT".equals(kind) && definition.has("notation")
        && (!PublishedBatchSearch.boundedText(definition.path("notation").textValue(),256) || definition.path("notation").asText().isBlank()))
      throw new IllegalArgumentException(Issue.VOCABULARY.code);
  }

  // A class or a name alone is not evidence that an IRI denotes a unit.
  static String unitIri(JdbcClient db, JsonNode unit) {
    String iri = unit.path("iri").textValue();
    var candidates = db.sql("""
        select a.semantic_id,rdf.content_bytes,rdf.media_type,rdf.content_hash
        """ + SemanticReadService.SEARCH_JOINS + PublishedReferences.JOIN + """
        where r.lifecycle_status='ACTIVE' and rdf.revision_id is not null and
        """ + SemanticReadService.CURRENT_PUBLISHED + """
          and (a.semantic_id=:iri or (cast(:iri as text) is null
            and lower(btrim(r.label_json->>'it'))=lower(btrim(:label))))
        order by a.semantic_id
        """).param("iri",iri).param("label",unit.path("label").textValue())
        .query((rs,i) -> {
          var model = new PublishedRdfSnapshot().verifiedModel(rs.getBytes(2),rs.getString(3),rs.getString(4));
          try {
            var id = rs.getString(1);
            return model.contains(model.getResource(id), RDF.type, model.getResource(RdfInterchangeCodec.MU+"MeasurementUnit"))
                ? id : "";
          } finally { model.close(); }
        }).list().stream().filter(id -> !id.isEmpty()).toList();
    if (candidates.isEmpty() && iri==null) return null;
    if (candidates.size()!=1) throw new IllegalArgumentException(Issue.UNIT.code);
    return candidates.getFirst();
  }

  Issue validate(UUID revision) {
    return check(List.of(revision), false);
  }

  private Issue check(List<UUID> revisions, boolean publishing) {
    if (revisions.isEmpty()) return null;
    var targets = db.sql("""
        select a.semantic_id,a.artifact_type,a.origin_kind,a.namespace,a.retired_at,r.label_json::text labels,
          case when a.origin_kind='OUF' and (jsonb_exists(r.definition_json,'unit')
              or jsonb_exists(r.definition_json,'vocabularyRef') or jsonb_exists(r.definition_json,'notation'))
            then r.definition_json::text end native_definition,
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
    if (references!=null) references.verify(revisions);
    for (var target : targets) {
      var issue = check(target);
      if (issue != null) return issue;
      if (target.get("native_definition") instanceof String raw) {
        try {
          var definition = json.readTree(raw);
          String kind = (String)target.get("artifact_type");
          checkDefinition(kind,definition);
          if (definition.has("unit") && definition.get("unit").has("iri")) unitIri(db,definition.get("unit"));
          if (publishing && "PROPERTY".equals(kind) && definition.has("vocabularyRef")
              && !available(definition.get("vocabularyRef").asText(),revisions)) return Issue.VOCABULARY;
        } catch (IllegalArgumentException invalid) {
          return Issue.UNIT.code.equals(invalid.getMessage()) ? Issue.UNIT : Issue.VOCABULARY;
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
          throw new IllegalStateException("SEMANTIC_DEFINITION_INVALID",malformed);
        }
      }
    }
    return null;
  }

  private boolean available(String scheme, List<UUID> approved) {
    return db.sql("""
        select count(*) filter(where a.artifact_type='VOCABULARY')=1
           and count(*) filter(where a.artifact_type='CONCEPT')>0
        """ + SemanticReadService.SEARCH_JOINS + """
        where a.retired_at is null and ((a.semantic_id=:scheme and a.artifact_type='VOCABULARY')
           or (a.artifact_type='CONCEPT' and r.definition_json->>'vocabularyRef'=:scheme))
          and (r.revision_id in (:approved) or (r.lifecycle_status='ACTIVE' and
        """ + SemanticReadService.CURRENT_PUBLISHED + "))")
        .param("approved",approved).param("scheme",scheme).query(Boolean.class).single();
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

  // Recheck the complete submitted document (including all three server fields) under
  // the existing batch and revision locks. Replay of a decided card bypasses publication.
  void requireReviewedReferences(UUID batch,List<UUID> approved) {
    if (references==null || approved.isEmpty()) return;
    if (db.sql("""
        select exists(select from ouf_sem.review_batch_item i
          join ouf_sem.artifact_revision r using(revision_id)
          left join ouf_sem.reference_definition d on d.revision_id=r.revision_id
          where i.review_batch_id=:id and i.revision_id in (:ids)
            and r.definition_json->>'contract'='ReferenceDefinitionV1'
            and (d.revision_id is null or i.submitted_content->'definition_json' is distinct from r.definition_json
              or r.definition_json->>'definitionId' is distinct from r.artifact_id::text
              or r.definition_json->>'revisionId' is distinct from r.revision_id::text
              or r.definition_json->>'version' is distinct from r.revision_no::text))
        """).param("id",batch).param("ids",approved).query(Boolean.class).single()) throw ReferenceRevisions.conflict();
  }

  void requirePublishable(List<UUID> revisions) {
    var issue = check(revisions, true);
    if (issue != null) throw new PreWriteRejection(issue);
  }
}

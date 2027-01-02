-- Project only evidence from current revisions. The definition and its pin remain in V62.
ALTER TABLE ouf_sem.reference_definition
 ADD COLUMN source_revision_id uuid REFERENCES ouf_sem.artifact_revision(revision_id);
CREATE INDEX reference_relation_shape ON ouf_sem.artifact_revision
 ((definition_json->>'iri'),revision_no)
 WHERE definition_json->>'contract'='ReferenceDefinitionV1';
CREATE INDEX reference_active_domain ON ouf_sem.artifact_revision
 ((definition_json->>'domain'),(definition_json->>'range'),revision_id)
 WHERE lifecycle_status='ACTIVE' AND definition_json->>'contract'='ReferenceDefinitionV1';
CREATE INDEX reference_active_range ON ouf_sem.artifact_revision
 ((definition_json->>'range'),(definition_json->>'domain'),revision_id)
 WHERE lifecycle_status='ACTIVE' AND definition_json->>'contract'='ReferenceDefinitionV1';
CREATE INDEX reference_domain_range ON ouf_sem.semantic_dependency
 (target_semantic_id,dependency_role,source_revision_id) WHERE dependency_role IN ('DOMAIN','RANGE');

CREATE VIEW ouf_sem.reference_discovery AS
 SELECT a.artifact_id,a.semantic_id,a.artifact_type,a.origin_kind,r.revision_id,r.revision_no,
        r.definition_json,r.label_json,d.definition_hash,d.ontology_revision_id,d.source_revision_id,o.provider_id,
        auto.revision_id IS NOT NULL AS automatic
 FROM ouf_sem.artifact_active_revision ar
 JOIN ouf_sem.artifact_revision r ON r.revision_id=ar.revision_id AND r.artifact_id=ar.artifact_id
 JOIN ouf_sem.semantic_artifact a ON a.artifact_id=r.artifact_id
 LEFT JOIN ouf_sem.reference_definition d ON d.revision_id=r.revision_id
 LEFT JOIN ouf_sem.ontopia_revision auto ON auto.revision_id=r.revision_id
 LEFT JOIN ouf_sem.revision_adoption b ON b.revision_id=r.revision_id
 LEFT JOIN ouf_sem.immutable_semantic_snapshot s ON s.snapshot_id=b.snapshot_id
 LEFT JOIN ouf_sem.external_semantic_origin o ON o.origin_id=s.origin_id AND o.artifact_id=a.artifact_id
 WHERE a.artifact_type IN ('CLASS','PROPERTY','RELATIONSHIP') AND a.retired_at IS NULL
   AND r.lifecycle_status='ACTIVE' AND r.published_at IS NOT NULL
   AND (b.revision_id IS NULL OR o.upstream_status<>'WITHDRAWN')
   AND EXISTS (SELECT FROM ouf_sem.semantic_publication_member m
     JOIN ouf_sem.semantic_publication_set p USING(publication_set_id)
     WHERE m.revision_id=r.revision_id AND m.semantic_id=a.semantic_id AND p.status='PUBLISHED')
   AND (d.source_revision_id IS NULL OR EXISTS (
     SELECT FROM ouf_sem.artifact_active_revision current_source
       JOIN ouf_sem.artifact_revision source USING(revision_id)
       JOIN ouf_sem.semantic_artifact owner ON owner.artifact_id=source.artifact_id
     WHERE current_source.revision_id=d.source_revision_id AND source.lifecycle_status='ACTIVE'
       AND owner.retired_at IS NULL))
   AND (d.ontology_revision_id IS NULL OR EXISTS (
     SELECT FROM ouf_sem.artifact_active_revision x JOIN ouf_sem.artifact_revision y USING(revision_id)
     JOIN ouf_sem.semantic_artifact z ON z.artifact_id=y.artifact_id
     JOIN ouf_sem.revision_adoption adoption ON adoption.revision_id=y.revision_id
     JOIN ouf_sem.immutable_semantic_snapshot snapshot ON snapshot.snapshot_id=adoption.snapshot_id
     JOIN ouf_sem.external_semantic_origin upstream ON upstream.origin_id=snapshot.origin_id
     WHERE x.revision_id=d.ontology_revision_id AND y.lifecycle_status='ACTIVE'
       AND z.retired_at IS NULL AND upstream.upstream_status<>'WITHDRAWN'));

-- Search-only cache. The key binds the immutable V13 snapshot to exactly one revision.
-- The live service rebuilds it from verified RDF, never from draft JSON.
CREATE TABLE ouf_sem.mirror_domain_projection (
 snapshot_id uuid PRIMARY KEY REFERENCES ouf_sem.revision_adoption(snapshot_id),
 domains text[] NOT NULL
);

-- Only the server's live adoption transaction records this evidence. No JSON marker,
-- provider name alone, session variable or subsequent draft edit can opt in.
CREATE TABLE ouf_sem.live_mirror_adoption (
 revision_id uuid PRIMARY KEY REFERENCES ouf_sem.revision_adoption,
 definition_sha256 bytea NOT NULL CHECK(octet_length(definition_sha256)=32)
);
REVOKE ALL ON ouf_sem.live_mirror_adoption FROM PUBLIC;
CREATE TRIGGER live_mirror_adoption_immutable BEFORE UPDATE OR DELETE ON ouf_sem.live_mirror_adoption
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.enforce_immutable();

CREATE FUNCTION ouf_sem.original_mirror_definition(p_revision uuid,p_definition jsonb)
RETURNS boolean LANGUAGE sql STABLE AS $$
 SELECT EXISTS (
   SELECT FROM ouf_sem.live_mirror_adoption proof
   JOIN ouf_sem.revision_adoption b USING(revision_id)
   JOIN ouf_sem.immutable_semantic_snapshot s USING(snapshot_id)
   JOIN ouf_sem.external_semantic_origin o USING(origin_id)
   JOIN ouf_sem.semantic_artifact a USING(artifact_id)
   JOIN ouf_sem.artifact_revision r ON r.artifact_id=a.artifact_id AND r.revision_id=b.revision_id
   WHERE b.revision_id=p_revision AND a.origin_kind='EXTERNAL' AND o.provider_id='ONTOPIA_MIRROR'
     AND o.canonical_uri=a.semantic_id AND a.artifact_type IN ('PROPERTY','RELATIONSHIP')
     AND s.media_type='application/n-triples' AND s.content_hash=encode(sha256(s.content_bytes),'hex')
     AND s.ontology_sha256=encode(sha256(s.ontology_rdf),'hex')
     AND p_definition=r.definition_json AND p_definition->'adoptionProvenance'=ouf_sem.adoption_provenance(o,s)
     AND proof.definition_sha256=sha256(convert_to(p_definition::text,'UTF8'))
 )
$$;

-- Leave the ordinary V20/V19 entry points unchanged, including after a flag rollback.
CREATE FUNCTION ouf_sem.validate_live_revision(p_revision uuid,p_actor text) RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE v_run uuid:=gen_random_uuid();v_artifact_type text;v_semantic_version text;v_definition jsonb;v_labels jsonb;v_descriptions jsonb;v_row_version bigint;v_fingerprint char(64);v_errors integer;v_warnings integer;
BEGIN
 SELECT definition_json INTO STRICT v_definition FROM ouf_sem.artifact_revision WHERE revision_id=p_revision FOR UPDATE;
 IF NOT ouf_sem.original_mirror_definition(p_revision,v_definition) THEN
   RETURN ouf_sem.validate_revision(p_revision,p_actor);
 END IF;
 PERFORM ouf_sem.rebuild_revision_dependencies(p_revision);
 SELECT a.artifact_type,r.semantic_version,r.definition_json,r.label_json,r.description_json,r.row_version,encode(public.digest(convert_to(r.label_json::text||r.description_json::text||r.definition_json::text,'UTF8'),'sha256'),'hex') INTO STRICT v_artifact_type,v_semantic_version,v_definition,v_labels,v_descriptions,v_row_version,v_fingerprint FROM ouf_sem.artifact_revision r JOIN ouf_sem.semantic_artifact a USING(artifact_id) WHERE r.revision_id=p_revision;
 -- Keep local class edges for THS. External IRIs remain in the exact definition.
 DELETE FROM ouf_sem.semantic_dependency d
  WHERE d.source_revision_id=p_revision AND d.dependency_role IN ('DOMAIN','RANGE')
    AND NOT EXISTS (SELECT FROM ouf_sem.semantic_artifact a WHERE a.semantic_id=d.target_semantic_id);
 INSERT INTO ouf_sem.validation_run(validation_run_id,revision_id,status,error_count,warning_count,validated_row_version,validated_content_hash,validator_version,created_by_subject,created_at) VALUES(v_run,p_revision,'BUILDING',0,0,v_row_version,v_fingerprint,'ouf-sem-validator/1.1-mirror',p_actor,transaction_timestamp());
 IF coalesce(v_semantic_version,'')='' THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L0','VAL-VERSION','ERROR','semanticVersion','Versione semantica mancante','{}');END IF;
 IF coalesce(v_labels->>'it','')='' THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-008','WARN','label.it','Label italiana mancante','{}');END IF;
 IF v_descriptions='{}'::jsonb THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-008','WARN','description','Descrizione mancante','{}');END IF;
 IF EXISTS(SELECT 1 FROM ouf_sem.semantic_dependency d LEFT JOIN ouf_sem.semantic_artifact a ON a.semantic_id=d.target_semantic_id WHERE d.source_revision_id=p_revision AND a.artifact_id IS NULL) THEN INSERT INTO ouf_sem.validation_issue SELECT gen_random_uuid(),v_run,'L1','VAL-002','ERROR','dependencies','Riferimento semantico non risolto',jsonb_build_object('targets',jsonb_agg(d.target_semantic_id)) FROM ouf_sem.semantic_dependency d LEFT JOIN ouf_sem.semantic_artifact a ON a.semantic_id=d.target_semantic_id WHERE d.source_revision_id=p_revision AND a.artifact_id IS NULL;END IF;
 -- A verified RDF relationship may have an anonymous domain or range.
 IF v_artifact_type='PROPERTY' AND v_definition ? 'datatype' AND jsonb_array_length(coalesce(v_definition->'rangeRefs','[]'))>0 THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-004','ERROR','definition','Property con datatype e range di classe','{}');END IF;
 IF v_artifact_type='CONCEPT' AND NOT (v_definition ? 'vocabularyRef') THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-005','ERROR','definition.vocabularyRef','Concept privo di Vocabulary','{}');END IF;
 IF v_definition ? 'minCardinality' AND (v_definition->>'minCardinality')::integer<0 THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-CARD','ERROR','definition.minCardinality','Cardinalità minima negativa','{}');END IF;
 IF v_definition ? 'maxCardinality' AND ((v_definition->>'maxCardinality')::integer<0 OR (v_definition ? 'minCardinality' AND (v_definition->>'maxCardinality')::integer<(v_definition->>'minCardinality')::integer)) THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-CARD','ERROR','definition.maxCardinality','Cardinalità massima incompatibile','{}');END IF;
 WITH RECURSIVE graph(source_revision_id,target_semantic_id,path,cycle) AS (SELECT d.source_revision_id,d.target_semantic_id,ARRAY[a.semantic_id,d.target_semantic_id],false FROM ouf_sem.semantic_dependency d JOIN ouf_sem.artifact_revision r ON r.revision_id=d.source_revision_id JOIN ouf_sem.semantic_artifact a ON a.artifact_id=r.artifact_id WHERE d.source_revision_id=p_revision AND coalesce((d.metadata_json->>'required')::boolean,false) UNION ALL SELECT g.source_revision_id,d.target_semantic_id,g.path||d.target_semantic_id,d.target_semantic_id=ANY(g.path) FROM graph g JOIN ouf_sem.semantic_artifact a ON a.semantic_id=g.target_semantic_id JOIN ouf_sem.artifact_active_revision ar ON ar.artifact_id=a.artifact_id JOIN ouf_sem.semantic_dependency d ON d.source_revision_id=ar.revision_id WHERE NOT g.cycle AND coalesce((d.metadata_json->>'required')::boolean,false)) INSERT INTO ouf_sem.validation_issue SELECT gen_random_uuid(),v_run,'L2','VAL-007','ERROR','dependencies','Ciclo REQUIRED rilevato',jsonb_build_object('path',path) FROM graph WHERE cycle LIMIT 1;
 SELECT count(*) FILTER(WHERE severity='ERROR'),count(*) FILTER(WHERE severity='WARN') INTO v_errors,v_warnings FROM ouf_sem.validation_issue WHERE validation_run_id=v_run;
 UPDATE ouf_sem.validation_run SET status=CASE WHEN v_errors=0 THEN 'PASS' ELSE 'FAIL' END,error_count=v_errors,warning_count=v_warnings WHERE validation_run_id=v_run;
 RETURN v_run;
END $$;

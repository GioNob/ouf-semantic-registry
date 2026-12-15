-- V13 makes the association immutable. Bind the definition at insertion, before
-- any draft edits. Existing associations and validations retain their original semantics.
ALTER TABLE ouf_sem.revision_adoption ADD COLUMN mirror_definition_sha256 bytea;

CREATE FUNCTION ouf_sem.bind_mirror_definition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 SELECT sha256(convert_to(r.definition_json::text,'UTF8')) INTO NEW.mirror_definition_sha256
 FROM ouf_sem.artifact_revision r
 JOIN ouf_sem.semantic_artifact a USING(artifact_id)
 JOIN ouf_sem.external_semantic_origin o USING(artifact_id)
 JOIN ouf_sem.immutable_semantic_snapshot s USING(origin_id)
 WHERE r.revision_id=NEW.revision_id AND s.snapshot_id=NEW.snapshot_id
   AND o.provider_id='ONTOPIA_MIRROR' AND a.artifact_type IN ('PROPERTY','RELATIONSHIP');
 RETURN NEW;
END $$;

CREATE TRIGGER bind_mirror_definition BEFORE INSERT ON ouf_sem.revision_adoption
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.bind_mirror_definition();

-- V20 delegates to this function. Preserve the V19 fingerprint and every other check.
CREATE OR REPLACE FUNCTION ouf_sem.validate_revision_v19(p_revision uuid,p_actor text) RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE v_mirror boolean;v_run uuid:=gen_random_uuid();v_artifact_type text;v_semantic_version text;v_definition jsonb;v_labels jsonb;v_descriptions jsonb;v_row_version bigint;v_fingerprint char(64);v_errors integer;v_warnings integer;
BEGIN
 PERFORM ouf_sem.rebuild_revision_dependencies(p_revision);
 SELECT a.artifact_type,r.semantic_version,r.definition_json,r.label_json,r.description_json,r.row_version,encode(public.digest(convert_to(r.label_json::text||r.description_json::text||r.definition_json::text,'UTF8'),'sha256'),'hex') INTO STRICT v_artifact_type,v_semantic_version,v_definition,v_labels,v_descriptions,v_row_version,v_fingerprint FROM ouf_sem.artifact_revision r JOIN ouf_sem.semantic_artifact a USING(artifact_id) WHERE r.revision_id=p_revision;
 -- The external graph is authoritative only for the exact projection captured at adoption.
 SELECT EXISTS (
   SELECT FROM ouf_sem.revision_adoption b
   JOIN ouf_sem.immutable_semantic_snapshot s USING(snapshot_id)
   JOIN ouf_sem.external_semantic_origin o USING(origin_id)
   JOIN ouf_sem.semantic_artifact a USING(artifact_id)
   JOIN ouf_sem.artifact_revision r ON r.artifact_id=a.artifact_id AND r.revision_id=b.revision_id
   WHERE b.revision_id=p_revision AND a.origin_kind='EXTERNAL' AND o.provider_id='ONTOPIA_MIRROR'
     AND o.canonical_uri=a.semantic_id AND a.artifact_type IN ('PROPERTY','RELATIONSHIP')
     AND s.media_type='application/n-triples' AND s.content_hash=encode(sha256(s.content_bytes),'hex')
     AND s.ontology_sha256=encode(sha256(s.ontology_rdf),'hex')
     AND v_definition->'adoptionProvenance'=ouf_sem.adoption_provenance(o,s)
     AND b.mirror_definition_sha256=sha256(convert_to(v_definition::text,'UTF8'))
 ) INTO v_mirror;
 IF v_mirror THEN
   -- Keep local class edges for THS. External IRIs remain searchable in the definition
   -- but cannot become unresolved REQUIRED edges in V26 readiness or publication.
   DELETE FROM ouf_sem.semantic_dependency d
    WHERE d.source_revision_id=p_revision AND d.dependency_role IN ('DOMAIN','RANGE')
      AND NOT EXISTS (SELECT FROM ouf_sem.semantic_artifact a WHERE a.semantic_id=d.target_semantic_id);
 END IF;
 INSERT INTO ouf_sem.validation_run(validation_run_id,revision_id,status,error_count,warning_count,validated_row_version,validated_content_hash,validator_version,created_by_subject,created_at) VALUES(v_run,p_revision,'BUILDING',0,0,v_row_version,v_fingerprint,CASE WHEN v_mirror THEN 'ouf-sem-validator/1.1-mirror' ELSE 'ouf-sem-validator/1.0' END,p_actor,transaction_timestamp());
 IF coalesce(v_semantic_version,'')='' THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L0','VAL-VERSION','ERROR','semanticVersion','Versione semantica mancante','{}');END IF;
 IF coalesce(v_labels->>'it','')='' THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-008','WARN','label.it','Label italiana mancante','{}');END IF;
 IF v_descriptions='{}'::jsonb THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-008','WARN','description','Descrizione mancante','{}');END IF;
 IF EXISTS(SELECT 1 FROM ouf_sem.semantic_dependency d LEFT JOIN ouf_sem.semantic_artifact a ON a.semantic_id=d.target_semantic_id WHERE d.source_revision_id=p_revision AND a.artifact_id IS NULL) THEN INSERT INTO ouf_sem.validation_issue SELECT gen_random_uuid(),v_run,'L1','VAL-002','ERROR','dependencies','Riferimento semantico non risolto',jsonb_build_object('targets',jsonb_agg(d.target_semantic_id)) FROM ouf_sem.semantic_dependency d LEFT JOIN ouf_sem.semantic_artifact a ON a.semantic_id=d.target_semantic_id WHERE d.source_revision_id=p_revision AND a.artifact_id IS NULL;END IF;
 IF NOT v_mirror AND v_artifact_type='RELATIONSHIP' AND (jsonb_array_length(coalesce(v_definition->'domainRefs','[]'))=0 OR jsonb_array_length(coalesce(v_definition->'rangeRefs','[]'))=0) THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-003','ERROR','definition','Relationship priva di domain o range','{}');END IF;
 IF v_artifact_type='PROPERTY' AND v_definition ? 'datatype' AND jsonb_array_length(coalesce(v_definition->'rangeRefs','[]'))>0 THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-004','ERROR','definition','Property con datatype e range di classe','{}');END IF;
 IF v_artifact_type='CONCEPT' AND NOT (v_definition ? 'vocabularyRef') THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-005','ERROR','definition.vocabularyRef','Concept privo di Vocabulary','{}');END IF;
 IF v_definition ? 'minCardinality' AND (v_definition->>'minCardinality')::integer<0 THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-CARD','ERROR','definition.minCardinality','Cardinalità minima negativa','{}');END IF;
 IF v_definition ? 'maxCardinality' AND ((v_definition->>'maxCardinality')::integer<0 OR (v_definition ? 'minCardinality' AND (v_definition->>'maxCardinality')::integer<(v_definition->>'minCardinality')::integer)) THEN INSERT INTO ouf_sem.validation_issue VALUES(gen_random_uuid(),v_run,'L2','VAL-CARD','ERROR','definition.maxCardinality','Cardinalità massima incompatibile','{}');END IF;
 WITH RECURSIVE graph(source_revision_id,target_semantic_id,path,cycle) AS (SELECT d.source_revision_id,d.target_semantic_id,ARRAY[a.semantic_id,d.target_semantic_id],false FROM ouf_sem.semantic_dependency d JOIN ouf_sem.artifact_revision r ON r.revision_id=d.source_revision_id JOIN ouf_sem.semantic_artifact a ON a.artifact_id=r.artifact_id WHERE d.source_revision_id=p_revision AND coalesce((d.metadata_json->>'required')::boolean,false) UNION ALL SELECT g.source_revision_id,d.target_semantic_id,g.path||d.target_semantic_id,d.target_semantic_id=ANY(g.path) FROM graph g JOIN ouf_sem.semantic_artifact a ON a.semantic_id=g.target_semantic_id JOIN ouf_sem.artifact_active_revision ar ON ar.artifact_id=a.artifact_id JOIN ouf_sem.semantic_dependency d ON d.source_revision_id=ar.revision_id WHERE NOT g.cycle AND coalesce((d.metadata_json->>'required')::boolean,false)) INSERT INTO ouf_sem.validation_issue SELECT gen_random_uuid(),v_run,'L2','VAL-007','ERROR','dependencies','Ciclo REQUIRED rilevato',jsonb_build_object('path',path) FROM graph WHERE cycle LIMIT 1;
 SELECT count(*) FILTER(WHERE severity='ERROR'),count(*) FILTER(WHERE severity='WARN') INTO v_errors,v_warnings FROM ouf_sem.validation_issue WHERE validation_run_id=v_run;
 UPDATE ouf_sem.validation_run SET status=CASE WHEN v_errors=0 THEN 'PASS' ELSE 'FAIL' END,error_count=v_errors,warning_count=v_warnings WHERE validation_run_id=v_run;
 RETURN v_run;
END $$;

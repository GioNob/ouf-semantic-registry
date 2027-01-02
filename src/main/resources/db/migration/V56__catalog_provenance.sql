-- Persist the probe schedule separately from business attempts and Retry-After.
ALTER TABLE ouf_sem.discovery_incident
 ADD COLUMN catalog_probe_step integer,
 ADD COLUMN catalog_probe_after timestamptz;

-- Capture the declaration at discovery time. Existing immutable revisions keep their exact JSON.
ALTER TABLE ouf_sem.discovery_candidate
 ADD COLUMN provider_name varchar(100),
 ADD COLUMN catalog_priority integer NOT NULL DEFAULT 0,
 ADD COLUMN provenance jsonb,
 ADD COLUMN other_declarations jsonb;

-- One RDF document can describe the same IRI under more than one artifact type.
DO $key$
DECLARE old_key name;
BEGIN
 SELECT conname INTO STRICT old_key FROM pg_constraint
 WHERE conrelid='ouf_sem.discovery_candidate'::regclass AND contype='u'
   AND pg_get_constraintdef(oid)='UNIQUE (request_id, provider_id, canonical_uri, content_hash)';
 EXECUTE format('ALTER TABLE ouf_sem.discovery_candidate DROP CONSTRAINT %I',old_key);
END $key$;
ALTER TABLE ouf_sem.discovery_candidate
 ADD UNIQUE(request_id,provider_id,canonical_uri,artifact_type,content_hash);

DROP INDEX ouf_sem.discovery_candidate_page_idx;
CREATE INDEX discovery_candidate_page_idx ON ouf_sem.discovery_candidate
 (request_id,catalog_priority,(-score),canonical_uri COLLATE "C",candidate_id);

-- Up to 16 live catalogs, each with 16 candidates and up to three tries
-- per candidate. Rejections are diagnostics, not a publication limit.
ALTER TABLE ouf_sem.discovery_request
 DROP CONSTRAINT discovery_request_rdf_invalid_count_check,
 DROP CONSTRAINT discovery_request_rdf_bound_count_check,
 DROP CONSTRAINT discovery_request_fetch_denied_count_check,
 ADD CHECK(rdf_invalid_count >= 0),
 ADD CHECK(rdf_bound_count >= 0),
 ADD CHECK(fetch_denied_count >= 0);

ALTER TABLE ouf_sem.external_semantic_origin
 ADD COLUMN provider_name varchar(100),
 ADD COLUMN provider_trust varchar(16) CHECK(provider_trust IN ('HIGH','MEDIUM','LOW'));

CREATE OR REPLACE FUNCTION ouf_sem.finish_discovery_job(p_request uuid,p_generation bigint,p_outcome text,p_code text,p_candidates jsonb,p_next timestamptz DEFAULT NULL)
RETURNS boolean LANGUAGE plpgsql AS $$
DECLARE r ouf_sem.discovery_request; c jsonb; ontology bytea;
BEGIN
 SELECT * INTO r FROM ouf_sem.discovery_request WHERE request_id=p_request FOR UPDATE;
 IF NOT FOUND OR r.state<>'RUNNING' OR r.worker_generation<>p_generation OR r.lease_until<=clock_timestamp()
 OR r.budget_deadline<=clock_timestamp() THEN RETURN false; END IF;
 IF p_outcome IS NULL OR p_outcome NOT IN ('SUCCESS','PREVIEW','RETRY_WAIT','PAUSED_EXHAUSTED','BLOCKED','CANCELLED') THEN RAISE EXCEPTION 'DISCOVERY_OUTCOME_INVALID'; END IF;
 IF p_outcome IN ('SUCCESS','PREVIEW') THEN
  -- Provisional IDs cannot be adopted. Replacement invalidates their page cursors.
  DELETE FROM ouf_sem.discovery_candidate WHERE request_id=p_request AND adopted_at IS NULL;
  IF p_candidates IS NULL OR jsonb_typeof(p_candidates)<>'array' OR jsonb_array_length(p_candidates)>256 THEN RAISE EXCEPTION 'DISCOVERY_CANDIDATES_INVALID'; END IF;
  FOR c IN SELECT value FROM jsonb_array_elements(p_candidates) LOOP
   ontology=decode(c->>'ontology','base64');
   INSERT INTO ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,provider_name,canonical_uri,source_location,
     artifact_type,provider_trust,score,match_reasons,gaps,normalized_payload,content_hash,media_type,content_bytes,
     ontology_rdf,ontology_sha256,discovery_labels,expires_at,catalog_priority,provenance,other_declarations)
   VALUES(gen_random_uuid(),p_request,c->>'provider',c->>'name',c->>'uri',c->>'source',c->>'type',c->>'trust',(c->>'score')::numeric,
     c->'reasons',c->'gaps','{}',c->>'hash',c->>'mediaType',decode(c->>'bytes','base64'),
     ontology,encode(sha256(ontology),'hex'),coalesce(c->'labels','{}'::jsonb),
      -- A later publication must not extend the validity of an inherited assertion.
      coalesce((SELECT previous.expires_at FROM ouf_sem.discovery_candidate previous
        WHERE previous.request_id=(r.provider_policy->>'continuedFrom')::uuid
          AND previous.provider_id=c->>'provider' AND previous.canonical_uri=c->>'uri'
          AND previous.artifact_type=c->>'type' AND previous.content_hash=c->>'hash'),
        clock_timestamp()+interval '24 hours'),
     coalesce((c->>'priority')::integer,0),c->'provenance',c->'otherDeclarations');
  END LOOP;
  -- Parsing/inserts/lock acquisition consume lease time too. Failure rolls back the whole set.
  IF r.lease_until<=clock_timestamp() OR r.budget_deadline<=clock_timestamp() THEN RAISE EXCEPTION 'DISCOVERY_PUBLICATION_LEASE_EXPIRED'; END IF;
  IF p_outcome='PREVIEW' THEN RETURN true; END IF;
  UPDATE ouf_sem.discovery_request SET state='SUCCEEDED',completed_at=clock_timestamp(),lease_until=NULL,last_error_code=NULL WHERE request_id=p_request;
 ELSE
  IF p_outcome='RETRY_WAIT' AND p_next IS NULL THEN
   SELECT clock_timestamp()+make_interval(secs=>backoff_steps[1]) INTO p_next
   FROM ouf_sem.discovery_compat_recovery_profile;
  END IF;
  RETURN ouf_sem.pause_discovery_job(p_request,p_generation,p_outcome,p_code,p_next);
 END IF;
 RETURN true;
END $$;

CREATE OR REPLACE FUNCTION ouf_sem.adoption_provenance(p_origin ouf_sem.external_semantic_origin,
 p_snapshot ouf_sem.immutable_semantic_snapshot) RETURNS jsonb LANGUAGE sql IMMUTABLE AS $$
 SELECT coalesce(p_snapshot.adoption_source,
   jsonb_build_object('sourceLocation',p_origin.source_url,'publisher',p_origin.publisher,
    'license',p_origin.license_ref,'licenseWarning',CASE WHEN p_origin.license_ref IS NULL THEN 'licenza mancante' END))
  || jsonb_build_object('providerId',p_origin.provider_id,'canonicalUri',p_origin.canonical_uri,
   'snapshotId',p_snapshot.snapshot_id,'rdfSha256',p_snapshot.content_hash)
  || CASE WHEN p_origin.provider_trust IS NULL THEN '{}'::jsonb ELSE
       jsonb_build_object('providerName',coalesce(p_origin.provider_name,p_origin.provider_id),
         'providerTrust',p_origin.provider_trust) END
  || CASE WHEN p_snapshot.ontology_rdf IS NULL THEN '{}'::jsonb ELSE
       jsonb_build_object('ontologySha256',p_snapshot.ontology_sha256) END
$$;

CREATE OR REPLACE FUNCTION ouf_sem.adopt_candidate(p_candidate uuid,p_semantic_id text,p_namespace text,p_local_name text,
 p_owner text,p_authority text,p_actor text,p_publisher text,p_license text,p_definition jsonb,p_description jsonb)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE
 c ouf_sem.discovery_candidate;
 o ouf_sem.external_semantic_origin;
 s ouf_sem.immutable_semantic_snapshot;
 artifact uuid:=gen_random_uuid();
 revision uuid:=gen_random_uuid();
BEGIN
 SELECT * INTO STRICT c FROM ouf_sem.discovery_candidate WHERE candidate_id=p_candidate FOR UPDATE;
 IF NOT EXISTS (SELECT FROM ouf_sem.discovery_request WHERE request_id=c.request_id AND state='SUCCEEDED')
 THEN RAISE EXCEPTION 'DISCOVERY_NOT_COMPLETE'; END IF;
 IF c.expires_at<=clock_timestamp() THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='CANDIDATE_EXPIRED'; END IF;
 IF c.adopted_at IS NOT NULL THEN RETURN c.adopted_artifact_id; END IF;
 IF encode(public.digest(c.content_bytes,'sha256'),'hex')<>c.content_hash THEN
  RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='CANDIDATE_HASH_MISMATCH';
 END IF;
 INSERT INTO ouf_sem.semantic_artifact(artifact_id,semantic_id,artifact_type,namespace,local_name,owner_ref,authority_ref,origin_kind)
 VALUES(artifact,p_semantic_id,c.artifact_type,p_namespace,p_local_name,p_owner,p_authority,'EXTERNAL');
 INSERT INTO ouf_sem.external_semantic_origin(origin_id,artifact_id,canonical_uri,provider_id,provider_name,provider_trust,source_url,publisher,license_ref,upstream_status,last_checked_at)
 VALUES(gen_random_uuid(),artifact,c.canonical_uri,c.provider_id,c.provider_name,c.provider_trust,c.source_location,p_publisher,p_license,'ACTIVE',transaction_timestamp())
 RETURNING * INTO o;
 INSERT INTO ouf_sem.immutable_semantic_snapshot(snapshot_id,origin_id,content_hash,media_type,content_bytes,ontology_rdf,ontology_sha256,retrieved_at)
 VALUES(gen_random_uuid(),o.origin_id,c.content_hash,c.media_type,c.content_bytes,c.ontology_rdf,c.ontology_sha256,transaction_timestamp()) RETURNING * INTO s;
 INSERT INTO ouf_sem.artifact_revision(revision_id,artifact_id,revision_no,semantic_version,lifecycle_status,label_json,description_json,definition_json,content_hash,created_by_subject)
 VALUES(revision,artifact,1,'1.0.0','DRAFT',c.discovery_labels,p_description,c.normalized_payload || p_definition ||
  jsonb_build_object('adoptionProvenance',ouf_sem.adoption_provenance(o,s)),c.content_hash,p_actor);
 INSERT INTO ouf_sem.revision_adoption VALUES(revision,s.snapshot_id);
 UPDATE ouf_sem.discovery_candidate SET adopted_at=clock_timestamp(),adopted_artifact_id=artifact
 WHERE candidate_id=p_candidate AND expires_at>clock_timestamp();
 IF NOT FOUND THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='CANDIDATE_EXPIRED'; END IF;
 INSERT INTO ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
 VALUES(gen_random_uuid(),'SEMANTIC_CANDIDATE_ADOPTED',p_actor,'CANDIDATE',p_candidate::text,
  jsonb_build_object('artifactId',artifact,'revisionId',revision,'snapshotId',s.snapshot_id,'requestId',c.request_id));
 RETURN artifact;
END $$;

-- Keep the V55 decision for historical codes without changing incident evidence.
ALTER FUNCTION ouf_sem.discovery_operator_recoverable(text,text)
 RENAME TO discovery_operator_recoverable_v55;

CREATE FUNCTION ouf_sem.discovery_operator_recoverable(p_state text,p_code text)
RETURNS boolean LANGUAGE sql IMMUTABLE AS $$
 SELECT ouf_sem.discovery_operator_recoverable_v55(p_state,p_code)
   OR coalesce(p_state IN ('BLOCKED','PAUSED_EXHAUSTED')
      AND p_code='LIVE_CATALOG_SPARQL_RESULT_INVALID',false)
$$;

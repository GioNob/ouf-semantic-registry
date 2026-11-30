CREATE TABLE ouf_sem.review_batch (
 review_batch_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
 tenant_id text NOT NULL, principal_id text NOT NULL, context_ref char(64) NOT NULL CHECK(context_ref ~ '^[0-9a-f]{64}$'),
 state text NOT NULL DEFAULT 'COLLECTING' CHECK(state IN ('COLLECTING','UNDER_REVIEW','DECIDED','EXPIRED','DISCARDED')),
 content_hash char(64), expires_at timestamptz,
 resubmitted_from uuid UNIQUE REFERENCES ouf_sem.review_batch,
 resubmission_readiness jsonb CHECK((resubmitted_from IS NULL)=(resubmission_readiness IS NULL)),
 remaining_batch_id uuid REFERENCES ouf_sem.review_batch DEFERRABLE INITIALLY DEFERRED,
 remaining_count integer CHECK(remaining_count>0),
 decision_request_hash char(64), publication_set_id uuid REFERENCES ouf_sem.semantic_publication_set,
 submitted_by_subject text, submitted_at timestamptz, decided_by_subject text, decided_at timestamptz,
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 CHECK((state IN ('UNDER_REVIEW','DECIDED','EXPIRED'))=(content_hash IS NOT NULL)),
 CHECK((state='DECIDED')=(decision_request_hash IS NOT NULL)),
 CHECK((remaining_batch_id IS NULL)=(remaining_count IS NULL)),
 CHECK(content_hash IS NULL OR content_hash ~ '^[0-9a-f]{64}$'),
 CHECK(decision_request_hash IS NULL OR decision_request_hash ~ '^[0-9a-f]{64}$'),
 CHECK((content_hash IS NULL)=(submitted_by_subject IS NULL) AND (content_hash IS NULL)=(submitted_at IS NULL)
   AND (content_hash IS NULL)=(expires_at IS NULL)),
 CHECK((decision_request_hash IS NULL)=(decided_at IS NULL) AND (decided_at IS NULL)=(decided_by_subject IS NULL)),
 CHECK(publication_set_id IS NULL OR state='DECIDED')
);
CREATE UNIQUE INDEX review_batch_collecting ON ouf_sem.review_batch(tenant_id,principal_id,context_ref) WHERE state='COLLECTING' AND resubmitted_from IS NULL;
CREATE INDEX review_batch_context ON ouf_sem.review_batch(tenant_id,principal_id,context_ref,created_at DESC);

CREATE TABLE ouf_sem.review_batch_item (
 review_batch_id uuid NOT NULL REFERENCES ouf_sem.review_batch, revision_id uuid NOT NULL REFERENCES ouf_sem.artifact_revision,
 artifact_id uuid NOT NULL REFERENCES ouf_sem.semantic_artifact,
 added_at timestamptz NOT NULL DEFAULT clock_timestamp(), expected_row_version bigint NOT NULL,
 validation_run_id uuid NOT NULL REFERENCES ouf_sem.validation_run,
 position integer CHECK(position>0), challenge_id uuid UNIQUE REFERENCES ouf_sem.approval_challenge,
 outcome text CHECK(outcome IN ('APPROVED','CHANGES_REQUESTED','REJECTED')), comment text CHECK(char_length(comment)<=500),
 publication_set_id uuid REFERENCES ouf_sem.semantic_publication_set,
 request_id uuid, supersedes_batch_id uuid, supersedes_position integer,
 -- Freeze the approved input even when the same revision is subsequently edited.
 submitted_content jsonb, live boolean NOT NULL DEFAULT true,
 PRIMARY KEY(review_batch_id,revision_id), UNIQUE(review_batch_id,artifact_id), UNIQUE(review_batch_id,position),
 FOREIGN KEY(supersedes_batch_id,supersedes_position) REFERENCES ouf_sem.review_batch_item(review_batch_id,position) MATCH FULL,
 CHECK((outcome IS NOT DISTINCT FROM 'APPROVED')=(publication_set_id IS NOT NULL)),
 CHECK(comment IS NULL OR outcome IS NOT NULL),
 CHECK((position IS NULL)=(challenge_id IS NULL)), CHECK((position IS NULL)=(submitted_content IS NULL))
);
CREATE UNIQUE INDEX review_batch_live_revision ON ouf_sem.review_batch_item(revision_id) WHERE live;

-- A successor is assembled inside SUBMIT's transaction. It must never
-- commit in COLLECTING, including when another collection already exists.
CREATE FUNCTION ouf_sem.check_successor_submitted() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF EXISTS(SELECT FROM ouf_sem.review_batch WHERE review_batch_id=NEW.review_batch_id AND state='COLLECTING') THEN
  RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Incomplete resubmission';
 END IF;
 RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER successor_submitted AFTER INSERT ON ouf_sem.review_batch
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN(NEW.resubmitted_from IS NOT NULL)
 EXECUTE FUNCTION ouf_sem.check_successor_submitted();

CREATE VIEW ouf_sem.review_batch_readiness AS
 SELECT i.*,r.row_version,r.semantic_version,a.semantic_id,a.artifact_type,
 v.validated_content_hash,
 CASE WHEN r.lifecycle_status<>'DRAFT' AND NOT (b.state='UNDER_REVIEW' AND b.expires_at<=transaction_timestamp()
       AND r.lifecycle_status='UNDER_REVIEW' AND c.status='OPEN') THEN 'NOT_DRAFT'
      WHEN NOT i.live AND EXISTS(SELECT FROM ouf_sem.review_batch_item other JOIN ouf_sem.review_batch owner USING(review_batch_id)
        WHERE other.revision_id=i.revision_id AND other.live AND
         (owner.state<>'COLLECTING' OR owner.tenant_id<>b.tenant_id OR owner.principal_id<>b.principal_id))
        THEN 'NOT_DRAFT'
      WHEN r.row_version<>i.expected_row_version THEN 'ROW_VERSION_CHANGED'
      WHEN v.status<>'PASS' OR v.error_count<>0 OR v.revision_id<>r.revision_id OR v.validated_row_version<>r.row_version
        OR v.validated_content_hash<>encode(public.digest(convert_to(r.label_json::text||r.description_json::text||
          r.definition_json::text,'UTF8'),'sha256'),'hex') THEN 'VALIDATION_NOT_CURRENT'
      WHEN EXISTS(SELECT FROM ouf_sem.semantic_dependency d WHERE d.source_revision_id=r.revision_id AND NOT EXISTS
        (SELECT FROM ouf_sem.semantic_artifact t WHERE t.semantic_id=d.target_semantic_id)) THEN 'UNRESOLVED_DEPENDENCY'
 END AS reason
 FROM ouf_sem.review_batch_item i JOIN ouf_sem.review_batch b USING(review_batch_id)
 JOIN ouf_sem.artifact_revision r USING(revision_id) JOIN ouf_sem.semantic_artifact a ON a.artifact_id=r.artifact_id
 JOIN ouf_sem.validation_run v USING(validation_run_id) LEFT JOIN ouf_sem.approval_challenge c USING(challenge_id);

CREATE FUNCTION ouf_sem.guard_review_batch() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='INSERT' AND NEW.state='COLLECTING' THEN RETURN NEW; END IF;
 IF TG_OP='UPDATE' AND (NEW.review_batch_id,NEW.tenant_id,NEW.principal_id,NEW.context_ref,NEW.created_at,NEW.resubmitted_from,NEW.resubmission_readiness)
    IS NOT DISTINCT FROM (OLD.review_batch_id,OLD.tenant_id,OLD.principal_id,OLD.context_ref,OLD.created_at,OLD.resubmitted_from,OLD.resubmission_readiness)
 AND ((OLD.state='COLLECTING' AND NEW.state IN ('UNDER_REVIEW','DISCARDED'))
   OR (OLD.state='UNDER_REVIEW' AND NEW.state IN ('EXPIRED','DECIDED')
       AND (to_jsonb(NEW)-ARRAY['state','decided_by_subject','decided_at','decision_request_hash','publication_set_id'])
         =(to_jsonb(OLD)-ARRAY['state','decided_by_subject','decided_at','decision_request_hash','publication_set_id']))) THEN
   IF (NEW.state='DISCARDED' AND EXISTS(SELECT FROM ouf_sem.review_batch_item WHERE review_batch_id=NEW.review_batch_id))
     OR (NEW.state<>'DISCARDED' AND NOT EXISTS(SELECT FROM ouf_sem.review_batch_item WHERE review_batch_id=NEW.review_batch_id))
     OR EXISTS(SELECT FROM ouf_sem.review_batch_item i WHERE i.review_batch_id=NEW.review_batch_id AND
       (i.position IS NULL OR i.live<>(NEW.state='UNDER_REVIEW') OR (i.outcome IS NOT NULL)<>(NEW.state='DECIDED')
        OR i.publication_set_id IS NOT NULL AND i.publication_set_id IS DISTINCT FROM NEW.publication_set_id)) THEN
     RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Incomplete batch transition';
   END IF;
   RETURN NEW;
 END IF;
 RAISE EXCEPTION USING ERRCODE='23001',MESSAGE='Immutable review batch';
END $$;
CREATE TRIGGER review_batch_transition BEFORE INSERT OR UPDATE OR DELETE ON ouf_sem.review_batch
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.guard_review_batch();

CREATE FUNCTION ouf_sem.guard_review_batch_item() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE parent_state text;
BEGIN
 IF TG_OP<>'INSERT' THEN
  SELECT state INTO STRICT parent_state FROM ouf_sem.review_batch WHERE review_batch_id=OLD.review_batch_id FOR UPDATE;
  IF parent_state='COLLECTING' AND TG_OP='DELETE' THEN RETURN OLD; END IF;
  IF parent_state='UNDER_REVIEW' AND TG_OP='UPDATE' AND OLD.live AND NOT NEW.live
    AND (to_jsonb(NEW)-ARRAY['outcome','comment','publication_set_id','live'])
       =(to_jsonb(OLD)-ARRAY['outcome','comment','publication_set_id','live']) THEN RETURN NEW; END IF;
  IF parent_state<>'COLLECTING' THEN RAISE EXCEPTION USING ERRCODE='23001',MESSAGE='Immutable review batch item'; END IF;
 END IF;
 SELECT state INTO STRICT parent_state FROM ouf_sem.review_batch WHERE review_batch_id=NEW.review_batch_id FOR UPDATE;
 IF parent_state<>'COLLECTING' OR NOT NEW.live OR NEW.outcome IS NOT NULL OR NEW.comment IS NOT NULL
 OR NEW.publication_set_id IS NOT NULL OR NOT EXISTS(SELECT FROM ouf_sem.artifact_revision
 WHERE revision_id=NEW.revision_id AND artifact_id=NEW.artifact_id) THEN
  RAISE EXCEPTION USING ERRCODE='23001',MESSAGE='Invalid review batch item';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER review_batch_item_transition BEFORE INSERT OR UPDATE OR DELETE ON ouf_sem.review_batch_item
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.guard_review_batch_item();

-- Item preparation and the parent transition must commit together.
CREATE FUNCTION ouf_sem.require_batch_item_transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF EXISTS(SELECT FROM ouf_sem.review_batch_item i JOIN ouf_sem.review_batch b USING(review_batch_id)
  WHERE i.review_batch_id=NEW.review_batch_id AND i.revision_id=NEW.revision_id AND
   (i.live<>(b.state IN ('COLLECTING','UNDER_REVIEW')) OR (i.position IS NULL)<>(b.state='COLLECTING')
    OR (i.outcome IS NOT NULL)<>(b.state='DECIDED'))) THEN
   RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Incomplete item transition';
 END IF;
 RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER batch_item_final_state AFTER INSERT OR UPDATE ON ouf_sem.review_batch_item
 DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN(NEW.position IS NOT NULL)
 EXECUTE FUNCTION ouf_sem.require_batch_item_transition();

-- Serialize the active pointers, sequence allocation, complete manifest and activation.
CREATE FUNCTION ouf_sem.lock_publication() RETURNS void LANGUAGE sql VOLATILE AS $$
 SELECT pg_advisory_xact_lock(1869964915,26)
$$;

CREATE FUNCTION ouf_sem.publish_approved_revisions(ids uuid[], actor text, correlation text, batch uuid)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE sid uuid:=gen_random_uuid();
BEGIN
 IF cardinality(ids) IS NULL OR cardinality(ids)=0 OR EXISTS (
  SELECT FROM unnest(ids) x WHERE NOT EXISTS (
   SELECT FROM ouf_sem.artifact_revision r JOIN ouf_sem.approval_challenge c USING(revision_id)
   JOIN ouf_sem.approval_decision d USING(challenge_id)
   WHERE r.revision_id=x AND r.lifecycle_status='UNDER_REVIEW' AND r.content_hash=c.target_content_hash
   AND d.target_content_hash=c.target_content_hash AND d.decision='APPROVED' AND c.status='APPROVED'
   AND d.decided_at<=c.expires_at AND (batch IS NULL OR EXISTS(SELECT FROM ouf_sem.review_batch_item i
      WHERE i.review_batch_id=batch AND i.challenge_id=c.challenge_id)))
 ) THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='Timely approval required'; END IF;
 PERFORM ouf_sem.lock_publication();
 INSERT INTO ouf_sem.semantic_publication_set VALUES(sid,nextval('ouf_sem.publication_no_seq'),
  encode(public.digest(sid::text::bytea,'sha256'),'hex'),transaction_timestamp(),actor,'BUILDING');
 UPDATE ouf_sem.artifact_revision SET lifecycle_status='ACTIVE',published_at=transaction_timestamp() WHERE revision_id=ANY(ids);
 INSERT INTO ouf_sem.artifact_active_revision
 SELECT artifact_id,revision_id,transaction_timestamp(),actor FROM ouf_sem.artifact_revision WHERE revision_id=ANY(ids)
 ON CONFLICT(artifact_id) DO UPDATE SET revision_id=excluded.revision_id,activated_at=excluded.activated_at,activated_by_subject=excluded.activated_by_subject;
 INSERT INTO ouf_sem.semantic_publication_member
 SELECT sid,a.semantic_id,ar.revision_id FROM ouf_sem.artifact_active_revision ar JOIN ouf_sem.semantic_artifact a USING(artifact_id);
 UPDATE ouf_sem.semantic_publication_set SET checksum=(SELECT
   encode(public.digest(string_agg(m.semantic_id||':'||m.revision_id::text,'|' ORDER BY m.semantic_id)::bytea,'sha256'),'hex')
   FROM ouf_sem.semantic_publication_member m WHERE m.publication_set_id=sid),status='PUBLISHED' WHERE publication_set_id=sid;
 INSERT INTO ouf_sem.audit_event
 SELECT gen_random_uuid(),'SEMANTIC_PUBLISHED',actor,'REVISION',r::text,correlation,
  jsonb_strip_nulls(jsonb_build_object('publicationSetId',sid,'reviewBatchId',batch)),transaction_timestamp() FROM unnest(ids) r;
 RETURN sid;
END $$;

CREATE OR REPLACE FUNCTION ouf_sem.publish_revision(
 p_revision uuid,p_decision uuid,p_key text,p_request_hash char(64),p_actor text,p_correlation text)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE v_art uuid; v_set uuid; v_claim ouf_sem.publish_claim;
 v_inserted int; v_approved char(64);
BEGIN
 INSERT INTO ouf_sem.publish_claim(idempotency_key,request_hash,revision_id,decision_id)
 VALUES(p_key,p_request_hash,p_revision,p_decision) ON CONFLICT(idempotency_key) DO NOTHING;
 GET DIAGNOSTICS v_inserted=ROW_COUNT;
 IF v_inserted=0 THEN
  SELECT * INTO STRICT v_claim FROM ouf_sem.publish_claim WHERE idempotency_key=p_key FOR UPDATE;
  IF v_claim.revision_id IS NULL OR v_claim.decision_id IS NULL OR v_claim.publication_set_id IS NULL THEN
   RAISE EXCEPTION USING ERRCODE='P1502',MESSAGE='PUBLICATION_RECONCILIATION_REQUIRED';
  END IF;
  IF (v_claim.revision_id,v_claim.decision_id,v_claim.request_hash)
     IS DISTINCT FROM (p_revision,p_decision,p_request_hash) THEN
   RAISE EXCEPTION USING ERRCODE='P1501',MESSAGE='PUBLICATION_IDEMPOTENCY_CONFLICT';
  END IF;
  RETURN v_claim.publication_set_id;
 END IF;
 PERFORM 1 FROM ouf_sem.artifact_revision WHERE revision_id=p_revision FOR UPDATE;
 SELECT d.target_content_hash INTO STRICT v_approved
 FROM ouf_sem.approval_decision d JOIN ouf_sem.approval_challenge c USING(challenge_id)
 WHERE d.decision_id=p_decision AND d.decision='APPROVED' AND c.status='APPROVED'
   AND c.revision_id=p_revision AND c.target_content_hash=d.target_content_hash AND c.expires_at>=d.decided_at FOR SHARE OF d,c;
 IF v_approved<>p_request_hash THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='APPROVAL_STALE'; END IF;

 SELECT artifact_id INTO STRICT v_art FROM ouf_sem.artifact_revision WHERE revision_id=p_revision
  AND lifecycle_status='UNDER_REVIEW' AND content_hash=p_request_hash;
 IF EXISTS(SELECT 1 FROM ouf_sem.semantic_dependency d LEFT JOIN ouf_sem.semantic_artifact a ON a.semantic_id=d.target_semantic_id WHERE d.source_revision_id=p_revision AND a.artifact_id IS NULL)
 THEN RAISE EXCEPTION USING ERRCODE='23503',MESSAGE='UNRESOLVED_DEPENDENCY'; END IF;

 v_set=ouf_sem.publish_approved_revisions(ARRAY[p_revision],p_actor,p_correlation,NULL);
 UPDATE ouf_sem.publish_claim SET publication_set_id=v_set WHERE idempotency_key=p_key;
 RETURN v_set;
END $$;

CREATE FUNCTION ouf_sem.submit_review_batch(bid uuid,prepared jsonb,ttl interval,actor text,correlation text)
RETURNS void LANGUAGE plpgsql AS $$
DECLARE deadline timestamptz:=clock_timestamp()+ttl; tail jsonb; rest uuid; fingerprint char(64);
BEGIN
 WITH moved AS (DELETE FROM ouf_sem.review_batch_item WHERE review_batch_id=bid AND revision_id IN (
    SELECT revision_id FROM ouf_sem.review_batch_item WHERE review_batch_id=bid ORDER BY added_at,revision_id OFFSET jsonb_array_length(prepared))
    RETURNING *)
 SELECT jsonb_agg(to_jsonb(moved)) INTO tail FROM moved;
 IF tail IS NOT NULL THEN rest:=gen_random_uuid(); END IF;

 WITH selected AS MATERIALIZED (
  SELECT (content->>'revision_id')::uuid revision_id,(content->>'challengeId')::uuid challenge_id,content
  FROM jsonb_array_elements(prepared) AS input(content)
 ), challenges AS (
  INSERT INTO ouf_sem.approval_challenge(challenge_id,revision_id,target_content_hash,status,expires_at,created_by_subject)
  SELECT s.challenge_id,s.revision_id,v.validated_content_hash,'OPEN',deadline,actor FROM selected s
  JOIN ouf_sem.review_batch_item i ON i.review_batch_id=bid AND i.revision_id=s.revision_id
  JOIN ouf_sem.validation_run v USING(validation_run_id)
  RETURNING challenge_id,revision_id
 )
 UPDATE ouf_sem.review_batch_item i SET position=(s.content->>'position')::int,challenge_id=c.challenge_id,submitted_content=s.content
 FROM selected s JOIN challenges c USING(revision_id) WHERE i.review_batch_id=bid AND i.revision_id=s.revision_id;

 UPDATE ouf_sem.artifact_revision r SET lifecycle_status='UNDER_REVIEW',content_hash=c.target_content_hash
 FROM ouf_sem.review_batch_item i JOIN ouf_sem.approval_challenge c USING(challenge_id)
 WHERE i.review_batch_id=bid AND r.revision_id=i.revision_id;
 SELECT encode(public.digest(convert_to(string_agg(i.position||':'||i.revision_id||':'||c.target_content_hash,'|' ORDER BY i.position),
    'UTF8'),'sha256'),'hex') INTO STRICT fingerprint
 FROM ouf_sem.review_batch_item i JOIN ouf_sem.approval_challenge c USING(challenge_id) WHERE i.review_batch_id=bid;
 UPDATE ouf_sem.review_batch SET state='UNDER_REVIEW',submitted_at=clock_timestamp(),submitted_by_subject=actor,
   content_hash=fingerprint,expires_at=deadline,remaining_batch_id=rest,remaining_count=jsonb_array_length(tail)
 WHERE review_batch_id=bid;
 IF rest IS NOT NULL THEN
  INSERT INTO ouf_sem.review_batch(review_batch_id,tenant_id,principal_id,context_ref)
  SELECT rest,tenant_id,principal_id,context_ref FROM ouf_sem.review_batch WHERE review_batch_id=bid;
  INSERT INTO ouf_sem.review_batch_item(review_batch_id,revision_id,artifact_id,added_at,expected_row_version,
   validation_run_id,request_id,supersedes_batch_id,supersedes_position)
  SELECT rest,revision_id,artifact_id,added_at,expected_row_version,validation_run_id,request_id,supersedes_batch_id,supersedes_position
  FROM jsonb_populate_recordset(NULL::ouf_sem.review_batch_item,tail);
 END IF;
 INSERT INTO ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,correlation_id,detail_json)
 SELECT gen_random_uuid(),'SEMANTIC_APPROVAL_CHALLENGE_CREATED',actor,'APPROVAL_CHALLENGE',i.challenge_id::text,correlation,
   jsonb_build_object('revisionId',i.revision_id,'reviewBatchId',bid,'contentHash',c.target_content_hash)
 FROM ouf_sem.review_batch_item i JOIN ouf_sem.approval_challenge c USING(challenge_id) WHERE i.review_batch_id=bid;
 INSERT INTO ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,correlation_id,detail_json)
 VALUES(gen_random_uuid(),'SEMANTIC_REVIEW_BATCH_SUBMITTED',actor,'REVIEW_BATCH',bid::text,correlation,jsonb_build_object('contentHash',fingerprint));
END $$;

CREATE FUNCTION ouf_sem.decide_review_batch(bid uuid,choices jsonb,request_hash text,actor text,auth text,correlation text)
RETURNS boolean LANGUAGE plpgsql AS $$
DECLARE instant timestamptz; approved uuid[]; sid uuid;
BEGIN
 IF choices @> '[{"decision":"APPROVED"}]'::jsonb THEN PERFORM ouf_sem.lock_publication(); END IF;
 instant:=clock_timestamp();
 IF NOT EXISTS(SELECT FROM ouf_sem.review_batch WHERE review_batch_id=bid AND state='UNDER_REVIEW' AND expires_at>instant)
 THEN RETURN false; END IF;
 WITH answers AS (
   SELECT i.challenge_id,i.revision_id,x.decision FROM jsonb_to_recordset(choices) AS x(position int,decision text)
   JOIN ouf_sem.review_batch_item i USING(position) WHERE i.review_batch_id=bid
 ), changed AS (
   UPDATE ouf_sem.approval_challenge c SET status=CASE a.decision WHEN 'APPROVED' THEN 'APPROVED' ELSE 'REJECTED' END
   FROM answers a WHERE c.challenge_id=a.challenge_id AND c.status='OPEN'
   RETURNING c.challenge_id,c.target_content_hash,c.status
 ), evidence AS (
   INSERT INTO ouf_sem.approval_decision(decision_id,challenge_id,decision,target_content_hash,decided_by_subject,
     actor_type,authorization_context_ref,decided_at)
   SELECT gen_random_uuid(),challenge_id,status,target_content_hash,actor,'HUMAN',auth,instant FROM changed
   RETURNING challenge_id,decision_id
 )
 INSERT INTO ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,correlation_id,detail_json)
 SELECT gen_random_uuid(),'SEMANTIC_'||a.decision,actor,'APPROVAL_CHALLENGE',a.challenge_id::text,correlation,
   jsonb_build_object('reviewBatchId',bid,'revisionId',a.revision_id,'decisionId',e.decision_id,'authorizationDecisionRef',auth)
 FROM evidence e JOIN answers a USING(challenge_id);

 UPDATE ouf_sem.artifact_revision r SET lifecycle_status='DRAFT',row_version=r.row_version+1
 FROM jsonb_to_recordset(choices) AS x(position int,decision text) JOIN ouf_sem.review_batch_item i USING(position)
 WHERE i.review_batch_id=bid AND x.decision<>'APPROVED' AND i.revision_id=r.revision_id;
 SELECT array_agg(i.revision_id ORDER BY i.revision_id) INTO approved
 FROM jsonb_to_recordset(choices) AS x(position int,decision text) JOIN ouf_sem.review_batch_item i USING(position)
 WHERE i.review_batch_id=bid AND x.decision='APPROVED';
 IF approved IS NOT NULL THEN sid:=ouf_sem.publish_approved_revisions(approved,actor,correlation,bid); END IF;
 UPDATE ouf_sem.review_batch_item i SET live=false,outcome=x.decision,comment=x.comment,
  publication_set_id=CASE WHEN x.decision='APPROVED' THEN sid END
 FROM jsonb_to_recordset(choices) AS x(position int,decision text,comment text)
 WHERE i.review_batch_id=bid AND i.position=x.position;
 UPDATE ouf_sem.review_batch SET state='DECIDED',decision_request_hash=request_hash,decided_at=instant,
  decided_by_subject=actor,publication_set_id=sid WHERE review_batch_id=bid;
 RETURN true;
END $$;

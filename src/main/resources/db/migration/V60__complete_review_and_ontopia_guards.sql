-- V26 freezes every non-decision field when COLLECTING ends. Preserve the five-argument ABI.
ALTER TABLE ouf_sem.review_batch ADD COLUMN require_complete boolean NOT NULL DEFAULT false,
  ADD CHECK (NOT require_complete OR (state IN ('UNDER_REVIEW','EXPIRED','DECIDED') AND remaining_batch_id IS NULL));

CREATE FUNCTION ouf_sem.require_unitary_decision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF (SELECT count(DISTINCT outcome) FROM ouf_sem.review_batch_item
     WHERE review_batch_id=NEW.review_batch_id) <> 1 THEN
   RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='SEM_REVIEW_BATCH_UNITARY_DECISION_REQUIRED';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER review_batch_unitary BEFORE UPDATE ON ouf_sem.review_batch
 FOR EACH ROW WHEN (NEW.require_complete AND NEW.state='DECIDED')
 EXECUTE FUNCTION ouf_sem.require_unitary_decision();

CREATE FUNCTION ouf_sem.submit_review_batch(bid uuid,prepared jsonb,ttl interval,actor text,correlation text,complete_group boolean)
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
 UPDATE ouf_sem.review_batch SET state='UNDER_REVIEW',require_complete=complete_group,submitted_at=clock_timestamp(),submitted_by_subject=actor,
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

-- Bind the selected file even when an unchanged revision moves to another file.
ALTER TABLE ouf_sem.ontopia_result
  ADD COLUMN source_path text, ADD COLUMN source_hash text,
  ADD COLUMN source_set_id uuid REFERENCES ouf_sem.ontopia_release(publication_set_id),
  DROP CONSTRAINT ontopia_result_outcome_check,
  ADD CHECK (outcome IN ('ADDED','CHANGED','UNCHANGED','RETAINED','RETIRED','EXCLUDED','CONFLICT')),
  ADD CHECK (outcome <> 'RETAINED' OR
    (reason IS NOT NULL AND revision_id IS NOT NULL AND previous_revision IS NOT NULL AND revision_id=previous_revision));
CREATE INDEX ontopia_retained ON ouf_sem.ontopia_result(publication_set_id,revision_id)
  WHERE outcome='RETAINED';

-- Extend the V46 public reason allowlist. V58 retained this table constraint.
DO $$
DECLARE reason_check name;
BEGIN
  SELECT conname INTO STRICT reason_check FROM pg_constraint
   WHERE conrelid='ouf_sem.ontopia_publication_attempt'::regclass
     AND contype='c' AND pg_get_constraintdef(oid) LIKE '%ONTOPIA_REJECTED%';
  EXECUTE format('ALTER TABLE ouf_sem.ontopia_publication_attempt DROP CONSTRAINT %I', reason_check);
END $$;
ALTER TABLE ouf_sem.ontopia_publication_attempt
  ADD CONSTRAINT ontopia_publication_reason CHECK (
    (state <> 'BLOCKED' OR rejected_pin IS NOT NULL) AND
    rejected_pin IN ('ONTOPIA_SCOPE_CHANGED','ONTOPIA_SUPERSEDED','ONTOPIA_EMPTY_SCOPE',
      'ONTOPIA_NOT_VERIFIED','ONTOPIA_PIN_CHANGED','ONTOPIA_AMBIGUOUS_IDENTITY','ONTOPIA_REJECTED',
      'ONTOPIA_REMOVAL_UNPROVEN','ONTOPIA_ABNORMAL_LOSS'));

-- Retention probes have a lease (asked_at) and a separate, owner-supplied minimum delay.
ALTER TABLE ouf_sem.codelist_upload ADD COLUMN ask_not_before timestamptz;
ALTER TABLE ouf_sem.codelist_session ADD COLUMN ask_not_before timestamptz;

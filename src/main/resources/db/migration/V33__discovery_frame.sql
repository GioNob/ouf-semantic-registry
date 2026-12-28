-- One installation-wide fence. The legacy image can still use the V28 ABI.
CREATE TABLE ouf_sem.discovery_frame (
 singleton boolean PRIMARY KEY DEFAULT true CHECK(singleton),
 generation bigint NOT NULL DEFAULT 0,
 configuration_digest text NOT NULL CHECK(configuration_digest ~ '^[0-9a-f]{64}$' OR configuration_digest='LEGACY'),
 state text NOT NULL DEFAULT 'ACTIVE' CHECK(state IN ('ACTIVE','DRAINING','DRAINED','DRAIN_FAILED')),
 deadline timestamptz,
 urgent boolean NOT NULL DEFAULT false,
 CHECK((state='ACTIVE')=(deadline IS NULL))
);

CREATE TABLE ouf_sem.discovery_frame_event (
 generation bigint NOT NULL, action text NOT NULL, decision_ref text NOT NULL CHECK(length(btrim(decision_ref)) BETWEEN 1 AND 512),
 actor text NOT NULL DEFAULT session_user, recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 deadline timestamptz, configuration_digest text, PRIMARY KEY(generation,action)
);
CREATE TRIGGER discovery_frame_history BEFORE UPDATE OR DELETE ON ouf_sem.discovery_frame_event
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.enforce_immutable();

-- A process crash can leave a marker. Time alone never proves that a worker stopped.
CREATE TABLE ouf_sem.discovery_execution (
 execution_id uuid PRIMARY KEY, request_id uuid NOT NULL REFERENCES ouf_sem.discovery_request,
 worker_generation bigint NOT NULL, frame_generation bigint NOT NULL,
 started_at timestamptz NOT NULL DEFAULT clock_timestamp(), stopped_by_decision text
);
CREATE TABLE ouf_sem.discovery_terminal_evidence (
 request_id uuid PRIMARY KEY REFERENCES ouf_sem.discovery_request,
 frame_generation bigint NOT NULL, incident_id uuid NOT NULL REFERENCES ouf_sem.discovery_incident,
 state text NOT NULL, recovery_state text NOT NULL, worker_generation bigint NOT NULL,
 attempt_count integer NOT NULL, budget_deadline timestamptz, last_error_code text,
 recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TRIGGER discovery_terminal_history BEFORE UPDATE OR DELETE ON ouf_sem.discovery_terminal_evidence
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.enforce_immutable();

-- Also serialize the predecessor's insert with the producer freeze.
CREATE FUNCTION ouf_sem.guard_discovery_insert() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE f ouf_sem.discovery_frame;
BEGIN
 SELECT * INTO f FROM ouf_sem.discovery_frame FOR SHARE;
 IF NOT FOUND OR f.state<>'ACTIVE' OR
    (CASE WHEN f.configuration_digest='LEGACY' THEN
      NEW.provider_policy ?| ARRAY['frameDigest','frameGeneration']
    ELSE
      (NEW.provider_policy->>'frameDigest',NEW.provider_policy->>'frameGeneration')
        IS DISTINCT FROM (f.configuration_digest,f.generation::text)
    END) THEN
   RAISE EXCEPTION 'SEM_DISCOVERY_FRAME_NOT_DRAINED';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER discovery_producer_gate BEFORE INSERT ON ouf_sem.discovery_request
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.guard_discovery_insert();

-- #85 has no frame identity. Its sweeper, claim and HUMAN command all
-- require the same positive proof, held until their own transaction commits.
CREATE FUNCTION ouf_sem.active_legacy_discovery_generation() RETURNS bigint LANGUAGE sql VOLATILE AS $$
 SELECT generation FROM ouf_sem.discovery_frame
 WHERE state='ACTIVE' AND configuration_digest='LEGACY' FOR SHARE
$$;

-- #85 runs this sweep in a separate transaction before attempting a claim.
-- V33 checks deferred evidence under the dependency lock and uses the scoped
-- overload only for proven exhaustion.
CREATE OR REPLACE FUNCTION ouf_sem.expire_discovery_dependency()
RETURNS void LANGUAGE plpgsql AS $$
DECLARE d ouf_sem.discovery_dependency; now_at timestamptz;
BEGIN
 IF ouf_sem.active_legacy_discovery_generation() IS NULL THEN RETURN; END IF;
 now_at=clock_timestamp();
 SELECT * INTO d FROM ouf_sem.discovery_dependency
 WHERE state IN ('ACTIVE','RETRY_WAIT') AND budget_deadline<=now_at AND (busy_until IS NULL OR busy_until<=now_at)
 ORDER BY budget_deadline,dependency_id FOR UPDATE SKIP LOCKED LIMIT 1;
 IF FOUND THEN PERFORM ouf_sem.exhaust_discovery_dependency(d,NULL); END IF;
END $$;

-- One V28 transition for both callers. Fence even an idempotent replay before
-- looking up the incident, then keep the frame locked through session creation.
CREATE FUNCTION ouf_sem.resume_discovery_dependency(p_incident uuid,p_expected_generation bigint,
 p_actor text,p_tenant text,p_issuer text,p_decision text,p_reason text,p_budget_seconds bigint,p_attempt_limit integer,
 p_frame_digest text,p_frame_generation bigint)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE
 d ouf_sem.discovery_dependency;
 i ouf_sem.discovery_incident;
 existing ouf_sem.discovery_recovery_session;
 new_session uuid:=gen_random_uuid();
 now_at timestamptz;
BEGIN
 PERFORM FROM ouf_sem.discovery_frame
 WHERE state='ACTIVE' AND configuration_digest=p_frame_digest AND generation=p_frame_generation FOR SHARE;
 IF NOT FOUND THEN RETURN NULL; END IF;
 IF p_actor IS NULL OR p_tenant IS NULL OR p_issuer IS NULL OR p_decision IS NULL
 OR p_reason IS NULL OR length(btrim(p_reason)) NOT BETWEEN 1 AND 512
 OR p_budget_seconds IS NULL OR p_budget_seconds NOT BETWEEN 1 AND 86400
 OR p_attempt_limit IS NULL OR p_attempt_limit NOT BETWEEN 1 AND 128 THEN
  RAISE EXCEPTION 'DISCOVERY_RECOVERY_DECISION_INVALID';
 END IF;
 SELECT * INTO i FROM ouf_sem.discovery_incident WHERE incident_id=p_incident;
 IF NOT FOUND THEN RETURN NULL; END IF;
 SELECT * INTO d FROM ouf_sem.discovery_dependency
 WHERE scope_subject=i.scope_subject AND provider_id=i.provider_id FOR UPDATE;
 SELECT * INTO existing FROM ouf_sem.discovery_recovery_session
 WHERE incident_id=p_incident AND expected_generation=p_expected_generation;
 IF FOUND THEN
  IF (existing.actor_subject,existing.actor_tenant,existing.actor_issuer,existing.reason)
     IS NOT DISTINCT FROM (p_actor,p_tenant,p_issuer,p_reason)
  THEN RETURN existing.session_id; END IF;
  RETURN NULL;
 END IF;
 SELECT * INTO STRICT i FROM ouf_sem.discovery_incident WHERE incident_id=p_incident;
 now_at=clock_timestamp();
 IF i.state<>'OPEN' OR d.generation IS DISTINCT FROM p_expected_generation OR d.incident_id IS DISTINCT FROM p_incident
 OR d.busy_until>now_at OR greatest(d.retry_not_before,d.next_attempt_at)>now_at
 OR NOT ouf_sem.discovery_operator_recoverable(d.state,i.code) THEN RETURN NULL; END IF;
 INSERT INTO ouf_sem.discovery_recovery_session(incident_id,expected_generation,session_id,request_id,
  actor_subject,actor_tenant,actor_issuer,decision_ref,reason,granted_at,previous_attempts,previous_code,previous_deadline,
  cumulative_attempts,budget_seconds,attempt_limit)
 VALUES(p_incident,p_expected_generation,new_session,(
  SELECT request_id FROM ouf_sem.discovery_attempt WHERE scope_subject=d.scope_subject AND provider_id=d.provider_id
  AND generation=d.generation),p_actor,p_tenant,p_issuer,p_decision,p_reason,now_at,d.attempts,i.code,
  coalesce(d.budget_deadline,i.blocked_budget_deadline),d.cumulative_attempts,p_budget_seconds,p_attempt_limit);
 UPDATE ouf_sem.discovery_dependency SET generation=generation+1,state='HEALTHY',attempts=0,budget_deadline=NULL,
  recovery_budget_seconds=p_budget_seconds,recovery_attempt_limit=p_attempt_limit,
  next_attempt_at=NULL,retry_not_before=NULL,active_request=NULL,request_generation=NULL,busy_until=NULL
 WHERE scope_subject=d.scope_subject AND provider_id=d.provider_id;
 RETURN new_session;
END $$;

CREATE OR REPLACE FUNCTION ouf_sem.resume_discovery_dependency(p_incident uuid,p_expected_generation bigint,
 p_actor text,p_tenant text,p_issuer text,p_decision text,p_reason text,p_budget_seconds bigint,p_attempt_limit integer)
RETURNS uuid LANGUAGE sql AS $$
 SELECT ouf_sem.resume_discovery_dependency(p_incident,p_expected_generation,p_actor,p_tenant,p_issuer,
   p_decision,p_reason,p_budget_seconds,p_attempt_limit,'LEGACY',ouf_sem.active_legacy_discovery_generation())
$$;

CREATE OR REPLACE FUNCTION ouf_sem.claim_discovery_owner_job(p_providers text[],p_lease_seconds bigint,p_budget_seconds bigint,p_attempt_limit integer)
RETURNS SETOF ouf_sem.discovery_request LANGUAGE plpgsql AS $$
DECLARE job uuid;
BEGIN
 -- Both historical wrappers delegate here. Keep this lock through the sweep and claim.
 IF ouf_sem.active_legacy_discovery_generation() IS NULL THEN RETURN; END IF;
 UPDATE ouf_sem.discovery_request SET state='PENDING',recovery_state='PAUSED_EXHAUSTED',
   lease_until=NULL,worker_generation=worker_generation+1
 WHERE state IN ('PENDING','RUNNING') AND recovery_state IN ('ACTIVE','RETRY_WAIT')
 AND ((attempt_count>=coalesce(recovery_attempt_limit,p_attempt_limit) AND NOT (state='PENDING' AND recovery_state='RETRY_WAIT'
   AND last_error_code IS NOT DISTINCT FROM 'SEM_DISCOVERY_PROVIDER_SLOT_BUSY')) OR budget_deadline<=clock_timestamp())
 AND (state='PENDING' OR lease_until<=clock_timestamp());
 SELECT r.request_id INTO job FROM ouf_sem.discovery_request r
 WHERE r.recovery_state IN ('ACTIVE','RETRY_WAIT') AND r.next_attempt_at<=clock_timestamp()
 AND (r.state='PENDING' OR (r.state='RUNNING' AND r.lease_until<=clock_timestamp()))
 AND NOT EXISTS (SELECT FROM ouf_sem.discovery_provider_owner o
   JOIN ouf_sem.discovery_request owner ON owner.request_id=o.request_id
   WHERE o.scope_subject=r.created_by_subject AND o.provider_id=ANY(p_providers)
   AND o.request_id<>r.request_id AND owner.state IN ('RUNNING','PENDING')
   AND owner.recovery_state IN ('ACTIVE','RETRY_WAIT'))
 ORDER BY r.created_at,r.request_id FOR UPDATE OF r SKIP LOCKED LIMIT 1;
 IF job IS NULL THEN RETURN; END IF;
 RETURN QUERY UPDATE ouf_sem.discovery_request SET state='RUNNING',recovery_state='ACTIVE',
   attempt_count=attempt_count+CASE WHEN state='PENDING' AND recovery_state='RETRY_WAIT'
     AND last_error_code='SEM_DISCOVERY_PROVIDER_SLOT_BUSY' THEN 0 ELSE 1 END,
   worker_generation=worker_generation+1,
   budget_started_at=coalesce(budget_started_at,clock_timestamp()),
   recovery_attempt_limit=coalesce(recovery_attempt_limit,p_attempt_limit),
   budget_deadline=coalesce(budget_deadline,clock_timestamp()+make_interval(secs=>p_budget_seconds)),
   lease_until=least(coalesce(budget_deadline,clock_timestamp()+make_interval(secs=>p_budget_seconds)),clock_timestamp()+make_interval(secs=>p_lease_seconds))
 WHERE request_id=job RETURNING *;
END $$;

CREATE INDEX discovery_attempt_unfinished ON ouf_sem.discovery_attempt(request_id)
 WHERE completed_at IS NULL OR outcome IS NULL;
CREATE INDEX discovery_frame_pending ON ouf_sem.discovery_request(request_id)
 WHERE state IN ('PENDING','RUNNING') OR lease_until IS NOT NULL;

-- Proof applies only to the exact token verified by the reconciler.
ALTER TABLE ouf_sem.discovery_dependency ADD COLUMN deferred_generation bigint;

-- V28 charged even a sibling which it never visited. Prove a contiguous
-- suffix. The caller closing a verified parked token excludes only that token.
CREATE FUNCTION ouf_sem.discovery_only_deferred(d ouf_sem.discovery_dependency,skip_count integer,charged integer)
RETURNS boolean LANGUAGE sql STABLE AS $$
 SELECT d.incident_id IS NULL AND d.next_attempt_at IS NULL AND d.retry_not_before IS NULL
 AND NOT EXISTS(SELECT FROM ouf_sem.discovery_incident i
   WHERE i.scope_subject=d.scope_subject AND i.provider_id=d.provider_id AND i.state='OPEN')
 -- A new uncharged reservation extends the immediately preceding proof.
 -- Never reinterpret an older parked token's terminal code as a real read.
 AND ((skip_count=1 AND charged=0 AND d.budget_deadline IS NULL
       AND d.deferred_generation=d.generation-1)
   OR (d.attempts>=charged AND d.attempts-charged=(
   SELECT count(*) FROM ouf_sem.discovery_attempt a
   WHERE a.scope_subject=d.scope_subject AND a.provider_id=d.provider_id
     AND a.generation>d.generation-skip_count-d.attempts+charged AND a.generation<=d.generation-skip_count
     AND a.completed_at IS NOT NULL AND a.outcome='DEFERRED' AND a.code IS NULL AND a.incident_id IS NULL)))
$$;

-- #85 tests the count even with no deadline. Keep the old amounts intact at
-- handoff. Its first real charge starts the next episode just as V33 does.
CREATE FUNCTION ouf_sem.discovery_first_legacy_charge() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF OLD.deferred_generation=OLD.generation AND OLD.state='HEALTHY' AND OLD.budget_deadline IS NULL AND OLD.incident_id IS NULL AND OLD.attempts>0
    AND NEW.state='ACTIVE' AND NEW.generation=OLD.generation+1
    AND NEW.cumulative_attempts=OLD.cumulative_attempts+1 THEN
   NEW.attempts=1;
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER discovery_legacy_charge BEFORE UPDATE OF cumulative_attempts ON ouf_sem.discovery_dependency
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.discovery_first_legacy_charge();

CREATE FUNCTION ouf_sem.discovery_quiescent() RETURNS boolean LANGUAGE sql STABLE AS $$
 SELECT NOT EXISTS(SELECT FROM ouf_sem.discovery_request WHERE state IN ('PENDING','RUNNING') OR lease_until IS NOT NULL)
 AND NOT EXISTS(SELECT FROM ouf_sem.discovery_execution WHERE stopped_by_decision IS NULL)
 AND NOT EXISTS(SELECT FROM ouf_sem.discovery_provider_owner)
 AND NOT EXISTS(SELECT FROM ouf_sem.discovery_attempt WHERE completed_at IS NULL OR outcome IS NULL)
 AND NOT EXISTS(SELECT FROM ouf_sem.discovery_slot_waiter)
 AND NOT EXISTS(SELECT FROM ouf_sem.discovery_provider_slot WHERE outcome IN ('RESERVED','IN_FLIGHT','UNCERTAIN'))
 AND NOT EXISTS(SELECT FROM ouf_sem.discovery_dependency d
   WHERE active_request IS NOT NULL OR request_generation IS NOT NULL OR busy_until IS NOT NULL OR state='ACTIVE'
   OR (state='RETRY_WAIT' AND budget_deadline IS NOT NULL AND attempts>0 AND ouf_sem.discovery_only_deferred(d,0,0))
   OR (state='PAUSED_EXHAUSTED' AND NOT EXISTS(SELECT FROM ouf_sem.discovery_incident i
     WHERE i.incident_id=d.incident_id AND i.state='OPEN' AND i.scope_subject=d.scope_subject AND i.provider_id=d.provider_id)))
 AND NOT EXISTS(SELECT FROM ouf_sem.discovery_request r WHERE recovery_state='PAUSED_EXHAUSTED'
   AND (state<>'FAILED' OR completed_at IS NULL OR NOT EXISTS(
     SELECT FROM ouf_sem.discovery_terminal_evidence e WHERE e.request_id=r.request_id AND e.attempt_count=r.attempt_count)))
$$;

-- Never attach an upgraded worker to unresolved predecessor work.
-- A clean installation gets its non-null digest from the service before scheduling.
-- Until then both the trigger and the historical ABI fail closed.
INSERT INTO ouf_sem.discovery_frame(configuration_digest)
 SELECT 'LEGACY' WHERE NOT ouf_sem.discovery_quiescent();

-- Evaluate the wall clock on every observation, even if polling has stopped.
CREATE FUNCTION ouf_sem.discovery_frame_state(f ouf_sem.discovery_frame) RETURNS text LANGUAGE plpgsql VOLATILE AS $$
BEGIN
 IF f.state='DRAINING' AND f.deadline<=clock_timestamp() THEN RETURN 'DRAIN_FAILED'; END IF;
 IF f.state='DRAINED' AND NOT ouf_sem.discovery_quiescent() THEN RETURN 'DRAIN_FAILED'; END IF;
 RETURN f.state;
END $$;
CREATE VIEW ouf_sem.discovery_drain_status AS
 SELECT ouf_sem.discovery_frame_state(f) AS state,generation,deadline,urgent FROM ouf_sem.discovery_frame f;

-- Owner commands, never application HTTP writes. The timeout is supplied by the
-- release configuration. A duplicate or stale command cannot extend the window.
CREATE FUNCTION ouf_sem.begin_discovery_drain(expected bigint,max_seconds integer,decision text)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
 IF max_seconds IS NULL OR max_seconds<=0 THEN RAISE EXCEPTION 'SEM_DISCOVERY_DRAIN_TIMEOUT_INVALID'; END IF;
 UPDATE ouf_sem.discovery_frame SET state='DRAINING',deadline=clock_timestamp()+make_interval(secs=>max_seconds)
 WHERE generation=expected AND state='ACTIVE';
 IF NOT FOUND THEN RETURN false; END IF;
 INSERT INTO ouf_sem.discovery_frame_event(generation,action,decision_ref,deadline,configuration_digest)
 SELECT generation,'BEGIN',decision,deadline,configuration_digest FROM ouf_sem.discovery_frame;
 RETURN true;
END $$;

CREATE FUNCTION ouf_sem.authorize_discovery_return(expected bigint,stop_proof text)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
 UPDATE ouf_sem.discovery_frame SET state='DRAIN_FAILED',urgent=true
 WHERE generation=expected AND state IN ('DRAINING','DRAIN_FAILED') AND deadline<=clock_timestamp() AND NOT urgent;
 IF NOT FOUND THEN RETURN false; END IF;
 INSERT INTO ouf_sem.discovery_frame_event(generation,action,decision_ref) VALUES(expected,'URGENT',stop_proof);
 UPDATE ouf_sem.discovery_execution SET stopped_by_decision=stop_proof
 WHERE frame_generation=expected AND stopped_by_decision IS NULL;
 RETURN true;
END $$;

CREATE FUNCTION ouf_sem.activate_discovery_frame(expected bigint,target_digest text,decision text)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
 PERFORM FROM ouf_sem.discovery_frame WHERE generation=expected AND state='DRAINED' FOR UPDATE;
 IF NOT FOUND OR target_digest IS NULL OR NOT ouf_sem.discovery_quiescent() THEN RETURN false; END IF;
 INSERT INTO ouf_sem.discovery_frame_event(generation,action,decision_ref,configuration_digest)
 VALUES(expected,'ACTIVATE',decision,target_digest);
 IF target_digest='LEGACY' THEN
   UPDATE ouf_sem.discovery_dependency d SET state='HEALTHY'
   WHERE state='RETRY_WAIT' AND deferred_generation=generation AND budget_deadline IS NULL AND incident_id IS NULL
     AND next_attempt_at IS NULL AND retry_not_before IS NULL AND attempts>0
     AND EXISTS(SELECT FROM ouf_sem.discovery_attempt a
        WHERE (a.scope_subject,a.provider_id,a.generation)=(d.scope_subject,d.provider_id,d.generation)
          AND a.outcome='DEFERRED' AND a.completed_at IS NOT NULL AND a.incident_id IS NULL)
     AND NOT EXISTS(SELECT FROM ouf_sem.discovery_incident i
        WHERE i.scope_subject=d.scope_subject AND i.provider_id=d.provider_id AND i.state='OPEN');
 END IF;
 UPDATE ouf_sem.discovery_frame SET generation=generation+1,configuration_digest=target_digest,
   state='ACTIVE',deadline=NULL,urgent=false;
 RETURN true;
END $$;
REVOKE EXECUTE ON FUNCTION ouf_sem.begin_discovery_drain(bigint,integer,text),
 ouf_sem.authorize_discovery_return(bigint,text),ouf_sem.activate_discovery_frame(bigint,text,text) FROM PUBLIC;

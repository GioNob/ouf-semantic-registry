-- Historical worker versions and attempts are retained. A new image is no longer a recovery decision.
DROP FUNCTION ouf_sem.reserve_discovery_dependency(uuid,bigint,text);
DROP FUNCTION ouf_sem.reserve_discovery_dependency(uuid,bigint,text,text);
DROP FUNCTION ouf_sem.claim_discovery_version_probe(text,text[]);
DROP FUNCTION ouf_sem.discovery_probe_allowed(ouf_sem.discovery_dependency,text);
DROP FUNCTION ouf_sem.claim_discovery_job(text,integer);
DROP FUNCTION ouf_sem.finish_discovery_dependency(uuid,bigint,text,bigint,text,text,double precision);
DROP INDEX ouf_sem.discovery_one_probe_per_version;
DROP INDEX ouf_sem.discovery_blocked_probe_queue;
DROP INDEX ouf_sem.discovery_exhausted_probe_queue;

ALTER TABLE ouf_sem.discovery_request ADD COLUMN recovery_attempt_limit integer;
ALTER TABLE ouf_sem.discovery_dependency
 ADD COLUMN dependency_id uuid NOT NULL DEFAULT gen_random_uuid() UNIQUE,
 ADD COLUMN recovery_attempt_limit integer,
 ADD COLUMN recovery_budget_seconds bigint,
 ADD COLUMN retry_not_before timestamptz,
 ALTER COLUMN next_attempt_at DROP NOT NULL;
ALTER TABLE ouf_sem.discovery_incident ADD COLUMN blocked_budget_deadline timestamptz;
CREATE INDEX discovery_active_budget_deadline ON ouf_sem.discovery_dependency(budget_deadline)
 WHERE state IN ('ACTIVE','RETRY_WAIT');

-- A legacy block may have an in-flight image probe. Fence its completion and keep its evidence.
UPDATE ouf_sem.discovery_attempt a
 SET completed_at=clock_timestamp(),outcome='LEASE_EXPIRED',code='PROVIDER_RESULT_UNPROVEN'
 FROM ouf_sem.discovery_dependency d
 WHERE (a.scope_subject,a.provider_id,a.generation)=(d.scope_subject,d.provider_id,d.generation)
 AND d.state='BLOCKED' AND a.completed_at IS NULL;

INSERT INTO ouf_sem.discovery_incident(incident_id,scope_subject,provider_id,state,code,attempts)
 SELECT gen_random_uuid(),d.scope_subject,d.provider_id,'OPEN',coalesce(a.code,'PROVIDER_UNKNOWN'),d.attempts
 FROM ouf_sem.discovery_dependency d LEFT JOIN ouf_sem.discovery_attempt a USING(scope_subject,provider_id,generation)
 WHERE d.state IN ('BLOCKED','PAUSED_EXHAUSTED')
 ON CONFLICT(scope_subject,provider_id) WHERE state='OPEN' DO NOTHING;

UPDATE ouf_sem.discovery_incident i SET blocked_budget_deadline=d.budget_deadline
 FROM ouf_sem.discovery_dependency d
 WHERE (i.scope_subject,i.provider_id)=(d.scope_subject,d.provider_id) AND i.state='OPEN' AND d.state='BLOCKED';

UPDATE ouf_sem.discovery_dependency d SET
 incident_id=i.incident_id,next_attempt_at=NULL,
 retry_not_before=CASE WHEN d.state='PAUSED_EXHAUSTED' THEN d.next_attempt_at END,
 budget_deadline=CASE WHEN d.state='BLOCKED' THEN NULL ELSE d.budget_deadline END,
 busy_until=NULL,active_request=NULL,request_generation=NULL
 FROM ouf_sem.discovery_incident i
 WHERE (i.scope_subject,i.provider_id)=(d.scope_subject,d.provider_id)
 AND i.state='OPEN' AND d.state IN ('BLOCKED','PAUSED_EXHAUSTED');

CREATE TABLE ouf_sem.discovery_recovery_session (
 incident_id uuid NOT NULL REFERENCES ouf_sem.discovery_incident,
 expected_generation bigint NOT NULL,
 session_id uuid NOT NULL UNIQUE,
 request_id uuid REFERENCES ouf_sem.discovery_request,
 actor_subject text NOT NULL,
 actor_tenant text NOT NULL,
 actor_issuer text NOT NULL,
 decision_ref text NOT NULL,
 reason text NOT NULL,
 granted_at timestamptz NOT NULL,
 previous_attempts integer NOT NULL,
 previous_deadline timestamptz,
 cumulative_attempts bigint NOT NULL,
 budget_seconds bigint NOT NULL,
 attempt_limit integer NOT NULL,
 PRIMARY KEY(incident_id,expected_generation)
);
CREATE TRIGGER discovery_recovery_session_immutable BEFORE UPDATE OR DELETE ON ouf_sem.discovery_recovery_session
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.enforce_immutable();

CREATE FUNCTION ouf_sem.claim_discovery_job(p_worker text,p_lease_seconds bigint,p_budget_seconds bigint,p_attempt_limit integer)
RETURNS SETOF ouf_sem.discovery_request LANGUAGE plpgsql AS $$
DECLARE v_id uuid; now_at timestamptz:=clock_timestamp();
BEGIN
 IF p_worker IS NULL OR p_worker='' OR p_lease_seconds<=0 OR p_budget_seconds<=0 OR p_attempt_limit<=0 THEN
  RAISE EXCEPTION 'DISCOVERY_RECOVERY_POLICY_INVALID'; END IF;
 UPDATE ouf_sem.discovery_request SET state='PENDING',recovery_state='PAUSED_EXHAUSTED',
  lease_until=NULL,worker_generation=worker_generation+1
 WHERE state IN ('PENDING','RUNNING') AND recovery_state IN ('ACTIVE','RETRY_WAIT')
 AND (attempt_count>=coalesce(recovery_attempt_limit,p_attempt_limit) OR budget_deadline<=now_at)
 AND (state='PENDING' OR lease_until<=now_at);
 SELECT request_id INTO v_id FROM ouf_sem.discovery_request
 WHERE recovery_state IN ('ACTIVE','RETRY_WAIT') AND next_attempt_at<=now_at
 AND attempt_count<coalesce(recovery_attempt_limit,p_attempt_limit)
 AND (budget_deadline IS NULL OR budget_deadline>now_at)
 AND (state='PENDING' OR (state='RUNNING' AND lease_until<=now_at))
 ORDER BY created_at,request_id FOR UPDATE SKIP LOCKED LIMIT 1;
 -- One expired dependency per claim/poll, including when its last job is already paused.
 PERFORM ouf_sem.expire_discovery_dependency();
 IF v_id IS NULL THEN RETURN; END IF;
 RETURN QUERY UPDATE ouf_sem.discovery_request SET state='RUNNING',recovery_state='ACTIVE',
 attempt_count=attempt_count+1,worker_generation=worker_generation+1,
 budget_started_at=coalesce(budget_started_at,clock_timestamp()),
 budget_deadline=coalesce(budget_deadline,clock_timestamp()+make_interval(secs=>p_budget_seconds)),
 recovery_attempt_limit=coalesce(recovery_attempt_limit,p_attempt_limit),
 lease_until=least(budget_deadline,clock_timestamp()+make_interval(secs=>least(p_lease_seconds,p_budget_seconds)))
 WHERE request_id=v_id RETURNING *;
END $$;

CREATE FUNCTION ouf_sem.open_discovery_incident(d ouf_sem.discovery_dependency,p_code text,p_version text)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE incident uuid;
BEGIN
 IF p_code IS NULL OR p_code !~ '^[A-Z][A-Z0-9_]{0,79}$' THEN RAISE EXCEPTION 'DISCOVERY_CODE_INVALID'; END IF;
 INSERT INTO ouf_sem.discovery_incident(incident_id,scope_subject,provider_id,state,code,attempts,opened_worker_version)
 VALUES(gen_random_uuid(),d.scope_subject,d.provider_id,'OPEN',p_code,d.attempts,p_version)
 ON CONFLICT(scope_subject,provider_id) WHERE state='OPEN' DO UPDATE
 SET last_seen_at=clock_timestamp(),code=excluded.code
 RETURNING incident_id INTO incident;
 RETURN incident;
END $$;

-- Callers hold the dependency row lock. Unproven attempts remain in the history.
CREATE FUNCTION ouf_sem.exhaust_discovery_dependency(d ouf_sem.discovery_dependency,p_version text)
RETURNS text LANGUAGE plpgsql AS $$
DECLARE cause text; incident uuid;
BEGIN
 SELECT code INTO cause FROM ouf_sem.discovery_incident WHERE incident_id=d.incident_id;
 cause=coalesce(cause,'PROVIDER_RESULT_UNPROVEN');
 incident=ouf_sem.open_discovery_incident(d,cause,p_version);
 UPDATE ouf_sem.discovery_attempt SET incident_id=incident,completed_at=coalesce(completed_at,clock_timestamp()),
  outcome=coalesce(outcome,'LEASE_EXPIRED'),code=coalesce(code,'PROVIDER_RESULT_UNPROVEN')
 WHERE scope_subject=d.scope_subject AND provider_id=d.provider_id AND generation=d.generation;
 UPDATE ouf_sem.discovery_dependency SET state='PAUSED_EXHAUSTED',incident_id=incident,next_attempt_at=NULL,
  busy_until=NULL,active_request=NULL,request_generation=NULL
 WHERE scope_subject=d.scope_subject AND provider_id=d.provider_id;
 RETURN cause;
END $$;

CREATE FUNCTION ouf_sem.expire_discovery_dependency()
RETURNS void LANGUAGE plpgsql AS $$
DECLARE d ouf_sem.discovery_dependency; now_at timestamptz:=clock_timestamp();
BEGIN
 SELECT * INTO d FROM ouf_sem.discovery_dependency
 WHERE state IN ('ACTIVE','RETRY_WAIT') AND budget_deadline<=now_at AND (busy_until IS NULL OR busy_until<=now_at)
 ORDER BY budget_deadline,dependency_id FOR UPDATE SKIP LOCKED LIMIT 1;
 IF FOUND THEN PERFORM ouf_sem.exhaust_discovery_dependency(d,NULL); END IF;
END $$;

CREATE FUNCTION ouf_sem.reserve_discovery_dependency(p_request uuid,p_generation bigint,p_provider text,p_version text,
 p_budget_seconds bigint,p_attempt_limit integer)
RETURNS jsonb LANGUAGE plpgsql AS $$
DECLARE
 r ouf_sem.discovery_request;
 d ouf_sem.discovery_dependency;
 now_at timestamptz;
 deadline timestamptz;
 cause text;
BEGIN
 SELECT * INTO r FROM ouf_sem.discovery_request WHERE request_id=p_request FOR UPDATE;
 IF NOT FOUND OR r.state<>'RUNNING' OR r.worker_generation IS DISTINCT FROM p_generation
 OR r.lease_until IS NULL OR r.budget_deadline IS NULL
 OR least(r.lease_until,r.budget_deadline)<=clock_timestamp() THEN RETURN jsonb_build_object('admitted',false,'state','STALE'); END IF;
 INSERT INTO ouf_sem.discovery_dependency(scope_subject,provider_id) VALUES(r.created_by_subject,p_provider) ON CONFLICT DO NOTHING;
 SELECT * INTO STRICT d FROM ouf_sem.discovery_dependency WHERE scope_subject=r.created_by_subject AND provider_id=p_provider FOR UPDATE;
 now_at=clock_timestamp();
 IF least(r.lease_until,r.budget_deadline)<=now_at THEN RETURN jsonb_build_object('admitted',false,'state','STALE'); END IF;
 IF d.state IN ('BLOCKED','PAUSED_EXHAUSTED') THEN
  SELECT code INTO cause FROM ouf_sem.discovery_incident WHERE incident_id=d.incident_id;
  RETURN jsonb_build_object('admitted',false,'state',d.state,'code',cause);
 END IF;
 IF d.busy_until>now_at THEN
  RETURN jsonb_build_object('admitted',false,'state','RETRY_WAIT','next',d.busy_until); END IF;
 IF d.state<>'HEALTHY' AND (d.attempts>=coalesce(d.recovery_attempt_limit,p_attempt_limit) OR d.budget_deadline<=now_at) THEN
  cause=ouf_sem.exhaust_discovery_dependency(d,p_version);
  RETURN jsonb_build_object('admitted',false,'state','PAUSED_EXHAUSTED','code',cause);
 END IF;
 IF d.next_attempt_at>now_at THEN
  RETURN jsonb_build_object('admitted',false,'state','RETRY_WAIT','next',d.next_attempt_at); END IF;
 UPDATE ouf_sem.discovery_attempt SET completed_at=now_at,outcome='LEASE_EXPIRED',code='PROVIDER_RESULT_UNPROVEN'
 WHERE scope_subject=d.scope_subject AND provider_id=p_provider AND generation=d.generation AND completed_at IS NULL;
 deadline=coalesce(d.budget_deadline,now_at+make_interval(secs=>coalesce(d.recovery_budget_seconds,p_budget_seconds)));
 UPDATE ouf_sem.discovery_dependency SET generation=generation+1,state='ACTIVE',attempts=attempts+1,
  cumulative_attempts=cumulative_attempts+1,budget_deadline=deadline,
  recovery_attempt_limit=coalesce(recovery_attempt_limit,p_attempt_limit),
  recovery_budget_seconds=coalesce(recovery_budget_seconds,p_budget_seconds),
  active_request=p_request,request_generation=p_generation,busy_until=least(r.lease_until,r.budget_deadline,deadline)
 WHERE scope_subject=d.scope_subject AND provider_id=p_provider RETURNING * INTO d;
 UPDATE ouf_sem.discovery_incident SET attempts=attempts+1 WHERE incident_id=d.incident_id;
 INSERT INTO ouf_sem.discovery_attempt(scope_subject,provider_id,generation,request_id,request_generation,incident_id,worker_version)
 VALUES(d.scope_subject,p_provider,d.generation,p_request,p_generation,d.incident_id,p_version);
 RETURN jsonb_build_object('admitted',true,'generation',d.generation);
END $$;

CREATE FUNCTION ouf_sem.finish_discovery_dependency(p_request uuid,p_generation bigint,p_provider text,p_token bigint,
 p_kind text,p_code text,p_retry_seconds bigint,p_steps bigint[],p_cap bigint,p_jitter double precision)
RETURNS jsonb LANGUAGE plpgsql AS $$
DECLARE
 r ouf_sem.discovery_request;
 d ouf_sem.discovery_dependency;
 now_at timestamptz;
 delay double precision;
 incident uuid;
 next_at timestamptz;
 retry_at timestamptz;
 next_state text;
BEGIN
 IF p_kind IS NULL OR p_kind NOT IN ('SUCCESS','TRANSIENT','BLOCKED','CANCELLED') OR p_retry_seconds<0 THEN
  RAISE EXCEPTION 'DISCOVERY_OUTCOME_INVALID'; END IF;
 SELECT * INTO r FROM ouf_sem.discovery_request WHERE request_id=p_request FOR UPDATE;
 IF NOT FOUND OR r.state<>'RUNNING' OR r.worker_generation IS DISTINCT FROM p_generation
 OR r.lease_until IS NULL OR r.budget_deadline IS NULL THEN RETURN NULL; END IF;
 SELECT * INTO d FROM ouf_sem.discovery_dependency WHERE scope_subject=r.created_by_subject AND provider_id=p_provider FOR UPDATE;
 now_at=clock_timestamp();
 IF NOT FOUND OR d.generation IS DISTINCT FROM p_token OR d.active_request IS DISTINCT FROM p_request
 OR d.request_generation IS DISTINCT FROM p_generation OR d.busy_until IS NULL
 OR least(r.lease_until,r.budget_deadline,d.busy_until)<=now_at THEN RETURN NULL; END IF;
 incident=d.incident_id;
 IF p_kind='SUCCESS' THEN
  next_state='HEALTHY';
  UPDATE ouf_sem.discovery_incident SET state='RESOLVED',resolved_at=now_at,last_seen_at=now_at WHERE incident_id=incident;
 ELSE
  IF p_kind<>'CANCELLED' THEN
   incident=ouf_sem.open_discovery_incident(d,p_code,(
    SELECT worker_version FROM ouf_sem.discovery_attempt
    WHERE scope_subject=d.scope_subject AND provider_id=p_provider AND generation=p_token));
  END IF;
  IF p_kind='BLOCKED' THEN
   next_state='BLOCKED';
   UPDATE ouf_sem.discovery_incident SET blocked_budget_deadline=d.budget_deadline WHERE incident_id=incident;
  ELSE
   delay=greatest(p_retry_seconds,least(p_cap,p_steps[least(d.attempts,cardinality(p_steps))]*(1+random()*p_jitter)));
   IF p_retry_seconds>0 THEN
    -- Keep even an unrepresentably distant Retry-After as a hold.
    retry_at=CASE WHEN p_retry_seconds>=extract(epoch from timestamptz '9999-12-31 23:59:59+00'-now_at)
                  THEN 'infinity'::timestamptz ELSE now_at+make_interval(secs=>p_retry_seconds) END;
   END IF;
   IF d.attempts>=d.recovery_attempt_limit OR delay>=extract(epoch from d.budget_deadline-now_at) THEN
    next_state='PAUSED_EXHAUSTED';
    IF incident IS NULL THEN incident=ouf_sem.open_discovery_incident(d,'PROVIDER_RESULT_UNPROVEN',NULL); END IF;
   ELSE
    next_state='RETRY_WAIT';
    next_at=now_at+make_interval(secs=>delay);
   END IF;
  END IF;
 END IF;
 UPDATE ouf_sem.discovery_dependency SET state=next_state,next_attempt_at=next_at,retry_not_before=retry_at,
  attempts=CASE WHEN p_kind='SUCCESS' THEN 0 ELSE attempts END,
  budget_deadline=CASE WHEN next_state IN ('HEALTHY','BLOCKED') THEN NULL ELSE budget_deadline END,
  recovery_attempt_limit=CASE WHEN p_kind='SUCCESS' THEN NULL ELSE recovery_attempt_limit END,
  recovery_budget_seconds=CASE WHEN p_kind='SUCCESS' THEN NULL ELSE recovery_budget_seconds END,
  incident_id=CASE WHEN p_kind='SUCCESS' THEN NULL ELSE incident END,
  busy_until=NULL,active_request=NULL,request_generation=NULL
 WHERE scope_subject=d.scope_subject AND provider_id=p_provider;
 UPDATE ouf_sem.discovery_attempt SET completed_at=now_at,outcome=p_kind,code=p_code,incident_id=incident
 WHERE scope_subject=d.scope_subject AND provider_id=p_provider AND generation=p_token;
 RETURN jsonb_build_object('state',next_state,'next',next_at);
END $$;

-- The candidate publisher continues to own the success transaction and candidate retention.
CREATE FUNCTION ouf_sem.pause_discovery_job(p_request uuid,p_generation bigint,p_outcome text,p_code text,p_next timestamptz)
RETURNS boolean LANGUAGE plpgsql AS $$
DECLARE r ouf_sem.discovery_request; now_at timestamptz;
BEGIN
 SELECT * INTO r FROM ouf_sem.discovery_request WHERE request_id=p_request FOR UPDATE;
 now_at=clock_timestamp();
 IF NOT FOUND OR r.state<>'RUNNING' OR r.worker_generation IS DISTINCT FROM p_generation
 OR r.lease_until IS NULL OR r.budget_deadline IS NULL
 OR least(r.lease_until,r.budget_deadline)<=now_at THEN RETURN false; END IF;
 IF p_outcome IS NULL OR p_outcome NOT IN ('RETRY_WAIT','PAUSED_EXHAUSTED','BLOCKED','CANCELLED')
 OR (p_outcome='RETRY_WAIT' AND p_next IS NULL) THEN RAISE EXCEPTION 'DISCOVERY_OUTCOME_INVALID'; END IF;
 UPDATE ouf_sem.discovery_request SET
  state=CASE WHEN p_outcome='CANCELLED' THEN 'CANCELLED' WHEN p_outcome='BLOCKED' THEN 'FAILED' ELSE 'PENDING' END,
  recovery_state=CASE WHEN p_outcome='RETRY_WAIT' AND
   (r.attempt_count>=r.recovery_attempt_limit OR p_next>=r.budget_deadline) THEN 'PAUSED_EXHAUSTED' ELSE p_outcome END,
  next_attempt_at=coalesce(p_next,now_at),lease_until=NULL,last_error_code=p_code,
  completed_at=CASE WHEN p_outcome IN ('BLOCKED','CANCELLED') THEN now_at END
 WHERE request_id=p_request;
 RETURN true;
END $$;

-- Recovery is limited to evidenced retryable faults and remediable request/configuration errors.
CREATE FUNCTION ouf_sem.discovery_operator_recoverable(p_state text,p_code text)
RETURNS boolean LANGUAGE sql IMMUTABLE AS $$
 SELECT coalesce(
  (p_state='BLOCKED' AND p_code IN ('PROVIDER_HTTP_400','PROVIDER_REQUEST_REJECTED','SCHEMA_GOV_SPARQL_RESULT_INVALID',
   'GATEWAY_AUTH_CONFIGURATION_INVALID'))
  OR (p_state='PAUSED_EXHAUSTED' AND (p_code IN ('PROVIDER_TIMEOUT','PROVIDER_UNAVAILABLE','PROVIDER_RESULT_UNPROVEN',
   'PROVIDER_HTTP_408','PROVIDER_HTTP_429') OR
   (p_code ~ '^PROVIDER_HTTP_5[0-9]{2}$' AND p_code NOT IN ('PROVIDER_HTTP_501','PROVIDER_HTTP_505')))),false)
$$;

CREATE FUNCTION ouf_sem.resume_discovery_dependency(p_incident uuid,p_expected_generation bigint,
 p_actor text,p_tenant text,p_issuer text,p_decision text,p_reason text,p_budget_seconds bigint,p_attempt_limit integer)
RETURNS uuid LANGUAGE plpgsql AS $$
DECLARE
 d ouf_sem.discovery_dependency;
 i ouf_sem.discovery_incident;
 existing ouf_sem.discovery_recovery_session;
 new_session uuid:=gen_random_uuid();
 now_at timestamptz;
BEGIN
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
 OR d.busy_until>now_at OR d.retry_not_before>now_at
 OR NOT ouf_sem.discovery_operator_recoverable(d.state,i.code) THEN RETURN NULL; END IF;
 INSERT INTO ouf_sem.discovery_recovery_session(incident_id,expected_generation,session_id,request_id,
  actor_subject,actor_tenant,actor_issuer,decision_ref,reason,granted_at,previous_attempts,previous_deadline,
  cumulative_attempts,budget_seconds,attempt_limit)
 VALUES(p_incident,p_expected_generation,new_session,(
  SELECT request_id FROM ouf_sem.discovery_attempt WHERE scope_subject=d.scope_subject AND provider_id=d.provider_id
  AND generation=d.generation),p_actor,p_tenant,p_issuer,p_decision,p_reason,now_at,d.attempts,
  coalesce(d.budget_deadline,i.blocked_budget_deadline),d.cumulative_attempts,p_budget_seconds,p_attempt_limit);
 UPDATE ouf_sem.discovery_dependency SET generation=generation+1,state='HEALTHY',attempts=0,budget_deadline=NULL,
  recovery_budget_seconds=p_budget_seconds,recovery_attempt_limit=p_attempt_limit,
  next_attempt_at=NULL,retry_not_before=NULL,active_request=NULL,request_generation=NULL,busy_until=NULL
 WHERE scope_subject=d.scope_subject AND provider_id=d.provider_id;
 RETURN new_session;
END $$;

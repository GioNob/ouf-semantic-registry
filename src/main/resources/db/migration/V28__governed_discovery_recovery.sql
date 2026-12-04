-- V27 remains the owner of the provider slot protocol. Earlier clients use
-- the versioned compatibility profile below when they cannot supply a profile.
CREATE TABLE ouf_sem.discovery_compat_recovery_profile (
 singleton boolean PRIMARY KEY CHECK(singleton),
 budget_seconds bigint NOT NULL, attempt_limit integer NOT NULL,
 worker_lease_seconds bigint NOT NULL, backoff_steps bigint[] NOT NULL,
 backoff_cap bigint NOT NULL, jitter double precision NOT NULL
);
INSERT INTO ouf_sem.discovery_compat_recovery_profile
 VALUES(true,3600,128,120,ARRAY[5,15,60,300,900]::bigint[],900,0.2);

-- An image replacement is no longer an operator recovery decision.
CREATE OR REPLACE FUNCTION ouf_sem.discovery_probe_allowed(d ouf_sem.discovery_dependency,p_version text)
RETURNS boolean LANGUAGE sql STABLE AS $$ SELECT false $$;

CREATE OR REPLACE FUNCTION ouf_sem.claim_discovery_version_probe(p_version text,p_providers text[])
RETURNS SETOF ouf_sem.discovery_request LANGUAGE sql AS $$
 SELECT * FROM ouf_sem.discovery_request WHERE false
$$;

ALTER TABLE ouf_sem.discovery_request ADD COLUMN recovery_attempt_limit integer;
ALTER TABLE ouf_sem.discovery_dependency
 ADD COLUMN dependency_id uuid NOT NULL DEFAULT gen_random_uuid() UNIQUE,
 ADD COLUMN recovery_attempt_limit integer,
 ADD COLUMN recovery_budget_seconds bigint,
 ADD COLUMN retry_not_before timestamptz,
 ALTER COLUMN next_attempt_at DROP NOT NULL;
ALTER TABLE ouf_sem.discovery_incident ADD COLUMN blocked_budget_deadline timestamptz;

-- Preserve the pending cooldown of retryable episodes. Blocked and exhausted
-- episodes transfer it when their scheduling fields are retired below.
UPDATE ouf_sem.discovery_dependency d SET retry_not_before=d.next_attempt_at
 WHERE d.next_attempt_at>clock_timestamp() AND d.state IN ('ACTIVE','RETRY_WAIT');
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

-- A T2 slot can persist Retry-After before its BLOCKED probe records an outcome.
-- Carry that lower bound into the operator gate as we retire next_attempt_at.
UPDATE ouf_sem.discovery_dependency d SET
 incident_id=i.incident_id,next_attempt_at=NULL,
 retry_not_before=greatest(d.retry_not_before,CASE WHEN d.next_attempt_at>clock_timestamp() THEN d.next_attempt_at END),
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
 previous_code text NOT NULL,
 previous_deadline timestamptz,
 cumulative_attempts bigint NOT NULL,
 budget_seconds bigint NOT NULL,
 attempt_limit integer NOT NULL,
 PRIMARY KEY(incident_id,expected_generation)
);
CREATE TRIGGER discovery_recovery_session_immutable BEFORE UPDATE OR DELETE ON ouf_sem.discovery_recovery_session
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.enforce_immutable();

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
 SELECT a.code INTO cause FROM ouf_sem.discovery_attempt a
 WHERE (a.scope_subject,a.provider_id,a.generation)=(d.scope_subject,d.provider_id,d.generation)
   AND a.outcome='TRANSIENT';
 cause=coalesce(cause,'PROVIDER_RESULT_UNPROVEN');
 incident=ouf_sem.open_discovery_incident(d,cause,p_version);
 UPDATE ouf_sem.discovery_attempt SET incident_id=incident,completed_at=coalesce(completed_at,clock_timestamp()),
  outcome=coalesce(outcome,'LEASE_EXPIRED'),code=coalesce(code,'PROVIDER_RESULT_UNPROVEN')
 WHERE scope_subject=d.scope_subject AND provider_id=d.provider_id AND generation=d.generation;
 UPDATE ouf_sem.discovery_dependency SET state='PAUSED_EXHAUSTED',incident_id=incident,next_attempt_at=NULL,
  retry_not_before=greatest(retry_not_before,next_attempt_at),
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

-- Re-apply only a proven exhaustion after the worker rolls back partial admission.
CREATE FUNCTION ouf_sem.expire_discovery_dependency(p_scope text,p_provider text,p_limit integer)
RETURNS void LANGUAGE plpgsql AS $$
DECLARE d ouf_sem.discovery_dependency;
BEGIN
 SELECT * INTO d FROM ouf_sem.discovery_dependency
 WHERE scope_subject=p_scope AND provider_id=p_provider AND state IN ('ACTIVE','RETRY_WAIT')
 AND (attempts>=coalesce(recovery_attempt_limit,p_limit) OR budget_deadline<=clock_timestamp())
 AND (busy_until IS NULL OR busy_until<=clock_timestamp()) FOR UPDATE;
 IF FOUND THEN PERFORM ouf_sem.exhaust_discovery_dependency(d,NULL); END IF;
END $$;

CREATE FUNCTION ouf_sem.claim_discovery_owner_job(p_providers text[],p_lease_seconds bigint,p_budget_seconds bigint,p_attempt_limit integer)
RETURNS SETOF ouf_sem.discovery_request LANGUAGE plpgsql AS $$
DECLARE job uuid;
BEGIN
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

CREATE OR REPLACE FUNCTION ouf_sem.claim_discovery_owner_job(p_providers text[])
RETURNS SETOF ouf_sem.discovery_request LANGUAGE sql AS $$
 SELECT job.* FROM ouf_sem.discovery_compat_recovery_profile p
 CROSS JOIN LATERAL ouf_sem.claim_discovery_owner_job(p_providers,p.worker_lease_seconds,p.budget_seconds,p.attempt_limit) job
$$;

CREATE OR REPLACE FUNCTION ouf_sem.claim_discovery_job(p_worker text,p_lease_seconds integer)
RETURNS SETOF ouf_sem.discovery_request LANGUAGE plpgsql AS $$
BEGIN
 IF p_worker IS NULL OR p_worker='' OR p_lease_seconds NOT BETWEEN 1 AND 120 THEN
   RAISE EXCEPTION 'DISCOVERY_LEASE_INVALID';
 END IF;
 RETURN QUERY SELECT job.* FROM ouf_sem.discovery_compat_recovery_profile p
 CROSS JOIN LATERAL ouf_sem.claim_discovery_owner_job(ARRAY[]::text[],p_lease_seconds,p.budget_seconds,p.attempt_limit) job;
END $$;

CREATE OR REPLACE FUNCTION ouf_sem.bind_discovery_owner(p_job uuid,p_subject text,p_provider text)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
 INSERT INTO ouf_sem.discovery_provider_owner AS o VALUES(p_subject,p_provider,p_job)
 ON CONFLICT (scope_subject,provider_id) DO UPDATE SET request_id=excluded.request_id
 WHERE o.request_id=p_job OR EXISTS (
   SELECT FROM ouf_sem.discovery_request r WHERE r.request_id=o.request_id
   AND (r.state IN ('FAILED','CANCELLED','SUCCEEDED') OR r.recovery_state='PAUSED_EXHAUSTED'));
 IF NOT FOUND THEN RETURN false; END IF;
 -- A cancellation may arrive outside the worker. Once the old job is terminal
 -- its execution fence can expire immediately; its physical reservation survives.
 UPDATE ouf_sem.discovery_dependency d SET busy_until=clock_timestamp()
 FROM ouf_sem.discovery_request r WHERE d.scope_subject=p_subject AND d.provider_id=p_provider
 AND d.active_request=r.request_id AND r.state IN ('CANCELLED','FAILED','SUCCEEDED')
 AND d.busy_until>clock_timestamp();
 RETURN true;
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
 IF p_version IS NOT NULL AND p_version !~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$' THEN
  RAISE EXCEPTION 'DISCOVERY_WORKER_VERSION_INVALID';
 END IF;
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
 IF greatest(d.next_attempt_at,d.retry_not_before)>now_at THEN
  RETURN jsonb_build_object('admitted',false,'state','RETRY_WAIT',
   'next',CASE WHEN isfinite(greatest(d.next_attempt_at,d.retry_not_before))
               THEN greatest(d.next_attempt_at,d.retry_not_before) ELSE r.budget_deadline END);
 END IF;
 UPDATE ouf_sem.discovery_attempt SET completed_at=now_at,outcome='LEASE_EXPIRED',code='PROVIDER_RESULT_UNPROVEN'
 WHERE scope_subject=d.scope_subject AND provider_id=p_provider AND generation=d.generation AND completed_at IS NULL;
 deadline=coalesce(d.budget_deadline,now_at+make_interval(secs=>coalesce(d.recovery_budget_seconds,p_budget_seconds)));
 UPDATE ouf_sem.discovery_dependency SET generation=generation+1,state='ACTIVE',attempts=attempts+1,
  cumulative_attempts=cumulative_attempts+1,budget_deadline=deadline,
  recovery_attempt_limit=coalesce(recovery_attempt_limit,p_attempt_limit),
  recovery_budget_seconds=coalesce(recovery_budget_seconds,p_budget_seconds),
  next_attempt_at=NULL,retry_not_before=NULL,
  active_request=p_request,request_generation=p_generation,busy_until=least(r.lease_until,r.budget_deadline,deadline)
 WHERE scope_subject=d.scope_subject AND provider_id=p_provider RETURNING * INTO d;
 UPDATE ouf_sem.discovery_incident SET attempts=attempts+1 WHERE incident_id=d.incident_id;
 INSERT INTO ouf_sem.discovery_attempt(scope_subject,provider_id,generation,request_id,request_generation,incident_id,worker_version)
 VALUES(d.scope_subject,p_provider,d.generation,p_request,p_generation,d.incident_id,p_version);
 RETURN jsonb_build_object('admitted',true,'generation',d.generation);
END $$;


CREATE OR REPLACE FUNCTION ouf_sem.reserve_discovery_dependency(p_request uuid,p_generation bigint,p_provider text,p_version text)
RETURNS jsonb LANGUAGE sql AS $$
 SELECT ouf_sem.reserve_discovery_dependency(p_request,p_generation,p_provider,p_version,budget_seconds,attempt_limit)
 FROM ouf_sem.discovery_compat_recovery_profile
$$;

CREATE FUNCTION ouf_sem.reserve_owner_dependency(p_job uuid,p_worker bigint,p_provider text,p_version text,p_budget_seconds bigint,p_attempt_limit integer)
RETURNS jsonb LANGUAGE plpgsql AS $$
DECLARE token bigint;
BEGIN
 UPDATE ouf_sem.discovery_dependency d SET request_generation=p_worker,
   busy_until=least(r.lease_until,r.budget_deadline,d.budget_deadline)
 FROM ouf_sem.discovery_request r, ouf_sem.discovery_attempt a
 WHERE r.request_id=p_job AND r.worker_generation=p_worker AND r.state='RUNNING' AND r.recovery_state='ACTIVE'
 AND r.last_error_code='SEM_DISCOVERY_PROVIDER_SLOT_BUSY' AND r.created_by_subject=d.scope_subject
 AND d.provider_id=p_provider AND d.active_request=p_job AND d.request_generation=p_worker-1
 AND d.busy_until IS NULL AND coalesce(d.next_attempt_at<=clock_timestamp(),true)
 AND coalesce(d.retry_not_before<=clock_timestamp(),true)
 AND least(r.lease_until,r.budget_deadline,d.budget_deadline)>clock_timestamp()
 AND (a.scope_subject,a.provider_id,a.generation)=(d.scope_subject,d.provider_id,d.generation)
 AND a.request_id=p_job AND a.request_generation=d.request_generation AND a.completed_at IS NULL
 AND d.state='ACTIVE'
 RETURNING d.generation INTO token;
 IF FOUND THEN
   UPDATE ouf_sem.discovery_attempt SET request_generation=p_worker WHERE request_id=p_job
   AND provider_id=p_provider AND generation=token;
   RETURN jsonb_build_object('admitted',true,'generation',token);
 END IF;
 RETURN ouf_sem.reserve_discovery_dependency(p_job,p_worker,p_provider,p_version,p_budget_seconds,p_attempt_limit);
END $$;

CREATE OR REPLACE FUNCTION ouf_sem.reserve_owner_dependency(p_job uuid,p_worker bigint,p_provider text,p_version text)
RETURNS jsonb LANGUAGE sql AS $$
 SELECT ouf_sem.reserve_owner_dependency(p_job,p_worker,p_provider,p_version,budget_seconds,attempt_limit)
 FROM ouf_sem.discovery_compat_recovery_profile
$$;

CREATE FUNCTION ouf_sem.discovery_backoff(p_attempt integer,p_steps bigint[],p_cap bigint,p_jitter double precision)
RETURNS double precision LANGUAGE sql VOLATILE AS $$
 SELECT least(p_cap,p_steps[greatest(1,least(p_attempt,cardinality(p_steps)))]*(1+random()*p_jitter))
$$;

CREATE FUNCTION ouf_sem.discovery_retry_at(p_now timestamptz,p_seconds bigint)
RETURNS timestamptz LANGUAGE sql IMMUTABLE AS $$
 SELECT CASE WHEN p_seconds>=extract(epoch FROM timestamptz '9999-12-31 23:59:59+00'-p_now)
             THEN 'infinity'::timestamptz WHEN p_seconds>0 THEN p_now+make_interval(secs=>p_seconds) END
$$;

CREATE FUNCTION ouf_sem.finish_discovery_dependency(p_request uuid,p_generation bigint,p_provider text,p_token bigint,
 p_kind text,p_code text,p_retry_seconds bigint,p_steps bigint[],p_cap bigint,p_jitter double precision)
RETURNS jsonb LANGUAGE plpgsql AS $$
DECLARE
 r ouf_sem.discovery_request;
 d ouf_sem.discovery_dependency;
 now_at timestamptz;
 incident uuid;
 next_at timestamptz;
 retry_at timestamptz;
 next_state text;
BEGIN
 IF p_kind IS NULL OR p_kind NOT IN ('SUCCESS','TRANSIENT','BLOCKED','CANCELLED') OR p_retry_seconds IS NULL OR p_retry_seconds<0 THEN
  RAISE EXCEPTION 'DISCOVERY_OUTCOME_INVALID'; END IF;
 SELECT * INTO r FROM ouf_sem.discovery_request WHERE request_id=p_request FOR UPDATE;
 IF NOT FOUND OR r.state<>'RUNNING' OR r.worker_generation IS DISTINCT FROM p_generation
 OR r.lease_until IS NULL OR r.budget_deadline IS NULL THEN RETURN NULL; END IF;
 SELECT * INTO d FROM ouf_sem.discovery_dependency WHERE scope_subject=r.created_by_subject AND provider_id=p_provider FOR UPDATE;
 now_at=clock_timestamp();
 IF NOT FOUND OR d.generation IS DISTINCT FROM p_token OR d.active_request IS DISTINCT FROM p_request
 OR d.request_generation IS DISTINCT FROM p_generation OR d.busy_until IS NULL
 OR least(r.lease_until,r.budget_deadline,d.busy_until)<=now_at THEN RETURN NULL; END IF;
 IF p_code='PROVIDER_HTTP_400' THEN p_code='PROVIDER_REQUEST_REJECTED'; END IF;
 incident=d.incident_id;
 retry_at=greatest(d.retry_not_before,d.next_attempt_at);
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
   IF d.retry_not_before IS NULL THEN
    retry_at=greatest(retry_at,ouf_sem.discovery_retry_at(now_at,p_retry_seconds));
   END IF;
   next_at=greatest(retry_at,now_at+make_interval(secs=>ouf_sem.discovery_backoff(d.attempts,p_steps,p_cap,p_jitter)));
   IF d.attempts>=coalesce(d.recovery_attempt_limit,(SELECT attempt_limit FROM ouf_sem.discovery_compat_recovery_profile))
     OR next_at>=d.budget_deadline THEN
    next_state='PAUSED_EXHAUSTED';
    IF incident IS NULL THEN incident=ouf_sem.open_discovery_incident(d,'PROVIDER_RESULT_UNPROVEN',NULL); END IF;
   ELSE
    next_state='RETRY_WAIT';
   END IF;
  END IF;
 END IF;
 UPDATE ouf_sem.discovery_dependency SET state=next_state,next_attempt_at=CASE WHEN next_state='RETRY_WAIT' THEN next_at END,
  retry_not_before=CASE WHEN p_kind<>'SUCCESS' THEN retry_at END,
  attempts=CASE WHEN p_kind='SUCCESS' THEN 0 ELSE attempts END,
  budget_deadline=CASE WHEN next_state IN ('HEALTHY','BLOCKED') THEN NULL ELSE budget_deadline END,
  recovery_attempt_limit=CASE WHEN p_kind='SUCCESS' THEN NULL ELSE recovery_attempt_limit END,
  recovery_budget_seconds=CASE WHEN p_kind='SUCCESS' THEN NULL ELSE recovery_budget_seconds END,
  incident_id=CASE WHEN p_kind='SUCCESS' THEN NULL ELSE incident END,
  busy_until=NULL,active_request=NULL,request_generation=NULL
 WHERE scope_subject=d.scope_subject AND provider_id=p_provider;
 UPDATE ouf_sem.discovery_attempt SET completed_at=now_at,outcome=p_kind,code=p_code,incident_id=incident
 WHERE scope_subject=d.scope_subject AND provider_id=p_provider AND generation=p_token;
 RETURN jsonb_build_object('state',next_state,
  'next',CASE WHEN isfinite(next_at) THEN next_at WHEN next_state='PAUSED_EXHAUSTED' THEN r.budget_deadline END,
  'code',p_code);
END $$;

-- V24 and V27 completion signatures still share the same state transitions.
CREATE OR REPLACE FUNCTION ouf_sem.finish_discovery_dependency(p_request uuid,p_generation bigint,p_provider text,p_token bigint,
 p_kind text,p_code text,p_retry_seconds double precision)
RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
 IF p_retry_seconds IS NULL OR p_retry_seconds<0 OR p_retry_seconds IN ('Infinity'::float8,'NaN'::float8) THEN
  RAISE EXCEPTION 'DISCOVERY_OUTCOME_INVALID';
 END IF;
 RETURN (SELECT ouf_sem.finish_discovery_dependency(p_request,p_generation,p_provider,p_token,p_kind,p_code,
   ceil(p_retry_seconds)::bigint,backoff_steps,backoff_cap,jitter) IS NOT NULL
   FROM ouf_sem.discovery_compat_recovery_profile);
END $$;

CREATE OR REPLACE FUNCTION ouf_sem.finish_owner_dependency(p_job uuid,p_worker bigint,p_provider text,p_token bigint,
 p_kind text,p_code text,p_delay double precision)
RETURNS boolean LANGUAGE sql AS $$
 SELECT ouf_sem.finish_discovery_dependency(p_job,p_worker,p_provider,p_token,p_kind,p_code,p_delay)
$$;

CREATE FUNCTION ouf_sem.finish_owner_dependency(p_job uuid,p_worker bigint,p_provider text,p_token bigint,
 p_kind text,p_code text,p_delay bigint,p_steps bigint[],p_cap bigint,p_jitter double precision)
RETURNS jsonb LANGUAGE sql AS $$
 SELECT ouf_sem.finish_discovery_dependency(p_job,p_worker,p_provider,p_token,p_kind,p_code,p_delay,p_steps,p_cap,p_jitter)
$$;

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
   (r.attempt_count>=coalesce(r.recovery_attempt_limit,(SELECT attempt_limit FROM ouf_sem.discovery_compat_recovery_profile)) OR p_next>=r.budget_deadline) THEN 'PAUSED_EXHAUSTED' ELSE p_outcome END,
  next_attempt_at=coalesce(p_next,now_at),lease_until=NULL,last_error_code=p_code,
  completed_at=CASE WHEN p_outcome IN ('BLOCKED','CANCELLED') THEN now_at END
 WHERE request_id=p_request;
 RETURN true;
END $$;

CREATE OR REPLACE FUNCTION ouf_sem.finish_discovery_job(p_request uuid,p_generation bigint,p_outcome text,p_code text,p_candidates jsonb,p_next timestamptz DEFAULT NULL)
RETURNS boolean LANGUAGE plpgsql AS $$
DECLARE r ouf_sem.discovery_request; c jsonb; ontology bytea;
BEGIN
 SELECT * INTO r FROM ouf_sem.discovery_request WHERE request_id=p_request FOR UPDATE;
 IF NOT FOUND OR r.state<>'RUNNING' OR r.worker_generation<>p_generation OR r.lease_until<=clock_timestamp()
 OR r.budget_deadline<=clock_timestamp() THEN RETURN false; END IF;
 IF p_outcome IS NULL OR p_outcome NOT IN ('SUCCESS','RETRY_WAIT','PAUSED_EXHAUSTED','BLOCKED','CANCELLED') THEN RAISE EXCEPTION 'DISCOVERY_OUTCOME_INVALID'; END IF;
 IF p_outcome='SUCCESS' THEN
  IF p_candidates IS NULL OR jsonb_typeof(p_candidates)<>'array' OR jsonb_array_length(p_candidates)>256 THEN RAISE EXCEPTION 'DISCOVERY_CANDIDATES_INVALID'; END IF;
  FOR c IN SELECT value FROM jsonb_array_elements(p_candidates) LOOP
   ontology=decode(c->>'ontology','base64');
   INSERT INTO ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,canonical_uri,source_location,
     artifact_type,provider_trust,score,match_reasons,gaps,normalized_payload,content_hash,media_type,content_bytes,
     ontology_rdf,ontology_sha256,discovery_labels,expires_at)
   VALUES(gen_random_uuid(),p_request,c->>'provider',c->>'uri',c->>'source',c->>'type',c->>'trust',(c->>'score')::numeric,
     c->'reasons',c->'gaps','{}',c->>'hash',c->>'mediaType',decode(c->>'bytes','base64'),
     ontology,encode(sha256(ontology),'hex'),coalesce(c->'labels','{}'::jsonb),clock_timestamp()+interval '24 hours');
  END LOOP;
  -- Parsing/inserts/lock acquisition consume lease time too. Failure rolls back the whole set.
  IF r.lease_until<=clock_timestamp() OR r.budget_deadline<=clock_timestamp() THEN RAISE EXCEPTION 'DISCOVERY_PUBLICATION_LEASE_EXPIRED'; END IF;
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

-- Recovery is limited to evidenced retryable faults and remediable request/configuration errors.
CREATE FUNCTION ouf_sem.discovery_operator_recoverable(p_state text,p_code text)
RETURNS boolean LANGUAGE sql IMMUTABLE AS $$
 SELECT coalesce(
  (p_state IN ('BLOCKED','PAUSED_EXHAUSTED') AND p_code IN ('PROVIDER_HTTP_400','PROVIDER_REQUEST_REJECTED','SCHEMA_GOV_SPARQL_RESULT_INVALID',
   'GATEWAY_AUTH_CONFIGURATION_INVALID','PROVIDER_HTTP_506','PROVIDER_HTTP_511'))
  OR (p_state='PAUSED_EXHAUSTED' AND (p_code IN ('PROVIDER_TIMEOUT','PROVIDER_UNAVAILABLE','PROVIDER_RESULT_UNPROVEN',
   'PROVIDER_HTTP_408','PROVIDER_HTTP_429') OR
   p_code IN ('PROVIDER_HTTP_500','PROVIDER_HTTP_502','PROVIDER_HTTP_503','PROVIDER_HTTP_504'))),false)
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

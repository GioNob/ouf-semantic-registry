-- D-155 / D-174. V28 owns completion even for the current Java worker.
-- Legacy claim/reserve signatures still serve the active LEGACY frame.
CREATE FUNCTION ouf_sem.discovery_slow_read(code text) RETURNS boolean LANGUAGE sql IMMUTABLE AS $$
 SELECT code ~ '^PROVIDER_HTTP_5[0-9]{2}$' OR code IN ('PROVIDER_HTTP_408','PROVIDER_HTTP_425',
   'PROVIDER_HTTP_429','PROVIDER_TIMEOUT','PROVIDER_UNAVAILABLE','PROVIDER_TLS_UNPROVEN',
   'PROVIDER_RESULT_UNPROVEN','SPARQL_QUERY_BUDGET_EXHAUSTED')
$$;

CREATE OR REPLACE FUNCTION ouf_sem.pause_discovery_job(p_request uuid,p_generation bigint,p_outcome text,p_code text,p_next timestamptz)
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
 -- A window sets the pace only. Keep the original request, generation and any later provider hold.
 IF p_outcome='PAUSED_EXHAUSTED' OR (p_outcome='RETRY_WAIT' AND
    (r.attempt_count>=coalesce(r.recovery_attempt_limit,(SELECT attempt_limit FROM ouf_sem.discovery_compat_recovery_profile))
     OR p_next>=r.budget_deadline)) THEN
   p_outcome='RETRY_WAIT';
   p_next=greatest(p_next,now_at+interval '15 minutes');
 END IF;
 UPDATE ouf_sem.discovery_request SET
  state=CASE WHEN p_outcome='CANCELLED' THEN 'CANCELLED' WHEN p_outcome='BLOCKED' THEN 'FAILED' ELSE 'PENDING' END,
  recovery_state=p_outcome,
  next_attempt_at=coalesce(p_next,now_at),lease_until=NULL,last_error_code=p_code,
  completed_at=CASE WHEN p_outcome IN ('BLOCKED','CANCELLED') THEN now_at END
 WHERE request_id=p_request;
 RETURN true;
END $$;

CREATE OR REPLACE FUNCTION ouf_sem.claim_discovery_owner_job(p_providers text[],p_lease_seconds bigint,p_budget_seconds bigint,p_attempt_limit integer)
RETURNS SETOF ouf_sem.discovery_request LANGUAGE plpgsql AS $$
DECLARE job uuid;
BEGIN
 -- Both historical wrappers delegate here. Keep this lock through the claim.
 IF ouf_sem.active_legacy_discovery_generation() IS NULL THEN RETURN; END IF;
 SELECT r.request_id INTO job FROM ouf_sem.discovery_request r
 WHERE r.recovery_state IN ('ACTIVE','RETRY_WAIT','PAUSED_EXHAUSTED') AND r.next_attempt_at<=clock_timestamp()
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
   budget_deadline=CASE WHEN budget_deadline>clock_timestamp() THEN budget_deadline
     ELSE clock_timestamp()+make_interval(secs=>p_budget_seconds) END,
   lease_until=least(CASE WHEN budget_deadline>clock_timestamp() THEN budget_deadline END,
     clock_timestamp()+make_interval(secs=>least(p_lease_seconds,p_budget_seconds)))
 WHERE request_id=job RETURNING *;
END $$;

CREATE OR REPLACE FUNCTION ouf_sem.reserve_discovery_dependency(p_request uuid,p_generation bigint,p_provider text,p_version text,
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
 -- A legacy reader has no independent health probe. Retry the same read under a fresh token.
 IF d.state='PAUSED_EXHAUSTED' AND d.active_request IS NULL AND d.busy_until IS NULL AND EXISTS (
   SELECT FROM ouf_sem.discovery_incident i WHERE i.incident_id=d.incident_id AND i.state='OPEN'
    AND i.scope_subject=d.scope_subject AND i.provider_id=d.provider_id
    AND ouf_sem.discovery_slow_read(i.code)
    AND greatest(d.next_attempt_at,d.retry_not_before,i.last_seen_at+interval '15 minutes')<=now_at
 ) THEN
   d.state='RETRY_WAIT';
   d.budget_deadline=NULL;
 END IF;
 IF d.state IN ('BLOCKED','PAUSED_EXHAUSTED') THEN
  SELECT code INTO cause FROM ouf_sem.discovery_incident WHERE incident_id=d.incident_id;
  RETURN jsonb_build_object('admitted',false,'state',d.state,'code',cause);
 END IF;
 IF d.busy_until>now_at THEN
  RETURN jsonb_build_object('admitted',false,'state','RETRY_WAIT','next',d.busy_until); END IF;
 IF d.state<>'HEALTHY' AND d.budget_deadline IS NOT NULL AND (d.attempts>=coalesce(d.recovery_attempt_limit,p_attempt_limit) OR d.budget_deadline<=now_at) THEN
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

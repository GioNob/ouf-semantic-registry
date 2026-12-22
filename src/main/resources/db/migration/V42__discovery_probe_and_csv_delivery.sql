-- NULL means that no single route is proven, including incidents opened before V42.
alter table ouf_sem.discovery_incident add column failed_route text
  check (failed_route in ('search','fetch'));

-- A sealed body is immutable until ACK removes the checkpoint. Older callbacks
-- are classified from the authenticated body on the first disabled poll.
alter table ouf_sem.row_model_csv_checkpoint add column requires_codelist boolean not null default false;

-- Jobs and idle probes use the same V27 capacity lock, FIFO, profile and cells.
-- For probes the slot owner is the incident and the worker is the frame generation.
CREATE FUNCTION ouf_sem.acquire_discovery_slot(p_job uuid,p_worker bigint,p_provider text,p_token bigint,
 p_install text,p_logical text,p_version text,p_limit integer,p_seconds integer,p_reconcile integer,
 p_wait integer,p_id uuid,p_first boolean,p_probe boolean)
RETURNS TABLE(status text,remaining_ms bigint) LANGUAGE plpgsql AS $$
DECLARE c ouf_sem.discovery_provider_capacity; target ouf_sem.discovery_capacity_version;
 waiter ouf_sem.discovery_slot_waiter; chosen integer; head uuid; deadline timestamptz;
 started timestamptz:=clock_timestamp(); checked timestamptz; cutoff timestamptz;
 draining boolean;
BEGIN
 IF p_probe THEN
   SELECT d.retry_not_before INTO deadline FROM ouf_sem.discovery_dependency d
   WHERE d.incident_id=p_job AND d.provider_id=p_provider AND d.generation=p_token
     AND d.active_request IS NULL AND d.busy_until IS NULL AND d.retry_not_before>clock_timestamp()
   FOR UPDATE;
 ELSE
   deadline=ouf_sem.discovery_owner_deadline(p_job,p_worker,p_provider,p_token);
 END IF;
 IF deadline IS NULL THEN
   DELETE FROM ouf_sem.discovery_slot_waiter WHERE id=p_id AND request_id=p_job AND worker_generation=p_worker;
   RETURN QUERY SELECT 'STALE'::text,0::bigint; RETURN;
 END IF;
 INSERT INTO ouf_sem.discovery_provider_capacity(installation,logical_provider,adapter,profile_version)
 VALUES(p_install,p_logical,p_provider,p_version) ON CONFLICT DO NOTHING;
 SELECT * INTO c FROM ouf_sem.discovery_provider_capacity WHERE adapter=p_provider FOR UPDATE;
 IF deadline<=clock_timestamp() THEN RETURN QUERY SELECT 'STALE'::text,0::bigint; RETURN; END IF;
 IF NOT FOUND OR (c.installation,c.logical_provider) IS DISTINCT FROM (p_install,p_logical) THEN
   RETURN QUERY SELECT 'DRIFT'::text,0::bigint; RETURN;
 END IF;
 SELECT * INTO target FROM ouf_sem.discovery_capacity_version WHERE adapter=p_provider AND profile_version=p_version;
 IF NOT FOUND THEN
   INSERT INTO ouf_sem.discovery_capacity_version(adapter,profile_version,max_in_flight,slot_seconds,reconcile_seconds,wait_seconds)
   VALUES(p_provider,p_version,p_limit,p_seconds,p_reconcile,p_wait);
 ELSIF (target.max_in_flight,target.slot_seconds,target.reconcile_seconds,target.wait_seconds)
   IS DISTINCT FROM (p_limit,p_seconds,p_reconcile,p_wait) THEN
   RETURN QUERY SELECT 'DRIFT'::text,0::bigint; RETURN;
 END IF;
 SELECT * INTO STRICT target FROM ouf_sem.discovery_capacity_version WHERE adapter=p_provider
 ORDER BY revision DESC LIMIT 1;
 PERFORM ouf_sem.reconcile_discovery_slots(p_install,p_logical);
 draining=c.profile_version<>target.profile_version;
 IF draining AND NOT EXISTS (SELECT FROM ouf_sem.discovery_provider_slot WHERE installation=p_install
   AND logical_provider=p_logical AND outcome IN ('RESERVED','IN_FLIGHT','UNCERTAIN')) THEN
   UPDATE ouf_sem.discovery_provider_capacity SET profile_version=target.profile_version WHERE adapter=p_provider;
   draining=false;
 END IF;

 checked=clock_timestamp();
 IF deadline<=checked THEN RETURN QUERY SELECT 'STALE'::text,0::bigint; RETURN; END IF;
 DELETE FROM ouf_sem.discovery_slot_waiter w WHERE w.adapter=p_provider AND
   (w.wait_until<=checked OR NOT EXISTS (SELECT FROM ouf_sem.discovery_request r
     JOIN ouf_sem.discovery_dependency d ON d.scope_subject=r.created_by_subject AND d.provider_id=w.adapter
     WHERE r.request_id=w.request_id AND r.state='RUNNING' AND r.recovery_state='ACTIVE'
     AND r.worker_generation=w.worker_generation AND d.active_request=r.request_id
     AND d.request_generation=r.worker_generation AND d.generation=w.dependency_generation
     AND r.lease_until>checked AND d.busy_until>checked));
 SELECT * INTO waiter FROM ouf_sem.discovery_slot_waiter WHERE id=p_id AND request_id=p_job AND worker_generation=p_worker;
 IF NOT FOUND AND NOT p_first THEN RETURN QUERY SELECT 'TIMEOUT'::text,0::bigint; RETURN; END IF;
 started=coalesce(waiter.started_at,started);
 cutoff=least(waiter.wait_until,started+make_interval(secs=>target.wait_seconds),
   deadline-make_interval(secs=>target.slot_seconds));
 SELECT id INTO head FROM ouf_sem.discovery_slot_waiter WHERE adapter=p_provider ORDER BY ticket LIMIT 1;
 IF NOT draining AND (head IS NULL OR head=p_id) AND (p_first OR checked<cutoff) THEN
   SELECT n INTO chosen FROM generate_series(1,target.max_in_flight) n
   WHERE NOT EXISTS (SELECT FROM ouf_sem.discovery_provider_slot s WHERE s.installation=p_install
     AND s.logical_provider=p_logical AND s.cell=n AND s.outcome IN ('RESERVED','IN_FLIGHT','UNCERTAIN'))
   ORDER BY n LIMIT 1;
 END IF;
 checked=clock_timestamp();
 IF checked>=deadline THEN RETURN QUERY SELECT 'STALE'::text,0::bigint; RETURN; END IF;
 IF NOT p_first AND checked>=cutoff THEN chosen=NULL; END IF;
 IF chosen IS NULL THEN
   IF p_first THEN
     UPDATE ouf_sem.discovery_provider_capacity SET waits=waits+1 WHERE adapter=p_provider;
   END IF;
   -- Probes never enqueue ahead of a job or wait for a cell.
   IF p_probe THEN RETURN QUERY SELECT 'WAIT'::text,0::bigint; RETURN; END IF;
   IF cutoff<=clock_timestamp() THEN
     DELETE FROM ouf_sem.discovery_slot_waiter WHERE id=p_id;
     RETURN QUERY SELECT 'TIMEOUT'::text,0::bigint; RETURN;
   END IF;
   IF p_first THEN
     INSERT INTO ouf_sem.discovery_slot_waiter(id,adapter,request_id,worker_generation,dependency_generation,started_at,wait_until)
     VALUES(p_id,p_provider,p_job,p_worker,p_token,started,cutoff);
   ELSIF cutoff<waiter.wait_until THEN
     UPDATE ouf_sem.discovery_slot_waiter SET wait_until=cutoff WHERE id=p_id;
   END IF;
   RETURN QUERY SELECT 'WAIT'::text,greatest(0,floor(extract(epoch FROM cutoff-clock_timestamp())*1000)::bigint);
   RETURN;
 END IF;

 INSERT INTO ouf_sem.discovery_provider_slot(installation,logical_provider,cell,reservation,request_id,
   worker_generation,dependency_generation,expires_at,reconcile_at,outcome)
 VALUES(p_install,p_logical,chosen,p_id,p_job,p_worker,p_token,
   least(deadline,checked+make_interval(secs=>target.slot_seconds)),checked+make_interval(secs=>target.reconcile_seconds),'RESERVED')
 ON CONFLICT (installation,logical_provider,cell) DO UPDATE SET reservation=excluded.reservation,
   request_id=p_job,worker_generation=p_worker,dependency_generation=p_token,
   expires_at=excluded.expires_at,reconcile_at=excluded.reconcile_at,outcome='RESERVED',ended_at=NULL;
 DELETE FROM ouf_sem.discovery_slot_waiter WHERE id=p_id;
 UPDATE ouf_sem.discovery_provider_capacity SET acquisitions=acquisitions+1,
   acquisition_micros=acquisition_micros+greatest(0,extract(epoch FROM clock_timestamp()-started)*1000000)::bigint
 WHERE adapter=p_provider;
 RETURN QUERY SELECT 'ACQUIRED'::text,0::bigint;
END $$;

CREATE OR REPLACE FUNCTION ouf_sem.acquire_discovery_slot(p_job uuid,p_worker bigint,p_provider text,p_token bigint,
 p_install text,p_logical text,p_version text,p_limit integer,p_seconds integer,p_reconcile integer,
 p_wait integer,p_id uuid,p_first boolean)
RETURNS TABLE(status text,remaining_ms bigint) LANGUAGE sql AS $$
 SELECT * FROM ouf_sem.acquire_discovery_slot(p_job,p_worker,p_provider,p_token,p_install,p_logical,
   p_version,p_limit,p_seconds,p_reconcile,p_wait,p_id,p_first,false)
$$;

-- Keep probe counters separate from user requests. The aggregate includes both.
create table ouf_sem.discovery_probe_traffic (
  incident_id uuid references ouf_sem.discovery_incident on delete cascade,
  metric text, route text, origin text, amount bigint not null check(amount>0),
  primary key(incident_id,metric,route,origin)
);

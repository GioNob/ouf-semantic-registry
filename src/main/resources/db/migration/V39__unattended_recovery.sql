-- Additive. The predecessor ignores the new columns and does not depend on the index.
-- A suspended provider is asked again after each wait, also by the same image and for the same incident.
drop index ouf_sem.discovery_one_probe_per_version;
create index discovery_attempt_incident on ouf_sem.discovery_attempt(incident_id,worker_version)
 where version_probe or outcome='BLOCKED';

-- Why a notice waits and since when. next_at already holds the next attempt. Codes only, never a message.
alter table ouf_sem.row_model_catalog_outbox
  add column last_error text check (length(last_error) <= 128),
  add column failing_since timestamptz;
-- One row is one open incident: its creation is its start.
alter table ouf_sem.row_model_catalog_load
  add column failing_since timestamptz not null default now();

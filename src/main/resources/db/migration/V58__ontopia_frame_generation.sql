-- An authorized return appends a set. Keep all V45/V53 evidence and checksums intact.
alter table ouf_sem.ontopia_release
  drop constraint ontopia_release_manifest_sha256_admission_rules_key,
  add unique (manifest_sha256, admission_rules, frame_generation);

-- V46 has only the digest of tenant, pin, scope and rules. Carry outstanding
-- leases, counters and deadlines into the installed frame at upgrade.
alter table ouf_sem.ontopia_publication_attempt add column frame_generation bigint;
update ouf_sem.ontopia_publication_attempt
  set frame_generation = coalesce((select generation from ouf_sem.discovery_frame), 0),
      state = case when state='EXHAUSTED' then 'PAUSED' else state end;
alter table ouf_sem.ontopia_publication_attempt
  alter column frame_generation set not null,
  drop constraint ontopia_publication_attempt_pkey,
  drop constraint if exists row_model_catalog_load_state_check,
  drop constraint if exists ontopia_publication_attempt_state_check,
  add check (state in ('PAUSED','BUILDING','BLOCKED','SUPERSEDED')),
  add primary key (operation_id, frame_generation);

-- Only activation closes an outstanding generation. Keep the last reason and
-- counters, including when no replica of the outgoing configuration survives.
create function ouf_sem.close_ontopia_generation() returns trigger language plpgsql as $$
begin
  update ouf_sem.ontopia_publication_attempt set state='SUPERSEDED', token=null
    where frame_generation=old.generation;
  return new;
end $$;

create trigger ontopia_generation_closed after update of generation on ouf_sem.discovery_frame
  for each row when (new.generation > old.generation)
  execute function ouf_sem.close_ontopia_generation();

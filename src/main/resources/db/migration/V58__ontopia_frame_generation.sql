-- An authorized return appends a set. Keep all V45/V53 evidence and checksums intact.
alter table ouf_sem.ontopia_release
  drop constraint ontopia_release_manifest_sha256_admission_rules_key,
  add unique (manifest_sha256, admission_rules, frame_generation);

-- V46 has only the digest of tenant, pin, scope and rules. Carry outstanding
-- leases, counters and deadlines into the installed frame at upgrade.
alter table ouf_sem.ontopia_publication_attempt add column frame_generation bigint;
update ouf_sem.ontopia_publication_attempt
  set frame_generation = coalesce((select generation from ouf_sem.discovery_frame), 0);
alter table ouf_sem.ontopia_publication_attempt
  alter column frame_generation set not null,
  drop constraint ontopia_publication_attempt_pkey,
  add primary key (operation_id, frame_generation);

-- What a practice or an accepted model still cites is never deleted, everything else expires.
-- used_at: last contact, or last confirmation by the owner. asked_at: lease of the process asking the owner.
-- denied_at: since when the owner refuses to answer.
alter table ouf_sem.codelist_upload
  add column used_at timestamptz not null default now(), add column asked_at timestamptz, add column denied_at timestamptz;
alter table ouf_sem.codelist_session
  add column used_at timestamptz not null default now(), add column asked_at timestamptz, add column denied_at timestamptz;
alter table ouf_sem.codelist_index add column used_at timestamptz not null default now();
alter table ouf_sem.codelist_value_index add column used_at timestamptz not null default now();
alter table ouf_sem.codelist_v2_run add column used_at timestamptz not null default now();

-- Set before the model that cites the proof leaves for its owner, and never cleared.
alter table ouf_sem.codelist_receipt add column cited_at timestamptz;
-- Until now nobody recorded which models left: a proof that could be in one counts as cited.
update ouf_sem.codelist_receipt set cited_at=now() where candidate is not null;

create index codelist_session_idle on ouf_sem.codelist_session(tenant_id,used_at) where state='DONE';
create index codelist_receipt_attestation on ouf_sem.codelist_receipt(tenant_id,attestation) where attestation is not null;

-- The installation sets the limit of a file, the table only its technical ceiling.
alter table ouf_sem.row_model_csv_checkpoint
  drop constraint row_model_csv_checkpoint_byte_count_check,
  add constraint row_model_csv_checkpoint_byte_count_check check (byte_count between 0 and 1073741824);

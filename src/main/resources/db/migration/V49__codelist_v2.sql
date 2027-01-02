-- D-181. Only committed D-180 releases can own a generation. The run is also
-- the single durable incident and lease for the shared input and storage.
create table ouf_sem.codelist_v2_run (
  id uuid primary key default gen_random_uuid(),
  tenant_id text not null,
  generation text not null,
  publication_set_id uuid not null references ouf_sem.ontopia_release,
  profile_hash text not null,
  unique (tenant_id,generation),
  unique (tenant_id,publication_set_id),
  state text not null default 'PENDING' check (state in ('PENDING','BUILDING','PAUSED','BLOCKED','DONE')),
  attempts bigint not null default 0,
  started_at timestamptz not null default now(),
  next_at timestamptz not null default now(),
  token uuid,
  reason text check (reason in ('SOURCE_UNAVAILABLE','STORAGE_UNAVAILABLE','CLOSURE_INVALID',
    'ADMISSION_CHANGED','BUILD_FAILED','INTERRUPTED','PROFILE_CHANGED')),
  checkpoint_hash text,
  chunks integer check (chunks>=0),
  check ((state='BUILDING')=(token is not null)),
  check ((checkpoint_hash is null)=(chunks is null))
);

create table ouf_sem.codelist_v2_checkpoint (
  run_id uuid references ouf_sem.codelist_v2_run,
  ordinal integer check (ordinal>=0),
  content bytea not null,
  primary key (run_id,ordinal)
);

create table ouf_sem.codelist_v2_scheme (
  id uuid primary key default gen_random_uuid(),
  run_id uuid not null references ouf_sem.codelist_v2_run,
  scheme text not null,
  scheme_hash text not null check (scheme_hash=encode(sha256(convert_to(scheme,'UTF8')),'hex')),
  state text not null default 'BUILDING' check (state in ('BUILDING','READY','DEGRADED')),
  reason text check (reason in ('EMPTY','INVALID_PROJECTION','INCOMPLETE_LINK','LIMIT','INVALID_INTERVAL','INTEGRITY')),
  manifest bytea,
  index_hash text,
  check ((state='DEGRADED')=(reason is not null)),
  check ((state='READY' or coalesce(reason='INTEGRITY',false))=(manifest is not null and index_hash is not null))
);
create unique index codelist_v2_member on ouf_sem.codelist_v2_scheme(run_id,scheme_hash);

create table ouf_sem.codelist_v2_page (
  scheme_id uuid references ouf_sem.codelist_v2_scheme,
  ordinal integer check (ordinal between 0 and 65535),
  content bytea not null,
  primary key (scheme_id,ordinal)
);

revoke all on ouf_sem.codelist_v2_run,ouf_sem.codelist_v2_checkpoint,
  ouf_sem.codelist_v2_scheme,ouf_sem.codelist_v2_page from public;

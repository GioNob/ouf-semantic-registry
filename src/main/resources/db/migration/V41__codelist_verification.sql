-- Immutable pages are scoped to a release and the complete projection, never to the sample.
create table ouf_sem.codelist_index (
  tenant_id text not null, publication_set uuid not null, scheme text not null,
  revision uuid not null, format_version integer not null check (format_version = 1),
  projection_hash text not null, index_ref text not null, catalog_hash text not null,
  generation text not null, manifest jsonb, index_hash text,
  state text not null default 'BUILDING' check (state in ('BUILDING','READY')),
  primary key (tenant_id,index_ref),
  unique (tenant_id,publication_set,scheme,revision,format_version,projection_hash),
  check ((state='READY') = (manifest is not null and index_hash is not null))
);
create table ouf_sem.codelist_page (
  tenant_id text not null, index_ref text not null, ordinal integer not null check (ordinal>=0),
  page_hash text not null, content jsonb not null,
  primary key (tenant_id,index_ref,ordinal),
  foreign key (tenant_id,index_ref) references ouf_sem.codelist_index
);
create table ouf_sem.codelist_pending (
  tenant_id text not null, operation text not null, source_hash text not null,
  sealed bytea not null, primary key (tenant_id,operation)
);
create table ouf_sem.codelist_session (
  tenant_id text not null, operation text not null, session_no bigint not null,
  state text not null check (state in ('RUNNING','PAUSED','OPEN','DONE','BLOCKED','RENEWED')),
  started_at timestamptz not null, deadline timestamptz not null, next_at timestamptz not null,
  attempts integer not null check (attempts between 1 and 128), cumulative bigint not null,
  fence bigint not null, checkpoint text not null, reason text,
  primary key (tenant_id,operation,session_no)
);
create unique index codelist_current on ouf_sem.codelist_session(tenant_id,operation) where state <> 'RENEWED';
-- Aggregate checkpoint survives loss of a response, lease or retry session. No source material.
create table ouf_sem.codelist_evaluation (
  tenant_id text not null, operation text not null, binding text not null,
  result jsonb not null, result_hash text not null, primary key (tenant_id,operation),
  check (result ? 'summary' and not (result ?| array['observations','evidence','original','description']))
);
create table ouf_sem.codelist_receipt (
  tenant_id text not null, operation text not null, assessment_ref uuid not null,
  pin_hash text not null, index_ref text, receipt jsonb not null, receipt_hash text not null,
  candidate jsonb, descriptor jsonb,
  primary key (tenant_id,operation), unique (tenant_id,assessment_ref),
  foreign key (tenant_id,index_ref) references ouf_sem.codelist_index,
  check (not (receipt ?| array['observations','original','description']))
);

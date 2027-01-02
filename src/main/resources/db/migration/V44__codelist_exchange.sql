-- Scope is H(tenant, operation, source). Epoch survives replica and process changes.
create table ouf_sem.codelist_scope (
  tenant_id text not null, scope_hash text not null, source_hash text not null,
  primary key (tenant_id,scope_hash)
);
create sequence ouf_sem.codelist_ready_epoch no cycle;

create table ouf_sem.codelist_upload (
  tenant_id text not null, upload_id text not null, binding text not null,
  next_offset integer not null check (next_offset between 0 and 10000),
  stored_bytes bigint not null check (stored_bytes between 0 and 67108864),
  primary key (tenant_id,upload_id)
);
create table ouf_sem.codelist_chunk (
  tenant_id text not null, upload_id text not null, page_offset integer not null,
  page_hash text not null, sealed bytea not null,
  primary key (tenant_id,upload_id,page_offset),
  foreign key (tenant_id,upload_id) references ouf_sem.codelist_upload
);
create table ouf_sem.codelist_artifact (
  tenant_id text not null, operation text not null, source_hash text not null, generation text not null,
  kind text not null check (kind in ('receipt','evidence','localMap')),
  digest text not null, sealed bytea not null,
  primary key (tenant_id,operation,kind),
  foreign key (tenant_id,operation) references ouf_sem.codelist_receipt
);
create index codelist_artifact_lookup on ouf_sem.codelist_artifact
  (tenant_id,source_hash,generation,kind,digest);

-- The receipt formula stays frozen. Keep the owner attestation and selectors beside it.
alter table ouf_sem.codelist_receipt
  add column attestation text,
  add column batch_id text,
  add column expected_revision integer,
  add constraint codelist_reader_pair check ((batch_id is null) = (expected_revision is null));
alter table ouf_sem.codelist_index add column manifest_hash text;

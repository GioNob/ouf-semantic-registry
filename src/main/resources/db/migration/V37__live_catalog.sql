-- Admission, notification and completion of the load reservation share one transaction.
create table ouf_sem.row_model_live_catalog (
  tenant_id text not null,
  epoch bigint not null,
  base_epoch bigint not null check (base_epoch > 0),
  base_hash text not null check (base_hash ~ '^sha256:[a-f0-9]{64}$'),
  mirror_hash text not null check (mirror_hash ~ '^[a-f0-9]{64}$'),
  publication_set_id uuid not null references ouf_sem.semantic_publication_set,
  manifest text not null check (octet_length(manifest) between 1 and 2097152
    and (manifest::jsonb->>'publicationSetId') is not distinct from publication_set_id::text),
  primary key (tenant_id,epoch),
  foreign key (tenant_id,epoch) references ouf_sem.row_model_catalog_outbox,
  unique (tenant_id,base_epoch,publication_set_id)
);

create trigger live_catalog_immutable before update or delete on ouf_sem.row_model_live_catalog
  for each row execute function ouf_sem.enforce_immutable();

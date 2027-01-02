-- Additive. The previous binary neither consumes the queue nor changes its checkpoints.
create table ouf_sem.row_model_catalog_outbox (
  tenant_id text not null,
  epoch bigint not null check (epoch > 0),
  event_id uuid not null unique,
  catalog_version text not null,
  publication_set_id uuid not null,
  catalog_hash text not null check (catalog_hash ~ '^sha256:[0-9a-f]{64}$'),
  generation text not null check (generation ~ '^[0-9a-f]{64}$'),
  destination_hash text not null,
  created_at timestamptz not null default now(),
  state text not null check (state in ('BASELINE','READY','CLAIMED','ACKED','BLOCKED','EXHAUSTED')),
  attempts integer not null default 0 check (attempts between 0 and 128),
  deadline timestamptz not null,
  next_at timestamptz not null,
  primary key (tenant_id, epoch)
);

create index row_model_catalog_pending on ouf_sem.row_model_catalog_outbox(tenant_id, epoch)
  where state not in ('BASELINE','ACKED');

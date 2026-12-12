-- Additive. V30 checkpoints keep their original event identity, attempts and deadline.
create table ouf_sem.row_model_codelist_proof (
  tenant_id text not null,
  digest text not null check (digest ~ '^sha256:[0-9a-f]{64}$'),
  assessment_ref text not null unique,
  proof jsonb not null,
  created_at timestamptz not null default now(),
  primary key (tenant_id, digest)
);

alter table ouf_sem.row_model_catalog_outbox
  add column recovery_session bigint not null default 0,
  add column previous_attempts bigint not null default 0;

create table ouf_sem.row_model_catalog_recovery (
  event_id uuid not null references ouf_sem.row_model_catalog_outbox(event_id),
  recovery_session bigint not null,
  actor text not null,
  decision_ref text not null,
  reason text not null,
  exhausted_attempts integer not null,
  exhausted_deadline timestamptz not null,
  cumulative_attempts bigint not null,
  granted_at timestamptz not null,
  attempt_limit integer not null check (attempt_limit = 128),
  deadline timestamptz not null,
  primary key (event_id,recovery_session)
);

-- A prefix is usable only under a fresh grant for the same snapshot.
create table ouf_sem.row_model_csv_checkpoint (
  scope_hash text primary key,
  snapshot_hash text not null,
  session_id uuid not null default gen_random_uuid(),
  state text not null check (state in ('READING','PAUSED','BLOCKED','EXHAUSTED')),
  attempt integer not null check (attempt between 1 and 128),
  next_at timestamptz not null,
  deadline timestamptz not null,
  page_count integer not null default 0 check (page_count between 0 and 4096),
  next_offset bigint not null default 0 check (next_offset >= 0),
  byte_count integer not null default 0 check (byte_count between 0 and 33554432)
);
create index row_model_csv_expiry on ouf_sem.row_model_csv_checkpoint(deadline)
  where state in ('READING','PAUSED');

create table ouf_sem.row_model_csv_page (
  scope_hash text not null references ouf_sem.row_model_csv_checkpoint on delete cascade,
  page_index integer not null check (page_index between 0 and 4095),
  sealed bytea not null check (octet_length(sealed) between 29 and 2097180),
  primary key (scope_hash, page_index)
);

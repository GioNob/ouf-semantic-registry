-- The encryption session survives budget renewal. The deadline also fences workers across windows.
alter table ouf_sem.row_model_csv_checkpoint
  add column reader_dependency text,
  add column reader_claim uuid,
  add column reader_destination text,
  add column reader_probe uuid,
  add column reader_ready boolean not null default false;

create table ouf_sem.csv_reader_window (
  scope_hash text not null,
  session_id uuid not null,
  deadline timestamptz not null,
  dependency text not null,
  attempts integer not null check (attempts between 1 and 128),
  exhausted_at timestamptz not null,
  recovered_at timestamptz,
  primary key (scope_hash,session_id,deadline)
);
create unique index csv_reader_open on ouf_sem.csv_reader_window(scope_hash) where recovered_at is null;

-- The pin contains the owner's practice UUID. Keep the delegated batch and the model UUID distinct.
create table ouf_sem.csv_reader_practice (
  pin_hash text primary key,
  scope_ref text not null,
  batch_id text not null,
  analysis_id uuid
);

-- An older worker can still select a callback or try to expire a reading.
-- Abort its transaction before it can dispatch, reset the window or discard the prefix.
create function ouf_sem.guard_csv_reader_checkpoint() returns trigger language plpgsql as $$
begin
  if old.snapshot_hash like 'csv-reader-v1:%' and
     (new.snapshot_hash is distinct from old.snapshot_hash or
      (new.reader_claim is not distinct from old.reader_claim and
       (new.attempt <> old.attempt or new.deadline <> old.deadline or new.session_id <> old.session_id
        or (new.state = 'READING' and old.state <> 'READING')
        or (new.state = 'EXHAUSTED' and old.state <> 'EXHAUSTED')))) then
    raise exception 'CSV_TYPED_NOT_NEGOTIATED' using errcode = '23514';
  end if;
  return new;
end $$;
create trigger csv_reader_checkpoint_guard before update on ouf_sem.row_model_csv_checkpoint
  for each row execute function ouf_sem.guard_csv_reader_checkpoint();

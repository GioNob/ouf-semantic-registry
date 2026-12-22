-- V42 only polls non-BLOCKED callbacks and expires READING/PAUSED. Reserve
-- BLOCKED in that queue for the lifetime of a reader, including probe renewal.
alter table ouf_sem.row_model_csv_checkpoint
  add column reader_state text,
  add column reader_dependency text,
  add column reader_daily boolean not null default false,
  add column reader_destination text,
  add column reader_probe uuid,
  add constraint csv_reader_queue check (
    (snapshot_hash like 'csv-reader-v1:%') = (reader_state is not null)
    and (reader_state is null or (state='BLOCKED' and not database_failure
      and reader_destination is not null
      and reader_state in ('READING','PAUSED','EXHAUSTED','READY','BLOCKED','SUPERSEDED')))
  );
create index csv_reader_due on ouf_sem.row_model_csv_checkpoint(reader_destination,next_at,scope_hash)
  where reader_state in ('READING','PAUSED','EXHAUSTED','READY');

create table ouf_sem.csv_reader_window (
  scope_hash text not null,
  session_id uuid not null,
  deadline timestamptz not null,
  dependency text not null,
  attempts integer not null check (attempts between 1 and 128),
  exhausted_at timestamptz not null,
  recovered_at timestamptz,
  superseded_at timestamptz,
  primary key (scope_hash,session_id,deadline)
);
create unique index csv_reader_open on ouf_sem.csv_reader_window(scope_hash)
  where recovered_at is null and superseded_at is null;

-- The pin contains the owner's practice UUID. Keep the delegated batch and the model UUID distinct.
create table ouf_sem.csv_reader_practice (
  pin_hash text primary key,
  scope_ref text not null,
  batch_id text not null,
  expected_revision bigint not null check (expected_revision >= 0),
  analysis_id uuid
);

-- Keep the V36 projection for ordinary jobs and expose the effective reader state.
create or replace view ouf_sem.row_model_csv_status as
select coalesce(r.scope_hash,c.scope_hash) as scope_hash, r.practice_hash, r.expected_version, r.revision,
       case
         when r.state = 'ACKED' then 'ACKED'
         when c.state in ('SUPERSEDED','READY') then c.state
         when r.state = 'SENDING' and (c.state is null or c.state in ('BLOCKED','EXHAUSTED')) then 'RECONCILE'
         when r.state = 'SENDING' and c.state = 'PAUSED' then 'RETRY'
         when r.state = 'SENDING' then 'SENDING'
         else coalesce(c.state,'BLOCKED')
       end as phase,
       c.state as checkpoint, c.attempt, c.next_at, c.deadline
from ouf_sem.row_model_csv_review r full join
  (select scope_hash, coalesce(reader_state,state) as state, attempt, next_at, deadline
   from ouf_sem.row_model_csv_checkpoint) c using(scope_hash);

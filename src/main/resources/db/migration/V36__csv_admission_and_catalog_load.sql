-- The locator advances independently of review admission. Only a matching
-- digest can reconstruct the serial of an older admission during upgrade.
alter table ouf_sem.row_model_csv_review
  add column pin_version bigint check (pin_version > 0);

update ouf_sem.row_model_csv_review r
   set pin_version = p.pin_version
  from ouf_sem.row_model_pin_locator p
 where p.pin_hash = r.pin_hash;

-- One bounded incident across process restarts and replica races. No release content.
create table ouf_sem.row_model_catalog_load (
  tenant_id text primary key,
  token uuid,
  attempts integer not null default 0 check (attempts between 0 and 128),
  deadline timestamptz not null,
  next_at timestamptz not null,
  state text not null default 'PAUSED' check (state in ('PAUSED','BUILDING','EXHAUSTED','BLOCKED')),
  rejected_pin text
);

-- Some historical pins cannot be reconstructed. Keep those rows updatable
-- (including late receipts), but never accept another unknown serial.
create function ouf_sem.require_csv_pin_version() returns trigger language plpgsql as $$
begin
  raise exception 'CSV review requires a pin version' using errcode = '23502';
end;
$$;

create trigger csv_review_known_pin
before insert or update of pin_version on ouf_sem.row_model_csv_review
for each row when (new.pin_version is null)
execute function ouf_sem.require_csv_pin_version();

-- Keep the V35 columns. A V32 prefix or installed profile may have no review.
create or replace view ouf_sem.row_model_csv_status as
select coalesce(r.scope_hash,c.scope_hash) as scope_hash, r.practice_hash, r.expected_version, r.revision,
       case
         when r.state = 'ACKED' then 'ACKED'
         when r.state = 'SENDING' and (c.state is null or c.state in ('BLOCKED','EXHAUSTED')) then 'RECONCILE'
         when r.state = 'SENDING' and c.state = 'PAUSED' then 'RETRY'
         when r.state = 'SENDING' then 'SENDING'
         else coalesce(c.state,'BLOCKED')
       end as phase,
       c.state as checkpoint, c.attempt, c.next_at, c.deadline
from ouf_sem.row_model_csv_review r full join ouf_sem.row_model_csv_checkpoint c using(scope_hash);

-- Reconcile ACKED replays left by V35. The unique scope identifies the
-- review. snapshot_hash records the request intent, not the locator pin.
-- V32 cascades to the pages of the completed scope only.
delete from ouf_sem.row_model_csv_checkpoint
 where scope_hash in (
   select scope_hash from ouf_sem.row_model_csv_review
    where state = 'ACKED' and receipt is not null and jsonb_typeof(receipt) = 'object'
 );

-- Existing blocks have no proven database diagnosis.
alter table ouf_sem.row_model_csv_checkpoint
  add column database_failure boolean not null default false check (not database_failure or state = 'BLOCKED');

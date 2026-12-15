-- Service identity for re-evaluating the current source grant. No bearer token.
-- V34 callbacks have no such proof and require an authenticated owner or intervention.
alter table ouf_sem.row_model_csv_review
  add column sealed_actor bytea,
  add column destination_hash text,
  add check ((sealed_actor is null) = (destination_hash is null));
create index row_model_csv_due on ouf_sem.row_model_csv_checkpoint(next_at, scope_hash)
  where state in ('READING','PAUSED');

-- Read-only projection. V34 keeps the sealed payload on a stopped delivery.
create view ouf_sem.row_model_csv_status as
select r.scope_hash, r.practice_hash, r.expected_version, r.revision,
       case
         when r.state = 'ACKED' then 'ACKED'
         when r.state = 'SENDING' and (c.state is null or c.state in ('BLOCKED','EXHAUSTED')) then 'RECONCILE'
         when r.state = 'SENDING' and c.state = 'PAUSED' then 'RETRY'
         when r.state = 'SENDING' then 'SENDING'
         else coalesce(c.state,'BLOCKED')
       end as phase,
       c.state as checkpoint, c.attempt, c.next_at, c.deadline
from ouf_sem.row_model_csv_review r left join ouf_sem.row_model_csv_checkpoint c using(scope_hash);

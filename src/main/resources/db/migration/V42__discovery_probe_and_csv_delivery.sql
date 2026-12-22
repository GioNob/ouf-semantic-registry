-- NULL means that no single route is proven, including incidents opened before V42.
alter table ouf_sem.discovery_incident add column failed_route text
  check (failed_route in ('search','fetch'));

-- A sealed body is immutable until ACK removes the checkpoint. Older callbacks
-- are classified from the authenticated body on the first disabled poll.
alter table ouf_sem.row_model_csv_checkpoint add column requires_codelist boolean not null default false;

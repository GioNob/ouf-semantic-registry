-- Uploads share the existing encrypted chunks and byte quotas. V1 keeps its schema bound.
alter table ouf_sem.codelist_session add column joint_evidence boolean not null default false;

alter table ouf_sem.codelist_upload
  drop constraint codelist_upload_next_offset_check,
  add constraint codelist_upload_next_offset_check check (next_offset between 0 and 100000);

create index codelist_v2_receipt_lookup on ouf_sem.codelist_receipt
  (tenant_id, (candidate #>> '{rule,indexHash}'), operation)
  where candidate->>'contract'='ouf.codelist.rule.v2';

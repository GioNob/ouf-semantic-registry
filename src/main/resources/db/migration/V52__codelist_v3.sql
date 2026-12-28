-- One lease and one closure checkpoint for both independently sealed projections.
alter table ouf_sem.codelist_v2_run add column includes_v3 boolean not null default false;
alter table ouf_sem.codelist_v2_scheme add column format_version smallint not null default 2
  check (format_version in (2,3));
drop index ouf_sem.codelist_v2_member;
create unique index codelist_v2_member on ouf_sem.codelist_v2_scheme(run_id,scheme_hash,format_version);
create index codelist_v3_receipt_lookup on ouf_sem.codelist_receipt
  (tenant_id, (candidate #>> '{rule,indexHash}'), operation)
  where candidate->>'contract'='ouf.codelist.rule.v3';

alter table ouf_sem.codelist_session add column third_profile boolean not null default false
  check (not third_profile or joint_evidence);
create table ouf_sem.codelist_v3_block (
  tenant_id text not null, operation text not null, binding text not null, rule_hash text not null,
  first_tuple integer not null check (first_tuple between 0 and 99999),
  sealed bytea not null,
  primary key (tenant_id,operation,binding,rule_hash,first_tuple),
  foreign key (tenant_id,operation) references ouf_sem.codelist_pending on delete cascade
);
revoke all on ouf_sem.codelist_v3_block from public;

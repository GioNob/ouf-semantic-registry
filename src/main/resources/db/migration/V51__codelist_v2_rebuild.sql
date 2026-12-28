-- A replacement owns the build lease. Readers switch only at fenced completion.
alter table ouf_sem.codelist_v2_run
  drop constraint codelist_v2_run_tenant_id_generation_key,
  drop constraint codelist_v2_run_tenant_id_publication_set_id_key,
  add column is_current boolean not null default true,
  add column serving boolean not null default true,
  add constraint codelist_v2_retired check (is_current or state in ('DONE','BLOCKED'));

create unique index codelist_v2_current_generation
  on ouf_sem.codelist_v2_run(tenant_id,generation) where is_current;
create unique index codelist_v2_current_set
  on ouf_sem.codelist_v2_run(tenant_id,publication_set_id) where is_current;
create unique index codelist_v2_serving_set
  on ouf_sem.codelist_v2_run(tenant_id,publication_set_id) where serving;

alter table ouf_sem.codelist_v2_scheme add column retry_at timestamptz;
update ouf_sem.codelist_v2_scheme set retry_at=now() where reason='INTEGRITY';
create index codelist_v2_recheck on ouf_sem.codelist_v2_scheme(retry_at,id) where reason='INTEGRITY';

-- Old workers classified temporary failures as permanent.
update ouf_sem.codelist_v2_run set state='PAUSED',next_at=now() where state='BLOCKED';

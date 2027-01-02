-- Internal, release-local source for property-specific projections. Never exchanged under the v1 grant.
create table ouf_sem.codelist_value_index (
  tenant_id text not null,
  generation text not null,
  scheme text not null,
  index_hash text not null,
  manifest jsonb not null,
  ready boolean not null default false,
  primary key (tenant_id,generation,scheme),
  unique (tenant_id,generation,index_hash)
);

create table ouf_sem.codelist_value_page (
  tenant_id text not null,
  generation text not null,
  index_hash text not null,
  ordinal integer not null check (ordinal between 0 and 4095),
  content jsonb not null check (jsonb_typeof(content) = 'array'),
  primary key (tenant_id,generation,index_hash,ordinal),
  foreign key (tenant_id,generation,index_hash)
    references ouf_sem.codelist_value_index (tenant_id,generation,index_hash)
);

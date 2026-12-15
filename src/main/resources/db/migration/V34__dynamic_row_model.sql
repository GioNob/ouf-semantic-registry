-- The locator contains selectors, never authority. Every use requires a live read.
create table ouf_sem.row_model_pin_locator (
  tenant_id text not null,
  source_id text not null,
  profile_hash text not null,
  profile_id uuid not null,
  profile_version integer not null check (profile_version > 0),
  practice_ref uuid not null,
  pin_version bigint not null check (pin_version > 0),
  pin_hash text not null,
  primary key (tenant_id, profile_id, profile_version),
  unique (tenant_id, source_id, profile_hash),
  unique (tenant_id, pin_hash)
);

-- Separate key space from V29 and from discovery frame draining (V33).
alter table ouf_sem.discovery_assessment add column logical_key text;
create unique index discovery_assessment_logical_key on ouf_sem.discovery_assessment(logical_key);

-- Fenced by the V32 lease. Keep only the encrypted callback until acknowledged.
create table ouf_sem.row_model_csv_review (
  practice_hash text not null,
  expected_version bigint not null,
  revision bigint not null,
  basis_hash text not null,
  identity_hash text not null,
  scope_hash text not null unique,
  pin_hash text not null,
  state text not null check (state in ('READING','SENDING','ACKED')),
  sealed bytea,
  receipt jsonb,
  primary key (practice_hash, expected_version),
  check ((state='ACKED') = (receipt is not null)),
  check ((state='SENDING') = (sealed is not null)),
  check (octet_length(sealed) between 29 and 2097180)
);

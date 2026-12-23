-- D-180. The existing V36 reservation, V26 publication lock and V37 admission
-- are the only writers. No new callable publication function or approval path.
create table ouf_sem.ontopia_release (
  publication_set_id uuid primary key references ouf_sem.semantic_publication_set,
  manifest_sha256 text not null unique check (manifest_sha256 ~ '^[0-9a-f]{64}$'),
  source_commit text not null check (source_commit ~ '^[0-9a-f]{40}$'),
  namespaces jsonb not null check (jsonb_array_length(namespaces)>0),
  frame_generation bigint not null,
  policy_ref text not null check (policy_ref='D-180'),
  actor text not null check (actor='SYSTEM:ONTOPIA'),
  attempts integer not null check (attempts between 1 and 128),
  created_at timestamptz not null default transaction_timestamp()
);

-- Original bytes are in V6 (also exposed through V13). The exact companion
-- belongs to the revision, including when a previously removed IRI returns.
create table ouf_sem.ontopia_revision (
  revision_id uuid primary key references ouf_sem.revision_interchange_snapshot,
  publication_set_id uuid not null references ouf_sem.ontopia_release,
  companion bytea not null check (octet_length(companion) between 1 and 65536),
  companion_sha256 text not null check (companion_sha256=encode(sha256(companion),'hex')),
  proof jsonb not null
);

create table ouf_sem.ontopia_result (
  publication_set_id uuid not null references ouf_sem.ontopia_release,
  semantic_id text not null,
  outcome text not null check (outcome in ('ADDED','CHANGED','UNCHANGED','RETIRED','EXCLUDED','CONFLICT')),
  reason text,
  previous_revision uuid references ouf_sem.artifact_revision,
  revision_id uuid references ouf_sem.artifact_revision,
  consumer_count bigint not null check (consumer_count>=0),
  primary key(publication_set_id,semantic_id),
  check (outcome not in ('EXCLUDED','CONFLICT','RETIRED') or reason is not null)
);

revoke all on ouf_sem.ontopia_release,ouf_sem.ontopia_revision,ouf_sem.ontopia_result from public;
create trigger ontopia_release_immutable before update or delete on ouf_sem.ontopia_release
  for each row execute function ouf_sem.enforce_immutable();
create trigger ontopia_revision_immutable before update or delete on ouf_sem.ontopia_revision
  for each row execute function ouf_sem.enforce_immutable();
create trigger ontopia_result_immutable before update or delete on ouf_sem.ontopia_result
  for each row execute function ouf_sem.enforce_immutable();

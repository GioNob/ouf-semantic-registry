-- Retain the original manifest pin. A rule upgrade is a separate governed publication.
alter table ouf_sem.ontopia_release
  add column admission_rules text not null default 'D-180/v1'
    check (admission_rules in ('D-180/v1','D-187/v1')),
  drop constraint ontopia_release_manifest_sha256_key,
  add unique (manifest_sha256, admission_rules);

-- D-155. Preserve existing incident keys, leases, start times and cumulative counts.
alter table ouf_sem.row_model_catalog_load
  drop constraint row_model_catalog_load_attempts_check,
  add check (attempts >= 0);
alter table ouf_sem.ontopia_publication_attempt
  -- V46 copied the V36 check with LIKE INCLUDING ALL.
  drop constraint if exists row_model_catalog_load_attempts_check,
  drop constraint if exists ontopia_publication_attempt_attempts_check,
  add check (attempts >= 0);
alter table ouf_sem.ontopia_release
  drop constraint ontopia_release_attempts_check,
  add check (attempts >= 1);

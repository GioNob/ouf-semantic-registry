-- Independent V36 reservations. A failed publication cannot consume a load attempt.
create table ouf_sem.ontopia_publication_attempt
  (like ouf_sem.row_model_catalog_load including all);
alter table ouf_sem.ontopia_publication_attempt rename column tenant_id to operation_id;
alter table ouf_sem.ontopia_publication_attempt add check (operation_id ~ '^[0-9a-f]{64}$');
-- The key already identifies the pin and scope. Store only a public reason code.
alter table ouf_sem.ontopia_publication_attempt add check (
  (state <> 'BLOCKED' or rejected_pin is not null) and
  rejected_pin in ('ONTOPIA_SCOPE_CHANGED','ONTOPIA_SUPERSEDED','ONTOPIA_EMPTY_SCOPE',
                   'ONTOPIA_NOT_VERIFIED','ONTOPIA_PIN_CHANGED','ONTOPIA_AMBIGUOUS_IDENTITY','ONTOPIA_REJECTED')
);
revoke all on ouf_sem.ontopia_publication_attempt from public;

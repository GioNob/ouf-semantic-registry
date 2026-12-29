-- A V8 withdrawal can change the manifest of an existing publication set.
-- Keep every immutable epoch. Admission is serialized by the publication and outbox locks.
do $$
declare prior_name name;
begin
  select conname into strict prior_name from pg_constraint
    where conrelid='ouf_sem.row_model_live_catalog'::regclass and contype='u'
      and pg_get_constraintdef(oid)='UNIQUE (tenant_id, base_epoch, publication_set_id)';
  execute format('alter table ouf_sem.row_model_live_catalog drop constraint %I', prior_name);
end $$;

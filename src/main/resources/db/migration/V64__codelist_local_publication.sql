-- Every publication needs the index of the national lists, also one that only adds local terms.
ALTER TABLE ouf_sem.codelist_v2_run
 DROP CONSTRAINT codelist_v2_run_publication_set_id_fkey,
 ADD CONSTRAINT codelist_v2_run_publication_set_id_fkey
  FOREIGN KEY (publication_set_id) REFERENCES ouf_sem.semantic_publication_set(publication_set_id);

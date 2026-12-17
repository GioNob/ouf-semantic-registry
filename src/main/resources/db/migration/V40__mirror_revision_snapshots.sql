-- A governed revision needs its own immutable evidence, even for an Italian label correction
-- that leaves the RDF bytes unchanged. The V19 insertion path keeps its original uniqueness.
ALTER TABLE ouf_sem.immutable_semantic_snapshot
 ADD COLUMN adoption_source jsonb CHECK (
   adoption_source IS NULL OR (
     jsonb_typeof(adoption_source)='object'
     AND adoption_source ?& ARRAY['sourceLocation','publisher','license','licenseWarning']
     AND jsonb_typeof(adoption_source->'sourceLocation')='string'
     AND jsonb_typeof(adoption_source->'publisher')='string'
   ));
ALTER TABLE ouf_sem.immutable_semantic_snapshot
 DROP CONSTRAINT immutable_semantic_snapshot_origin_id_content_hash_key;
CREATE UNIQUE INDEX immutable_semantic_snapshot_legacy_hash
 ON ouf_sem.immutable_semantic_snapshot(origin_id,content_hash) WHERE adoption_source IS NULL;

CREATE OR REPLACE FUNCTION ouf_sem.adoption_provenance(p_origin ouf_sem.external_semantic_origin,
 p_snapshot ouf_sem.immutable_semantic_snapshot) RETURNS jsonb LANGUAGE sql IMMUTABLE AS $$
 SELECT coalesce(p_snapshot.adoption_source,
   jsonb_build_object('sourceLocation',p_origin.source_url,'publisher',p_origin.publisher,
    'license',p_origin.license_ref,'licenseWarning',CASE WHEN p_origin.license_ref IS NULL THEN 'licenza mancante' END))
  || jsonb_build_object('providerId',p_origin.provider_id,'canonicalUri',p_origin.canonical_uri,
   'snapshotId',p_snapshot.snapshot_id,'rdfSha256',p_snapshot.content_hash)
  || CASE WHEN p_snapshot.ontology_rdf IS NULL THEN '{}'::jsonb ELSE
       jsonb_build_object('ontologySha256',p_snapshot.ontology_sha256) END
$$;

-- The document stays in artifact_revision. Only the server can pin a succession
-- and the exact adopted revision that justified its origin.
CREATE TABLE ouf_sem.reference_definition (
 revision_id uuid PRIMARY KEY REFERENCES ouf_sem.artifact_revision,
 definition_hash text NOT NULL CHECK (definition_hash ~ '^sha256:[0-9a-f]{64}$'),
 predecessor_id uuid REFERENCES ouf_sem.reference_definition,
 ontology_revision_id uuid REFERENCES ouf_sem.revision_adoption(revision_id),
 compatible_profiles text[] NOT NULL
);

CREATE FUNCTION ouf_sem.guard_reference_definition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP='DELETE' OR (TG_OP='UPDATE' AND NEW.revision_id<>OLD.revision_id)
 OR NOT EXISTS (
   SELECT FROM ouf_sem.artifact_revision r JOIN ouf_sem.semantic_artifact a USING(artifact_id)
   WHERE r.revision_id=NEW.revision_id AND r.lifecycle_status='DRAFT'
    AND a.artifact_type='RELATIONSHIP' AND a.origin_kind='OUF'
    AND r.definition_json->>'contract'='ReferenceDefinitionV1'
    AND r.definition_json->>'definitionId'=r.artifact_id::text
    AND r.definition_json->>'revisionId'=r.revision_id::text
    AND r.definition_json->>'version'=r.revision_no::text
    AND (r.definition_json->>'origin'='ontopia')=(NEW.ontology_revision_id IS NOT NULL)
    AND ((r.revision_no=1 AND NEW.predecessor_id IS NULL) OR EXISTS (
      SELECT FROM ouf_sem.artifact_revision prior WHERE prior.revision_id=NEW.predecessor_id
       AND prior.artifact_id=r.artifact_id AND prior.revision_no=r.revision_no-1 AND prior.published_at IS NOT NULL))
    FOR UPDATE OF r
 ) THEN RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='REFERENCE_VERSION_CONFLICT'; END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER reference_draft BEFORE INSERT OR UPDATE OR DELETE ON ouf_sem.reference_definition
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.guard_reference_definition();

-- Adapt only the validator's local view. Hashing and all read surfaces retain
-- the exact closed document. A legacy JSON marker alone cannot opt in.
CREATE FUNCTION ouf_sem.reference_dependency_view(id uuid, doc jsonb) RETURNS jsonb
LANGUAGE sql STABLE AS $$
 SELECT CASE WHEN doc->>'contract'='ReferenceDefinitionV1' AND EXISTS (
   SELECT FROM ouf_sem.reference_definition WHERE revision_id=id)
 THEN doc || jsonb_build_object('domainRefs',jsonb_build_array(doc->>'domain'),
                                'rangeRefs',jsonb_build_array(doc->>'range'))
 ELSE doc END
$$;

-- Extend the two existing readers in place, keeping V19's original content
-- fingerprint and V20's dispatch. Fail the migration on a divergent baseline.
DO $$
DECLARE
 fn regprocedure;
 original text;
 needle text;
BEGIN
 FOREACH fn IN ARRAY ARRAY['ouf_sem.rebuild_revision_dependencies(uuid)'::regprocedure,
                           'ouf_sem.validate_revision_v19(uuid,text)'::regprocedure] LOOP
   original := pg_get_functiondef(fn);
   needle := CASE WHEN fn='ouf_sem.rebuild_revision_dependencies(uuid)'::regprocedure
                  THEN 'r.definition_json,a.artifact_type INTO STRICT'
                  ELSE 'r.definition_json,r.label_json,r.description_json,r.row_version,' END;
   IF position(needle IN original)=0 THEN RAISE EXCEPTION 'Unexpected validation baseline'; END IF;
   EXECUTE replace(original,needle,replace(needle,'r.definition_json',
     'ouf_sem.reference_dependency_view(p_revision,r.definition_json)'));
 END LOOP;
END $$;

-- Reuse the fingerprint and impact gates of native versioned definitions.
CREATE OR REPLACE FUNCTION ouf_sem.check_datatype_review() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 IF (EXISTS (SELECT FROM ouf_sem.semantic_artifact WHERE artifact_id=NEW.artifact_id AND artifact_type IN ('DATATYPE','VALUE_MAP'))
     OR EXISTS (SELECT FROM ouf_sem.reference_definition WHERE revision_id=NEW.revision_id))
    AND NOT EXISTS (SELECT FROM ouf_sem.validation_run WHERE revision_id=NEW.revision_id AND status='PASS'
      AND validated_row_version=NEW.row_version AND validated_content_hash=NEW.content_hash
      AND validated_content_hash=encode(public.digest(convert_to(NEW.label_json::text||NEW.description_json::text||
          NEW.definition_json::text,'UTF8'),'sha256'),'hex'))
 THEN RAISE EXCEPTION USING ERRCODE='P0841',MESSAGE='CURRENT_GREEN_VALIDATION_REQUIRED'; END IF;
 RETURN NEW;
END $$;
-- An approved revision is frozen. Use the existing impact classifier and publication gates.
CREATE OR REPLACE FUNCTION ouf_sem.datatype_revision_impact() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
 PERFORM ouf_sem.compute_impact(previous.revision_id,r.revision_id,NEW.decided_by_subject)
 FROM ouf_sem.approval_challenge c JOIN ouf_sem.artifact_revision r USING(revision_id)
 JOIN ouf_sem.semantic_artifact a USING(artifact_id)
 JOIN LATERAL (SELECT p.revision_id FROM ouf_sem.artifact_revision p WHERE p.artifact_id=r.artifact_id
               AND p.revision_no<r.revision_no AND p.published_at IS NOT NULL ORDER BY p.revision_no DESC LIMIT 1) previous ON true
 WHERE c.challenge_id=NEW.challenge_id AND r.revision_no>1
   AND (a.artifact_type IN ('DATATYPE','VALUE_MAP')
        OR EXISTS (SELECT FROM ouf_sem.reference_definition WHERE revision_id=r.revision_id))
 AND NOT EXISTS (SELECT FROM ouf_sem.impact_report WHERE from_revision_id=previous.revision_id AND to_revision_id=r.revision_id);
 RETURN NEW;
END $$;

-- V5 has a single immutable report per pair. Classify the frozen pair, never
-- an editable draft. A removed/incompatible profile requires governed migration.
CREATE FUNCTION ouf_sem.reference_impact() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE pin ouf_sem.reference_definition; previous jsonb; current_doc jsonb;
BEGIN
 SELECT * INTO pin FROM ouf_sem.reference_definition WHERE revision_id=NEW.to_revision_id;
 IF NOT FOUND THEN RETURN NEW; END IF;
 IF pin.predecessor_id IS DISTINCT FROM NEW.from_revision_id OR NOT EXISTS (
   SELECT FROM ouf_sem.approval_challenge c JOIN ouf_sem.approval_decision d USING(challenge_id)
   JOIN ouf_sem.artifact_revision r ON r.revision_id=c.revision_id
   WHERE r.revision_id=pin.revision_id AND c.status='APPROVED' AND d.decision='APPROVED'
     AND d.target_content_hash=r.content_hash AND c.target_content_hash=r.content_hash
 ) THEN RAISE EXCEPTION USING ERRCODE='23514',MESSAGE='REFERENCE_VERSION_CONFLICT'; END IF;
 SELECT definition_json INTO STRICT previous FROM ouf_sem.artifact_revision WHERE revision_id=pin.predecessor_id;
 SELECT definition_json INTO STRICT current_doc FROM ouf_sem.artifact_revision WHERE revision_id=pin.revision_id;
 IF cardinality(pin.compatible_profiles)<jsonb_array_length(previous->'profiles') THEN
   NEW.computed_classification:='BREAKING';
   NEW.blocking_issues:=jsonb_build_array('Dominio, codominio, cardinalità o profili incompatibili.');
 ELSIF (previous-'revisionId'-'version')=(current_doc-'revisionId'-'version') THEN
   NEW.computed_classification:='NO_SEMANTIC_CHANGE';
 ELSE
   NEW.computed_classification:='NON_BREAKING';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER reference_impact BEFORE INSERT ON ouf_sem.impact_report
 FOR EACH ROW EXECUTE FUNCTION ouf_sem.reference_impact();

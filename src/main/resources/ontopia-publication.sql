-- Run only inside the fenced catalog admission transaction. d180_input and
-- d180_context are transaction-local and have already been populated by JDBC.
-- Keep a concurrent manual create/edit from racing the conflict decision.
lock table ouf_sem.semantic_artifact, ouf_sem.artifact_revision, ouf_sem.artifact_active_revision
  in share row exclusive mode nowait;

create temporary table d180_delta on commit drop as
with latest as (
  select distinct on (artifact_id) artifact_id,revision_id,revision_no,lifecycle_status
  from ouf_sem.artifact_revision order by artifact_id,revision_no desc
), previous as (
  select a.semantic_id,a.artifact_id,a.artifact_type,r.revision_no,r.revision_id as old_id,
         ar.revision_id as active_id, src.content_hash, o.proof,
         o.revision_id is not null and (
           (ar.revision_id=r.revision_id and r.lifecycle_status='ACTIVE' and a.retired_at is null)
           or (ar.revision_id is null and r.lifecycle_status='RETIRED' and exists (
             select from ouf_sem.ontopia_result h where h.previous_revision=r.revision_id and h.outcome='RETIRED'))
         ) as owned
  from ouf_sem.semantic_artifact a
  left join latest r using(artifact_id)
  left join ouf_sem.artifact_active_revision ar using(artifact_id)
  left join ouf_sem.ontopia_revision o on o.revision_id=r.revision_id
  left join ouf_sem.revision_interchange_snapshot src on src.revision_id=r.revision_id
), compared as (
  select coalesce(i.iri,p.semantic_id) as semantic_id,coalesce(p.artifact_id,gen_random_uuid()) as aid,
         coalesce(kept.revision_id,p.old_id) as old_id, coalesce(p.revision_no,0)+1 as next_no,
         case
           when kept.reason is not null then 'RETAINED'
           when p.artifact_id is not null and (p.owned is not true or p.artifact_type<>i.kind) then 'CONFLICT'
           when i.reason is not null and i.reason<>'DEPRECATED' then 'EXCLUDED'
           when i.reason='DEPRECATED' or i.iri is null then
             case when p.active_id is not null then 'RETIRED' else 'EXCLUDED' end
           when p.active_id is null then 'ADDED'
           when p.content_hash=i.definition #>> '{adoptionProvenance,rdfSha256}' and p.proof=i.proof then 'UNCHANGED'
           else 'CHANGED' end as outcome,
         coalesce(kept.reason,case when i.iri is null then 'REMOVED' else i.reason end) as reason,
         case when p.active_id is not null then i.conflict_reason end as conflict_reason
  from d180_input i full join previous p on p.semantic_id=i.iri
  -- Match the active automatic revision, even if a human draft now exists above it.
  left join (select o.revision_id,k.value as reason from d180_context c
             cross join lateral jsonb_each_text(c.retained) k
             join ouf_sem.ontopia_revision o on o.revision_id=k.key::uuid) kept
    on kept.revision_id=p.active_id
  where i.iri is not null or kept.revision_id is not null or (p.owned and p.active_id is not null)
)
select c.*,case when outcome in ('ADDED','CHANGED') then gen_random_uuid()
                when outcome in ('UNCHANGED','RETAINED') then old_id end as new_id,
       coalesce(consumers.n,0) as consumer_count
from compared c left join (
  select revision_id,count(*) n from ouf_sem.semantic_consumer_reference group by revision_id
) consumers on consumers.revision_id=c.old_id;

insert into ouf_sem.semantic_artifact(artifact_id,semantic_id,artifact_type,namespace,local_name,
  owner_ref,authority_ref,origin_kind)
select d.aid,i.iri,i.kind,i.ns,i.localname,c.actor,c.policy_ref,'EXTERNAL'
from d180_delta d join d180_input i on i.iri=d.semantic_id cross join d180_context c
where d.outcome='ADDED' and d.old_id is null;

update ouf_sem.semantic_artifact a set retired_at=case when d.outcome='RETIRED' then now() end
from d180_delta d where d.aid=a.artifact_id and (d.outcome='RETIRED' or (d.outcome='ADDED' and d.old_id is not null));

insert into ouf_sem.artifact_revision(revision_id,artifact_id,revision_no,semantic_version,lifecycle_status,
  label_json,description_json,definition_json,content_hash,created_by_subject)
select d.new_id,d.aid,d.next_no,d.next_no::text||'.0.0','DRAFT',i.labels,i.descriptions,i.definition,
       encode(sha256(convert_to(i.labels::text||i.descriptions::text||i.definition::text,'UTF8')),'hex'),c.actor
from d180_delta d join d180_input i on i.iri=d.semantic_id cross join d180_context c
where d.outcome in ('ADDED','CHANGED');

insert into ouf_sem.revision_interchange_snapshot(revision_id,media_type,content_hash,content_bytes,
  statement_count,imported_by_subject)
select d.new_id,'application/n-triples',encode(sha256(i.rdf),'hex'),i.rdf,i.statements,c.actor
from d180_delta d join d180_input i on i.iri=d.semantic_id cross join d180_context c
where d.outcome in ('ADDED','CHANGED');

insert into ouf_sem.ontopia_revision(revision_id,publication_set_id,companion,companion_sha256,proof)
select d.new_id,c.publication_set_id,i.companion,i.definition #>> '{adoptionProvenance,ontologySha256}',i.proof
from d180_delta d join d180_input i on i.iri=d.semantic_id cross join d180_context c
where d.outcome in ('ADDED','CHANGED');

-- Retain local named dependencies. Unions are never flattened into conjunctions.
insert into ouf_sem.semantic_dependency(source_revision_id,dependency_type,target_semantic_id,metadata_json,dependency_role)
select d.new_id,'USES_CLASS',a.semantic_id,jsonb_build_object('required',true,'role',lower(v.role)),v.role
from d180_delta d join d180_input i on i.iri=d.semantic_id
cross join lateral (values ('DOMAIN', i.definition->'domainRefs'),('RANGE',i.definition->'rangeRefs')) v(role,refs)
cross join lateral jsonb_array_elements_text(v.refs) ref(iri)
join ouf_sem.semantic_artifact a on a.semantic_id=ref.iri and a.artifact_type='CLASS'
where d.outcome in ('ADDED','CHANGED');

-- D-180 checks the original graph and both roles before staging. Bind its
-- verdict to the exact V19 fingerprint; the normal activation triggers still fire.
insert into ouf_sem.validation_run(validation_run_id,revision_id,status,error_count,warning_count,
  validated_row_version,validated_content_hash,validator_version,created_by_subject)
select gen_random_uuid(),r.revision_id,'PASS',0,0,r.row_version,r.content_hash,c.admission_rules,c.actor
from d180_delta d join ouf_sem.artifact_revision r on r.revision_id=d.new_id cross join d180_context c
where d.outcome in ('ADDED','CHANGED');

insert into ouf_sem.impact_report(change_id,artifact_id,from_revision_id,to_revision_id,
  computed_classification,impacts_json,created_by_subject)
select gen_random_uuid(),d.aid,d.old_id,d.new_id,'POTENTIALLY_BREAKING',
       jsonb_build_object('consumerCount',d.consumer_count,'policyRef',c.policy_ref),c.actor
from d180_delta d cross join d180_context c where d.old_id is not null and d.outcome in ('ADDED','CHANGED');

insert into ouf_sem.semantic_change_notice
select gen_random_uuid(),p.change_id,d.semantic_id,d.old_id,d.new_id,p.computed_classification,
       'D-180',now(),c.actor
from d180_delta d join ouf_sem.impact_report p on p.to_revision_id=d.new_id cross join d180_context c
where d.outcome='CHANGED' and d.consumer_count>0;

update ouf_sem.artifact_revision r set lifecycle_status='ACTIVE',published_at=now()
from d180_delta d where r.revision_id=d.new_id and d.outcome in ('ADDED','CHANGED');
insert into ouf_sem.artifact_active_revision
select d.aid,d.new_id,now(),c.actor from d180_delta d cross join d180_context c
where d.outcome in ('ADDED','CHANGED')
on conflict(artifact_id) do update set revision_id=excluded.revision_id,activated_at=now(),
  activated_by_subject=excluded.activated_by_subject;

delete from ouf_sem.artifact_active_revision ar using d180_delta d
where d.outcome='RETIRED' and ar.revision_id=d.old_id;
update ouf_sem.artifact_revision r set lifecycle_status='DEPRECATED'
from d180_delta d where d.outcome='RETIRED' and r.revision_id=d.old_id;
update ouf_sem.artifact_revision r set lifecycle_status='RETIRED'
from d180_delta d where d.outcome='RETIRED' and r.revision_id=d.old_id;

-- Keep the last verified file for future removal checks, even through multiple
-- bad copies. The revision's original RDF and companion remain immutable.
insert into ouf_sem.ontopia_result(publication_set_id,semantic_id,outcome,reason,previous_revision,
  revision_id,consumer_count,source_path,source_hash,source_set_id)
with prior as (
  select publication_set_id from ouf_sem.ontopia_release join ouf_sem.semantic_publication_set using(publication_set_id)
  where status='PUBLISHED' order by publication_no desc limit 1
)
select c.publication_set_id,d.semantic_id,d.outcome,
       case when d.outcome='CONFLICT' then coalesce(d.conflict_reason,'EXISTING_IDENTITY') else d.reason end,
       d.old_id,d.new_id,d.consumer_count,
       case when d.outcome='RETAINED' then h.source_path else i.source_path end,
       case when d.outcome='RETAINED' then h.source_hash else i.source_hash end,
       case when d.outcome='RETAINED' then h.source_set_id when i.iri is not null then c.publication_set_id end
from d180_delta d left join d180_input i on i.iri=d.semantic_id cross join d180_context c
left join ouf_sem.ontopia_result h on h.publication_set_id=(select publication_set_id from prior)
  and h.semantic_id=d.semantic_id and h.revision_id=d.old_id;

insert into ouf_sem.audit_event
select gen_random_uuid(),case when d.outcome='RETIRED' then 'SEMANTIC_RETIRED' else 'SEMANTIC_PUBLISHED' end,
       c.actor,'REVISION',coalesce(d.new_id,d.old_id)::text,c.manifest_sha256,
       jsonb_build_object('publicationSetId',c.publication_set_id,'actorType','SYSTEM','policyRef',c.policy_ref,
         'commit',c.source_commit,'manifestSha256',c.manifest_sha256,'consumerCount',d.consumer_count),now()
from d180_delta d cross join d180_context c where d.outcome in ('ADDED','CHANGED','RETIRED');

-- One complete membership, including every independent local publication.
insert into ouf_sem.semantic_publication_member
select c.publication_set_id,a.semantic_id,ar.revision_id
from ouf_sem.artifact_active_revision ar join ouf_sem.semantic_artifact a using(artifact_id)
cross join d180_context c;

-- A governed return may have the same pin, rules and members as the original.
update ouf_sem.semantic_publication_set s set status='PUBLISHED',checksum=encode(sha256(convert_to(
  c.manifest_sha256||'|'||c.admission_rules||'|D-141/'||c.frame_generation::text
  ||'|'||coalesce((select string_agg(m.semantic_id||':'||m.revision_id::text,'|' order by m.semantic_id)
  from ouf_sem.semantic_publication_member m where m.publication_set_id=s.publication_set_id),''),'UTF8')),'hex')
from d180_context c where s.publication_set_id=c.publication_set_id;

package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.domain.ItalianTermLabel;
import java.util.*;
import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.DC;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.SKOS;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Effects inside the proposal receipt transaction. All evidence is read locally. */
@Service
class CandidateAdoptionService {
  private static final int MAX_DESCRIPTION_LANGUAGES=16;
  private static final int MAX_DESCRIPTION_CODE_POINTS=4096;
  private final JdbcClient db;
  private final ObjectMapper json;
  private final DiscoveryService discovery;
  private final boolean live;
  private final OntopiaMirrorProvider configuredMirror;
  private final ReviewBatchLocks batchLocks;

  CandidateAdoptionService(JdbcClient db,ObjectMapper json,DiscoveryService discovery) {
    this(db,json,discovery,false);
  }

  CandidateAdoptionService(JdbcClient db,ObjectMapper json,DiscoveryService discovery,boolean live) {
    this(db,json,discovery,live,null,null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  CandidateAdoptionService(JdbcClient db,ObjectMapper json,DiscoveryService discovery,
      @org.springframework.beans.factory.annotation.Value("${ouf.semantic.row-model.live-catalog:false}") boolean live,
      OntopiaMirrorProvider configuredMirror, ReviewBatchLocks batchLocks) {
    this.live=live;
    this.discovery=discovery;
    this.db=db;
    this.json=json;
    this.configuredMirror=configuredMirror;
    this.batchLocks=batchLocks;
  }

  // Persist the exact projection only inside the authorized adoption transaction.
  // V33 admission, candidate immutability and the normal V19 identity checks still apply.
  TableDiscovery.CandidateRef capture(it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate term,
      String scope, java.time.Instant expires) {
    var request = UUID.randomUUID();
    var candidate = UUID.randomUUID();
    long generation = discovery.requireActiveFrame();
    db.sql("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject,
          provider_policy,completed_at) values(?,?,?,'SUCCEEDED',?,
          jsonb_build_object('frameDigest',cast(? as text),'frameGeneration',cast(? as bigint)),clock_timestamp())
        """).param(request).param(term.artifactType()).param(term.canonicalUri()).param(scope)
        .param(discovery.configurationDigest()).param(generation).update();
    db.sql("""
        insert into ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,canonical_uri,source_location,
            artifact_type,provider_trust,score,normalized_payload,content_bytes,content_hash,media_type,
            ontology_rdf,ontology_sha256,discovery_labels,expires_at,match_reasons)
        values(?,?,'ONTOPIA_MIRROR',?,?,?,'HIGH',1,'{}',?,encode(sha256(?),'hex'),?,
            ?,encode(sha256(?),'hex'),cast(? as jsonb),?,'["ASSERTED_CSV_PATH"]')
        """).param(candidate).param(request).param(term.canonicalUri()).param(term.sourceLocation())
        .param(term.artifactType()).param(term.content()).param(term.content()).param(term.mediaType())
        .param(term.ontologyProvenance()).param(term.ontologyProvenance()).param(json.valueToTree(term.labels()).toString())
        .param(java.sql.Timestamp.from(expires)).update();
    return new TableDiscovery.CandidateRef(request,candidate,null);
  }

  Map<String,Object> adopt(UUID request,UUID candidate,String jobSubject,String principal) {
    return adopt(request,candidate,jobSubject,principal,null,configuredMirror);
  }

  @Transactional(timeout=10)
  public Map<String,Object> adopt(UUID request,UUID candidate,String jobSubject,String principal,String tenant,
      OntopiaMirrorProvider selectedMirror) {
    return adopt(request,candidate,jobSubject,principal,tenant,selectedMirror,null);
  }

  @Transactional(timeout=10)
  public Map<String,Object> adopt(UUID request,UUID candidate,String jobSubject,String principal,String tenant,
      OntopiaMirrorProvider selectedMirror, DiscoveryAssessmentService.Receipt receipt) {
    var row=db.sql("""
        select c.canonical_uri,c.artifact_type,c.provider_id,c.source_location,c.media_type,c.content_hash,c.content_bytes,
               c.ontology_rdf,c.ontology_sha256,c.adopted_artifact_id,
               j.provider_policy #>> '{discoveryContext,origin,termsOrigin}'='MCP_ONBOARDING_METADATA_V2' residual,
               case when jsonb_typeof(c.discovery_labels->'it')='string' then c.discovery_labels->>'it' end discovered_italian,
               c.expires_at<=clock_timestamp() expired
          from ouf_sem.discovery_request j join ouf_sem.discovery_candidate c using(request_id)
         where j.request_id=:r and c.candidate_id=:c and j.created_by_subject=:actor and j.state='SUCCEEDED'
         for update of c,j
        """).param("r",request).param("c",candidate).param("actor",jobSubject).query().listOfRows().stream().findFirst()
        .orElseThrow(()->new NoSuchElementException("SEMANTIC_CANDIDATE_NOT_FOUND"));
    if (Boolean.TRUE.equals(row.get("residual")) && (receipt == null
        || receipt.binding().result().verdict() != TableDiscovery.Verdict.FIT
        || !receipt.binding().scope().equals(jobSubject)
        || !new TableDiscovery.CandidateRef(request,candidate,null).equals(receipt.binding().request().candidate())))
      throw new GovernanceService.Conflict("SEM_ASSESS_FIT_REQUIRED");
    String uri=(String)row.get("canonical_uri"), type=(String)row.get("artifact_type"), provider=(String)row.get("provider_id");
    boolean mirror = OntopiaMirrorProvider.ID.equals(provider);
    var release = selectedMirror == null ? configuredMirror : selectedMirror;
    String source = (String)row.get("source_location"), rdfHash = (String)row.get("content_hash");
    String companionHash = (String)row.get("ontology_sha256");
    var historical = mirror && release != null
        ? release.historicalLabel(uri, type, source, rdfHash, companionHash) : null;
    boolean verified = mirror && tenant != null && release != null && "application/n-triples".equals(row.get("media_type"))
        && release.verifiesCandidate(uri,type,source,rdfHash,companionHash);
    boolean expired = Boolean.TRUE.equals(row.get("expired"));
    UUID bound = (UUID) row.get("adopted_artifact_id");
    if (expired && bound == null) throw new GovernanceService.Conflict("CANDIDATE_EXPIRED");
    if (verified && !expired) {
      // Serialize proposals for this IRI, including across requests with different idempotency keys.
      db.sql("select 1 from pg_advisory_xact_lock(hashtextextended(:iri,166))")
          .param("iri",uri).query(Integer.class).single();
      withdrawNativeDraft(uri,tenant,principal,candidate);
    }

    Map<String,Object> existingReference = null;
    if (bound != null && (!verified || expired)) {
      existingReference = reference(request,candidate,jobSubject,bound,null,false);
      if (!mirror || expired || !Set.of("DRAFT","UNDER_REVIEW").contains(existingReference.get("status")))
        return existingReference;
    }

    var snapshot = new PublishedRdfSnapshot();
    Model model = snapshot.verifiedModel((byte[]) row.get("content_bytes"),(String) row.get("media_type"),rdfHash);
    try {
      Resource resource = model.getResource(uri);
      String italian = mirror ? ItalianTermLabel.select(resource,type) : null;
      if (italian == null && historical != null) italian = historical.value();
      if (verified && !expired) {
        UUID existing = db.sql("select artifact_id from ouf_sem.semantic_artifact where semantic_id=:iri and retired_at is null")
            .param("iri",uri).query(UUID.class).optional().orElse(null);
        if (existing != null)
          return reconcileMirror(request,candidate,jobSubject,principal,tenant,existing,row,resource,italian,historical);
      }
      if (existingReference != null) {
        if (italian != null) repairDraft(existingReference,italian,historical,tenant,principal,candidate);
        return existingReference;
      }

      // metadata() merges the companion into the model. Only live mode projects before that merge.
      String definition = live ? referenceDefinition(resource,type,provider,Boolean.TRUE.equals(row.get("residual"))).toString() : null;
      var metadata = metadata(resource,(byte[]) row.get("ontology_rdf"),companionHash);
      if (metadata.publisher() == null) throw new GovernanceService.Conflict("CANDIDATE_PUBLISHER_MISSING");
      if (!live) definition = referenceDefinition(resource,type,provider).toString();

      UUID artifact = db.sql("select ouf_sem.adopt_or_find_candidate(:c,:uri,:ns,:name,:actor,:publisher,:license,cast(:definition as jsonb),cast(:description as jsonb))")
          .param("c",candidate).param("uri",uri).param("ns",resource.getNameSpace()).param("name",resource.getLocalName())
          .param("actor",principal).param("publisher",metadata.publisher()).param("license",metadata.license())
          .param("definition",definition).param("description",json.valueToTree(metadata.descriptions()).toString())
          .query(UUID.class).single();

      if (mirror) {
        var inserted = db.sql("""
            select (detail_json->>'revisionId')::uuid from ouf_sem.audit_event
            where resource_type='CANDIDATE' and event_type='SEMANTIC_CANDIDATE_ADOPTED' and resource_id=:candidate
            """).param("candidate",candidate.toString()).query(UUID.class).optional().orElse(null);
        if (inserted != null) {
          if (!Objects.equals(italian,row.get("discovered_italian"))) db.sql("""
              update ouf_sem.artifact_revision
              set label_json=(label_json - 'it') || jsonb_strip_nulls(jsonb_build_object('it',cast(:italian as text)))
              where revision_id=:revision
              """).param("italian",italian).param("revision",inserted).update();
          if (historical != null) labelEvidence(inserted,historical,principal);
          certifyLive(inserted,type,definition);
          return reference(request,candidate,jobSubject,artifact,inserted,false);
        }
      }
      var result = reference(request,candidate,jobSubject,artifact,null,false);
      if (mirror && italian != null) repairDraft(result,italian,historical,tenant,principal,candidate);
      return result;
    } catch (DataAccessException e) {
      if (e.getMostSpecificCause() instanceof java.sql.SQLException sql) {
        if ("P1503".equals(sql.getSQLState()))
          throw new GovernanceService.Conflict("SEMANTIC_IDENTITY_MISMATCH","NAME_OR_ORIGIN_ALREADY_BOUND");
        if ("23514".equals(sql.getSQLState()) && sql.getMessage().contains("CANDIDATE_EXPIRED"))
          throw new GovernanceService.Conflict("CANDIDATE_EXPIRED");
      }
      throw e;
    } finally { model.close(); }
  }

  private void withdrawNativeDraft(String iri, String tenant, String actor, UUID candidate) {
    var occupied = db.sql("""
        select a.artifact_id,r.revision_id from ouf_sem.semantic_artifact a
        join ouf_sem.artifact_revision r using(artifact_id) where a.semantic_id=:iri and a.origin_kind in ('OUF','IMPORTED')
        """).param("iri", iri).query().listOfRows();
    if (occupied.isEmpty()) return;
    if (occupied.size() != 1) throw nativeReconciliationRequired();
    var artifact = (UUID)occupied.getFirst().get("artifact_id");
    var revision = (UUID)occupied.getFirst().get("revision_id");
    UUID batch = batchLocks.revision(revision,null,actor,null,false).member();
    var current = db.sql("""
        select r.lifecycle_status,r.created_by_subject,a.semantic_id,a.namespace,a.local_name,a.artifact_type,
          a.retired_at,(
            exists(select from ouf_sem.proposal_command_receipt c where c.operation='CREATE'
              and c.tenant_id=:tenant and c.principal_id=:actor and c.result_json->>'revisionId'=r.revision_id::text)
            or (not exists(select from ouf_sem.proposal_command_receipt c where c.operation='CREATE'
                    and c.result_json->>'revisionId'=r.revision_id::text)
                and (a.origin_kind='OUF' and exists(select from ouf_sem.audit_event e
                       where e.event_type='SEMANTIC_ARTIFACT_CREATED' and e.resource_type='ARTIFACT'
                         and e.resource_id=a.artifact_id::text and e.subject_ref=:actor
                         and e.detail_json->>'actorType'='HUMAN'
                         and e.detail_json #>> '{detail,revisionId}'=r.revision_id::text
                         and e.detail_json #>> '{detail,semanticId}'=a.semantic_id)
                     or a.origin_kind='IMPORTED' and exists(select from ouf_sem.revision_interchange_snapshot s
                         where s.revision_id=r.revision_id and s.imported_by_subject=:actor)))) owned,
          exists(select from ouf_sem.artifact_revision other
            where other.artifact_id=a.artifact_id and other.revision_id<>r.revision_id) multiple_revisions
        from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id)
        where r.revision_id=:revision for update of a
        """).param("tenant",tenant).param("actor",actor).param("revision",revision).query().singleRow();
    if (!iri.equals(current.get("semantic_id"))) return; // A concurrent adoption already released the IRI.
    if (!actor.equals(current.get("created_by_subject")) || !Boolean.TRUE.equals(current.get("owned"))
        || Boolean.TRUE.equals(current.get("multiple_revisions"))
        || current.get("retired_at") != null || !Set.of("DRAFT","UNDER_REVIEW").contains(current.get("lifecycle_status")))
      throw nativeReconciliationRequired();
    detachCollecting(batch,revision,tenant,actor,candidate,nativeReconciliationRequired().getMessage());
    resetReview(revision);
    db.sql("update ouf_sem.artifact_revision set row_version=row_version+1 where revision_id=:r")
        .param("r",revision).update();
    db.sql("""
        update ouf_sem.semantic_artifact set semantic_id=:archived,namespace=:namespace,local_name=:name,
          retired_at=clock_timestamp() where artifact_id=:artifact
        """).param("archived",TermGovernanceRules.WITHDRAWN_NAMESPACE + artifact)
        .param("namespace",TermGovernanceRules.WITHDRAWN_NAMESPACE).param("name",artifact.toString())
        .param("artifact",artifact).update();
    db.sql("""
        insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
        values(gen_random_uuid(),'SEMANTIC_NATIVE_DRAFT_WITHDRAWN',:actor,'REVISION',cast(:revision as text),
          cast(:evidence as jsonb))
        """).param("actor",actor).param("revision",revision).param("evidence",json.valueToTree(Map.of(
            "semanticId",iri,"namespace",current.get("namespace"),"localName",current.get("local_name"),
            "artifactType",current.get("artifact_type"),"artifactId",artifact,"candidateId",candidate)).toString()).update();
  }

  private static GovernanceService.Conflict nativeReconciliationRequired() {
    return new GovernanceService.Conflict("SEMANTIC_NATIVE_DRAFT_RECONCILIATION_REQUIRED", "OWNED_UNPUBLISHED_REVISION_REQUIRED");
  }

  private Map<String,Object> reconcileMirror(UUID request, UUID candidate, String jobSubject, String actor,
      String tenant, UUID artifact, Map<String,Object> incoming, Resource resource, String italian,
      OntopiaMirrorProvider.LabelEvidence historical) {
    var latest = db.sql("""
        select revision_id from ouf_sem.artifact_revision where artifact_id=:artifact order by revision_no desc limit 1
        """).param("artifact",artifact).query(UUID.class).single();
    var batch = batchLocks.revision(latest,null,actor,null,false).member();
    var rows = db.sql("""
        select r.revision_no,r.lifecycle_status,r.definition_json::text definition,
          case when jsonb_typeof(r.label_json->'it')='string' then r.label_json->>'it' end italian,
          o.origin_id,s.content_hash,s.media_type,s.content_bytes,
          ouf_sem.adoption_provenance(o,s)::text provenance,
          case when o.publisher is null and s.adoption_source is null then s.content_bytes end legacy_bytes,
          exists(select from ouf_sem.audit_event e join ouf_sem.discovery_candidate c on c.candidate_id::text=e.resource_id
             join ouf_sem.discovery_request j using(request_id)
             where e.event_type='SEMANTIC_CANDIDATE_ADOPTED' and e.resource_type='CANDIDATE'
               and e.detail_json->>'revisionId'=r.revision_id::text and c.adopted_artifact_id=a.artifact_id
               and j.created_by_subject=:subject) owned,
          (select e.detail_json->>'value' from ouf_sem.audit_event e where e.resource_type='REVISION'
             and e.resource_id=r.revision_id::text and e.event_type='SEMANTIC_ADOPTION_LABEL_RESOLVED'
             and jsonb_exists(e.detail_json,'sourceRef')
             order by e.occurred_at desc,e.event_id desc limit 1) historical_label
        from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id)
        join ouf_sem.revision_adoption b using(revision_id)
        join ouf_sem.immutable_semantic_snapshot s using(snapshot_id)
        join ouf_sem.external_semantic_origin o on o.origin_id=s.origin_id and o.artifact_id=a.artifact_id
        where r.revision_id=:revision and a.origin_kind='EXTERNAL' and a.retired_at is null
          and a.artifact_type=:kind and o.canonical_uri=a.semantic_id and o.provider_id='ONTOPIA_MIRROR'
          and (not jsonb_exists(r.definition_json,'adoptionProvenance')
               or r.definition_json->'adoptionProvenance'=ouf_sem.adoption_provenance(o,s))
        """).param("revision",latest).param("kind",incoming.get("artifact_type"))
        .param("subject",jobSubject).query().listOfRows();
    if (rows.size() != 1)
      throw new GovernanceService.Conflict("SEMANTIC_IDENTITY_MISMATCH","TYPE_OR_PROVENANCE_UNMATCHED");
    var previous = rows.getFirst();
    String state = (String) previous.get("lifecycle_status");
    boolean editable = Set.of("DRAFT","UNDER_REVIEW").contains(state);
    if (!editable && !"ACTIVE".equals(state)) throw new GovernanceService.Conflict("SEMANTIC_REVISION_UNAVAILABLE");
    if (editable && !Boolean.TRUE.equals(previous.get("owned"))) throw new NoSuchElementException("SEMANTIC_CANDIDATE_NOT_FOUND");
    boolean sameGraph = equivalent(resource.getModel(),incoming,previous);
    String type = (String) incoming.get("artifact_type");
    String definition = live ? referenceDefinition(resource,type,OntopiaMirrorProvider.ID).toString() : null;
    var metadata = metadata(resource,(byte[]) incoming.get("ontology_rdf"),(String) incoming.get("ontology_sha256"));
    if (metadata.publisher() == null) throw new GovernanceService.Conflict("CANDIDATE_PUBLISHER_MISSING");
    var provenance = provenance(previous);
    boolean equivalent = sameGraph && Objects.equals(metadata.publisher(),provenance.path("publisher").textValue())
        && Objects.equals(metadata.license(),provenance.path("license").textValue());
    if (equivalent && italian == null) italian = (String) previous.get("historical_label");
    boolean labelChanged = !Objects.equals(previous.get("italian"),italian);
    UUID target = latest;

    if (!equivalent || !editable && labelChanged) {
      if (editable) {
        detachCollecting(batch,latest,tenant,actor,candidate,"ADOPTION_RECONCILIATION_REQUIRED");
        resetReview(latest);
        db.sql("update ouf_sem.artifact_revision set row_version=row_version+1 where revision_id=:r")
            .param("r",latest).update();
      }
      if (!live) definition = referenceDefinition(resource,type,OntopiaMirrorProvider.ID).toString();
      target = createSuccessor(candidate,artifact,latest,previous,actor,incoming,metadata,definition,italian,equivalent);
      if (editable) audit("SEMANTIC_ADOPTION_SUPERSEDED",actor,"REVISION",latest,Map.of("successorRevisionId",target));
      if (historical != null) labelEvidence(target,historical,actor);
      else if (equivalent && italian != null && italian.equals(previous.get("historical_label"))) {
        db.sql("""
            insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
            select gen_random_uuid(),event_type,:actor,resource_type,cast(:target as text),detail_json
            from ouf_sem.audit_event where event_type='SEMANTIC_ADOPTION_LABEL_RESOLVED' and resource_type='REVISION'
              and resource_id=cast(:previous as text) and detail_json->>'value'=:italian
              and jsonb_exists(detail_json,'sourceRef')
            order by occurred_at desc,event_id desc limit 1
            """).param("actor",actor).param("target",target).param("previous",latest).param("italian",italian).update();
      }
    } else if (labelChanged) {
      updateLabel(batch,latest,tenant,actor,candidate,italian,historical);
    }
    UUID bound = (UUID) incoming.get("adopted_artifact_id");
    if (bound == null) {
      bindCandidate(request,candidate,artifact);
    } else {
      if (!artifact.equals(bound)) throw new GovernanceService.Conflict("SEMANTIC_IDENTITY_MISMATCH");
      boolean timely = db.sql("select expires_at>clock_timestamp() from ouf_sem.discovery_candidate where candidate_id=:c")
          .param("c",candidate).query(Boolean.class).single();
      if (!timely) throw new GovernanceService.Conflict("CANDIDATE_EXPIRED");
    }
    if (target.equals(latest)) {
      db.sql("""
          insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
          select gen_random_uuid(),'SEMANTIC_CANDIDATE_RECONCILED',:actor,'CANDIDATE',cast(:candidate as text),
            jsonb_build_object('revisionId',cast(:revision as uuid))
          where not exists(select from ouf_sem.audit_event where resource_type='CANDIDATE'
            and resource_id=cast(:candidate as text) and event_type in ('SEMANTIC_CANDIDATE_ADOPTED','SEMANTIC_CANDIDATE_RECONCILED')
            and detail_json->>'revisionId'=cast(:revision as text))
          """).param("actor",actor).param("candidate",candidate).param("revision",target).update();
    }
    return reference(request,candidate,jobSubject,artifact,target,false);
  }

  private boolean equivalent(Model incoming, Map<String,Object> candidate, Map<String,Object> snapshot) {
    byte[] bytes = (byte[]) snapshot.get("content_bytes");
    String hash = (String) snapshot.get("content_hash");
    if (hash.equals(candidate.get("content_hash")) && snapshot.get("media_type").equals(candidate.get("media_type"))) {
      PublishedRdfSnapshot.verifyHash(bytes,hash);
      return Arrays.equals(bytes,(byte[]) candidate.get("content_bytes"));
    }
    var previous = new PublishedRdfSnapshot().verifiedModel(bytes,(String) snapshot.get("media_type"),hash);
    try { return incoming.isIsomorphicWith(previous); }
    finally { previous.close(); }
  }

  private UUID createSuccessor(UUID candidate, UUID artifact, UUID prior, Map<String,Object> previous, String actor,
      Map<String,Object> incoming, Metadata metadata, String definition, String italian, boolean labelOnly) {
    UUID revision = UUID.randomUUID(), snapshot = UUID.randomUUID();
    var source = new LinkedHashMap<String,Object>();
    source.put("sourceLocation",incoming.get("source_location"));
    source.put("publisher",metadata.publisher());
    source.put("license",metadata.license());
    source.put("licenseWarning",metadata.license() == null ? "licenza mancante" : null);
    db.sql("""
        insert into ouf_sem.immutable_semantic_snapshot(snapshot_id,origin_id,content_hash,media_type,
          content_bytes,ontology_rdf,ontology_sha256,retrieved_at,adoption_source)
        select :snapshot,:origin,content_hash,media_type,content_bytes,ontology_rdf,ontology_sha256,
          transaction_timestamp(),cast(:source as jsonb)
        from ouf_sem.discovery_candidate where candidate_id=:candidate
        """).param("snapshot",snapshot).param("origin",previous.get("origin_id")).param("candidate",candidate)
        .param("source",json.valueToTree(source).toString()).update();

    int number = ((Number) previous.get("revision_no")).intValue() + 1;
    String projected = labelOnly ? (String) previous.get("definition") : definition;
    db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,artifact_id,revision_no,lifecycle_status,
          semantic_version,label_json,description_json,definition_json,created_by_subject)
        select :revision,:artifact,:number,'DRAFT',:version,
          (case when :labelOnly then prior.label_json else c.discovery_labels end - 'it')
            || jsonb_strip_nulls(jsonb_build_object('it',cast(:italian as text))),
          case when :labelOnly then prior.description_json else cast(:description as jsonb) end,
          cast(:definition as jsonb) || jsonb_build_object('adoptionProvenance',ouf_sem.adoption_provenance(o,s)),
          :actor from ouf_sem.discovery_candidate c cross join ouf_sem.immutable_semantic_snapshot s
          join ouf_sem.external_semantic_origin o using(origin_id) cross join ouf_sem.artifact_revision prior
        where c.candidate_id=:candidate and s.snapshot_id=:snapshot and prior.revision_id=:prior
        """).param("revision",revision).param("artifact",artifact).param("number",number)
        .param("version","1.0.0+adoption."+number).param("labelOnly",labelOnly).param("italian",italian)
        .param("description",json.valueToTree(metadata.descriptions()).toString()).param("definition",projected)
        .param("actor",actor).param("candidate",candidate).param("snapshot",snapshot).param("prior",prior).update();
    db.sql("insert into ouf_sem.revision_adoption values(:revision,:snapshot)")
        .param("revision",revision).param("snapshot",snapshot).update();
    certifyLive(revision,(String) incoming.get("artifact_type"),definition);
    db.sql("""
        select ouf_sem.compute_impact(coalesce((select revision_id from ouf_sem.artifact_active_revision
          where artifact_id=:artifact),:prior),:revision,:actor)
        """).param("artifact",artifact).param("prior",prior).param("revision",revision).param("actor",actor)
        .query(UUID.class).single();
    audit("SEMANTIC_CANDIDATE_ADOPTED",actor,"CANDIDATE",candidate,
        Map.of("artifactId",artifact,"revisionId",revision,"snapshotId",snapshot));
    return revision;
  }

  private void certifyLive(UUID revision, String type, String projection) {
    if (!liveMirror(type,OntopiaMirrorProvider.ID)) return;
    db.sql("""
        insert into ouf_sem.live_mirror_adoption(revision_id,definition_sha256)
        select r.revision_id,sha256(convert_to(r.definition_json::text,'UTF8'))
        from ouf_sem.artifact_revision r join ouf_sem.revision_adoption b using(revision_id)
        join ouf_sem.immutable_semantic_snapshot s using(snapshot_id)
        join ouf_sem.external_semantic_origin o on o.origin_id=s.origin_id and o.artifact_id=r.artifact_id
        where r.revision_id=:revision and o.provider_id='ONTOPIA_MIRROR'
          and r.definition_json=(cast(:projection as jsonb) ||
            jsonb_build_object('adoptionProvenance',ouf_sem.adoption_provenance(o,s)))
        """).param("revision",revision).param("projection",projection).update();
  }

  private void repairDraft(Map<String,Object> result, String italian, OntopiaMirrorProvider.LabelEvidence evidence,
      String tenant, String actor, UUID candidate) {
    if (!Set.of("DRAFT","UNDER_REVIEW").contains(result.get("status"))) return;
    var revision = (UUID) result.get("revisionId");
    var batch = batchLocks.revision(revision,null,actor,null,false).member();
    var row = db.sql("""
        select case when jsonb_typeof(label_json->'it')='string' then label_json->>'it' end italian,
          lifecycle_status,row_version from ouf_sem.artifact_revision where revision_id=:r
        """).param("r",revision).query().singleRow();
    if (!Set.of("DRAFT","UNDER_REVIEW").contains(row.get("lifecycle_status")))
      throw new GovernanceService.Conflict("DRAFT_VERSION_CONFLICT");
    if (!italian.equals(row.get("italian"))) {
      updateLabel(batch,revision,tenant,actor,candidate,italian,evidence);
      result.put("expectedRowVersion",((Number) row.get("row_version")).longValue()+1);
      result.put("status","DRAFT");
      for (String key : List.of("challengeId","challengeStatus","trustedApprovalRef")) result.remove(key);
    }
  }

  private void updateLabel(UUID batch, UUID revision, String tenant, String actor, UUID candidate,
      String italian, OntopiaMirrorProvider.LabelEvidence evidence) {
    detachCollecting(batch,revision,tenant,actor,candidate,"ADOPTION_RECONCILIATION_REQUIRED");
    resetReview(revision);
    db.sql("""
        update ouf_sem.artifact_revision set
          label_json=(label_json - 'it') || jsonb_strip_nulls(jsonb_build_object('it',cast(:label as text))),
          row_version=row_version+1 where revision_id=:revision
        """).param("label",italian).param("revision",revision).update();
    if (evidence != null) labelEvidence(revision,evidence,actor);
    else audit("SEMANTIC_ADOPTION_LABEL_CORRECTED",actor,"REVISION",revision,Map.of("candidateId",candidate));
  }

  private void detachCollecting(UUID batch, UUID revision, String tenant, String actor, UUID candidate, String error) {
    if (batch == null) return;
    boolean collecting = db.sql("""
        select state='COLLECTING' and tenant_id=:tenant and principal_id=:actor
        from ouf_sem.review_batch where review_batch_id=:batch
        """).param("tenant",tenant).param("actor",actor).param("batch",batch).query(Boolean.class).single();
    if (!collecting) throw new GovernanceService.Conflict(error,"REVIEW_BATCH_DECISION_REQUIRED");
    batchLocks.remove(batch,revision,actor,candidate.toString());
  }

  private void resetReview(UUID revision) {
    db.sql("update ouf_sem.approval_challenge set status='EXPIRED' where revision_id=:r and status='OPEN'")
        .param("r",revision).update();
    db.sql("update ouf_sem.artifact_revision set lifecycle_status='DRAFT',content_hash=null where revision_id=:r")
        .param("r",revision).update();
  }

  private void audit(String event, String actor, String type, UUID id, Map<String,?> detail) {
    db.sql("""
        insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
        values(gen_random_uuid(),:event,:actor,:type,cast(:id as text),cast(:detail as jsonb))
        """).param("event",event).param("actor",actor).param("type",type).param("id",id)
        .param("detail",json.valueToTree(detail).toString()).update();
  }

  private void labelEvidence(UUID revision, OntopiaMirrorProvider.LabelEvidence evidence, String actor) {
    db.sql("""
        insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
        values(gen_random_uuid(),'SEMANTIC_ADOPTION_LABEL_RESOLVED',:actor,'REVISION',cast(:r as text),cast(:evidence as jsonb))
        """).param("actor",actor).param("r",revision).param("evidence",json.valueToTree(evidence).toString()).update();
  }

  Map<String,Object> reference(UUID request,UUID candidate,String jobSubject,UUID artifact,UUID target,boolean replay) {
    var rows=db.sql("""
        select a.semantic_id,r.revision_id,r.row_version,r.lifecycle_status,c.adopted_at,
               exists(select from ouf_sem.audit_event e where e.event_type='SEMANTIC_ADOPTION_SUPERSEDED'
                 and e.resource_type='REVISION' and e.resource_id=r.revision_id::text) superseded,
               ouf_sem.adoption_provenance(o,s)::text provenance, s.media_type,
               case when o.publisher is null and s.adoption_source is null then s.content_bytes end legacy_bytes,
               exists(select 1 from ouf_sem.discovery_candidate original
                      join ouf_sem.discovery_request job using(request_id)
                      join ouf_sem.audit_event e on e.resource_type='CANDIDATE' and e.event_type='SEMANTIC_CANDIDATE_ADOPTED'
                        and e.resource_id=original.candidate_id::text and e.detail_json->>'revisionId'=r.revision_id::text
                      where original.adopted_artifact_id=a.artifact_id and job.created_by_subject=:actor) same_subject
        from ouf_sem.discovery_candidate c join ouf_sem.discovery_request j using(request_id)
        join ouf_sem.semantic_artifact a on a.artifact_id=:artifact and a.semantic_id=c.canonical_uri
          and a.artifact_type=c.artifact_type
        join ouf_sem.artifact_revision r on r.artifact_id=a.artifact_id
        join ouf_sem.revision_adoption b on b.revision_id=r.revision_id
        join ouf_sem.immutable_semantic_snapshot s on s.snapshot_id=b.snapshot_id
        join ouf_sem.external_semantic_origin o on o.origin_id=s.origin_id and o.artifact_id=a.artifact_id
          and o.provider_id=c.provider_id and o.canonical_uri=c.canonical_uri
          and (o.provider_id='ONTOPIA_MIRROR' or (o.provider_trust=c.provider_trust
               and o.provider_name is not distinct from c.provider_name)
            or (o.provider_trust is null and o.provider_name is null and c.provider_name is null
              and c.adopted_artifact_id=a.artifact_id and c.adopted_at is not null
              and exists(select from ouf_sem.audit_event e
                where e.event_type='SEMANTIC_CANDIDATE_ADOPTED' and e.resource_type='CANDIDATE'
                  and e.resource_id=c.candidate_id::text and e.detail_json @> jsonb_build_object(
                    'requestId',c.request_id,'artifactId',a.artifact_id,'revisionId',r.revision_id,'snapshotId',s.snapshot_id))))
        where (c.adopted_artifact_id is null or c.adopted_artifact_id=a.artifact_id)
          and (cast(:target as uuid) is null or r.revision_id=:target)
          and ((s.content_hash=c.content_hash and s.media_type=c.media_type
                 and s.ontology_sha256 is not distinct from c.ontology_sha256
                 and coalesce(s.adoption_source->>'sourceLocation',o.source_url)=c.source_location)
               or (o.provider_id='ONTOPIA_MIRROR' and exists(
                 select from ouf_sem.audit_event e where e.resource_type='CANDIDATE'
                   and e.resource_id=c.candidate_id::text and e.detail_json->>'revisionId'=r.revision_id::text
                   and e.event_type in ('SEMANTIC_CANDIDATE_ADOPTED','SEMANTIC_CANDIDATE_RECONCILED'))))
          and (not jsonb_exists(r.definition_json,'adoptionProvenance')
               or r.definition_json->'adoptionProvenance'=ouf_sem.adoption_provenance(o,s))
          and c.candidate_id=:candidate and j.request_id=:request and j.created_by_subject=:actor and j.state='SUCCEEDED'
        """).param("artifact",artifact).param("candidate",candidate).param("request",request)
        .param("actor",jobSubject).param("target",target).query().listOfRows();
    if(rows.isEmpty())throw new GovernanceService.Conflict("SEMANTIC_IDENTITY_MISMATCH","TYPE_OR_PROVENANCE_UNMATCHED");
    if(rows.size()>1)throw new GovernanceService.Conflict("ADOPTION_RECONCILIATION_REQUIRED");
    var revision=rows.get(0);
    if (Boolean.TRUE.equals(revision.get("superseded")))
      throw new GovernanceService.Conflict(TermGovernanceRules.Issue.SUPERSEDED_ADOPTION.code);
    var id=(UUID)revision.get("revision_id");
    var status=(String)revision.get("lifecycle_status");
    Map<String,Object> result=new LinkedHashMap<>();
    if("ACTIVE".equals(status)) {
      var publications=db.sql("""
          select m.publication_set_id from ouf_sem.semantic_publication_member m
          join ouf_sem.semantic_publication_set p using(publication_set_id)
          join ouf_sem.artifact_active_revision ar using(revision_id)
          join ouf_sem.audit_event e on e.event_type='SEMANTIC_PUBLISHED' and e.resource_type='REVISION'
            and e.resource_id=m.revision_id::text and e.detail_json->>'publicationSetId'=m.publication_set_id::text
          where m.revision_id=:r and ar.artifact_id=:a and m.semantic_id=:uri and p.status='PUBLISHED'
          """).param("r",id).param("a",artifact).param("uri",revision.get("semantic_id")).query(UUID.class).list();
      if(publications.size()!=1)throw new GovernanceService.Conflict("PUBLICATION_RECONCILIATION_REQUIRED");
      result.put("publicationSetId",publications.get(0));
    } else if("DRAFT".equals(status)||"UNDER_REVIEW".equals(status)) {
      if(!Boolean.TRUE.equals(revision.get("same_subject")))throw new NoSuchElementException("SEMANTIC_CANDIDATE_NOT_FOUND");
      if("UNDER_REVIEW".equals(status)) {
        var challenges=db.sql("""
            select challenge_id,case when status='OPEN' and expires_at<=clock_timestamp() then 'EXPIRED' else status end status
            from ouf_sem.approval_challenge where revision_id=:r and status in ('OPEN','APPROVED')
              and target_content_hash=(select content_hash from ouf_sem.artifact_revision where revision_id=:r)
            """).param("r",id).query().listOfRows();
        if(challenges.size()!=1)throw new GovernanceService.Conflict("REVIEW_RECONCILIATION_REQUIRED");
        var challenge=challenges.get(0);
        result.put("challengeId",challenge.get("challenge_id"));
        result.put("challengeStatus",challenge.get("status"));
        result.put("trustedApprovalRef","ths://semantic-approval-challenges/"+challenge.get("challenge_id"));
      }
    } else throw new GovernanceService.Conflict("SEMANTIC_REVISION_UNAVAILABLE");
    result.put("provenance",provenance(revision));
    result.put("requestId",request);
    result.put("candidateId",candidate);
    result.put("artifactId",artifact);
    result.put("revisionId",id);
    result.put("semanticId",revision.get("semantic_id"));
    result.put("expectedRowVersion",revision.get("row_version"));
    result.put("status",status);
    if (!replay && revision.get("adopted_at") == null) bindCandidate(request,candidate,artifact);
    return result;
  }

  private void bindCandidate(UUID request, UUID candidate, UUID artifact) {
    int changed = db.sql("""
        update ouf_sem.discovery_candidate set adopted_artifact_id=:a,adopted_at=clock_timestamp()
        where request_id=:r and candidate_id=:c and adopted_at is null and expires_at>clock_timestamp()
        """).param("a",artifact).param("r",request).param("c",candidate).update();
    if (changed!=1) throw new GovernanceService.Conflict("CANDIDATE_EXPIRED");
  }

  private JsonNode provenance(Map<String,Object> revision) {
    com.fasterxml.jackson.databind.node.ObjectNode source;
    try {source=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree((String)revision.get("provenance"));}
    catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException("ADOPTION_PROVENANCE_INVALID",e);}
    // V4 did not extract publisher/license. Read the exact snapshot bound by V13's adoption evidence.
    if(revision.get("legacy_bytes") instanceof byte[] bytes) {
      Model model=new PublishedRdfSnapshot().verifiedModel(bytes,(String)revision.get("media_type"),source.get("rdfSha256").asText());
      try {
        var terms=metadata(model.getResource(source.get("canonicalUri").asText()),(byte[])null,null);
        if(terms.publisher()==null)throw new GovernanceService.Conflict("CANDIDATE_PUBLISHER_MISSING");
        source.put("publisher",terms.publisher());
        source.put("license",terms.license());
        source.put("licenseWarning",terms.license()==null?"licenza mancante":null);
      } finally {model.close();}
    }
    return source;
  }

  static final String ORIGINAL_NOTE =
        "Si adotta la definizione nazionale originale. Può riferirsi a più tipi di oggetti o a tipi esterni "
        + "al catalogo. L'approvazione non aggiunge vincoli e l'uso nel CSV va verificato.";

  private boolean liveMirror(String type,String provider) {
    return live && it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider.ID.equals(provider)
        && ("PROPERTY".equals(type) || "RELATIONSHIP".equals(type));
  }

  JsonNode referenceDefinition(Resource subject,String type,String provider) {
    return referenceDefinition(subject,type,provider,false);
  }

  private JsonNode referenceDefinition(Resource subject,String type,String provider,boolean residual) {
    var definition=json.createObjectNode();
    if(liveMirror(type,provider) || residual && live && "PROPERTY".equals(type)
        && subject.hasProperty(org.apache.jena.vocabulary.RDF.type,org.apache.jena.vocabulary.OWL.DatatypeProperty)) {
      definition.set("domainRefs",json.valueToTree(assertedNames(subject,RDFS.domain)));
      // A literal datatype is not a class dependency. Keep the complete range in the RDF snapshot.
      if(subject.hasProperty(org.apache.jena.vocabulary.RDF.type,org.apache.jena.vocabulary.OWL.ObjectProperty))
        definition.set("rangeRefs",json.valueToTree(assertedNames(subject,RDFS.range)));
    } else if("RELATIONSHIP".equals(type)) {
      definition.set("domainRefs",json.valueToTree(references(subject,RDFS.domain)));
      definition.set("rangeRefs",json.valueToTree(references(subject,RDFS.range)));
    } else if("CONCEPT".equals(type)) {
      var schemes=references(subject,SKOS.inScheme);
      if(schemes.size()!=1)throw new GovernanceService.Conflict("CANDIDATE_VOCABULARY_UNRESOLVED");
      definition.put("vocabularyRef",schemes.first());
    }
    return definition;
  }

  static SortedSet<String> assertedNames(Resource subject,Property predicate) {
    var result=new TreeSet<String>();
    var statements=subject.listProperties(predicate);
    try {
      while(statements.hasNext()) {
        var target=statements.next().getObject();
        if(target.isURIResource())result.add(target.asResource().getURI());
        else if(!target.isAnon())throw new GovernanceService.Conflict("CANDIDATE_REFERENCE_UNRESOLVED");
        // A blank node can denote a union or restriction. Its operands are not separate assertions.
      }
    } finally {statements.close();}
    return result;
  }

  private SortedSet<String> references(Resource subject,Property predicate) {
    var result=new TreeSet<String>();
    var statements=subject.listProperties(predicate);
    try {
      while(statements.hasNext()) {
        RDFNode target=statements.next().getObject();
        if(!target.isURIResource())throw new GovernanceService.Conflict("CANDIDATE_REFERENCE_UNRESOLVED");
        result.add(target.asResource().getURI());
      }
    } finally {statements.close();}
    if(result.isEmpty())throw new GovernanceService.Conflict("CANDIDATE_REFERENCE_UNRESOLVED");
    long known=db.sql("select count(*) from ouf_sem.semantic_artifact where semantic_id=any(:refs)")
        .param("refs",result.toArray(String[]::new)).query(Long.class).single();
    if(known!=result.size())throw new GovernanceService.Conflict("CANDIDATE_REFERENCE_UNRESOLVED");
    return result;
  }

  record Metadata(String publisher,String license,Map<String,String> descriptions){}

  static Metadata metadata(Resource resource,byte[] ontology,String ontologyHash) {
    var descriptions=descriptions(resource);
    if(ontology!=null){
      var companion=new PublishedRdfSnapshot().verifiedModel(ontology,"application/n-triples",ontologyHash);
      try {resource.getModel().add(companion);}
      finally {companion.close();}
    }
    var sources=new ArrayList<Resource>();
    var links=resource.listProperties(RDFS.isDefinedBy);
    try {
      while(links.hasNext()) {
        RDFNode node=links.next().getObject();
        if(node.isURIResource())sources.add(node.asResource());
      }
    } finally {links.close();}
    return new Metadata(metadata(resource,sources,"publisher"),metadata(resource,sources,"license"),descriptions);
  }

  static Map<String,String> descriptions(Resource subject){
    var result=new TreeMap<String,String>();
    for(Property predicate:List.of(RDFS.comment,SKOS.definition,DCTerms.description,DC.description)){
      var values=new TreeMap<String,String>();
      var statements=subject.listProperties(predicate);
      try {
        while(statements.hasNext()){
          RDFNode node=statements.next().getObject();
          if(!node.isLiteral())continue;
          Literal literal=node.asLiteral();
          String language=literal.getLanguage().toLowerCase(Locale.ROOT);
          String value=literal.getLexicalForm().strip();
          if(language.length()>63 || value.isEmpty() || value.indexOf('\0')>=0)continue;
          if(value.codePointCount(0,value.length())>MAX_DESCRIPTION_CODE_POINTS)
            value=value.substring(0,value.offsetByCodePoints(0,MAX_DESCRIPTION_CODE_POINTS));
          values.merge(language.isEmpty()?"und":language,value,(a,b)->a.compareTo(b)<=0?a:b);
          if(values.size()>MAX_DESCRIPTION_LANGUAGES)values.pollLastEntry();
        }
      } finally {statements.close();}
      values.forEach(result::putIfAbsent);
    }
    while(result.size()>MAX_DESCRIPTION_LANGUAGES)result.pollLastEntry();
    return result;
  }

  private static String metadata(Resource resource,List<Resource> definingResources,String field) {
    var values=new TreeSet<String>();
    collect(resource,field,values);
    if(values.isEmpty())for(var defining:definingResources)collect(defining,field,values);
    if(values.size()>1)throw new GovernanceService.Conflict("CANDIDATE_METADATA_AMBIGUOUS");
    return values.isEmpty()?null:values.first();
  }

  private static void collect(Resource subject,String field,Set<String> values) {
    for(String ns:List.of("http://purl.org/dc/terms/","http://purl.org/dc/elements/1.1/")) {
      var statements=subject.listProperties(subject.getModel().createProperty(ns+field));
      try {
        while(statements.hasNext()) {
          RDFNode node=statements.next().getObject();
          String value=node.isURIResource()?node.asResource().getURI():node.isLiteral()?node.asLiteral().getString():null;
          if(value==null || value.isBlank())throw new GovernanceService.Conflict("CANDIDATE_METADATA_UNRESOLVED");
          values.add(value);
        }
      } finally {statements.close();}
    }
  }
}

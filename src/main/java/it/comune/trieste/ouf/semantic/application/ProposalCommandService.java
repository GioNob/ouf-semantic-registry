package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.SourceColumn;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Fixed owner commands. Receipts are scoped to authenticated tenant and principal. */
@Service
public class ProposalCommandService {
  private final JdbcClient db;
  private final ObjectMapper json;
  private final ArtifactService artifacts;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private ReferenceRevisions references;
  private final ValidationService validation;
  private final GovernanceService governance;
  private final InterchangeService interchange;
  private final CandidateAdoptionService adoption;
  private final ProposalObservation observation;
  private final ReviewBatchService batches;
  private final ReviewBatchProperties batchProperties;
  private final ReviewBatchLocks batchLocks;
  private final DiscoveryAssessmentService assessments;
  public ProposalCommandService(JdbcClient db,ObjectMapper json,ArtifactService artifacts,
      ValidationService validation,GovernanceService governance,InterchangeService interchange,CandidateAdoptionService adoption,
      ReviewBatchService batches,ReviewBatchProperties batchProperties,ReviewBatchLocks batchLocks,ProposalObservation observation,
      DiscoveryAssessmentService assessments) {
    this.assessments=assessments;
    this.observation=observation;
    this.batchProperties=batchProperties;
    this.batches=batches;this.batchLocks=batchLocks;
    this.adoption=adoption;
    this.db=db;this.json=json;this.artifacts=artifacts;this.validation=validation;this.governance=governance;this.interchange=interchange;
  }
  @Transactional(timeout=10)
  public Map<String,Object> adopt(PrincipalContext principal,String key,UUID requestId,UUID candidateId) {
    if(principal.actorType()!=PrincipalContext.ActorType.HUMAN)
      throw new GovernanceService.Forbidden("SEM_HUMAN_REQUIRED");
    String jobSubject=SemanticDiscoveryDelegation.jobSubject(principal,json);
    return execute(principal.tenantId(),principal.subjectId(),key,"ADOPT",
        Map.of("requestId",requestId,"candidateId",candidateId,"jobSubject",jobSubject),
        ()->resolveAdoptionChallenge(adoption.adopt(requestId,candidateId,jobSubject,principal.subjectId(),principal.tenantId(),null)),stored->{
          var current=resolveAdoptionChallenge(adoption.reference(requestId,candidateId,jobSubject,
              receiptRevision(stored.get("artifactId")),receiptRevision(stored.get("revisionId")),true));
          current.put("receiptSemantics",stored.get("receiptSemantics"));
          current.put("runtimeAuthorityIssued",false);
          current.put("notReleaseAcceptance",true);
          var projection=decode(encode(current));
          if(!projection.equals(stored))projection.put("receiptSemantics","CURRENT_ADOPTION_REFERENCE");
          return projection;
        });
  }
  private org.springframework.transaction.support.TransactionTemplate assessmentTx;

  @org.springframework.beans.factory.annotation.Autowired
  public void assessmentTransactions(org.springframework.transaction.PlatformTransactionManager manager) {
    assessmentTx = new org.springframework.transaction.support.TransactionTemplate(manager);
    assessmentTx.setTimeout(10);
  }

  public Map<String,Object> adoptAssessed(PrincipalContext principal,String key,String analysis,UUID ref,
      TableDiscovery.CurrentContext context,DiscoveryAssessmentService.AuthorityGeneration generation,
      Supplier<DiscoveryAssessmentService.AuthorityGeneration> active) {
    if(principal.actorType()!=PrincipalContext.ActorType.HUMAN)
      throw new GovernanceService.Forbidden("SEM_HUMAN_REQUIRED");
    assessments.requireEnabled();
    String scope=SemanticDiscoveryDelegation.jobSubject(principal,json);
    var selected = assessments.adoptionPin(ref, analysis, scope, principal.tenantId());
    var response = assessmentTx.execute(status -> execute(principal.tenantId(),principal.subjectId(),key,"ADOPT",
        Map.of("analysisId",analysis,"assessRef",ref,"jobSubject",scope),()->{
          var receipt=assessments.requireFit(ref,analysis,scope,context,principal.tenantId(),selected,generation,active);
          var binding=receipt.binding();
          var candidate=binding.request().candidate();
          Map<String,Object> result;
          var csv = binding.csv();
          var publication = csv == null ? binding.published() : csv.publication();
          if(publication!=null) {
            result = activeReference(publication, candidate, binding.discovered() == null ? null : binding.discovered().iri());
          } else {
            try {
              if (csv != null && (binding.discovered() == null ||
                  !csv.term().iri().equals(binding.discovered().iri()) ||
                  !csv.term().type().equals(binding.discovered().type()))) {
                var exact = selected.ontology().csvCandidate(csv.term().iri(), csv.term().type());
                candidate = adoption.capture(exact, scope, receipt.expiresAt());
              }
              result=resolveAdoptionChallenge(adoption.adopt(candidate.requestId(),candidate.candidateId(),scope,
                  principal.subjectId(),principal.tenantId(),selected == null ? null : selected.ontology().mirror(),receipt));
            } catch (GovernanceService.Conflict conflict) {
              if("CANDIDATE_EXPIRED".equals(conflict.getMessage()))
                throw new GovernanceService.Conflict("SEM_ASSESS_BINDING_STALE");
              throw conflict;
            }
            result.put("semanticVersion",db.sql("select semantic_version from ouf_sem.artifact_revision where revision_id=:id")
                .param("id",result.get("revisionId")).query(String.class).single());
          }
          if (csv != null && !csv.term().iri().equals(result.get("semanticId")))
            throw new GovernanceService.Conflict("SEM_ASSESS_BINDING_STALE");
          if (selected != null && "ACTIVE".equals(result.get("status"))) {
            var set = selected.view().catalog().publicationSetId();
            // The original audit event can predate the selected set. Require this exact revision there.
            if (csv != null) {
              assessments.requireCurrentPublication(receiptRevision(result.get("revisionId")), set);
              result.put("publicationSetId", set);
            } else if (!set.equals(receiptRevision(result.get("publicationSetId")))) {
              throw new GovernanceService.Conflict("SEM_ASSESS_BINDING_STALE");
            }
          }
          result.put("origin","ACTIVE".equals(result.get("status"))?"PUBLISHED":"DISCOVERY");
          result.put("assessRef",receipt.ref());
          result.put("targetOrdinal",binding.request().target().ordinal());
          result.put("bindingHash",receipt.hash());
          assessments.fenceAtCommit(generation,active,receipt.expiresAt());
          return result;
        },stored->{
          var receipt=assessments.requireFit(ref,analysis,scope,context,principal.tenantId(),selected,generation,active);
          var csv=receipt.binding().csv();
          if((csv==null ? receipt.binding().published() : csv.publication())==null && "PUBLISHED".equals(stored.get("origin")))
            assessments.requireCurrentPublication(receiptRevision(stored.get("revisionId")),
                receiptRevision(stored.get("publicationSetId")));
          assessments.fenceAtCommit(generation,active,receipt.expiresAt());
          return stored;
        },false));
    return adoptionResult(response, selected != null);
  }

  static Map<String,Object> activeReference(DiscoveryAssessmentService.Publication publication,
      TableDiscovery.CandidateRef candidate, String discoveredIri) {
    boolean terminal = publication.semanticId().equals(discoveredIri);
    var result = new LinkedHashMap<String,Object>();
    result.put("requestId", terminal ? candidate.requestId() : null);
    result.put("candidateId", terminal ? candidate.candidateId() : null);
    result.put("artifactId", publication.artifactId());
    result.put("semanticId", publication.semanticId());
    result.put("semanticVersion", publication.semanticVersion());
    result.put("revisionId", publication.revisionId());
    result.put("publicationSetId", publication.publicationSetId());
    result.put("expectedRowVersion", publication.rowVersion());
    result.put("status", "ACTIVE");
    return result;
  }

  private static Map<String,Object> adoptionResult(Map<String,Object> response, boolean dynamic) {
    if (!dynamic || response.get("requestId") != null || !"PUBLISHED".equals(response.get("origin"))) return response;
    // Keep the full durable command receipt internally. Expose only the B4 publication fields.
    var published = new LinkedHashMap<String,Object>();
    for (String field : List.of("requestId", "candidateId", "artifactId", "semanticId", "semanticVersion",
        "revisionId", "publicationSetId", "expectedRowVersion", "status", "origin", "assessRef", "targetOrdinal",
        "bindingHash")) published.put(field, response.get(field));
    return published;
  }
  private Map<String,Object> resolveAdoptionChallenge(Map<String,Object> result) {
    if(result.get("challengeId") instanceof UUID member &&
        observation.current((UUID)result.get("revisionId")).get("currentChallenge") instanceof Map<?,?> current &&
        current.get("challengeId") instanceof UUID batch && !member.equals(batch)) {
      result.put("challengeId",batch);
      result.put("trustedApprovalRef","ths://semantic-approval-challenges/"+batch);
      if(current.containsKey("reviewUrl")) result.put("reviewUrl",current.get("reviewUrl"));
    }
    return result;
  }
  @Transactional(timeout=10) public Map<String,Object> createImported(String tenant,String principal,String type,String key,
      CreateArtifact command,String turtle,String mediaType,String correlation) {
    if(!"ONTOLOGY".equals(command.artifactType())||!"text/turtle".equals(mediaType)||turtle==null||turtle.isBlank()
        ||turtle.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>49152
        ||(command.definition()!=null&&!command.definition().isEmpty()))throw new IllegalArgumentException("SEM_PROPOSAL_RDF_SHAPE_INVALID");
    return execute(tenant,principal,key,"CREATE",Map.of("artifact",command,"rdfTurtle",turtle,"mediaType",mediaType),()->{
      // The existing in-memory Turtle parser never resolves imports or fetches URLs.
      var result=interchange.importDraft(command.semanticId(),command.artifactType(),command.namespace(),command.localName(),
          command.ownerRef(),command.authorityRef(),command.semanticVersion(),mediaType,turtle.getBytes(java.nio.charset.StandardCharsets.UTF_8),principal);
      // Bind the immutable RDF digest into the same JSON fingerprint validated/approved by the owner.
      var definition=Map.of("importedSnapshot",Map.of("contentHash",result.get("contentHash"),"mediaType",mediaType,"statementCount",result.get("statementCount")));
      db.sql("update ouf_sem.artifact_revision set label_json=cast(:labels as jsonb),definition_json=cast(:definition as jsonb) where revision_id=:revision and lifecycle_status='DRAFT'")
          .param("labels",encode(command.labels()==null?Map.of():command.labels())).param("definition",encode(definition))
          .param("revision",result.get("revisionId")).update();
      return result;
    });
  }
  @Transactional(timeout=10) public Map<String,Object> create(String tenant,String principal,String type,String key,
      CreateArtifact command,String correlation) {
    return create(tenant,principal,type,key,command,null,correlation);
  }
  @Transactional(timeout=10) public Map<String,Object> create(String tenant,String principal,String type,String key,
      CreateArtifact command,SourceColumn sourceColumn,String correlation) {
    boolean valueMap="VALUE_MAP".equals(command.artifactType());
    if(sourceColumn!=null && !valueMap) throw new IllegalArgumentException("SEM_REQUEST_INVALID");
    Object payload=sourceColumn==null?command:Map.of("artifact",command,"sourceColumn",sourceColumn);
    try {
      return execute(tenant,principal,key,"CREATE",payload,()->{
        if (references!=null && ReferenceRevisions.requested(command.artifactType(),command.definition())) {
          if (!"HUMAN".equals(type)) throw new GovernanceService.Forbidden("SEM_HUMAN_REQUIRED");
          var existing=references.reconcile(tenant,principal,command);
          if (existing!=null) return existing;
        }
        var result=new LinkedHashMap<>(artifacts.create(command,principal,type,correlation));
        if ("PROPERTY".equals(command.artifactType()))
          result.put("possibleDuplicates",possibleDuplicates(tenant,principal,(UUID)result.get("revisionId")));
        if(sourceColumn!=null) db.sql("""
            insert into ouf_sem.value_map_proposal_source(revision_id,field_name,source_id) values(:r,:f,:s)
            """).param("r",result.get("revisionId")).param("f",sourceColumn.fieldName())
            .param("s",sourceColumn.sourceId()).update();
        return result;
      });
    } catch (DataAccessException error) {
      throw valueMap?ArtifactService.valueMapError(error):error;
    }
  }
  // Compare the stored definition (including an automatically resolved unit). Never expose another
  // principal's draft identifiers. The receipt freezes these suggestions across command replays.
  private List<Map<String,Object>> possibleDuplicates(String tenant,String principal,UUID revision) {
    return db.sql("""
        with proposed as (
          select definition_json d, label_json->>'it' label from ouf_sem.artifact_revision where revision_id=:id
        )
        select a.semantic_id,r.revision_id,r.lifecycle_status,r.created_by_subject,
               q.d->>'datatype' datatype,q.d->>'vocabularyRef' scheme,
               rdf.content_bytes,rdf.media_type,rdf.content_hash
        """ + SemanticReadService.SEARCH_JOINS + PublishedReferences.JOIN + """
        cross join proposed q
        where a.artifact_type='PROPERTY' and a.retired_at is null and r.revision_id<>:id
          and (r.lifecycle_status='ACTIVE' and ar.revision_id=r.revision_id and p.publication_set_id is not null
            or r.lifecycle_status in ('DRAFT','UNDER_REVIEW') and exists(select from ouf_sem.proposal_command_receipt c
                where c.tenant_id=:tenant and c.principal_id=r.created_by_subject and c.operation='CREATE'
                  and c.result_json->>'revisionId'=r.revision_id::text))
          and jsonb_typeof(q.d->'domainRefs')='array'
          and (r.definition_json->'domainRefs') @> (q.d->'domainRefs')
          and (q.d->'domainRefs') @> (r.definition_json->'domainRefs')
          and (rdf.revision_id is not null or (q.d->>'datatype')=(r.definition_json->>'datatype')
               or (q.d->>'vocabularyRef')=(r.definition_json->>'vocabularyRef'))
          and coalesce(q.d#>>'{unit,iri}',lower(btrim(q.d#>>'{unit,label}'))) is not distinct from
              coalesce(r.definition_json#>>'{unit,iri}',lower(btrim(r.definition_json#>>'{unit,label}')))
          and lower(btrim(regexp_replace(coalesce(q.d#>>'{description,it}',nullif(q.d->>'description',''),q.label),'[[:space:]]+',' ','g'))) =
              lower(btrim(regexp_replace(coalesce(r.definition_json#>>'{description,it}',nullif(r.definition_json->>'description',''),
                nullif(r.description_json->>'it',''),r.label_json->>'it'),'[[:space:]]+',' ','g')))
        order by (r.lifecycle_status='ACTIVE') desc, a.semantic_id,r.revision_id
        """).param("id",revision).param("tenant",tenant).query(rs -> {
          var matches = new ArrayList<Map<String,Object>>();
          while (matches.size()<20 && rs.next()) {
            String iri=rs.getString("semantic_id"), status=rs.getString("lifecycle_status");
            if (rs.getString("content_hash")!=null) {
              var model=new PublishedRdfSnapshot().verifiedModel(rs.getBytes("content_bytes"),
                  rs.getString("media_type"),rs.getString("content_hash"));
              try {
                var term=it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology.assertedTerm(
                    model,iri,"PROPERTY",null);
                if (term.objectProperty() ? rs.getString("scheme")==null || !term.vocabularies().schemes().contains(rs.getString("scheme"))
                    : rs.getString("datatype")==null || !term.ranges().equals(Set.of(rs.getString("datatype")))) continue;
              } finally { model.close(); }
            }
            if (!"ACTIVE".equals(status) && !principal.equals(rs.getString("created_by_subject")))
              matches.add(Map.of("status","PENDING"));
            else matches.add(Map.of("semanticId",iri,"revisionId",rs.getObject("revision_id"),"status",status));
          }
          return matches;
        });
  }

  @Transactional(timeout=10) public Map<String,Object> validate(String tenant,String principal,String key,
      UUID revision,long expectedVersion) {
    return execute(tenant,principal,key,"VALIDATE",Map.of("revisionId",revision,"expectedRowVersion",expectedVersion),()->{
      lockDraft(revision,expectedVersion,principal);
      return validation.validate(revision,principal);
    });
  }
  @Transactional(timeout=10) public Map<String,Object> review(String tenant,String principal,String type,String key,
      UUID revision,long expectedVersion,UUID validationRun,String correlation) {
    return execute(tenant,principal,key,"REVIEW",Map.of("revisionId",revision,
        "expectedRowVersion",expectedVersion,"validationRunId",validationRun),()->{
      Map<String,Object> current=lockDraft(revision,expectedVersion,principal);
      var rows=db.sql("select validated_content_hash from ouf_sem.validation_run where validation_run_id=:v "
          +"and revision_id=:r and validated_row_version=:version and status='PASS' and error_count=0 "
          +"and validated_content_hash=:hash")
          .param("v",validationRun).param("r",revision).param("version",expectedVersion)
          .param("hash",current.get("current_hash")).query().listOfRows();
      if(rows.size()!=1)throw new GovernanceService.Conflict("CURRENT_GREEN_VALIDATION_REQUIRED");
      long version=((Number)current.get("row_version")).longValue();
      UUID currentRun=validationRun;
      if(version!=expectedVersion) {
        var refreshed=validation.validate(revision,principal);
        if(!"PASS".equals(refreshed.get("status")))throw new GovernanceService.Conflict("CURRENT_GREEN_VALIDATION_REQUIRED");
        currentRun=(UUID)refreshed.get("validation_run_id");
      }
      Map<String,Object> out=new LinkedHashMap<>(governance.challenge(revision,
          String.valueOf(current.get("current_hash")),batchProperties.challengeTtl(),principal,type,correlation));
      out.put("validationRunId",currentRun);
      out.put("expectedRowVersion",version);
      out.put("humanAuthorityRequired",true);
      return out;
    });
  }
  public Map<String,Object> receipt(String tenant,String principal,String key) {
    validKey(key);
    var rows=db.sql("""
        select operation,result_json::text result,exists(
          select 1 from ouf_sem.discovery_assessment a
          where a.assess_ref=cast(result_json->>'assessRef' as uuid) and a.logical_key is not null
        ) as dynamic
        from ouf_sem.proposal_command_receipt
        where tenant_id=:t and principal_id=:p and idempotency_key=:k and result_json is not null
        """)
        .param("t",tenant).param("p",principal).param("k",key).query().listOfRows();
    if(rows.size()!=1)throw new NoSuchElementException("PROPOSAL_RECEIPT_NOT_FOUND");
    var row = rows.getFirst();
    var result = decode(row.get("result"));
    if ("ADOPT".equals(row.get("operation"))) result = adoptionResult(result, Boolean.TRUE.equals(row.get("dynamic")));
    return Map.of("operation",row.get("operation"),"result",result,"historicalSnapshot",true,"ownerStateMustBeRechecked",true);
  }
  @Transactional(timeout=10)
  public Map<String,Object> reviewBatch(String tenant,String actor,String type,String key,
      it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Review request,String correlation) {
    if(!"HUMAN".equals(type)) throw new GovernanceService.Forbidden("SEM_HUMAN_REQUIRED");
    request.validateShape();
    if(!batchProperties.enabled()) throw new GovernanceService.Forbidden("SEM_REVIEW_BATCH_DISABLED");
    return execute(tenant,actor,key,"REVIEW",request,()->Map.of("reviewBatchId",batches.command(tenant,actor,request,correlation)));
  }
  public record ReceiptIdentity(String operation,UUID revisionId,UUID reviewBatchId,UUID assessRef) {}
  public ReceiptIdentity receiptIdentity(String tenant,String principal,String key) {
    validKey(key);
    return db.sql("""
        select operation,coalesce(result_json->>'revisionId',result_json->>'revision_id') revision,
          result_json->>'reviewBatchId' batch,cast(result_json->>'assessRef' as uuid) assess_ref
        from ouf_sem.proposal_command_receipt
        where tenant_id=:t and principal_id=:p and idempotency_key=:k and result_json is not null
        """).param("t",tenant).param("p",principal).param("k",key)
        .query((rs,n)->new ReceiptIdentity(rs.getString("operation"),receiptRevision(rs.getString("revision")),
            receiptRevision(rs.getString("batch")),rs.getObject("assess_ref",UUID.class)))
        .optional().orElseThrow(()->new NoSuchElementException("PROPOSAL_RECEIPT_NOT_FOUND"));
  }

  public String receiptAnalysis(PrincipalContext principal, UUID assessRef) {
    return assessments.receiptAnalysis(assessRef,SemanticDiscoveryDelegation.jobSubject(principal,json));
  }

  public static UUID receiptRevision(Object value) {
    if(value instanceof UUID id)return id;
    if(value instanceof String id && id.length()==36) {
      try { return UUID.fromString(id); }
      catch(IllegalArgumentException historical) { return null; }
    }
    return null;
  }
  private Map<String,Object> lockDraft(UUID revision,long expected,String actor) {
    var locked=batchLocks.revision(revision,null,actor,null,false);
    var rows=db.sql("select row_version,lifecycle_status,encode(public.digest("+
        "convert_to(label_json::text||description_json::text||definition_json::text,'UTF8'),'sha256'),'hex') current_hash "
        +"from ouf_sem.artifact_revision where revision_id=:r for update")
        .param("r",revision).query().listOfRows();
    if(rows.size()!=1)throw new NoSuchElementException("REVISION_NOT_FOUND");
    var row=rows.get(0);
    if(((Number)row.get("row_version")).longValue()!=expected)throw new GovernanceService.Conflict("DRAFT_VERSION_CONFLICT");
    if("DRAFT".equals(row.get("lifecycle_status")))return row;
    if("UNDER_REVIEW".equals(row.get("lifecycle_status"))
        && locked.member()==null && governance.expireReview(revision,expected,actor)) {
      row.put("row_version",expected+1);
      row.put("lifecycle_status","DRAFT");
      return row;
    }
    throw new GovernanceService.Conflict("DRAFT_VERSION_CONFLICT");
  }
  private Map<String,Object> execute(String tenant,String principal,String key,String operation,Object payload,
      Supplier<Map<String,Object>> effects) {
    return execute(tenant,principal,key,operation,payload,effects,UnaryOperator.identity());
  }
  private Map<String,Object> execute(String tenant,String principal,String key,String operation,Object payload,
      Supplier<Map<String,Object>> effects,UnaryOperator<Map<String,Object>> replay) {
    return execute(tenant,principal,key,operation,payload,effects,replay,true);
  }
  private Map<String,Object> execute(String tenant,String principal,String key,String operation,Object payload,
      Supplier<Map<String,Object>> effects,UnaryOperator<Map<String,Object>> replay,boolean refreshReviewOnReplay) {
    validKey(key);
    // Unique insert fences concurrent callers; all I/O here is local and transactional.
    String hash=db.sql("select encode(public.digest(convert_to(cast(:p as jsonb)::text,'UTF8'),'sha256'),'hex')")
        .param("p",encode(payload)).query(String.class).single();
    int inserted=db.sql("insert into ouf_sem.proposal_command_receipt(tenant_id,principal_id,idempotency_key,operation,request_hash) "
        +"values(:t,:p,:k,:o,:h) on conflict do nothing")
        .param("t",tenant).param("p",principal).param("k",key).param("o",operation).param("h",hash).update();
    if(inserted==0) {
      var row=db.sql("select operation,request_hash,result_json::text result from ouf_sem.proposal_command_receipt "
          +"where tenant_id=:t and principal_id=:p and idempotency_key=:k")
          .param("t",tenant).param("p",principal).param("k",key).query().singleRow();
      if(!operation.equals(row.get("operation"))||!hash.equals(row.get("request_hash")))
        throw new GovernanceService.Conflict("IDEMPOTENCY_KEY_REUSE");
      if(row.get("result")==null)throw new GovernanceService.Conflict("PROPOSAL_RECONCILE_REQUIRED");
      var stored=decode(row.get("result"));
      if(refreshReviewOnReplay) {
        UUID batch=receiptRevision(stored.get("reviewBatchId"));
        if(batch!=null) batchLocks.touchExpired(batch);
        else {
          UUID revision=receiptRevision(stored.getOrDefault("revisionId",stored.get("revision_id")));
          if(revision!=null) {
            var member=batchLocks.membership(revision);
            if(member!=null) batchLocks.touchExpired(member);
          }
        }
      }
      return replay.apply(stored);
    }
    Map<String,Object> result=new LinkedHashMap<>(effects.get());
    result.put("receiptSemantics","DURABLE_COMMAND_RESULT_NOT_CURRENT_STATE");
    result.put("runtimeAuthorityIssued",false);
    result.put("notReleaseAcceptance",true);
    String encodedResult=encode(result);
    db.sql("update ouf_sem.proposal_command_receipt set result_json=cast(:r as jsonb) "
        +"where tenant_id=:t and principal_id=:p and idempotency_key=:k and result_json is null")
        .param("r",encodedResult).param("t",tenant).param("p",principal).param("k",key).update();
    return decode(encodedResult);
  }
  private static void validKey(String key) {
    if(key==null||!key.matches("[A-Za-z0-9_:.-]{1,128}"))throw new IllegalArgumentException("PROPOSAL_KEY_INVALID");
  }
  private String encode(Object value) {
    try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalArgumentException("PROPOSAL_JSON_INVALID",e);}
  }
  @SuppressWarnings("unchecked") private Map<String,Object> decode(Object value) {
    try{return json.readValue(String.valueOf(value),Map.class);}catch(Exception e){throw new IllegalStateException("PROPOSAL_RECEIPT_INVALID",e);}
  }
}

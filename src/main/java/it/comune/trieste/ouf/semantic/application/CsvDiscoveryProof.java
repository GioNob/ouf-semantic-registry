package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static it.comune.trieste.ouf.semantic.application.RowModelRemote.uuid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Onboarding's two closed reads. No selector from the caller can replace the stored assessment question. */
public record CsvDiscoveryProof(String tenant,UUID operation,long generation,String evidence,UUID publicationSetId,
    CandidateRef candidate,UUID assessRef,String bindingHash,String requestHash) {
  public static final int LIMIT=64*1024;
  public static final class Wait extends RuntimeException {
    public final long seconds;
    public Wait(long seconds){this.seconds=Math.max(5,seconds);}
  }
  private static final String INVALID="SEM_DISCOVERY_ARGUMENTS_INVALID";

  static CsvDiscoveryProof parse(byte[] bytes,String tenant) {
    var q=read(bytes);
    boolean offer="CANDIDATE_AVAILABLE".equals(q.path("state").textValue());
    var generation=q.path("classificationGeneration");
    require((offer || "NO_MATCH".equals(q.path("state").textValue())) && q.size()==(offer?11:7)
        && "CsvDiscoveryProofV1".equals(q.path("contract").textValue()) && q.path("tenantId").isTextual()
        && generation.isIntegralNumber() && generation.longValue()>0
        && q.path("evidenceHash").asText("").matches("sha256:[0-9a-f]{64}")
        && (!offer || q.path("bindingHash").asText("").matches("[0-9a-f]{64}")),INVALID);
    if(!tenant.equals(q.get("tenantId").textValue()))throw new SecurityException();
    return new CsvDiscoveryProof(tenant,id(q,"operationId"),generation.longValue(),q.get("evidenceHash").textValue(),
        id(q,"publicationSetId"),offer?new CandidateRef(id(q,"requestId"),id(q,"candidateId"),null):null,
        offer?id(q,"assessRef"):null,q.path("bindingHash").textValue(),hash(q));
  }

  private static UUID id(JsonNode q,String field) {
    var id=UUID.fromString(uuid(q.path(field)));
    require(!id.equals(new UUID(0,0)),INVALID);
    return id;
  }

  record Search(UUID id,String scope,String state,String recovery,JsonNode policy,JsonNode audit,
                long head,long live,long excluded,long unchecked,long expired,long retry) {}

  // A single statement reads the worker's publication, page head and every surviving candidate.
  // Neither a cursor supplied by MCP nor a new job under another subject can prove completeness.
  Search search(JdbcClient db,DiscoveryService sources,RowModelCatalog.Catalog current) {
    var jobs=db.sql("""
        select j.request_id,j.created_by_subject,j.state,j.recovery_state,
          (j.provider_policy-'completedSteps')::text,e.detail_json::text,coalesce(h.candidate_count,0),
          counts.live,j.rdf_invalid_count+j.rdf_bound_count+j.fetch_denied_count,counts.unchecked,counts.expired,
          case when isfinite(j.next_attempt_at) then ceil(extract(epoch from j.next_attempt_at-clock_timestamp())) end
        from ouf_sem.discovery_request j
        left join ouf_sem.audit_event e on j.completed_at is not null and e.event_id=j.request_id
          and e.event_type='DISCOVERY_COMPLETED' and e.resource_type='DISCOVERY_REQUEST'
          and e.resource_id=j.request_id::text and e.subject_ref=j.created_by_subject
        left join ouf_sem.discovery_candidate_page_head h using(request_id)
        left join lateral (
          with receipts as materialized (
            select a.verdict,a.analysis_id,a.binding,a.expires_at from ouf_sem.discovery_assessment a
            where :absence and j.state='SUCCEEDED' and a.scope_ref=j.created_by_subject
              and a.binding #>> '{request,candidate,requestId}'=j.request_id::text
          )
          select count(*) filter(where c.expires_at>clock_timestamp()) live,
            count(*) filter(where c.adopted_artifact_id is not null or negative.valid_until is null
              or exists(select from receipts where verdict='FIT')
              or (select count(distinct (analysis_id,binding->'context',binding->>'pinHash')) from receipts)>1
            ) unchecked,
            count(*) filter(where negative.valid_until<=clock_timestamp()) expired
          from ouf_sem.discovery_candidate c
          cross join lateral (
              select max(a.expires_at) valid_until from receipts a join ouf_sem.row_model_pin_locator pin
                on pin.tenant_id=:tenant and pin.pin_hash=a.binding->>'pinHash'
              where a.binding #>> '{request,candidate,candidateId}'=c.candidate_id::text
                and a.binding #>> '{context,catalogHash}'=:catalog
                and a.binding #>> '{discovered,contentHash}'=c.content_hash
                and a.binding #>> '{discovered,provider}'=c.provider_id
                and a.binding #>> '{discovered,iri}'=c.canonical_uri
                and a.verdict='INCOMPATIBLE'
          ) negative
          where c.request_id=j.request_id and :absence
        ) counts on true
        where j.requested_artifact_type='PROPERTY'
          and j.provider_policy #>> '{discoveryContext,origin,tenantId}'=:tenant
          and j.provider_policy #>> '{discoveryContext,origin,operationId}'=:operation
          and (:absence or j.request_id=:request)
        limit 2 for share of j
        """).param("tenant",tenant).param("operation",operation.toString()).param("absence",candidate==null)
        .param("catalog",current.hash().substring(7)).param("request",candidate==null?null:candidate.requestId())
        .query((rs,n)->new Search(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),rs.getString(4),
            document(rs.getString(5)),rs.getString(6)==null?null:document(rs.getString(6)),
            rs.getLong(7),rs.getLong(8),rs.getLong(9),rs.getLong(10),rs.getLong(11),rs.getLong(12))).list();
    if(jobs.size()!=1)throw new SecurityException();
    var job=jobs.getFirst();
    var policy=job.policy();
    var context=ExternalCandidateEvidence.context(policy);
    if(candidate!=null && !candidate.requestId().equals(job.id()))throw new SecurityException();
    if(context==null || !tenant.equals(context.origin().tenantId()) || !operation.equals(context.origin().operationId())
        || generation!=context.origin().classificationGeneration() || !evidence.equals(context.origin().evidenceHash())
        || policy.hasNonNull("publicationSetId") && !publicationSetId.toString().equals(policy.get("publicationSetId").textValue()))
      throw new SecurityException();
    if(!sources.configurationDigest().equals(policy.path("frameDigest").textValue())
        || sources.requireActiveFrame()!=policy.path("frameGeneration").asLong(-1))throw new RowModelRemote.Stale();
    requireComplete(current.publicationSetId(),job);
    return job;
  }

  private static JsonNode document(String json) {
    try{return JSON.readTree(json);}
    catch(java.io.IOException malformed){throw new SecurityException();}
  }

  void requireComplete(UUID currentSet,Search job) {
    switch(DiscoveryJobService.RecoveryState.valueOf(job.recovery())){
      case CANCELLED,BLOCKED -> throw new SecurityException();
      case RETRY_WAIT,PAUSED_EXHAUSTED -> throw new Wait(job.retry());
      case ACTIVE -> {}
    }
    switch(DiscoveryJobService.State.valueOf(job.state())){
      case CANCELLED,FAILED -> throw new SecurityException();
      case PENDING,RUNNING -> throw new Wait(job.retry());
      case SUCCEEDED -> {}
    }
    var p=job.policy();
    // A historical FIT can prove its release via the stored binding. Absence has no such fallback.
    // Check before counting missing receipts: the old ones cannot match a new catalog hash.
    if(candidate==null && (!p.hasNonNull("publicationSetId") || !publicationSetId.equals(currentSet)))
      throw new RowModelRemote.Stale();
    if("SEARCH_INCOMPLETE".equals(p.path("noCandidateReason").textValue()))
      throw new GovernanceService.Conflict("SEARCH_INCOMPLETE","SEARCH_INCOMPLETE");
    var audit=job.audit();
    if(audit==null || p.has("continuationRequestId") || p.has("remainingProviders") || p.has("localOnlyReason")
        || !p.path("missingProviderIds").isEmpty() || !p.path("catalogWaits").isEmpty())
      throw new Wait(job.retry());
    if(candidate!=null)return;
    var providers=p.path("admittedProviderIds");
    if(p.has("localTruncated") || p.has("truncated"))
      throw new GovernanceService.Conflict("SEARCH_INCOMPLETE","SEARCH_INCOMPLETE");
    if(!providers.isArray() || providers.size()<2 || !DiscoverySourcePolicy.mirrorId(providers.path(0).textValue())
        || !providers.equals(audit.path("sourceProviderIds"))
        || !audit.path("completedCandidateCount").isIntegralNumber()
        || audit.path("completedCandidateCount").asLong()!=job.head() || job.live()!=job.head()
        || job.excluded()!=0 || job.unchecked()!=0 || p.path("namespaceExcluded").asLong()!=0
        || p.has("noCandidateReason") && !"NO_CREDIBLE_CANDIDATE".equals(p.get("noCandidateReason").textValue()))
      throw new Wait(job.retry());
    var seen=new HashSet<String>();
    for(var provider:providers){
      if(!provider.isTextual() || provider.textValue().isBlank() || !seen.add(provider.textValue())
          || p.has("catalogStates") && !"ANSWERED".equals(p.path("catalogStates").path(provider.asText()).textValue()))
        throw new Wait(job.retry());
    }
    for(var diagnostic:p.path("searchDiagnostics"))
      if(DiscoveryService.truncated(diagnostic.path("code").asText()))
        throw new GovernanceService.Conflict("SEARCH_INCOMPLETE","SEARCH_INCOMPLETE");
    if(job.expired()>0)throw DiscoveryAssessmentService.expired();
  }

  byte[] complete(){
    return encode(JSON.createObjectNode().put("requestHash",requestHash).put("complete",true));
  }

  byte[] verified(ObjectMapper mapper,Assessment fit,AssessContext context,String analysis,ExternalCandidateEvidence.Display display){
    if(fit.verdict()!=Verdict.FIT || !fit.gaps().isEmpty() || !fit.reasonCodes().isEmpty()
        || !assessRef.equals(fit.assessRef()) || !bindingHash.equals(fit.bindingHash())
        || fit.terms().stream().noneMatch(t->"ROW_CLASS".equals(t.role()) && t.published()!=null
            && publicationSetId.equals(t.published().publicationSetId()) && context.rowClassRef().equals(t.semanticId())))
      throw new SecurityException();
    var result=JSON.createObjectNode().put("requestHash",requestHash);
    result.set("assessment",mapper.valueToTree(fit));
    result.put("label",display.label()).put("definition",display.definition()).put("providerName",display.providerName());
    result.set("context",mapper.valueToTree(new CurrentContext(context.profile().profileDigest(),context.catalogHash(),
        context.rowClassRef())));
    return encode(result.put("analysisId",analysis));
  }

  private static byte[] encode(ObjectNode result) {
    byte[] bytes=result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    if(bytes.length>LIMIT)throw new RowModelRemote.TooLarge();
    return bytes;
  }
}

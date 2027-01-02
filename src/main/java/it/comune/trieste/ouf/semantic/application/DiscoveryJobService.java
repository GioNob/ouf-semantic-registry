package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import static it.comune.trieste.ouf.semantic.application.WorkflowAction.*;

/** Native job access. MCP delegation and HUMAN governance are separate boundaries. */
@Service
public class DiscoveryJobService {
  public static final String SELFCHECK_SUBJECT="ouf-discovery-selfcheck";
  static final Set<String> TYPES=Set.of("CLASS","PROPERTY","RELATIONSHIP","VOCABULARY","CONCEPT","ONTOLOGY");
  private static final long MIN_POLL_SECONDS=5;
  public enum State { PENDING, RUNNING, SUCCEEDED, FAILED, CANCELLED }
  public enum RecoveryState { ACTIVE, RETRY_WAIT, PAUSED_EXHAUSTED, BLOCKED, CANCELLED }
  private final JdbcClient db;
  private final DiscoveryService discovery;
  private final ObjectMapper json;
  private final DiscoveryLocalCatalog localCatalog;
  public DiscoveryJobService(JdbcClient db,DiscoveryService discovery,List<SemanticDiscoveryProvider> providers,ObjectMapper json){
    this(db,discovery,json,null);
  }
  @org.springframework.beans.factory.annotation.Autowired
  public DiscoveryJobService(JdbcClient db,DiscoveryService discovery,ObjectMapper json,DiscoveryLocalCatalog localCatalog){
    this.db=db;this.discovery=discovery;this.json=json;this.localCatalog=localCatalog;
  }
  @Transactional
  public Map<String,Object> request(String type,String intent,List<String> languages,String actor,String key){
    return request(type,intent,languages,actor,key,SemanticDiscoveryProvider.Context.EMPTY);
  }
  @Transactional
  public Map<String,Object> request(String type,String intent,List<String> languages,String actor,String key,
      SemanticDiscoveryProvider.Context context){
    return request(type,intent,languages,actor,key,context,null);
  }
  // The selfcheck producer holds the frame and admission locks in the same transaction.
  @Transactional
  Map<String,Object> request(String type,String intent,List<String> languages,String actor,String key,
      SemanticDiscoveryProvider.Context context,Map<String,Object> selfcheck){
    if(SELFCHECK_SUBJECT.equals(actor)!=(selfcheck!=null))throw new IllegalArgumentException("SEM_RESERVED_SUBJECT");
    if(type==null || !TYPES.contains(type)
        || intent==null || intent.isBlank() || intent.length()>2000 || languages==null || languages.size()>5
        || languages.stream().anyMatch(x->x==null || !x.matches("[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8}){0,3}")))
      throw new IllegalArgumentException("SEM_DISCOVERY_REQUEST_INVALID");
    if(actor==null || actor.isBlank())throw new IllegalArgumentException("SEM_DISCOVERY_ACTOR_REQUIRED");
    intent=intent.strip();
    languages=languages.stream().map(x->x.toLowerCase(Locale.ROOT)).distinct().toList();
    if(key==null){
      var hits=localHits(type,intent,context);
      return status(discovery.enqueue(type,intent,languages,actor,context,hits),actor);
    }
    if(!key.matches("[A-Za-z0-9._:-]{16,128}"))throw new IllegalArgumentException("SEM_DISCOVERY_IDEMPOTENCY_KEY_INVALID");
    String keyHash=hash(key);
    var request=new RequestIdentity(type,intent,languages,context);
    // Serialize first admission with a concurrent replay before checking the
    // producer fence. An already committed identity stays readable during drain.
    db.sql("select pg_advisory_xact_lock(hashtextextended(?,0))").param(actor+":"+keyHash).query().singleRow();
    var previous=existing(actor,keyHash);
    if(!previous.isEmpty())return replay(previous.getFirst(),request,actor);
    if(context.origin()!=null){
      // A new transport key cannot start a second job for the same owner operation.
      var operation=context.origin().operationId().toString();
      db.sql("select pg_advisory_xact_lock(hashtextextended(?,1))").param(actor+":"+operation).query().singleRow();
      var prior=db.sql("""
          select idempotency_key_hash from ouf_sem.discovery_request
          where created_by_subject=? and idempotency_key_hash is not null
            and provider_policy #>> '{discoveryContext,origin,operationId}'=? limit 1
          """).param(actor).param(operation).query(String.class).optional();
      if(prior.isPresent())throw new ArtifactService.Conflict("IDEMPOTENCY_KEY_REUSE");
    }
    var policy=selfcheck!=null?discovery.selfcheckPolicy(context)
        :context.origin()!=null?discovery.csvPolicy(type,intent,context,localCatalog)
        :discovery.requestPolicy(context,localHits(type,intent,context));
    if(selfcheck!=null)policy.put("selfcheck",selfcheck);
    var fingerprint=fingerprintV2(request);
    policy.put("requestFingerprint",fingerprint);
    String column=(String)fingerprint.get("sha256");
    String previousId=discovery.v32ProviderId();
    if(previousId!=null && request.representableInV32(previousId,json.valueToTree(policy.get("admittedProviderIds")))){
      policy.put("v32ProviderId",previousId);
      column=v32Fingerprint(request,previousId);
    }
    UUID id=UUID.randomUUID();
    var inserted=db.sql("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,preferred_languages,state,
          created_by_subject,idempotency_key_hash,request_fingerprint,provider_policy)
        values(:id,:type,:intent,:languages,'PENDING',:actor,:key,:fingerprint,cast(:policy as jsonb))
        on conflict(created_by_subject,idempotency_key_hash) where idempotency_key_hash is not null
        do nothing returning request_id
        """)
      .param("id",id).param("type",type).param("intent",intent).param("languages",languages.toArray(String[]::new))
      .param("policy",write(policy))
      .param("actor",actor).param("key",keyHash).param("fingerprint",column)
      .query(UUID.class).list();
    if(!inserted.isEmpty())discovery.completeLocalOnly(id,actor,policy);
    return inserted.isEmpty()?replay(existing(actor,keyHash).getFirst(),request,actor):status(id,actor);
  }
  // Visibility belongs to the requesting principal, never to startup or the background worker.
  private List<DiscoveryLocalCatalog.Hit> localHits(String type,String intent,SemanticDiscoveryProvider.Context context){
    return localCatalog==null?List.of():localCatalog.search(type,intent,context);
  }

  private List<DiscoveryLocalCatalog.Hit> localMatches(String saved){
    if(localCatalog==null)return List.of();
    try{
      return Arrays.stream(json.readValue(saved,DiscoveryLocalCatalog.Hit[].class)).filter(localCatalog::visible).toList();
    }catch(com.fasterxml.jackson.core.JsonProcessingException invalid){
      throw new IllegalStateException(DiscoveryRecovery.INVALID,invalid);
    }
  }

  private record RequestIdentity(String type,String intent,List<String> languages,SemanticDiscoveryProvider.Context context){
    // The verified terms must be recoverable word for word from the legacy intent.
    // No local hit, additional context or multi-source search can use this projection.
    boolean representableInV32(String provider,JsonNode admitted){
      return provider!=null && provider.matches("[A-Za-z0-9._-]{1,64}") && !DiscoverySourcePolicy.mirrorId(provider)
          && admitted.isArray() && admitted.size()==1 && admitted.get(0).isTextual() && !admitted.get(0).asText().isBlank()
          && context.origin()==null && context.verifiedTerms() && intent.equals(String.join(" ",context.meaningTerms()))
          && context.classTerms().isEmpty() && context.rowClass()==null
          && context.sampleValues().isEmpty() && context.description()==null;
    }
    List<Object> arguments(){
      var args=new ArrayList<Object>(List.of(type,intent,languages));
      if(context.present())args.add(context);
      return args;
    }
  }
  private Map<String,Object> fingerprintV2(RequestIdentity request){
    return Map.of("version",2,"sha256",hash(write(request.arguments())));
  }
  private String v32Fingerprint(RequestIdentity request,String provider){
    return hash(write(List.of(request.type(),request.intent(),request.languages(),List.of(provider))));
  }
  private List<Map<String,Object>> existing(String actor,String key){
    return db.sql("""
        select request_id,request_fingerprint,requested_artifact_type,intent,
          to_json(preferred_languages)::text as languages,provider_policy::text as policy
        from ouf_sem.discovery_request where created_by_subject=:actor and idempotency_key_hash=:key
        """)
      .param("actor",actor).param("key",key).query().listOfRows();
  }
  private boolean matches(Map<String,Object> row,RequestIdentity request){
    try{
      var policy=json.readTree((String)row.get("policy"));
      // Compare the stored JSON structurally. Deserializing Context would normalize
      // damaged evidence (e.g. missing fields or duplicate samples) a second time.
      if(!policy.isObject() || !request.type().equals(row.get("requested_artifact_type"))
          || !request.intent().equals(row.get("intent"))
          || !json.readTree((String)row.get("languages")).equals(json.valueToTree(request.languages()))
          || !Objects.equals(policy.get("discoveryContext"),
              request.context().present()?json.readTree(write(request.context())):null))return false;
      var fingerprint=fingerprintV2(request);
      if(!json.valueToTree(fingerprint).equals(policy.get("requestFingerprint")))return false;
      var column=row.get("request_fingerprint");
      if(policy.has("v32ProviderId")){
        String provider=policy.get("v32ProviderId").textValue();
        return !policy.has("legacyProviderIds") && request.representableInV32(provider,policy.path("admittedProviderIds"))
            && v32Fingerprint(request,provider).equals(column);
      }
      if(!policy.has("legacyProviderIds"))return fingerprint.get("sha256").equals(column);
      // V55 wrote a second digest including its sorted inventory. Verify both
      // from the original evidence, independently of today's configured sources.
      var stored=policy.get("legacyProviderIds");
      if(!stored.isArray() || request.context().verifiedTerms())return false;
      var ids=new ArrayList<String>();
      for(var entry:stored){
        String id=entry.textValue();
        if(id==null || id.isBlank() || DiscoverySourcePolicy.mirrorId(id)
            || !ids.isEmpty() && ids.getLast().compareTo(id)>=0)return false;
        ids.add(id);
      }
      var arguments=request.arguments();
      arguments.add(3,ids);
      return hash(write(arguments)).equals(column);
    }catch(com.fasterxml.jackson.core.JsonProcessingException invalid){
      return false;
    }
  }
  private Map<String,Object> replay(Map<String,Object> row,RequestIdentity request,String actor){
    if(!matches(row,request))throw new ArtifactService.Conflict(request.context().origin()==null
        ?"SEM_DISCOVERY_IDEMPOTENCY_CONFLICT":"IDEMPOTENCY_KEY_REUSE");
    return status((UUID)row.get("request_id"),actor);
  }
  public Map<String,Object> status(UUID id,String actor){
    var rows=db.sql("""
        select r.request_id,r.state,r.attempt_count,r.recovery_state,r.next_attempt_at,r.budget_deadline,
          r.created_at,r.completed_at,r.last_error_code,r.rdf_invalid_count,r.rdf_bound_count,r.fetch_denied_count,
          (e.detail_json->>'completedCandidateCount')::integer as completed_candidate_count,
          (e.detail_json->'sourceProviderIds')::text as source_provider_ids,
          coalesce((r.provider_policy->>'namespaceExcluded')::integer,0) as namespace_excluded_count,
          r.provider_policy->>'localOnlyReason' as local_only_reason,
          (r.provider_policy->'localMatches')::text as local_matches,
          (r.provider_policy->'catalogWaits')::text as catalog_waits,
          (r.provider_policy->'catalogStates')::text as catalog_states,
          cast(r.provider_policy->>'continuationRequestId' as uuid) as continuation_id,
          (r.provider_policy->'searchDiagnostics')::text as search_diagnostics,
          r.provider_policy->>'noCandidateReason' as search_reason,
          (select count(*) from ouf_sem.discovery_candidate c
           where c.request_id=r.request_id and r.state in ('RUNNING','SUCCEEDED') and c.expires_at>transaction_timestamp()) as candidate_count,
          ceil(extract(epoch from (case when isfinite(r.next_attempt_at) then r.next_attempt_at
            else coalesce(r.budget_deadline,transaction_timestamp()) end)-transaction_timestamp()))::bigint as seconds_until_retry
        from ouf_sem.discovery_request r
        left join ouf_sem.audit_event e on e.event_id=r.request_id and r.state='SUCCEEDED'
          and e.event_type='DISCOVERY_COMPLETED' and e.resource_type='DISCOVERY_REQUEST'
          and e.resource_id=r.request_id::text and e.subject_ref=r.created_by_subject
        where r.request_id=:id and r.created_by_subject=:actor
        """)
      .param("id",id).param("actor",actor).query().listOfRows();
    if(rows.isEmpty())throw new NoSuchElementException("SEM_DISCOVERY_REQUEST_NOT_FOUND");
    var row=rows.getFirst();var out=new LinkedHashMap<String,Object>();
    out.put("requestId",row.get("request_id"));out.put("state",row.get("state"));out.put("attemptCount",row.get("attempt_count"));
    out.put("recoveryState",row.get("recovery_state"));
    boolean paused="BLOCKED".equals(row.get("recovery_state"))
        || "PAUSED_EXHAUSTED".equals(row.get("recovery_state")) && !"PENDING".equals(row.get("state"));
    out.put("nextAttemptAt",paused?null:row.get("next_attempt_at"));out.put("budgetDeadline",row.get("budget_deadline"));
    out.put("createdAt",row.get("created_at"));out.put("completedAt",row.get("completed_at"));out.put("candidateCount",row.get("candidate_count"));
    if(row.get("completed_candidate_count")!=null)out.put("completedCandidateCount",row.get("completed_candidate_count"));
    if(row.get("source_provider_ids") instanceof String ids)out.put("sourceProviderIds",DiscoveryService.sourceProviderIds(json,ids));
    if(row.get("local_only_reason") instanceof String reason)out.put("localOnlyReason",reason);
    if(row.get("local_matches") instanceof String saved)out.put("localMatches",localMatches(saved));
    if(row.get("continuation_id") instanceof UUID next)out.put("continuationRequestId",next);
    if(row.get("catalog_states") instanceof String states){
      try{out.put("catalogStates",json.readTree(states));}
      catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException(DiscoveryRecovery.INVALID);}
    }
    if(row.get("catalog_waits") instanceof String waits){
      try{
        var messages=new LinkedHashMap<String,String>();
        json.readTree(waits).fields().forEachRemaining(item->messages.put(item.getKey(),
            "RETRY_WAIT".equals(item.getValue().asText())
              ?"Catalogo in attesa. La ricerca riprende automaticamente se serve ancora."
              :"Catalogo non disponibile."));
        if(!messages.isEmpty()){
          out.put("catalogWaits",messages);
          out.put("missingProviderIds",messages.keySet().stream().sorted().toList());
        }
      }catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException("SEM_DISCOVERY_STATE_INVALID");}
    }
    if("SEARCH_INCOMPLETE".equals(row.get("search_reason")))out.put("reasonCode","SEARCH_INCOMPLETE");
    if(row.get("search_diagnostics") instanceof String diagnostics){
      try{out.put("searchDiagnostics",json.readTree(diagnostics));}
      catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException("SEM_DISCOVERY_DIAGNOSTICS_INVALID",e);}
    }
    out.put("excludedCandidates",Map.of("CANDIDATE_RDF_INVALID",row.get("rdf_invalid_count"),
        "CANDIDATE_RDF_BOUND",row.get("rdf_bound_count"),"CANDIDATE_FETCH_DENIED",row.get("fetch_denied_count"),
        "CANDIDATE_NAMESPACE_EXCLUDED",row.get("namespace_excluded_count")));
    // Provider exception text may contain endpoint/credential details; never expose it.
    if(row.get("last_error_code") instanceof String code){
      String publicCode=switch(code){
        case "INTENT_INVALID","SEM_DISCOVERY_NO_ENABLED_PROVIDER","SEM_DISCOVERY_PROVIDER_IDENTITY_INVALID",
             "SEM_DISCOVERY_DEPENDENCY_PAUSED","SEM_DISCOVERY_PROVIDER_SLOT_BUSY",
             "DISCOVERY_CAPACITY_CONFIG_DRIFT","SEM_DISCOVERY_FRAME_NOT_DRAINED",
             "ONTOPIA_INDEX_CHANGED","SEM_DISCOVERY_STATE_INVALID","MEANING_ORIGIN_DENIED",
             "MEANING_METADATA_STALE","MEANING_VERIFICATION_UNAVAILABLE" -> code;
        case "PROVIDER_TLS_UNPROVEN","PROVIDER_UNAVAILABLE" -> "RETRY_WAIT".equals(row.get("recovery_state"))
            ?"SEM_DISCOVERY_DEPENDENCY_PAUSED":"SEM_DISCOVERY_PROVIDER_FAILED";
        case "PROVIDER_HTTP_400","PROVIDER_REQUEST_REJECTED","LIVE_CATALOG_SPARQL_RESULT_INVALID",
             "GATEWAY_AUTH_CONFIGURATION_INVALID","GATEWAY_AUTH_REQUIRED","GATEWAY_CREDENTIAL_FILE_INVALID"
             -> "SEM_DISCOVERY_PROVIDER_CONFIGURATION_REQUIRED";
        case "PROVIDER_HTTP_429","PROVIDER_HTTP_429_RETRY_AFTER_INVALID" -> "SEM_DISCOVERY_RATE_LIMITED";
        default -> "RETRY_WAIT".equals(row.get("recovery_state")) && out.get("catalogWaits") instanceof Map<?,?> waits
            && discovery.providers().stream().anyMatch(p->p instanceof SemanticDiscoveryProvider.GatewayCatalog
                && waits.containsKey(p.providerId()))
            ?"SEM_DISCOVERY_DEPENDENCY_PAUSED":"SEM_DISCOVERY_PROVIDER_FAILED";
      };
      out.put("errorCode",publicCode);
      if("RETRY_WAIT".equals(row.get("recovery_state")))
        out.put("errorMessage","Ricerca in attesa. OUF riproverà automaticamente.");
      if("SEM_DISCOVERY_PROVIDER_CONFIGURATION_REQUIRED".equals(publicCode))
        out.put("errorMessage","Ricerca respinta dal provider di OUF per un errore di configurazione. Serve l’intervento dell’operatore.");
    }
    var state=State.valueOf((String)row.get("state"));
    var recovery=RecoveryState.valueOf((String)row.get("recovery_state"));
    WorkflowAction action=switch(state) {
      case PENDING, RUNNING -> switch(recovery) {
        case ACTIVE, RETRY_WAIT, PAUSED_EXHAUSTED -> POLL_DISCOVERY;
        case BLOCKED, CANCELLED -> NONE;
      };
      case SUCCEEDED -> ((Number)row.get("candidate_count")).longValue()>0 ? LIST_CANDIDATES : NONE;
      case FAILED, CANCELLED -> NONE;
    };
    boolean preview=state==State.RUNNING && ((Number)row.get("candidate_count")).longValue()>0;
    out.put("allowedActions",preview?List.of(action,LIST_CANDIDATES):List.of(action));
    if(action==POLL_DISCOVERY)
      out.put("pollAfterSeconds",Math.max(MIN_POLL_SECONDS,((Number)row.get("seconds_until_retry")).longValue()));
    return out;
  }
  public Map<String,Object> providerStatus(String provider,boolean enabled,String actor){
    var rows=db.sql("select state,attempts,cumulative_attempts,next_attempt_at,budget_deadline,incident_id from ouf_sem.discovery_dependency where scope_subject=:a and provider_id=:p")
      .param("a",actor).param("p",provider).query().listOfRows();
    var out=new LinkedHashMap<String,Object>();out.put("providerId",provider);out.put("enabled",enabled);
    out.put("recoveryState",rows.isEmpty()?"NOT_OBSERVED":rows.getFirst().get("state"));
    if(!rows.isEmpty())out.putAll(rows.getFirst());return out;
  }
  public List<Map<String,Object>> candidates(UUID id,String actor){status(id,actor);return discovery.candidates(id);}
  public DiscoveryService.CandidatePage candidatePage(UUID id,String actor,int limit,boolean compact,
      DiscoveryService.CandidatePosition after){
    return discovery.candidatePage(id,actor,limit,compact,after);
  }
  double slotMetric(String name){
    return db.sql("select amount from ouf_sem.discovery_slot_metrics where metric=?")
        .param(name).query(Double.class).single();
  }
  long trafficTotal(String metric,String route,String origin){
    return db.sql("""
        select coalesce(sum(amount),0) from (
          select metric,route,origin,amount from ouf_sem.discovery_job_traffic
          union all select metric,route,origin,amount from ouf_sem.discovery_probe_traffic
        ) traffic
        where metric=:metric and route=:route and origin=:origin
        """).param("metric",metric).param("route",route).param("origin",origin).query(Long.class).single();
  }
  @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
  public Map<String,Object> candidatesWithState(UUID id,String actor) {
    var response=status(id,actor);
    var candidates=discovery.candidates(id,true);
    var adoptable=new ArrayList<UUID>();
    for(var candidate:candidates) {
      if(candidate.remove("adopted_artifact_id")==null && State.SUCCEEDED.name().equals(response.get("state")))
        adoptable.add((UUID)candidate.get("candidate_id"));
    }
    if(State.SUCCEEDED.name().equals(response.get("state")))
      response.put("allowedActions",List.of(adoptable.isEmpty()?NONE:ADOPT_CANDIDATE));
    response.put("candidates",candidates);
    response.put("adoptableCandidateIds",adoptable);
    return response;
  }
  private String write(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalArgumentException("SEM_DISCOVERY_REQUEST_INVALID");}}
  static String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException("SEM_DISCOVERY_HASH_UNAVAILABLE");}}
}

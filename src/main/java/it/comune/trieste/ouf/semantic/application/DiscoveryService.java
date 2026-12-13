package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProvider;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@org.springframework.boot.context.properties.EnableConfigurationProperties(ProviderCapacityProfile.class)
public class DiscoveryService {
  private static final Logger log=LoggerFactory.getLogger(DiscoveryService.class);
  private static final int COMPACT_TEXT_BYTES=160;
  private static final String NO_CANDIDATE="NO_CREDIBLE_CANDIDATE";
  private static final String SLOT_BUSY="SEM_DISCOVERY_PROVIDER_SLOT_BUSY";
  private static final String DEPENDENCY_PAUSED="SEM_DISCOVERY_DEPENDENCY_PAUSED";
  private final String workerVersion;
  private final ProviderCapacityProfile capacity;
  private final TransactionTemplate transactions;
  private final DiscoverySourcePolicy sourcePolicy;
  private final DiscoveryRecoveryPolicy recovery;
  private final JdbcClient db;private final List<SemanticDiscoveryProvider> providers;private final SafeRdfParser parser;private final ObjectMapper json;
  public DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions){
    this(db,providers,parser,json,transactions,null);
  }
  public DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build){
    this(db,providers,parser,json,transactions,build,ProviderCapacityProfile.defaults());
  }
  public DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build,ProviderCapacityProfile capacity){
    this(db,providers,parser,json,transactions,build,capacity,DiscoverySourcePolicy.MIRROR_THEN_NATIONAL,
        DiscoveryRecoveryPolicy.defaults());
  }
  public DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build,DiscoverySourcePolicy sourcePolicy){
    this(db,providers,parser,json,transactions,build,ProviderCapacityProfile.defaults(),sourcePolicy,
        DiscoveryRecoveryPolicy.defaults());
  }
  @Autowired
  public DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build,ProviderCapacityProfile capacity,
      @Value("${ouf.semantic.providers.source-policy:MIRROR_THEN_NATIONAL}") DiscoverySourcePolicy sourcePolicy,
      DiscoveryRecoveryPolicy recovery){
    this.capacity=capacity;
    this.recovery=recovery;
    String workerVersion=build==null?null:build.getVersion();
    if(build!=null && (workerVersion==null || !workerVersion.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")))
      throw new IllegalArgumentException("DISCOVERY_WORKER_VERSION_INVALID");
    this.db=db;this.providers=List.copyOf(providers);this.parser=parser;this.json=json;this.workerVersion=workerVersion;
    this.transactions=transactions;this.sourcePolicy=sourcePolicy;
  }
  private List<SemanticDiscoveryProvider> enabledProviders(List<SemanticDiscoveryProvider> configured){
    return sourcePolicy.select(configured.stream().sorted(Comparator.comparing(SemanticDiscoveryProvider::providerId)).toList())
        .stream().filter(SemanticDiscoveryProvider::enabled).toList();
  }
  List<String> rollbackProviderIds(List<SemanticDiscoveryProvider> configured){
    return sourcePolicy.legacyIds(configured,false);
  }
  public static final class ProviderUnavailable extends RuntimeException {
    public ProviderUnavailable(){super("SEM_DISCOVERY_NO_ENABLED_PROVIDER");}
  }
  @Transactional public UUID request(String type,String intent,List<String> languages,String actor){
    return request(type,intent,languages,actor,SemanticDiscoveryProvider.Context.EMPTY);
  }
  @Transactional public UUID request(String type,String intent,List<String> languages,String actor,
      SemanticDiscoveryProvider.Context context){
    var policy=requestPolicy(providers,context);
    UUID id=UUID.randomUUID();
    db.sql("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,preferred_languages,state,
          created_by_subject,provider_policy)
        values(:i,:t,:n,:l,'PENDING',:a,cast(:policy as jsonb))
        """).param("i",id).param("t",type).param("n",intent).param("l",languages.toArray(String[]::new))
        .param("a",actor).param("policy",write(policy)).update();
    return id;
  }
  Map<String,Object> requestPolicy(List<SemanticDiscoveryProvider> configured,SemanticDiscoveryProvider.Context context){
    var enabled=enabledProviders(configured);
    if(enabled.isEmpty())throw new ProviderUnavailable();
    var policy=new LinkedHashMap<String,Object>();
    if(context.present())policy.put("discoveryContext",context);
    policy.put("admittedProviderIds",enabled.stream().map(SemanticDiscoveryProvider::providerId).toList());
    return policy;
  }
  private SemanticDiscoveryProvider.Context discoveryContext(Object policy){
    if(policy==null)return SemanticDiscoveryProvider.Context.EMPTY;
    try{
      var context=json.readTree(policy.toString()).get("discoveryContext");
      return context==null?SemanticDiscoveryProvider.Context.EMPTY:json.treeToValue(context,SemanticDiscoveryProvider.Context.class);
    }catch(JsonProcessingException invalid){
      throw new IllegalStateException("SEM_DISCOVERY_CONTEXT_INVALID",invalid);
    }
  }
  public List<Map<String,Object>> candidates(UUID request){return candidates(request,false);}
  List<Map<String,Object>> candidates(UUID request,boolean includeAdoption){return db.sql("""
      select candidate_id,provider_id,canonical_uri,artifact_type,provider_trust,score,match_reasons,gaps,expires_at%s
      from ouf_sem.discovery_candidate where request_id=:r and expires_at>transaction_timestamp()
      order by score desc,canonical_uri collate "C"
      """.formatted(includeAdoption?",adopted_artifact_id":"")).param("r",request).query().listOfRows();}

  public record CandidatePosition(long evidenceVersion, UUID candidateId, Instant expiresAt) {}
  public record CandidatePage(long evidenceVersion, long candidateCount, Instant evidenceExpiresAt,
      DiscoveryJobService.State state, DiscoveryJobService.RecoveryState recoveryState, long pollAfterSeconds,
      List<Map<String,Object>> candidates,List<String> sourceProviderIds,String reasonCode) {
    public CandidatePage(long evidenceVersion,long candidateCount,Instant evidenceExpiresAt,DiscoveryJobService.State state,
        DiscoveryJobService.RecoveryState recoveryState,long pollAfterSeconds,List<Map<String,Object>> candidates,
        List<String> sourceProviderIds) {
      this(evidenceVersion,candidateCount,evidenceExpiresAt,state,recoveryState,pollAfterSeconds,candidates,sourceProviderIds,null);
    }
    public CandidatePage(long evidenceVersion,long candidateCount,Instant evidenceExpiresAt,DiscoveryJobService.State state,
        DiscoveryJobService.RecoveryState recoveryState,long pollAfterSeconds,List<Map<String,Object>> candidates) {
      this(evidenceVersion,candidateCount,evidenceExpiresAt,state,recoveryState,pollAfterSeconds,candidates,List.of());
    }
  }

  // Negating the descending component gives PostgreSQL a single tuple range
  // in the index, including when an entire request has the same score.
  private static final String CANDIDATE_PAGE_ORDER = " order by (-score),canonical_uri collate \"C\",candidate_id limit :fetch";
  private static final String CANDIDATE_PAGE_SEEK =
      " and ((-score),canonical_uri collate \"C\",candidate_id) > (:rank,:uri,:candidate)";
  private static final String CANDIDATE_PAGE_FROM =
      " from ouf_sem.discovery_candidate where request_id=:request and expires_at>transaction_timestamp()";

  @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
  public CandidatePage candidatePage(UUID request,String actor,int limit,boolean compact,CandidatePosition after) {
    var head=db.sql("""
        select r.state,r.recovery_state,r.preferred_languages,
          (e.detail_json->'sourceProviderIds')::text as source_provider_ids,
          r.provider_policy->>'noCandidateReason' as no_candidate_reason,
          coalesce(h.evidence_version,0) as version,live.expires_at,
          coalesce(transaction_timestamp()>=:cursor_expiry,false) as cursor_expired,
          case when live.expires_at is null then 0 else h.candidate_count-(
            select count(*) from ouf_sem.discovery_candidate c
            where c.request_id=r.request_id and c.expires_at<=transaction_timestamp()
          ) end as total,
          greatest(5,ceil(extract(epoch from r.next_attempt_at-transaction_timestamp())))::bigint as poll_after
        from ouf_sem.discovery_request r left join ouf_sem.discovery_candidate_page_head h using(request_id)
        left join ouf_sem.audit_event e on e.event_id=r.request_id and r.state='SUCCEEDED'
          and e.event_type='DISCOVERY_COMPLETED' and e.resource_type='DISCOVERY_REQUEST'
          and e.resource_id=r.request_id::text and e.subject_ref=r.created_by_subject
        left join lateral (
          select c.expires_at
          from ouf_sem.discovery_candidate c where c.request_id=r.request_id and c.expires_at>transaction_timestamp()
          order by c.expires_at limit 1
        ) live on true
        where r.request_id=:request and r.created_by_subject=:actor
        """).param("request",request).param("actor",actor)
        .param("cursor_expiry",after==null?null:after.expiresAt().atOffset(ZoneOffset.UTC))
        .query((rs,n)->new CandidateHead(rs.getLong("version"),rs.getLong("total"),
            rs.getObject("expires_at",OffsetDateTime.class),rs.getBoolean("cursor_expired"),
            DiscoveryJobService.State.valueOf(rs.getString("state")),
            DiscoveryJobService.RecoveryState.valueOf(rs.getString("recovery_state")),rs.getLong("poll_after"),
            Arrays.asList((String[])rs.getArray("preferred_languages").getArray()),
            sourceProviderIds(json,rs.getString("source_provider_ids")),rs.getString("no_candidate_reason")))
        .optional().orElseThrow(()->new NoSuchElementException("SEM_DISCOVERY_REQUEST_NOT_FOUND"));
    // Use the original snapshot deadline with the same clock as the per-row filter.
    if(head.cursorExpired())throw new ArtifactService.Conflict("SEM_DISCOVERY_CURSOR_EXPIRED");
    boolean available=head.state()==DiscoveryJobService.State.SUCCEEDED && head.expiresAt()!=null;
    if(after!=null && (!available || head.version()!=after.evidenceVersion()))
      throw new ArtifactService.Conflict("SEM_DISCOVERY_CURSOR_STALE");
    List<Map<String,Object>> rows=available?candidateRows(request,limit,compact,after,head.languages()):List.of();
    return new CandidatePage(head.version(),available?head.total():0,available?head.expiresAt().toInstant():null,
        head.state(),head.recoveryState(),head.pollAfterSeconds(),rows,head.sourceProviderIds(),
        head.state()==DiscoveryJobService.State.SUCCEEDED?head.reasonCode():null);
  }

  private record CandidateHead(long version,long total,OffsetDateTime expiresAt,boolean cursorExpired,
      DiscoveryJobService.State state,DiscoveryJobService.RecoveryState recoveryState,long pollAfterSeconds,
      List<String> languages,List<String> sourceProviderIds,String reasonCode) {}

  static List<String> sourceProviderIds(ObjectMapper json,String ids) {
    if(ids==null)return List.of();
    try {return List.of(json.readValue(ids,String[].class));}
    catch(JsonProcessingException e){throw new IllegalStateException("SEM_DISCOVERY_SOURCES_INVALID",e);}
  }

  static String candidatePageSql(boolean compact,boolean continuation) {
    String fields=compact?"candidate_id,provider_id,canonical_uri,score,adopted_artifact_id,discovery_labels::text as labels":
        "candidate_id,provider_id,canonical_uri,artifact_type,provider_trust,score,match_reasons,gaps,expires_at,adopted_artifact_id";
    return "select "+fields+CANDIDATE_PAGE_FROM+(continuation?CANDIDATE_PAGE_SEEK:"")+CANDIDATE_PAGE_ORDER;
  }

  private List<Map<String,Object>> candidateRows(UUID request,int limit,boolean compact,CandidatePosition after,List<String> languages) {
    var query=db.sql(candidatePageSql(compact,after!=null)).param("request",request).param("fetch",limit+1);
    if(after!=null) {
      var anchor=db.sql("""
          select (-score) as rank,canonical_uri from ouf_sem.discovery_candidate
          where candidate_id=:candidate and request_id=:request
          """).param("candidate",after.candidateId()).param("request",request)
          .query((rs,n)->new CandidateKey(rs.getBigDecimal("rank"),rs.getString("canonical_uri")))
          .optional().orElseThrow(()->new ArtifactService.Conflict("SEM_DISCOVERY_CURSOR_STALE"));
      query.param("rank",anchor.rank()).param("uri",anchor.uri()).param("candidate",after.candidateId());
    }
    var rows=query.query().listOfRows();
    return compact?rows.stream().map(row->compactCandidate(row,languages)).toList():rows;
  }

  private record CandidateKey(java.math.BigDecimal rank,String uri) {}

  private Map<String,Object> compactCandidate(Map<String,Object> row,List<String> languages) {
    var out=new LinkedHashMap<String,Object>();
    String uri=(String)row.get("canonical_uri");
    String local=org.apache.jena.rdf.model.ResourceFactory.createResource(uri).getLocalName();
    String term=local==null || local.isEmpty()?uri:local;
    var labels=read((String)row.get("labels"));
    String label=languages.stream().map(labels::get).filter(String.class::isInstance).map(String.class::cast)
        .filter(value->!value.isBlank()).findFirst().orElseGet(()->new TreeMap<>(labels).values().stream()
            .filter(String.class::isInstance).map(String.class::cast).filter(value->!value.isBlank()).findFirst().orElse(term));
    var truncated=new ArrayList<String>();
    out.put("candidateId",row.get("candidate_id"));
    if(OntopiaMirrorProvider.ID.equals(row.get("provider_id"))
        || it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProvider.ID.equals(row.get("provider_id")))
      out.put("providerId",row.get("provider_id"));
    out.put("canonicalUri",uri);
    out.put("term",shortText(term,"term",truncated));
    out.put("label",shortText(label,"label",truncated));
    out.put("score",row.get("score"));
    out.put("state",row.get("adopted_artifact_id")==null?"AVAILABLE":"ADOPTED");
    if(!truncated.isEmpty())out.put("truncatedFields",truncated);
    return out;
  }

  private String shortText(String value,String field,List<String> truncated) {
    int low=0,high=Math.min(COMPACT_TEXT_BYTES,value.codePointCount(0,value.length()));
    try {
      while(low<high) {
        int middle=(low+high+1)/2;
        String prefix=value.substring(0,value.offsetByCodePoints(0,middle));
        // Count the escaped UTF-8 bytes, excluding the two JSON quotes.
        if(json.writeValueAsBytes(prefix).length<=COMPACT_TEXT_BYTES+2)low=middle;
        else high=middle-1;
      }
    }catch(JsonProcessingException e){throw new IllegalStateException("SEM_DISCOVERY_PAGE_SERIALIZATION_FAILED",e);}
    int end=value.offsetByCodePoints(0,low);
    if(end<value.length())truncated.add(field);
    return value.substring(0,end);
  }
  @Transactional public UUID adopt(UUID candidate,String semanticId,String namespace,String localName,String owner,String authority,String actor){
    UUID request=db.sql("select request_id from ouf_sem.discovery_candidate where candidate_id=:c")
        .param("c",candidate).query(UUID.class).optional().orElseThrow(()->new NoSuchElementException("SEMANTIC_CANDIDATE_NOT_FOUND"));
    return adopt(request,candidate,semanticId,namespace,localName,owner,authority,actor);
  }
  @Transactional public UUID adopt(UUID request,UUID candidate,String semanticId,String namespace,String localName,String owner,String authority,String actor){
    var rows=db.sql("""
        select c.canonical_uri,c.media_type,c.content_hash,c.content_bytes,c.ontology_rdf,c.ontology_sha256,c.adopted_artifact_id,
               c.expires_at<=clock_timestamp() expired
        from ouf_sem.discovery_candidate c join ouf_sem.discovery_request j using(request_id)
        where c.candidate_id=:c and j.request_id=:r and j.created_by_subject=:actor
          and j.created_by_subject not like 'mcp-discovery-v1:%' for update of c
        """).param("c",candidate).param("r",request).param("actor",actor).query().listOfRows();
    if(rows.size()!=1)throw new NoSuchElementException("SEMANTIC_CANDIDATE_NOT_FOUND");
    var row=rows.getFirst();
    if(Boolean.TRUE.equals(row.get("expired")))throw new GovernanceService.Conflict("CANDIDATE_EXPIRED");
    if(row.get("adopted_artifact_id") instanceof UUID artifact)return artifact;
    var model=new PublishedRdfSnapshot().verifiedModel((byte[])row.get("content_bytes"),
        (String)row.get("media_type"),(String)row.get("content_hash"));
    try {
      var metadata=CandidateAdoptionService.metadata(model.getResource((String)row.get("canonical_uri")),
          (byte[])row.get("ontology_rdf"),(String)row.get("ontology_sha256"));
      return db.sql("select ouf_sem.adopt_candidate(:c,:s,:n,:l,:o,:u,:a,:publisher,:license,'{}'::jsonb,cast(:description as jsonb))")
          .param("c",candidate).param("s",semanticId).param("n",namespace).param("l",localName)
          .param("o",owner).param("u",authority).param("a",actor)
          .param("publisher",metadata.publisher()).param("license",metadata.license())
          .param("description",write(metadata.descriptions())).query(UUID.class).single();
    } finally {model.close();}
  }
  private record Claim(Map<String,Object> job,Map<String,Long> tokens,boolean attemptDeferred,
                       List<SemanticDiscoveryProvider> remaining,MirrorResidual saved){
    static Claim stopped(Map<String,Object> job){return new Claim(job,Map.of(),false,List.of(),null);}
  }

  private Claim blockClaim(Map<String,Object> job,org.springframework.transaction.TransactionStatus tx,
      List<Map<String,Object>> parked,String code){
    return stopClaim(job,tx,parked,"BLOCKED",code);
  }

  private Claim stopClaim(Map<String,Object> job,org.springframework.transaction.TransactionStatus tx,
      List<Map<String,Object>> parked,String state,String code){
    UUID id=(UUID)job.get("request_id");
    long generation=((Number)job.get("worker_generation")).longValue();
    if(!finish(id,generation,state,code,null)){
      tx.setRollbackOnly();
    }else{
      if(!parked.isEmpty())reconcileParked(id,generation,generation-1,parked,code);
      db.sql("delete from ouf_sem.discovery_provider_owner where request_id=? and scope_subject=?")
          .param(id).param(job.get("created_by_subject")).update();
    }
    return Claim.stopped(job);
  }

  // The caller holds the job lock. A claim observes the previous generation,
  // whereas a slot timeout parks attempts under the current generation.
  private List<Map<String,Object>> lockSlotAttempts(UUID id,long generation,long attemptGeneration){
    return db.sql("""
        select d.provider_id,d.generation,d.budget_deadline::text as budget_deadline,d.busy_until is null as parked
        from ouf_sem.discovery_request r
        join ouf_sem.discovery_provider_owner o on o.request_id=r.request_id and o.scope_subject=r.created_by_subject
        join ouf_sem.discovery_dependency d using(scope_subject,provider_id)
        join ouf_sem.discovery_attempt a using(scope_subject,provider_id,generation)
        where r.request_id=:job and r.worker_generation=:worker and r.last_error_code=:busy
          and ((r.state='RUNNING' and r.recovery_state='ACTIVE' and :attempt=r.worker_generation-1)
            or (r.state='PENDING' and r.recovery_state='PAUSED_EXHAUSTED' and :attempt=r.worker_generation))
          and d.active_request=r.request_id and d.request_generation=:attempt
          and d.state='ACTIVE' and (d.busy_until is null or d.busy_until<=clock_timestamp())
          and d.budget_deadline is not null and a.request_id=r.request_id
          and a.request_generation=d.request_generation and a.completed_at is null and a.outcome is null
        order by d.provider_id for update of o,d,a
        """).param("job",id).param("worker",generation).param("attempt",attemptGeneration)
        .param("busy",SLOT_BUSY).query().listOfRows();
  }

  private boolean allOpenAttempts(UUID id,List<Map<String,Object>> attempts){
    return !attempts.isEmpty() && attempts.size()==db.sql("""
        select count(*) from ouf_sem.discovery_attempt a join ouf_sem.discovery_request r
          on r.request_id=a.request_id and r.created_by_subject=a.scope_subject
        where r.request_id=? and a.completed_at is null
        """).param(id).query(Integer.class).single();
  }

  private void reconcileParked(UUID id,long generation,long attemptGeneration,List<Map<String,Object>> parked,String code){
    for(var row:parked){
      // V28 expires any scheduled dependency with a deadline. Retire only
      // pure slot contention with the terminal job, retaining its exact
      // deadline there. An incident, prior failure or cooldown keeps its clock.
      int updated=db.sql("""
          with released as (
            update ouf_sem.discovery_dependency d set state='RETRY_WAIT',
              active_request=null,request_generation=null,
              next_attempt_at=coalesce(next_attempt_at,clock_timestamp()),
              budget_deadline=case when incident_id is null and retry_not_before is null and next_attempt_at is null
                and d.attempts-1=(
                  select count(*) from ouf_sem.discovery_attempt prev
                  where prev.scope_subject=d.scope_subject and prev.provider_id=d.provider_id
                    and prev.generation>d.generation-d.attempts and prev.generation<d.generation
                    and prev.outcome='DEFERRED'
                ) then null else budget_deadline end
            where scope_subject=(select created_by_subject from ouf_sem.discovery_request where request_id=:job)
              and active_request=:job and request_generation=:attempt and provider_id=:provider
              and generation=:token and state='ACTIVE' and busy_until is null
            returning scope_subject,provider_id,generation
          )
          update ouf_sem.discovery_attempt a set completed_at=clock_timestamp(),outcome='DEFERRED',code=:code
          from released d where (a.scope_subject,a.provider_id,a.generation)=(d.scope_subject,d.provider_id,d.generation)
            and a.request_id=:job and a.request_generation=:attempt and a.completed_at is null
          """).param("job",id).param("attempt",attemptGeneration).param("provider",row.get("provider_id"))
          .param("token",row.get("generation")).param("code",code).update();
      if(updated!=1)throw new IllegalStateException("SEM_DISCOVERY_STATE_INVALID");
    }
    db.sql("""
        update ouf_sem.discovery_request set provider_policy=provider_policy || cast(? as jsonb)
        where request_id=? and worker_generation=?
        """).param(write(Map.of("deferredSlots",parked))).param(id).param(generation).update();
  }

  private boolean carryParked(UUID id,long generation,List<Map<String,Object>> parked){
    // Admission of a sibling was rolled back. V28 can resume only a token
    // from the immediately preceding generation, even across a second wait.
    int carried=db.sql("""
        with moved as (
          update ouf_sem.discovery_dependency d set request_generation=:worker
          from ouf_sem.discovery_provider_owner o
          join ouf_sem.discovery_request r on r.request_id=o.request_id and r.created_by_subject=o.scope_subject
          where r.request_id=:job and r.worker_generation=:worker and (o.scope_subject,o.provider_id)=(d.scope_subject,d.provider_id)
            and d.active_request=:job and d.request_generation=:worker - 1 and d.state='ACTIVE' and d.busy_until is null
            and exists (select 1 from ouf_sem.discovery_attempt a
              where (a.scope_subject,a.provider_id,a.generation)=(d.scope_subject,d.provider_id,d.generation)
                and a.request_id=:job and a.request_generation=d.request_generation and a.completed_at is null)
          returning d.scope_subject,d.provider_id,d.generation
        )
        update ouf_sem.discovery_attempt a set request_generation=:worker from moved m
        where (a.scope_subject,a.provider_id,a.generation)=(m.scope_subject,m.provider_id,m.generation)
          and a.request_id=:job and a.request_generation=:worker - 1 and a.completed_at is null
        """).param("job",id).param("worker",generation).update();
    return carried==parked.size();
  }

  private Claim claim(List<SemanticDiscoveryProvider> required,List<SemanticDiscoveryProvider> enabled,
      boolean residualRoute,org.springframework.transaction.TransactionStatus tx){
    String[] ids=required.stream().map(SemanticDiscoveryProvider::providerId).toArray(String[]::new);
    var jobs=db.sql("""
        select * from ouf_sem.claim_discovery_owner_job(:providers,:lease,:budget,:limit)
        """)
        .param("providers",ids).param("lease",recovery.workerLease().getSeconds())
        .param("budget",recovery.budget().getSeconds()).param("limit",recovery.maxAttempts()).query().listOfRows();
    if(jobs.isEmpty())return null;
    var job=jobs.getFirst();
    UUID id=(UUID)job.get("request_id");
    long generation=((Number)job.get("worker_generation")).longValue();
    List<Map<String,Object>> parked=List.of();
    if(SLOT_BUSY.equals(job.get("last_error_code"))){
      // V28 retains SLOT_BUSY after restoring the execution lease. If that
      // worker crashed, V28 must expire the old token and charge a new attempt.
      var attempts=lockSlotAttempts(id,generation,generation-1);
      parked=attempts.stream().filter(row->Boolean.TRUE.equals(row.get("parked"))).toList();
      if(!allOpenAttempts(id,attempts) || (!parked.isEmpty() && parked.size()!=attempts.size())){
        if(!finish(id,generation,"BLOCKED","SEM_DISCOVERY_STATE_INVALID",null))tx.setRollbackOnly();
        return Claim.stopped(job);
      }
    }
    boolean slotWait=!parked.isEmpty();
    var enabledIds=enabled.stream().map(SemanticDiscoveryProvider::providerId).toList();
    if(enabled.isEmpty() || new HashSet<>(enabledIds).size()!=enabled.size()){
      return blockClaim(job,tx,parked,enabled.isEmpty()?"SEM_DISCOVERY_NO_ENABLED_PROVIDER":
          "SEM_DISCOVERY_PROVIDER_IDENTITY_INVALID");
    }
    MirrorResidual saved;
    try{
      saved=mirrorResidual(job.get("provider_policy"));
    }catch(IllegalStateException invalidState){
      return blockClaim(job,tx,parked,"SEM_DISCOVERY_STATE_INVALID");
    }
    if(saved!=null){
      var activeMirror=enabled.stream().filter(DiscoverySourcePolicy::mirror).findFirst().orElse(null);
      if(activeMirror!=null && (!(activeMirror instanceof OntopiaMirrorProvider mirror)
          || !saved.identity().equals(mirror.checkpointIdentity())))
        return blockClaim(job,tx,parked,"ONTOPIA_INDEX_CHANGED");
    }
    // An owner pins unfinished work, never its results. Only the local
    // abstention is durable. Rebuild every unpublished non-mirror result.
    var owned=db.sql("""
        select provider_id from ouf_sem.discovery_provider_owner
        where scope_subject=? and request_id=? order by provider_id for update
        """).param(job.get("created_by_subject")).param(id).query(String.class).list();
    if(!enabledIds.containsAll(owned) || (saved!=null && (!enabledIds.contains(SchemaGovProvider.ID)
        || missingResidualSource(job,enabledIds))))
      return blockClaim(job,tx,parked,"SEM_DISCOVERY_RESIDUAL_PROVIDER_UNAVAILABLE");
    boolean resuming=saved!=null || owned.contains(SchemaGovProvider.ID);
    var remaining=resuming?enabled.stream().filter(p->!DiscoverySourcePolicy.mirror(p)).toList():enabled;
    // On a fresh mirror route no sibling may be held while the local step
    // decides whether national admission is needed. Retries reserve the whole
    // unpublished set in the claim transaction.
    boolean deferred=residualRoute && !resuming && !slotWait;
    var tokens=new LinkedHashMap<String,Long>();
    var admission=deferred?null:reserveAll(job,id,generation,remaining,tokens,false,tx);
    if(admission!=null){
      String state=admission.get("state").toString();
      if((resuming || slotWait) && "RETRY_WAIT".equals(state)){
        if(saved!=null && !slotWait && !owned.isEmpty() && !owned.contains(SchemaGovProvider.ID))
          releaseUnpublishedOwners(job);
        boolean held=slotWait?carryParked(id,generation,parked):changeAttemptCount(id,generation,-1);
        if(!held || !parkJob(id,generation,slotWait?SLOT_BUSY:DEPENDENCY_PAUSED,admission.get("next")))tx.setRollbackOnly();
      }else if("BLOCKED".equals(state) || "PAUSED_EXHAUSTED".equals(state)){
        // V28 may have exhausted the parked provider itself. Its attempt
        // already has a terminal outcome, so only defer still-open siblings.
        if(slotWait && "PAUSED_EXHAUSTED".equals(state))parked=lockSlotAttempts(id,generation,generation-1);
        return stopClaim(job,tx,parked,state,admission.get("code") instanceof String code?code:DEPENDENCY_PAUSED);
      }else if(!finishAdmission(id,generation,admission))tx.setRollbackOnly();
      return Claim.stopped(job);
    }
    // The compatibility claim provisionally charges a new attempt. Defer that
    // charge before the claim commits. A physical-slot wait keeps its existing attempt.
    if(deferred && !changeAttemptCount(id,generation,-1)){
      tx.setRollbackOnly();
      return null;
    }
    return new Claim(job,tokens,deferred,remaining,saved);
  }

  // A predecessor may already have completed a sibling before waiting for
  // national admission. Its attempt history still pins the source for replay.
  private boolean missingResidualSource(Map<String,Object> job,List<String> enabled){
    return db.sql("""
        select exists(select from ouf_sem.discovery_attempt
          where scope_subject=? and request_id=? and provider_id<>? and not (provider_id=any(?)))
        """).param(job.get("created_by_subject")).param(job.get("request_id")).param(OntopiaMirrorProvider.ID)
        .param(enabled.toArray(String[]::new)).query(Boolean.class).single();
  }

  private void releaseUnpublishedOwners(Map<String,Object> job){
    db.sql("""
        delete from ouf_sem.discovery_provider_owner o
        using ouf_sem.discovery_dependency d join ouf_sem.discovery_attempt a using(scope_subject,provider_id,generation)
        where (o.scope_subject,o.provider_id)=(d.scope_subject,d.provider_id)
          and o.scope_subject=? and o.request_id=? and a.request_id=o.request_id
          and a.completed_at is not null and a.outcome in ('SUCCESS','DEFERRED')
          and d.active_request is null and d.request_generation is null and d.busy_until is null
        """).param(job.get("created_by_subject")).param(job.get("request_id")).update();
  }

  // Keep the provider order used by claims. A denial rolls back every new
  // owner and attempt in this batch, including successful earlier reservations.
  private Map<String,Object> reserveAll(Map<String,Object> job,UUID id,long generation,
      List<SemanticDiscoveryProvider> batch,Map<String,Long> tokens,boolean chargeDeferred,
      org.springframework.transaction.TransactionStatus tx){
    Object savepoint=tx.createSavepoint();
    // Lock the job before the residual owners and undo the charge on denial.
    if(chargeDeferred && !changeAttemptCount(id,generation,1)){
      tx.setRollbackOnly();
      return Map.of("state","STALE");
    }
    var reserved=new LinkedHashMap<String,Long>();
    for(var p:batch){
      String provider=p.providerId();
      var admission=reserve(job,id,generation,provider);
      if(!Boolean.TRUE.equals(admission.get("admitted"))){
        tx.rollbackToSavepoint(savepoint);
        tx.releaseSavepoint(savepoint);
        if("PAUSED_EXHAUSTED".equals(admission.get("state"))){
          db.sql("select ouf_sem.expire_discovery_dependency(?,?,?)").param(job.get("created_by_subject"))
              .param(provider).param(recovery.maxAttempts()).query().singleRow();
        }
        return admission;
      }
      reserved.put(provider,((Number)admission.get("generation")).longValue());
    }
    tx.releaseSavepoint(savepoint);
    tokens.putAll(reserved);
    return null;
  }

  private boolean changeAttemptCount(UUID id,long generation,int delta){
    return db.sql("""
        update ouf_sem.discovery_request set attempt_count=attempt_count+:delta
        where request_id=:job and worker_generation=:worker and state='RUNNING' and recovery_state='ACTIVE'
          and lease_until>clock_timestamp() and budget_deadline>clock_timestamp()
        """).param("delta",delta).param("job",id).param("worker",generation).update()==1;
  }

  private Map<String,Object> reserve(Map<String,Object> job,UUID id,long generation,String provider){
    // Do not wait on a competing owner's row while holding another provider
    // it may need. V28 still arbitrates concurrent inserts and terminal owners.
    boolean owner=db.sql("""
        select ouf_sem.bind_discovery_owner(:job,:scope,:provider)
        where not exists (
          select from ouf_sem.discovery_provider_owner o join ouf_sem.discovery_request r using(request_id)
          where o.scope_subject=:scope and o.provider_id=:provider and o.request_id<>:job
            and r.state in ('RUNNING','PENDING') and r.recovery_state in ('ACTIVE','RETRY_WAIT'))
        """).param("job",id).param("scope",job.get("created_by_subject")).param("provider",provider)
        .query(Boolean.class).optional().orElse(false);
    if(!owner){
      var cooldown=db.sql("""
          select greatest(next_attempt_at,retry_not_before)
          from ouf_sem.discovery_dependency
          where scope_subject=? and provider_id=? and greatest(next_attempt_at,retry_not_before)>clock_timestamp()
            and isfinite(greatest(next_attempt_at,retry_not_before))
          """).param(job.get("created_by_subject")).param(provider).query(OffsetDateTime.class).optional();
      return cooldown.<Map<String,Object>>map(next->Map.of("admitted",false,"state","RETRY_WAIT","next",next))
          .orElseGet(()->Map.of("admitted",false,"state","RETRY_WAIT"));
    }
    return read(db.sql("select ouf_sem.reserve_owner_dependency(:r,:g,:p,:v,:budget,:limit)::text")
        .param("r",id).param("g",generation).param("p",provider).param("v",workerVersion)
        .param("budget",recovery.budget().getSeconds()).param("limit",recovery.maxAttempts()).query(String.class).single());
  }

  private boolean finishAdmission(UUID id,long generation,Map<String,Object> admission){
    String state=admission.get("state").toString();
    if("STALE".equals(state))return false;
    Object next=admission.get("next");
    if(next==null && "RETRY_WAIT".equals(state)){
      next=db.sql("select clock_timestamp()+make_interval(secs=>?)")
          .param(recovery.backoffSteps().getFirst().getSeconds()).query(OffsetDateTime.class).single();
    }
    return finish(id,generation,state,
        admission.get("code") instanceof String code ? code : DEPENDENCY_PAUSED,next);
  }

  /** All remote work is outside the claim and publication transactions. */
  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NEVER)
  public int executeOne(){
    db.sql("select ouf_sem.reconcile_discovery_slots()").query().singleRow();
    db.sql("select ouf_sem.expire_discovery_dependency()").query().singleRow();
    var enabled=enabledProviders(providers);
    boolean residualRoute=sourcePolicy.hasResidualRoute(enabled);
    var required=enabled.stream().filter(provider->!residualRoute
        || !(DiscoverySourcePolicy.mirror(provider) || DiscoverySourcePolicy.national(provider))).toList();
    var claim=transactions.execute(tx->claim(required,enabled,residualRoute,tx));
    if(claim==null)return 0;
    if(claim.remaining().isEmpty())return 1;
    var job=claim.job();UUID id=(UUID)job.get("request_id");long generation=((Number)job.get("worker_generation")).longValue();
    var candidates=new ArrayList<Map<String,Object>>();
    var results=new LinkedHashMap<String,ProviderFailurePolicy.Decision>();
    var sources=new ArrayList<String>();
    var excludedNamespaces=new LinkedHashMap<String,Integer>();
    var searchDiagnostics=new LinkedHashMap<String,SemanticDiscoveryProvider.SearchDiagnostics>();
    var saved=claim.saved();
    int invalid=0, bound=0, fetchDenied=0, namespaceExcluded=0;
    // A completed mirror step remains evidence even when no longer selected.
    if(saved!=null){
      searchDiagnostics.put(OntopiaMirrorProvider.ID,saved.diagnostics());
      if(!OntopiaMirrorProvider.SNAPSHOT_UNAVAILABLE.equals(saved.diagnostics().code()))sources.add(OntopiaMirrorProvider.ID);
      namespaceExcluded=saved.excluded();
    }
    for(var p:claim.remaining()){
      boolean local=residualRoute && DiscoverySourcePolicy.mirror(p);
      var mirror=p instanceof OntopiaMirrorProvider source?source:null;
      Long token=claim.tokens().get(p.providerId());
      if(token==null){
        var admission=transactions.execute(tx->{
          var batch=local?List.of(p):claim.remaining().stream().filter(source->!DiscoverySourcePolicy.mirror(source)).toList();
          return reserveAll(job,id,generation,batch,claim.tokens(),!local,tx);
        });
        if(admission!=null){
          complete(claim,results,sources,p.providerId(),false,admission,List.of(),0,0,0,Map.of());
          return 1;
        }
        token=claim.tokens().get(p.providerId());
      }
      try{
        if(Thread.currentThread().isInterrupted())
          throw new it.comune.trieste.ouf.semantic.adapters.discovery.BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
        var started=java.time.Instant.now();
        var remaining=db.sql("select floor(extract(epoch from (busy_until-clock_timestamp()))*1000)::bigint from ouf_sem.discovery_dependency where scope_subject=:a and provider_id=:p and generation=:g")
            .param("a",job.get("created_by_subject")).param("p",p.providerId()).param("g",token)
            .query(Long.class).optional();
        if(remaining.isEmpty() || remaining.get()<=0)return 1;
        var query=new SemanticDiscoveryProvider.Query(job.get("requested_artifact_type").toString(),job.get("intent").toString(),
            languages(job.get("preferred_languages")),started.plusMillis(remaining.get()),discoveryContext(job.get("provider_policy")));
        SemanticDiscoveryProvider.SearchResult result;
        if(p instanceof NamespaceFilteredDiscoveryProvider filtered){
          var traffic=new JobDiscoveryTraffic(db,transactions,capacity,recovery,id,generation,p.providerId(),token);
          var response=filtered.searchWithNamespaceFilter(query,traffic);
          results.put(p.providerId(),traffic.optionalFailure());
          namespaceExcluded=Math.addExact(namespaceExcluded,response.namespaceExcluded());
          response.excludedNamespaces().forEach((namespace,count)->
              NamespaceFilteredDiscoveryProvider.countNamespace(excludedNamespaces,namespace,count));
          result=response.fetched();
        }else{
          result=p.searchWithExclusions(query);
          results.put(p.providerId(),null);
        }
        long attempted=(long)result.candidates().size()+result.fetchDenied()+result.rdfInvalid()+result.rdfBound();
        if(result.diagnostics()!=null)searchDiagnostics.put(p.providerId(),result.diagnostics());
        if(attempted>64 || candidates.size()+invalid+bound+fetchDenied+attempted>256)throw new IllegalArgumentException("candidate bound");
        fetchDenied+=result.fetchDenied();
        invalid+=result.rdfInvalid();
        bound+=result.rdfBound();
        for(var c:result.candidates()){
          SafeRdfParser.Parsed parsed;
          try{parsed=parser.parse(c.content(),c.mediaType());}
          catch(SafeRdfParser.UnsafeRdf rejected){
            if("RDF_SIZE_LIMIT".equals(rejected.getMessage()))bound++;
            else invalid++;
            continue;
          }
          var item=new LinkedHashMap<String,Object>();
          item.put("provider",p.providerId());item.put("uri",c.canonicalUri());item.put("source",c.sourceLocation());
          item.put("type",c.artifactType());item.put("trust",c.trust());item.put("score",c.score());
          item.put("reasons",c.reasons());item.put("gaps",c.gaps());item.put("hash",parsed.contentHash());
          item.put("labels",c.labels());
          if(c.ontologyProvenance()!=null)item.put("ontology",Base64.getEncoder().encodeToString(c.ontologyProvenance()));
          item.put("mediaType",c.mediaType());item.put("bytes",Base64.getEncoder().encodeToString(c.content()));candidates.add(item);
        }
        boolean missing=result.diagnostics()!=null && OntopiaMirrorProvider.SNAPSHOT_UNAVAILABLE.equals(result.diagnostics().code());
        if(!missing)sources.add(p.providerId());
        if(local){
          boolean abstained=result.candidates().isEmpty() && attempted==0 && (missing || result.diagnostics()==null
              || NO_CANDIDATE.equals(result.diagnostics().code()));
          if(!abstained)break;
          if(mirror!=null){
            var checkpoint=new MirrorResidual(mirror.checkpointIdentity(),result.diagnostics(),namespaceExcluded);
            if(!checkpointMirror(claim,p.providerId(),token,checkpoint))return 1;
            claim.tokens().remove(p.providerId());
          }
        }
      }catch(JobDiscoveryTraffic.Stale stale){
        return 1;
      }catch(JobDiscoveryTraffic.SlotWaitExpired timeout){
        complete(claim,results,sources,p.providerId(),true,null,List.of(),0,0,0,Map.of());
        return 1;
      }catch(RuntimeException error){
        var decision=error instanceof JobDiscoveryTraffic.ProfileDrift
            ?new ProviderFailurePolicy.Decision(ProviderFailurePolicy.Kind.BLOCKED,"DISCOVERY_CAPACITY_CONFIG_DRIFT",java.time.Duration.ZERO)
            :ProviderFailurePolicy.exception(error);
        if("PROVIDER_UNKNOWN".equals(decision.code()))logUnknown(error);
        if(decision.kind()==ProviderFailurePolicy.Kind.CANCELLED)Thread.currentThread().interrupt();
        results.put(p.providerId(),decision);
        complete(claim,results,sources,p.providerId(),false,null,List.of(),0,0,0,Map.of());
        return 1;
      }
    }
    var diagnostics=new LinkedHashMap<String,Object>();
    if(namespaceExcluded>0){
      diagnostics.put("namespaceExcluded",namespaceExcluded);
      diagnostics.put("excludedNamespaces",excludedNamespaces);
    }
    if(!searchDiagnostics.isEmpty())diagnostics.put("searchDiagnostics",searchDiagnostics);
    if(candidates.isEmpty()){
      var national=searchDiagnostics.get(SchemaGovProvider.ID);
      if(national!=null && SchemaGovProvider.FETCH_DENIED.equals(national.code()))
        diagnostics.put("noCandidateReason",national.code());
      else if(fetchDenied==0 && invalid==0 && bound==0
          && searchDiagnostics.values().stream().anyMatch(item->NO_CANDIDATE.equals(item.code()))
          && searchDiagnostics.values().stream().allMatch(item->NO_CANDIDATE.equals(item.code())
              || OntopiaMirrorProvider.SNAPSHOT_UNAVAILABLE.equals(item.code())))
        diagnostics.put("noCandidateReason",NO_CANDIDATE);
    }
    complete(claim,results,sources,null,false,null,candidates,invalid,bound,fetchDenied,diagnostics);
    return 1;
  }

  private record MirrorResidual(String identity,SemanticDiscoveryProvider.SearchDiagnostics diagnostics,int excluded) {
    MirrorResidual {
      boolean missing=diagnostics!=null && OntopiaMirrorProvider.SNAPSHOT_UNAVAILABLE.equals(diagnostics.code());
      if(identity==null || diagnostics==null || excluded<0 || (!missing && !NO_CANDIDATE.equals(diagnostics.code()))
          || !identity.matches((missing?"missing:":"")+"[0-9a-f]{64}"))
        throw new IllegalArgumentException("Invalid mirror checkpoint");
    }
  }

  private MirrorResidual mirrorResidual(Object policy){
    if(policy==null)return null;
    try{
      var root=json.readTree(policy.toString());
      if(!root.isObject())throw new IllegalStateException("SEM_DISCOVERY_STATE_INVALID");
      var saved=root.get("mirrorResidual");
      if(saved==null){
        if(root.path("searchDiagnostics").has(OntopiaMirrorProvider.ID))
          throw new IllegalStateException("SEM_DISCOVERY_STATE_INVALID");
        return null;
      }
      var checkpoint=json.treeToValue(saved,MirrorResidual.class);
      if(checkpoint==null || !saved.equals(json.valueToTree(checkpoint))
          || !saved.path("diagnostics").equals(root.path("searchDiagnostics").path(OntopiaMirrorProvider.ID)))
        throw new IllegalStateException("SEM_DISCOVERY_STATE_INVALID");
      return checkpoint;
    }catch(JsonProcessingException invalid){
      throw new IllegalStateException("SEM_DISCOVERY_STATE_INVALID",invalid);
    }
  }

  private boolean checkpointMirror(Claim claim,String provider,long token,MirrorResidual residual){
    var job=claim.job();
    UUID id=(UUID)job.get("request_id");
    long generation=((Number)job.get("worker_generation")).longValue();
    return Boolean.TRUE.equals(transactions.execute(tx->{
      int updated=db.sql("""
          update ouf_sem.discovery_request
          set provider_policy=provider_policy || cast(:residual as jsonb)
          where request_id=:job and worker_generation=:worker and state='RUNNING' and recovery_state='ACTIVE'
            and ouf_sem.discovery_owner_deadline(:job,:worker,:provider,:token)>clock_timestamp()
          """).param("residual",write(Map.of("mirrorResidual",residual,
              "searchDiagnostics",Map.of(provider,residual.diagnostics())))).param("job",id)
          .param("worker",generation).param("provider",provider).param("token",token).update();
      if(updated!=1 || providerFinished(id,generation,provider,token,"SUCCESS",null,0)==null){
        tx.setRollbackOnly();
        return false;
      }
      db.sql("delete from ouf_sem.discovery_provider_owner where request_id=? and provider_id=?")
          .param(id).param(provider).update();
      return true;
    }));
  }

  private void complete(Claim claim,Map<String,ProviderFailurePolicy.Decision> results,List<String> sources,String failed,
      boolean busy,Map<String,Object> admission,List<Map<String,Object>> candidates,int invalid,int bound,int denied,
      Map<String,Object> namespaceDiagnostics){
    UUID id=(UUID)claim.job().get("request_id");
    long generation=((Number)claim.job().get("worker_generation")).longValue();
    String actor=(String)claim.job().get("created_by_subject");
    String payload=write(candidates);
    String sourceProviderIds=write(sources);
    transactions.executeWithoutResult(tx->{
      // Record a local outcome atomically with publication or failure. A
      // rejected admission leaves the deferred attempt uncharged.
      if(claim.attemptDeferred() && admission==null && !claim.tokens().containsKey(SchemaGovProvider.ID)
          && !changeAttemptCount(id,generation,1)){
        tx.setRollbackOnly();
        return;
      }
      OffsetDateTime deadline=null;
      Map<String,Object> failureOutcome=null;
      for(var lease:claim.tokens().entrySet()){
        String provider=lease.getKey();
        var until=db.sql("select ouf_sem.discovery_owner_deadline(?,?,?,?)")
            .param(id).param(generation).param(provider).param(lease.getValue()).query(OffsetDateTime.class).optional();
        if(until.isEmpty()){tx.setRollbackOnly();return;}
        if(deadline==null || until.get().isBefore(deadline))deadline=until.get();
        if(busy && !results.containsKey(provider)){
          // Park the same attempt across the short wait. Its next execution
          // receives a fresh worker generation and keeps its original budget.
          db.sql("""
              update ouf_sem.discovery_dependency set busy_until=null where scope_subject=?
              and provider_id=? and generation=? and active_request=? and request_generation=?
              """).param(actor).param(provider).param(lease.getValue()).param(id).param(generation).update();
        }else{
          var outcome=closeDependency(id,generation,actor,provider,lease.getValue(),results);
          if(outcome==null){tx.setRollbackOnly();return;}
          if(provider.equals(failed))failureOutcome=outcome;
        }
      }
      boolean finished=failed==null
          ?publish(id,generation,actor,payload,candidates.size(),invalid,bound,denied,namespaceDiagnostics,sourceProviderIds)
          :admission!=null ? finishDeferredAdmission(claim,id,generation,admission)
          :finishUnpublished(id,generation,busy,results.get(failed),failureOutcome);
      if(!finished){tx.setRollbackOnly();return;}
      db.sql("""
          delete from ouf_sem.discovery_provider_owner o using ouf_sem.discovery_request r
          where o.request_id=r.request_id and r.request_id=?
            and (r.state in ('SUCCEEDED','FAILED','CANCELLED') or r.recovery_state='PAUSED_EXHAUSTED')
          """).param(id).update();
      if(deadline!=null && !db.sql("select clock_timestamp()<cast(? as timestamptz)").param(deadline).query(Boolean.class).single())
        tx.setRollbackOnly();
    });
  }

  private boolean finishDeferredAdmission(Claim claim,UUID id,long generation,Map<String,Object> admission){
    if(!"RETRY_WAIT".equals(admission.get("state")))return finishAdmission(id,generation,admission);
    String code=SLOT_BUSY.equals(claim.job().get("last_error_code"))?SLOT_BUSY:DEPENDENCY_PAUSED;
    return parkJob(id,generation,code,admission.get("next"));
  }

  private Map<String,Object> closeDependency(UUID job,long generation,String actor,String provider,long token,
      Map<String,ProviderFailurePolicy.Decision> results){
    if(!results.containsKey(provider)){
      // Contention or an unvisited adapter provides no evidence about provider health.
      db.sql("""
          update ouf_sem.discovery_dependency set active_request=null,request_generation=null,busy_until=null
          where scope_subject=? and provider_id=? and generation=?
          """).param(actor).param(provider).param(token).update();
      db.sql("""
          update ouf_sem.discovery_attempt set completed_at=clock_timestamp(),outcome='DEFERRED'
          where scope_subject=? and provider_id=? and generation=?
          """).param(actor).param(provider).param(token).update();
      return Map.of();
    }
    var failure=results.get(provider);
    if(failure==null)return providerFinished(job,generation,provider,token,"SUCCESS",null,0);
    return providerFinished(job,generation,provider,token,failure.kind().name(),failure.code(),failure.retrySeconds());
  }

  private boolean finishUnpublished(UUID job,long generation,boolean busy,
      ProviderFailurePolicy.Decision decision,Map<String,Object> outcome){
    if(busy)return parkJob(job,generation,SLOT_BUSY,null);
    String state=decision.kind()==ProviderFailurePolicy.Kind.CANCELLED?"CANCELLED":outcome.get("state").toString();
    return finish(job,generation,state,(String)outcome.get("code"),outcome.get("next"));
  }

  private boolean parkJob(UUID job,long generation,String code,Object notBefore){
    var state=db.sql("""
        with pause as (select greatest(cast(:notBefore as timestamptz),
          clock_timestamp()+make_interval(secs=>:delay*(1+random()*:jitter))) as resume_at)
        update ouf_sem.discovery_request set state='PENDING',lease_until=null,
          recovery_state=case when resume_at>=budget_deadline then 'PAUSED_EXHAUSTED' else 'RETRY_WAIT' end,
          next_attempt_at=resume_at,last_error_code=:code
        from pause where request_id=:job and worker_generation=:worker and state='RUNNING'
          and recovery_state='ACTIVE' and lease_until>clock_timestamp() and budget_deadline>clock_timestamp()
        returning recovery_state
        """).param("delay",recovery.slotRetry().getSeconds()).param("jitter",recovery.jitter())
        .param("notBefore",retryAt(notBefore)).param("code",code)
        .param("job",job).param("worker",generation).query(String.class).optional();
    if(state.isEmpty())return false;
    if("PAUSED_EXHAUSTED".equals(state.get())){
      if(SLOT_BUSY.equals(code)){
        var parked=lockSlotAttempts(job,generation,generation);
        if(!allOpenAttempts(job,parked) || parked.stream().anyMatch(row->!Boolean.TRUE.equals(row.get("parked"))))
          return false;
        reconcileParked(job,generation,generation,parked,code);
      }
      db.sql("delete from ouf_sem.discovery_provider_owner where request_id=?").param(job).update();
    }
    return true;
  }

  private boolean publish(UUID id,long generation,String actor,String payload,int count,
      int invalid,int bound,int denied,Map<String,Object> namespaceDiagnostics,String sourceProviderIds){
      int completed=db.sql("""
          insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
          select :r,'DISCOVERY_COMPLETED',:actor,'DISCOVERY_REQUEST',cast(:r as text),
                 jsonb_build_object('completedCandidateCount',cast(:count as integer),'sourceProviderIds',cast(:sources as jsonb))
          from ouf_sem.publish_discovery_candidates(:r,:g,cast(:b as jsonb),:invalid,:bound,:denied) as p(succeeded)
          where p.succeeded
          """)
          .param("r",id).param("g",generation).param("b",payload).param("invalid",invalid).param("bound",bound)
          .param("denied",denied).param("actor",actor).param("count",count).param("sources",sourceProviderIds).update();
      if(completed==1 && !namespaceDiagnostics.isEmpty()){
        db.sql("""
            update ouf_sem.discovery_request
            set provider_policy=provider_policy || cast(:diagnostics as jsonb)
            where request_id=:r
            """).param("diagnostics",write(namespaceDiagnostics)).param("r",id).update();
      }
      return completed==1;
  }
  private static void logUnknown(Throwable error){
    String location="unavailable";
    Throwable cause=error, innermost=error;
    for(int depth=0;cause!=null && depth<16;depth++,cause=cause.getCause()){
      innermost=cause;
      for(var frame:cause.getStackTrace()){
        if(frame.getClassName().startsWith("it.comune.trieste.ouf.semantic.")){
          location=frame.getClassName()+":"+frame.getLineNumber();
          break;
        }
      }
    }
    log.warn("Unclassified discovery exception type={} frame={}",innermost.getClass().getName(),location);
  }
  private Map<String,Object> providerFinished(UUID id,long generation,String provider,long token,String kind,String code,long delay){
    return db.sql("select ouf_sem.finish_owner_dependency(:r,:g,:p,:t,:k,:c,:d,:steps,:cap,:jitter)::text")
        .param("r",id).param("g",generation).param("p",provider).param("t",token).param("k",kind).param("c",code)
        .param("d",delay).param("steps",recovery.backoffSeconds()).param("cap",recovery.backoffCap().getSeconds())
        .param("jitter",recovery.jitter()).query(String.class).optional().map(this::read).orElse(null);
  }
  private boolean finish(UUID id,long generation,String outcome,String code,Object next){
    return db.sql("select ouf_sem.pause_discovery_job(:r,:g,:o,:c,:n)")
        .param("r",id).param("g",generation).param("o",outcome).param("c",code).param("n",retryAt(next)).query(Boolean.class).single();
  }
  private static OffsetDateTime retryAt(Object next){
    return next==null?null:next instanceof OffsetDateTime value?value:OffsetDateTime.parse(next.toString());
  }
  private Map<String,Object> read(String value){try{return json.readValue(value,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});}catch(Exception e){throw new IllegalStateException("SEM_DISCOVERY_STATE_INVALID");}}
  private static List<String> languages(Object value){if(value instanceof String[] a)return List.of(a);if(value instanceof java.sql.Array a){try{return List.of((String[])a.getArray());}catch(Exception ignored){return List.of();}}return List.of();}
  private String write(Object v){try{return json.writeValueAsString(v);}catch(Exception e){throw new IllegalArgumentException(e);}}
}

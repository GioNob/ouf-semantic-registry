package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.DiscoveryRecovery.*;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.domain.DiscoveryText;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogRegistry;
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
  private final DiscoveryRecovery machine;
  private final DiscoveryFrame frame;
  private final String v32ProviderId;
  private final boolean mirrorRejected;
  private final boolean ontopiaPublication;
  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<RowModelCatalog> catalogs;
  @Value("${ouf.semantic.csv-external-discovery-v2-enabled:false}")
  private boolean csvProofEnabled;

  // Capture the publication even on zero hits, when there will be no column receipt.
  Map<String,Object> csvPolicy(String type,String intent,SemanticDiscoveryProvider.Context context,DiscoveryLocalCatalog local){
    var catalog=csvProofEnabled && catalogs!=null ? catalogs.getIfAvailable() : null;
    if(catalog==null || local==null)return requestPolicy(context,local==null?List.of():local.search(type,intent,context));
    var release=catalog.snapshot();
    var lookup=local.lookup(type,intent,context,release.view().catalog().publicationSetId());
    var policy=requestPolicy(context,lookup.hits());
    if(release!=catalog.snapshot())throw new RowModelCatalog.Updating();
    policy.put("publicationSetId",release.view().catalog().publicationSetId());
    if(lookup.truncated())policy.put("localTruncated",true);
    return policy;
  }

  private boolean catalogUpdating() {
    if (!ontopiaPublication || catalogs == null) return false;
    var catalog = catalogs.getIfAvailable();
    return catalog != null && catalog.admittedForIndex() == null;
  }
  private final ProviderCapacityProfile capacity;
  private final TransactionTemplate transactions;
  private final DiscoverySourcePolicy sourcePolicy;
  private final String catalogIssue;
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
    this(db,providers,parser,json,transactions,build,capacity,DiscoverySourcePolicy.MIRROR_THEN_LIVE,
        DiscoveryRecoveryPolicy.defaults());
  }
  public DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build,DiscoverySourcePolicy sourcePolicy){
    this(db,providers,parser,json,transactions,build,ProviderCapacityProfile.defaults(),sourcePolicy,
        DiscoveryRecoveryPolicy.defaults());
  }
  public DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build,ProviderCapacityProfile capacity,
      DiscoverySourcePolicy sourcePolicy,DiscoveryRecoveryPolicy recovery){
    this(db,providers,parser,json,transactions,build,capacity,sourcePolicy,recovery,"");
  }
  public DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build,ProviderCapacityProfile capacity,
      DiscoverySourcePolicy sourcePolicy,DiscoveryRecoveryPolicy recovery,String frameId){
    this(db,providers,parser,json,transactions,build,capacity,sourcePolicy,recovery,frameId,false,"");
  }
  @Autowired
  public DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build,ProviderCapacityProfile capacity,
      LiveCatalogRegistry.Inventory inventory,
      @Value("${ouf.semantic.providers.source-policy:MIRROR_THEN_LIVE}") DiscoverySourcePolicy sourcePolicy,
      DiscoveryRecoveryPolicy recovery,
      @Value("${ouf.semantic.discovery-worker.frame-id:}") String frameId,
      @Value("${ouf.semantic.discovery-worker.v32-provider-id:}") String v32ProviderId,
      @Value("${ouf.semantic.ontopia-publication.enabled:false}") boolean publish,
      @Value("${ouf.semantic.ontopia-publication.policy-ref:}") String publicationPolicy,
      Optional<MeaningAuthority> authority){
    this(db,java.util.stream.Stream.concat(providers.stream(),inventory.entries().stream()).toList(),
        parser,json,transactions,build,capacity,sourcePolicy,recovery,frameId,publish,publicationPolicy,v32ProviderId,
        inventory.reason(),authority.orElse(null));
  }
  public List<SemanticDiscoveryProvider> providers(){return sourcePolicy.select(providers);}

  private MeaningAuthority owner;
  public void meaningAuthority(MeaningAuthority owner){this.owner=owner;}

  boolean admitsExternal(String provider,String name,String trust,String iri){
    return enabledProviders(providers).stream().anyMatch(p->p instanceof
        it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogProvider live
        && live.providerId().equals(provider) && live.admitsEvidence(name,trust,iri));
  }

  private static boolean eligible(SemanticDiscoveryProvider provider,SemanticDiscoveryProvider.Context context){
    if(context.origin()==null)return provider.eligible(context);
    // Always give the mirror priority. Common terms are captured under caller visibility at admission.
    if(DiscoverySourcePolicy.mirror(provider))return provider.eligible(context);
    return provider instanceof it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogProvider
        && provider.eligible(context);
  }

  public DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build,ProviderCapacityProfile capacity,
      DiscoverySourcePolicy sourcePolicy,DiscoveryRecoveryPolicy recovery,String frameId,boolean publish,String publicationPolicy){
    this(db,providers,parser,json,transactions,build,capacity,sourcePolicy,recovery,frameId,publish,publicationPolicy,"");
  }
  DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build,ProviderCapacityProfile capacity,
      DiscoverySourcePolicy sourcePolicy,DiscoveryRecoveryPolicy recovery,String frameId,boolean publish,String publicationPolicy,
      String v32ProviderId){
    this(db,providers,parser,json,transactions,build,capacity,sourcePolicy,recovery,frameId,publish,publicationPolicy,
        v32ProviderId,LiveCatalogRegistry.ABSENT,null);
  }
  private DiscoveryService(JdbcClient db,List<SemanticDiscoveryProvider> providers,SafeRdfParser parser,ObjectMapper json,
      TransactionTemplate transactions,BuildProperties build,ProviderCapacityProfile capacity,
      DiscoverySourcePolicy sourcePolicy,DiscoveryRecoveryPolicy recovery,String frameId,boolean publish,String publicationPolicy,
      String v32ProviderId,String inventoryIssue,MeaningAuthority owner){
    this.owner=owner;
    this.v32ProviderId=v32ProviderId;
    this.ontopiaPublication=publish && "D-180".equals(publicationPolicy);
    this.capacity=capacity;
    this.recovery=recovery;
    String workerVersion=build==null?null:build.getVersion();
    if(build!=null && (workerVersion==null || !workerVersion.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")))
      throw new IllegalArgumentException("DISCOVERY_WORKER_VERSION_INVALID");
    this.db=db;this.providers=List.copyOf(providers);this.parser=parser;this.json=json;
    this.machine=new DiscoveryRecovery(db,recovery,workerVersion);
    this.transactions=transactions;this.sourcePolicy=sourcePolicy;
    catalogIssue=sourcePolicy==DiscoverySourcePolicy.MIRROR_THEN_LIVE && enabledProviders(providers).stream()
        .noneMatch(SemanticDiscoveryProvider.GatewayCatalog.class::isInstance)?inventoryIssue:null;
    // A missing snapshot has an explicit checkpoint identity and permits fallback.
    mirrorRejected=providers.stream().anyMatch(p->p instanceof OntopiaMirrorProvider mirror
        && mirror.enabled() && mirror.checkpointIdentity()==null);
    var inventory=DiscoverySourcePolicy.MIRROR_THEN_LIVE.select(providers).stream()
        .map(p->List.of(p.providerId(),p.enabled(),p.configurationIdentity())).toList();
    // BuildProperties identifies the writer in discovery_attempt. Only the durable
    // checkpoint contract and admission inputs fence a compatible replacement.
    // An incompatible reader/writer must change the contract and drain first (D-141).
    Object authority=publish ? List.of(frameId,"ontopia-publication",publicationPolicy) : frameId;
    if(!v32ProviderId.isEmpty())authority=List.of(authority,"v32-provider",v32ProviderId);
    if(owner!=null)authority=List.of(authority,"MeaningAuthorityV1",owner.configurationIdentity());
    frame=new DiscoveryFrame(db,DiscoveryJobService.hash(write(List.of("discovery-frame-v2",
        authority,sourcePolicy.name(),capacity.toString(),recovery.toString(),inventory))));
  }

  public void initializeFrame(){
    transactions.executeWithoutResult(tx->frame.initialize());
  }

  long requireActiveFrame(){return frame.producer();}

  // Both the D-180 authority and the verified provider identity enter configurationDigest().
  boolean namesPublicationMirror(OntopiaMirrorProvider mirror) {
    if (!ontopiaPublication) return false;
    var mirrors = providers.stream().filter(p -> p.enabled() && DiscoverySourcePolicy.mirror(p)).toList();
    return mirrors.size() == 1 && mirrors.getFirst() instanceof OntopiaMirrorProvider configured
        && configured.configurationIdentity().equals(mirror.configurationIdentity());
  }

  public String frameReadinessFailure(){return frame.readinessFailure();}
  public String catalogIssue(){return catalogIssue;}

  record ActiveRecovery(String digest,long generation,DiscoveryRecoveryPolicy policy) {}

  ActiveRecovery activeRecovery(){
    return new ActiveRecovery(frame.digest(),requireActiveFrame(),recovery);
  }

  DiscoveryRecoveryPolicy recoveryPolicy(){return recovery;}

  public String configurationDigest(){return frame.digest();}
  // Only an explicitly mapped, single live source can represent the V32 selection.
  String v32ProviderId(){
    if(v32ProviderId.isEmpty())return null;
    var sources=enabledProviders(providers);
    return sources.size()==1 && sources.getFirst() instanceof SemanticDiscoveryProvider.GatewayCatalog
        ?v32ProviderId:null;
  }
  private List<SemanticDiscoveryProvider> enabledProviders(List<SemanticDiscoveryProvider> configured){
    return sourcePolicy.select(configured)
        .stream().filter(SemanticDiscoveryProvider::enabled).toList();
  }
  @Transactional public UUID request(String type,String intent,List<String> languages,String actor){
    return request(type,intent,languages,actor,SemanticDiscoveryProvider.Context.EMPTY);
  }
  @Transactional public UUID request(String type,String intent,List<String> languages,String actor,
      SemanticDiscoveryProvider.Context context){
    return enqueue(type,intent,languages,actor,context,List.of());
  }

  UUID enqueue(String type,String intent,List<String> languages,String actor,
      SemanticDiscoveryProvider.Context context,List<DiscoveryLocalCatalog.Hit> hits){
    if(DiscoveryJobService.SELFCHECK_SUBJECT.equals(actor))throw new IllegalArgumentException("SEM_RESERVED_SUBJECT");
    var policy=requestPolicy(context,hits);
    UUID id=UUID.randomUUID();
    db.sql("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,preferred_languages,state,
          created_by_subject,provider_policy)
        values(:i,:t,:n,:l,'PENDING',:a,cast(:policy as jsonb))
        """).param("i",id).param("t",type).param("n",intent).param("l",languages.toArray(String[]::new))
        .param("a",actor).param("policy",write(policy)).update();
    completeLocalOnly(id,actor,policy);
    return id;
  }

  void completeLocalOnly(UUID id,String actor,Map<String,Object> policy){
    if(!List.of().equals(policy.get("admittedProviderIds")))return;
    db.sql("""
        update ouf_sem.discovery_request set state='SUCCEEDED',completed_at=clock_timestamp()
        where request_id=? and state='PENDING'
        """).param(id).update();
    db.sql("""
        insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
        values(?,'DISCOVERY_COMPLETED',?,'DISCOVERY_REQUEST',?,
          '{"completedCandidateCount":0,"sourceProviderIds":[]}'::jsonb)
        """).param(id).param(actor).param(id.toString()).update();
  }

  Map<String,Object> requestPolicy(SemanticDiscoveryProvider.Context context,List<DiscoveryLocalCatalog.Hit> hits){
    return requestPolicy(context,hits,false);
  }

  Map<String,Object> selfcheckPolicy(SemanticDiscoveryProvider.Context context){
    if(!SemanticDiscoveryProvider.Context.EMPTY.equals(context))throw new IllegalArgumentException("SEM_RESERVED_SUBJECT");
    return requestPolicy(context,List.of(),true);
  }

  private Map<String,Object> requestPolicy(SemanticDiscoveryProvider.Context context,List<DiscoveryLocalCatalog.Hit> hits,
      boolean selfcheck){
    if (catalogUpdating()) throw new RowModelCatalog.Updating();
    var configured=enabledProviders(providers);
    // V2 matches are visible suggestions only. The row class is unknown at admission.
    boolean localAnswer=context.origin()==null && !hits.isEmpty();
    var enabled=selfcheck?DiscoverySourcePolicy.selfcheck(configured):configured.stream()
        .filter(p->!localAnswer && eligible(p,context)).toList();

    var policy=new LinkedHashMap<String,Object>();
    if(!hits.isEmpty())policy.put("localMatches",hits);
    if(!localAnswer && !selfcheck && enabled.stream().noneMatch(SemanticDiscoveryProvider.GatewayCatalog.class::isInstance)){
      boolean supplied=!context.meaningTerms().isEmpty() || !context.classTerms().isEmpty();
      if(supplied && !context.verifiedTerms())policy.put("localOnlyReason","TERMS_ORIGIN_UNVERIFIED");
      else if(catalogIssue!=null)policy.put("localOnlyReason",catalogIssue);
      else if(supplied || configured.stream().anyMatch(SemanticDiscoveryProvider.GatewayCatalog.class::isInstance))
        policy.put("localOnlyReason",context.verifiedTerms()?"LIVE_TERMS_OR_CATALOG_UNAVAILABLE":"TERMS_ORIGIN_UNVERIFIED");
    }
    // V33 fences every INSERT, including jobs completed in this transaction.
    policy.put("frameDigest",frame.digest());
    policy.put("frameGeneration",requireActiveFrame());
    if(context.present())policy.put("discoveryContext",context);
    if(context.origin()!=null)policy.put("residualHash",RowModelJson.hash(json.valueToTree(context)));
    policy.put("admittedProviderIds",enabled.stream().map(SemanticDiscoveryProvider::providerId).toList());
    return policy;
  }

  private SemanticDiscoveryProvider.Context discoveryContext(Object policy){
    if(policy==null)return SemanticDiscoveryProvider.Context.EMPTY;
    try{
      var root=json.readTree(policy.toString());
      var doc=root.get("discoveryContext");
      var context=doc==null?SemanticDiscoveryProvider.Context.EMPTY:json.treeToValue(doc,SemanticDiscoveryProvider.Context.class);
      if(context==null || root.has("residualHash")!=(context.origin()!=null)
          || context.origin()!=null && !RowModelJson.hash(doc).equals(root.get("residualHash").textValue()))
        throw new IllegalStateException(INVALID);
      return context;
    }catch(JsonProcessingException invalid){
      throw new IllegalStateException("SEM_DISCOVERY_CONTEXT_INVALID",invalid);
    }
  }
  public List<Map<String,Object>> candidates(UUID request){return candidates(request,false);}
  List<Map<String,Object>> candidates(UUID request,boolean includeAdoption) {
    var rows = JsonbRows.decode(json, db.sql("""
      select candidate_id,provider_id,provider_name,canonical_uri,artifact_type,provider_trust,score,match_reasons,gaps,provenance,expires_at%s
      from ouf_sem.discovery_candidate where request_id=:r and expires_at>transaction_timestamp()
        and exists(select from ouf_sem.discovery_request where request_id=:r and state in ('SUCCEEDED','RUNNING'))
      order by catalog_priority,score desc,canonical_uri collate "C",candidate_id
      """.formatted(includeAdoption?",adopted_artifact_id":"")).param("r",request).query().listOfRows());
    return candidateEvidence(rows);
  }

  private List<Map<String,Object>> candidateEvidence(List<Map<String,Object>> rows) {
    for (var row : rows) {
      if(row.get("provenance")==null)row.remove("provenance");
      if(row.get("provider_name")==null)row.remove("provider_name");
      for (String field : List.of("match_reasons", "gaps")) {
        if (!(row.get(field) instanceof List<?> values) || !values.stream().allMatch(String.class::isInstance))
          throw new IllegalStateException("SEM_DISCOVERY_EVIDENCE_INVALID");
      }
    }
    return rows;
  }

  public record CandidatePosition(long evidenceVersion, UUID candidateId, Instant expiresAt) {}
  public record CandidatePage(long evidenceVersion, long candidateCount, Instant evidenceExpiresAt,
      DiscoveryJobService.State state, DiscoveryJobService.RecoveryState recoveryState, long pollAfterSeconds,
      List<Map<String,Object>> candidates,List<String> sourceProviderIds,String reasonCode,List<String> missingProviderIds,
      UUID continuationRequestId) {
    public CandidatePage(long evidenceVersion,long candidateCount,Instant evidenceExpiresAt,DiscoveryJobService.State state,
        DiscoveryJobService.RecoveryState recoveryState,long pollAfterSeconds,List<Map<String,Object>> candidates,
        List<String> sourceProviderIds) {
      this(evidenceVersion,candidateCount,evidenceExpiresAt,state,recoveryState,pollAfterSeconds,candidates,sourceProviderIds,null,List.of(),null);
    }
    public CandidatePage(long evidenceVersion,long candidateCount,Instant evidenceExpiresAt,DiscoveryJobService.State state,
        DiscoveryJobService.RecoveryState recoveryState,long pollAfterSeconds,List<Map<String,Object>> candidates) {
      this(evidenceVersion,candidateCount,evidenceExpiresAt,state,recoveryState,pollAfterSeconds,candidates,List.of());
    }
  }

  // Negating the descending component gives PostgreSQL a single tuple range
  // in the index, including when an entire request has the same score.
  private static final String CANDIDATE_PAGE_ORDER = " order by catalog_priority,(-score),canonical_uri collate \"C\",candidate_id limit :fetch";
  private static final String CANDIDATE_PAGE_SEEK =
      " and (catalog_priority,(-score),canonical_uri collate \"C\",candidate_id) > (:priority,:rank,:uri,:candidate)";
  private static final String CANDIDATE_PAGE_FROM =
      " from ouf_sem.discovery_candidate where request_id=:request and expires_at>transaction_timestamp()";

  @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
  public CandidatePage candidatePage(UUID request,String actor,int limit,boolean compact,CandidatePosition after) {
    var head=db.sql("""
        select r.state,r.recovery_state,r.preferred_languages,
          (e.detail_json->'sourceProviderIds')::text as source_provider_ids,
          case when exists (
            select from jsonb_each(r.provider_policy->'searchDiagnostics') diagnostic
            where diagnostic.value->>'code'='SPARQL_QUERY_BUDGET_EXHAUSTED'
          ) then 'SPARQL_QUERY_BUDGET_EXHAUSTED'
          else r.provider_policy->>'noCandidateReason' end as page_reason,
          cast(r.provider_policy->>'continuationRequestId' as uuid) as continuation_id,
          array(select k from jsonb_object_keys(r.provider_policy->'catalogWaits') as k order by k) as missing,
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
            sourceProviderIds(json,rs.getString("source_provider_ids")),rs.getString("page_reason"),
            Arrays.asList((String[])rs.getArray("missing").getArray()),rs.getObject("continuation_id",UUID.class)))
        .optional().orElseThrow(()->new NoSuchElementException("SEM_DISCOVERY_REQUEST_NOT_FOUND"));
    // Use the original snapshot deadline with the same clock as the per-row filter.
    if(head.cursorExpired())throw new ArtifactService.Conflict("SEM_DISCOVERY_CURSOR_EXPIRED");
    boolean available=(head.state()==DiscoveryJobService.State.SUCCEEDED || head.state()==DiscoveryJobService.State.RUNNING)
        && head.expiresAt()!=null;
    if(after!=null && (!available || head.version()!=after.evidenceVersion()))
      throw new ArtifactService.Conflict("SEM_DISCOVERY_CURSOR_STALE");
    List<Map<String,Object>> rows=available?candidateRows(request,limit,compact,after,head.languages()):List.of();
    if(compact && head.state()==DiscoveryJobService.State.RUNNING)
      rows.forEach(row->row.put("state","PENDING"));
    return new CandidatePage(head.version(),available?head.total():0,available?head.expiresAt().toInstant():null,
        head.state(),head.recoveryState(),head.pollAfterSeconds(),rows,head.sourceProviderIds(),
        head.state()==DiscoveryJobService.State.SUCCEEDED?head.reasonCode():null,head.missingProviderIds(),head.continuationRequestId());
  }

  private record CandidateHead(long version,long total,OffsetDateTime expiresAt,boolean cursorExpired,
      DiscoveryJobService.State state,DiscoveryJobService.RecoveryState recoveryState,long pollAfterSeconds,
      List<String> languages,List<String> sourceProviderIds,String reasonCode,List<String> missingProviderIds,UUID continuationRequestId) {}

  static List<String> sourceProviderIds(ObjectMapper json,String ids) {
    if(ids==null)return List.of();
    try {return List.of(json.readValue(ids,String[].class));}
    catch(JsonProcessingException e){throw new IllegalStateException("SEM_DISCOVERY_SOURCES_INVALID",e);}
  }

  static String candidatePageSql(boolean compact,boolean continuation) {
    String fields=compact?"candidate_id,provider_id,provider_name,provider_trust,canonical_uri,score,provenance,adopted_artifact_id,discovery_labels::text as labels":
        "candidate_id,provider_id,provider_name,canonical_uri,artifact_type,provider_trust,score,match_reasons,gaps,provenance,expires_at,adopted_artifact_id";
    return "select "+fields+CANDIDATE_PAGE_FROM+(continuation?CANDIDATE_PAGE_SEEK:"")+CANDIDATE_PAGE_ORDER;
  }

  private List<Map<String,Object>> candidateRows(UUID request,int limit,boolean compact,CandidatePosition after,List<String> languages) {
    var query=db.sql(candidatePageSql(compact,after!=null)).param("request",request).param("fetch",limit+1);
    if(after!=null) {
      var anchor=db.sql("""
          select catalog_priority,(-score) as rank,canonical_uri from ouf_sem.discovery_candidate
          where candidate_id=:candidate and request_id=:request
          """).param("candidate",after.candidateId()).param("request",request)
          .query((rs,n)->new CandidateKey(rs.getInt("catalog_priority"),rs.getBigDecimal("rank"),rs.getString("canonical_uri")))
          .optional().orElseThrow(()->new ArtifactService.Conflict("SEM_DISCOVERY_CURSOR_STALE"));
      query.param("priority",anchor.priority()).param("rank",anchor.rank()).param("uri",anchor.uri()).param("candidate",after.candidateId());
    }
    var rows=JsonbRows.decode(json,query.query().listOfRows());
    return compact?rows.stream().map(row->compactCandidate(row,languages)).toList():candidateEvidence(rows);
  }

  private record CandidateKey(int priority,java.math.BigDecimal rank,String uri) {}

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
    if(row.get("provider_name")!=null){
      out.put("providerId",row.get("provider_id"));
      out.put("providerName",row.get("provider_name"));
      out.put("providerTrust",row.get("provider_trust"));
    }
    if(row.get("provenance") instanceof List<?> entries)
      out.put("provenance",entries.stream().map(entry->{
        var item=(Map<?,?>)entry;
        return Map.of("providerId",item.get("providerId"),"providerTrust",item.get("providerTrust"));
      }).toList());
    out.put("canonicalUri",uri);
    out.put("term",shortText(term,"term",truncated));
    if(label.codePointCount(0,label.length())>ExternalCandidateEvidence.LABEL_LIMIT){
      out.put("label",label.substring(0,label.offsetByCodePoints(0,ExternalCandidateEvidence.LABEL_LIMIT)));
      truncated.add("label");
    }else out.put("label",label);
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
          and j.state='SUCCEEDED' and j.created_by_subject not like 'mcp-discovery-v1:%' for update of c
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
  private record Step(String provider,List<Map<String,Object>> candidates,int invalid,int bound,int denied,
      int excluded,Map<String,Integer> namespaces,SemanticDiscoveryProvider.SearchDiagnostics diagnostics,
      @JsonInclude(JsonInclude.Include.NON_NULL) String checkpointIdentity){
    int size(){return candidates.size();}
    boolean rejected(){return diagnostics!=null && "INTENT_INVALID".equals(diagnostics.code());}
    boolean unavailable(){return rejected() || diagnostics!=null && OntopiaMirrorProvider.SNAPSHOT_UNAVAILABLE.equals(diagnostics.code());}
    boolean abstains(){return size()==0 && invalid==0 && bound==0 && denied==0 && (unavailable() || diagnostics==null || NO_CANDIDATE.equals(diagnostics.code()));}
  }
  private enum CatalogState { NEVER_SENT, SENT, ANSWERED, WAITING, REJECTED }
  private record Plan(List<SemanticDiscoveryProvider> remaining,List<Step> completed,boolean localFirst,boolean savedMirror,
      boolean multipleCatalogs,Map<String,CatalogState> states,int inherited){
    boolean hasNewCandidates(){
      return completed.stream().skip(inherited).anyMatch(step->step.size()>0);
    }
    boolean liveRound(){
      return multipleCatalogs && remaining.stream().allMatch(SemanticDiscoveryProvider.GatewayCatalog.class::isInstance);
    }
    boolean hasCandidates(){return completed.stream().anyMatch(step->!step.candidates().isEmpty());}
  }
  private record Run(Lease lease,Plan plan){}
  private record Reading(Step step,ProviderFailurePolicy.Decision optionalFailure){}

  private Plan plan(Job job,List<SemanticDiscoveryProvider> enabled,long generation){
    if(!Boolean.TRUE.equals(job.row().get("checkpoint_valid")))throw new IllegalStateException(INVALID);
    var selected=new LinkedHashMap<String,SemanticDiscoveryProvider>();
    var context=discoveryContext(job.row().get("provider_policy"));
    boolean selfcheck=DiscoveryJobService.SELFCHECK_SUBJECT.equals(job.actor());
    if(selfcheck)enabled=DiscoverySourcePolicy.selfcheck(enabled);
    for(var p:enabled)if(eligible(p,context) && selected.put(p.providerId(),p)!=null)
      throw new IllegalStateException("SEM_DISCOVERY_PROVIDER_IDENTITY_INVALID");
    Object policy=job.row().get("provider_policy");
    var saved=mirrorResidual(policy);
    boolean initial;
    var states=new LinkedHashMap<String,CatalogState>();
    int inherited;
    var completed=new ArrayList<Step>();
    if(saved!=null){
      completed.add(new Step(OntopiaMirrorProvider.ID,List.of(),0,0,0,saved.excluded(),Map.of(),saved.diagnostics(),saved.identity()));
    }
    List<String> residual;
    try{
      var root=json.readTree(policy.toString());
      if(selfcheck!=root.has("selfcheck") || selfcheck && (!root.path("selfcheck").isObject()
          || root.has("discoveryContext")))throw new IllegalStateException(INVALID);
      var inventory=List.copyOf(selected.keySet());
      if(!root.path("frameDigest").asText().equals(frame.digest())
          || root.path("frameGeneration").asLong(-1)!=generation
          || !root.path("admittedProviderIds").equals(json.valueToTree(inventory)))
        throw new ArtifactService.Conflict(DiscoveryFrame.DENIED);
      inherited=root.path("inheritedSteps").asInt(0);
      if(root.has("catalogStates")){
        var savedStates=root.required("catalogStates");
        if(!savedStates.isObject())throw new IllegalStateException(INVALID);
        savedStates.fields().forEachRemaining(e->states.put(e.getKey(),CatalogState.valueOf(e.getValue().asText())));
        if(!states.keySet().equals(selected.keySet()))throw new IllegalStateException(INVALID);
      }
      var steps=root.get("completedSteps");
      if(root.has("remainingProviders")!=(steps!=null))throw new IllegalStateException(INVALID);
      initial=steps==null;
      if(initial){
        if(saved!=null)throw new IllegalStateException(INVALID);
        residual=inventory;
      }else{
        residual=List.of(json.treeToValue(root.get("remainingProviders"),String[].class));
        var restored=json.treeToValue(steps,Step[].class);
        if(restored==null || !steps.equals(json.valueToTree(restored)))throw new IllegalStateException(INVALID);
        completed.addAll(List.of(restored));
      }
    }catch(JsonProcessingException | IllegalArgumentException | NullPointerException e){throw new IllegalStateException(INVALID,e);}
    var history=machine.history(job);
    var done=new HashSet<String>();
    for(var step:completed){
      if(DiscoverySourcePolicy.mirrorId(step.provider()) && selected.containsKey(step.provider())){
        if(!(selected.get(step.provider()) instanceof OntopiaMirrorProvider mirror)
            || step.checkpointIdentity()==null || !step.checkpointIdentity().equals(mirror.checkpointIdentity()))
          throw new IllegalStateException("ONTOPIA_INDEX_CHANGED");
      }
      if(!done.add(step.provider()) || !history.contains(step.provider()) || step.size()>64
          || step.candidates().stream().anyMatch(c->!step.provider().equals(c.get("provider"))))
        throw new IllegalStateException(INVALID);
    }
    history.removeAll(done);
    // Replay the same selection rule as the forward path. Only an adequate
    // local answer may intentionally remove live sources from the inventory.
    var expectedRemaining=new ArrayList<>(selected.values());
    for(var step:completed){
      var provider=selected.get(step.provider());
      if(provider==null || !expectedRemaining.remove(provider))throw new IllegalStateException(INVALID);
      DiscoverySourcePolicy.afterResult(expectedRemaining,provider,DiscoverySourcePolicy.adequate(context,step.candidates()));
    }
    if(!new HashSet<>(residual).equals(expectedRemaining.stream().map(SemanticDiscoveryProvider::providerId)
        .collect(java.util.stream.Collectors.toSet())) || inherited<0 || inherited>completed.size()
        || residual.isEmpty() || new HashSet<>(residual).size()!=residual.size()
        || !Collections.disjoint(residual,done) || !residual.containsAll(history)
        || !selected.keySet().containsAll(done) || !selected.keySet().containsAll(residual))
      throw new IllegalStateException(INVALID);
    var remaining=new ArrayList<SemanticDiscoveryProvider>();
    for(String id:residual)remaining.add(selected.get(id));
    boolean multiple=selected.values().stream().filter(SemanticDiscoveryProvider.GatewayCatalog.class::isInstance).count()>1;
    boolean legacy=states.isEmpty();
    if(multiple){
      for(var step:completed){
        var expected=step.rejected()?CatalogState.REJECTED:CatalogState.ANSWERED;
        if(!legacy && states.get(step.provider())!=expected)throw new IllegalStateException(INVALID);
        states.put(step.provider(),expected);
      }
      for(String id:selected.keySet()){
        if(done.contains(id))continue;
        var state=states.computeIfAbsent(id,key->history.contains(key)?CatalogState.WAITING:CatalogState.NEVER_SENT);
        if(state==CatalogState.ANSWERED || state==CatalogState.REJECTED)throw new IllegalStateException(INVALID);
      }
    }
    var plan=new Plan(remaining,completed,sourcePolicy.hasResidualRoute(remaining),saved!=null,multiple,states,inherited);
    if(initial || multiple && legacy)machine.checkpoint(job,checkpoint(plan,null));
    return plan;
  }

  private Run claim(List<SemanticDiscoveryProvider> enabled,long generation,boolean mirrorOnly){
    String[] required=enabled.stream().map(SemanticDiscoveryProvider::providerId).toArray(String[]::new);
    boolean fallback=sourcePolicy.hasResidualRoute(enabled);
    Job previous=mirrorOnly?machine.next(required,fallback,true):machine.next(required,fallback);
    if(previous==null)return null;
    var open=machine.verified(previous);
    if(open==null){
      machine.blockInvalidOwner(previous);
      return new Run(null,null);
    }
    Plan plan;
    try{
      plan=plan(previous,enabled,generation);
      if(mirrorOnly && !DiscoverySourcePolicy.mirror(plan.remaining().getFirst()))throw new IllegalStateException(INVALID);
    }catch(IllegalStateException invalid){
      machine.closeOpen(previous,open,invalid.getMessage());
      machine.stop(previous,invalid.getMessage());
      return new Run(null,null);
    }
    boolean validOpen=plan.liveRound()
        ?open.stream().allMatch(a->!a.parked() && plan.remaining().stream().anyMatch(p->p.providerId().equals(a.provider())))
        :open.isEmpty() || open.size()==1 && open.getFirst().provider().equals(plan.remaining().getFirst().providerId());
    if(!validOpen){
      machine.blockInvalidOwner(previous);
      return new Run(null,null);
    }
    var resume=open.stream().filter(Open::parked).toList();
    var lost=open.stream().filter(a->!a.parked()).toList();
    machine.closeOpen(previous,lost,"SEM_DISCOVERY_WORKER_STOPPED");
    if(Boolean.TRUE.equals(previous.row().get("slow")) && lost.stream().anyMatch(a->!a.reserved())){
      machine.closeOpen(previous,resume,"SEM_DISCOVERY_WORKER_STOPPED");
      machine.stop(previous,null);
      return new Run(null,null);
    }
    boolean continuing=plan.liveRound() && !lost.isEmpty() && Boolean.TRUE.equals(previous.row().get("started_round"))
        || resume.stream().anyMatch(a->!a.reserved()) || (Boolean.TRUE.equals(previous.row().get("started_round"))
        && lost.stream().allMatch(Open::reserved));
    Job job=machine.claim(previous,continuing);
    if(job==null){
      machine.closeOpen(previous,resume,"SEM_DISCOVERY_BUDGET_EXHAUSTED");
      machine.stop(previous,null);
      return new Run(null,null);
    }
    if(plan.liveRound() && !lost.isEmpty()){
      // RESERVED is write-ahead evidence that dispatch never began. Only
      // uncertain sends need a new round, and the reads are idempotent.
      for(var attempt:lost)if(!attempt.reserved())plan.states().put(attempt.provider(),CatalogState.WAITING);
      machine.release(job);
      if(lost.stream().anyMatch(a->!a.reserved())){
        machine.checkpoint(job,checkpoint(plan,null));
        machine.pauseRound(job,null);
        return new Run(null,null);
      }
    }
    return new Run(admitNext(job,plan,resume),plan);
  }

  private void probeDue(long generation,boolean suspended){
    var adapters=enabledProviders(providers).stream().filter(SemanticDiscoveryProvider.HealthProbe.class::isInstance)
        .collect(java.util.stream.Collectors.toMap(SemanticDiscoveryProvider::providerId,p->p));
    if(adapters.isEmpty())return;
    var probe=transactions.execute(tx->{
      var gate=frame.enter();
      return gate.local() && gate.state()==DiscoveryFrame.State.ACTIVE && gate.generation()==generation
          ? machine.reserveProbe(adapters.keySet().toArray(String[]::new),suspended) : null;
    });
    if(probe==null)return;
    var provider=adapters.get(probe.provider());
    if(provider instanceof SemanticDiscoveryProvider.HealthProbe health){
      ProviderFailurePolicy.Decision result;
      try{
        var traffic=new ProbeDiscoveryTraffic(db,transactions,capacity.forProvider(provider),frame,generation,provider.providerId(),
            probe,recovery.slotRetry());
        health.probe(java.time.Instant.now().plus(recovery.backoffCap()).minusMillis(100),probe.route(),traffic);
        result=null;
      }catch(ProbeDiscoveryTraffic.Deferred | JobDiscoveryTraffic.Stale | JobDiscoveryTraffic.ProfileDrift ignored){
        // Local capacity says nothing about the provider: keep the incident code, so probes stay due.
        return;
      }catch(RuntimeException failure){
        result=ProviderFailurePolicy.exception(failure);
        if(result.kind()==ProviderFailurePolicy.Kind.INTERRUPTED){
          Thread.currentThread().interrupt();
          return;
        }
      }
      var outcome=result;
      transactions.executeWithoutResult(tx->{
        var gate=frame.enter();
        if(gate.local() && gate.state()==DiscoveryFrame.State.ACTIVE && gate.generation()==generation)
          machine.finishProbe(probe,outcome==null?null:outcome.code(),outcome==null?0:outcome.retrySeconds());
      });
    }
  }

  // Reserve the first admissible source. A live round admits its siblings under the same job fence.
  private Lease admitNext(Job job,Plan plan,List<Open> resume){
    var remaining=plan.remaining();
    var first=remaining.getFirst();
    if(resume.isEmpty() && first instanceof SemanticDiscoveryProvider.GatewayCatalog){
      var chosen=DiscoverySourcePolicy.available(remaining,id->{
        var denied=machine.admission(job,id,true);
        if(denied!=null)rememberDelay(job,id,denied.state());
        return denied;
      });
      if(plan.liveRound() && machine.admission(job,chosen.providerId(),true)!=null){
        finishRound(job,plan);
        return null;
      }
      if(chosen!=first){
        remaining.remove(chosen);
        remaining.addFirst(chosen);
        machine.checkpoint(job,checkpoint(plan,null));
      }
    }
    var next=remaining.getFirst();
    return machine.admit(job,List.of(next.providerId()),resume,next instanceof SemanticDiscoveryProvider.HealthProbe);
  }

  private Lease advance(Job job,Plan plan){
    return transactions.execute(tx->{
      if(!machine.lock(job))throw new JobDiscoveryTraffic.Stale();
      return admitNext(job,plan,List.of());
    });
  }

  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NEVER)
  public int executeOne(){
    return executeOne(false);
  }

  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NEVER)
  public int executeMirrorOne(){
    return executeOne(true);
  }

  private int executeOne(boolean mirrorOnly){
    if(Thread.currentThread().isInterrupted())return 0;
    var execution=UUID.randomUUID();
    try{
      var initial=transactions.execute(tx->{
        var gate=frame.start();
        if(mirrorOnly)return gate;
        frame.retireExecutions();
        if(gate.local() && gate.state()==DiscoveryFrame.State.ACTIVE){
          if(!mirrorRejected)machine.resolveMirrorRejections();
          for(var provider:enabledProviders(providers))
            if(provider instanceof SemanticDiscoveryProvider.GatewayCatalog)
              machine.resumeTls(frame.digest(),gate.generation(),provider.providerId());
        }
        if(gate.runnable())db.sql("select ouf_sem.reconcile_discovery_slots()").query().singleRow();
        return gate;
      });
      if(mirrorOnly && (!initial.runnable() || initial.state()!=DiscoveryFrame.State.ACTIVE))return 0;
      if(!initial.runnable()){
        if(initial.state()!=DiscoveryFrame.State.DRAINED)
          transactions.executeWithoutResult(tx->frame.progress(machine,initial.generation()));
        return 0;
      }
      if(!mirrorOnly){
        transactions.executeWithoutResult(tx->{if(frame.enter().runnable())machine.retireOne();});
        transactions.executeWithoutResult(tx->{if(frame.enter().runnable())machine.expireOne();});
      }
      if (catalogUpdating()) {
        if (initial.state()==DiscoveryFrame.State.DRAINING)
          transactions.executeWithoutResult(tx->frame.progress(machine,initial.generation()));
        return 0;
      }
      // Suspended catalogs need a health check even with a non-empty queue.
      if(!mirrorOnly && initial.state()==DiscoveryFrame.State.ACTIVE)probeDue(initial.generation(),true);
      if(Thread.currentThread().isInterrupted())return 0;
      Run run=transactions.execute(tx->{
        var gate=frame.enter();
        if(!gate.runnable())return null;
        Run claimed=claim(enabledProviders(providers),gate.generation(),mirrorOnly);
        if(claimed!=null && claimed.lease()!=null)frame.register(execution,claimed.lease().job(),gate.generation());
        return claimed;
      });
      if(run==null){
        if(mirrorOnly)return 0;
        if(initial.state()==DiscoveryFrame.State.ACTIVE){
          transactions.executeWithoutResult(tx->{if(frame.enter().runnable())machine.reconcileDeferred();});
          probeDue(initial.generation(),false);
        }else{
          transactions.executeWithoutResult(tx->frame.progress(machine,initial.generation()));
        }
        return 0;
      }
      if(run.lease()!=null){
        try{execute(run,mirrorOnly);}
        finally{
          // An interrupted thread may otherwise be refused a pooled JDBC connection.
          boolean interrupted=Thread.interrupted();
          try{frame.stopped(execution);}
          finally{if(interrupted)Thread.currentThread().interrupt();}
        }
      }
    }catch(JobDiscoveryTraffic.Stale ignored){
      // A newer generation owns every further transition.
    }
    return 1;
  }

  private void execute(Run run,boolean mirrorOnly){
    Plan plan=run.plan();
    Lease current=run.lease();
    while(current!=null){
      Lease lease=current;
      if(plan.liveRound()){
        executeRound(plan,lease);
        return;
      }
      var provider=plan.remaining().removeFirst();
      boolean local=plan.localFirst() && DiscoverySourcePolicy.mirror(provider);
      Reading reading;
      var traffic=new JobDiscoveryTraffic(db,transactions,capacity.forProvider(provider),recovery,lease);
      try{
        reading=readProvider(lease,provider,local,traffic);
      }catch(JobDiscoveryTraffic.Stale stale){
        throw stale;
      }catch(MeaningAuthority.Denial denial){
        transition(lease,()->machine.originDenied(lease.job(),denial));
        return;
      }catch(JobDiscoveryTraffic.SlotWaitExpired timeout){
        transition(lease,()->machine.slotTimeout(lease));
        return;
      }catch(RuntimeException error){
        var decision=error instanceof JobDiscoveryTraffic.ProfileDrift
            ?new ProviderFailurePolicy.Decision(ProviderFailurePolicy.Kind.BLOCKED,"DISCOVERY_CAPACITY_CONFIG_DRIFT",java.time.Duration.ZERO)
            :ProviderFailurePolicy.exception(error);
        if(provider instanceof SemanticDiscoveryProvider.GatewayCatalog && "INTENT_INVALID".equals(decision.code())){
          transition(lease,()->{
            DiscoveryRecovery.started(db,recovery,lease,true);
            machine.rejectIntent(lease);
          });
          return;
        }
        if("PROVIDER_UNKNOWN".equals(decision.code()))logUnknown(error);
        if(decision.kind()==ProviderFailurePolicy.Kind.INTERRUPTED){
          // Transport interruption is process loss. Preserve the lease and the
          // write-ahead state for normal recovery or authorized urgent retirement.
          Thread.currentThread().interrupt();
          return;
        }
        transition(lease,()->{
          DiscoveryRecovery.started(db,recovery,lease,true);
          var outcome=finishProvider(lease,decision);
          machine.recordFailureRoute(lease,traffic.operation());
          rememberDelay(lease.job(),lease.provider(),decision.kind()==ProviderFailurePolicy.Kind.TRANSIENT
              ?"RETRY_WAIT":outcome.get("state").toString());
          machine.pause(lease.job(),outcome.get("state").toString(),(String)outcome.get("code"),retryAt(outcome.get("next")));
        });
        return;
      }
      var step=reading.step();
      plan.completed().add(step);
      if(plan.multipleCatalogs())plan.states().put(step.provider(),CatalogState.ANSWERED);
      boolean fallback=local && step.abstains();
      var context=discoveryContext(lease.job().row().get("provider_policy"));
      DiscoverySourcePolicy.afterResult(plan.remaining(),provider,DiscoverySourcePolicy.adequate(context,step.candidates()));
      boolean last=plan.remaining().isEmpty();
      var job=lease.job();
      var checkpoint=last && !plan.multipleCatalogs()?null:checkpoint(plan,fallback?step:null);
      transition(lease,()->{
        if(local && !fallback)DiscoveryRecovery.started(db,recovery,lease,true);
        completeReading(lease,provider,traffic,reading);
        if(checkpoint!=null)machine.checkpoint(job,checkpoint);
        if(last)publish(job,plan.completed());
        else if(mirrorOnly)machine.yieldToCatalogs(job);
      });
      if(last || mirrorOnly)return;
      current=advance(job,plan);
    }
  }

  private void completeReading(Lease lease,SemanticDiscoveryProvider provider,JobDiscoveryTraffic traffic,Reading reading){
    machine.slotRecovered(lease);
    if(provider instanceof SemanticDiscoveryProvider.GatewayCatalog
        && discoveryContext(lease.job().row().get("provider_policy")).origin()!=null)machine.originRecovered(lease);
    if(reading.optionalFailure()!=null || !(provider instanceof SemanticDiscoveryProvider.GatewayCatalog gateway)
        || !machine.releaseUnproven(lease,route->traffic.covers(gateway.requiredRoutes(route))))
      finishProvider(lease,reading.optionalFailure());
    if(reading.optionalFailure()!=null){
      machine.recordFailureRoute(lease,traffic.operation());
      rememberDelay(lease.job(),lease.provider(),"RETRY_WAIT");
    }else db.sql("""
        update ouf_sem.discovery_request set provider_policy=provider_policy #- array['catalogWaits',cast(? as text)]
        where request_id=?
        """).param(lease.provider()).param(lease.job().id()).update();
    machine.release(lease.job());
  }

  private record CatalogCall(Lease lease,SemanticDiscoveryProvider provider,JobDiscoveryTraffic traffic){}
  private record CatalogResult(CatalogCall call,Reading reading,RuntimeException failure){}

  // Freeze the admitted set once, before dispatch. All I/O is outside the
  // transaction. The coordinator alone mutates the plan and publishes evidence.
  private void executeRound(Plan plan,Lease first){
    var job=first.job();
    var calls=transactions.execute(tx->{
      if(!machine.lock(job))throw new JobDiscoveryTraffic.Stale();
      var admitted=new ArrayList<CatalogCall>();
      for(var provider:plan.remaining()){
        var id=provider.providerId();
        var lease=first;
        if(!id.equals(first.provider())){
          var denial=machine.admission(job,id,true);
          if(denial!=null){
            rememberDelay(job,id,denial.state());
            continue;
          }
          lease=machine.admit(job,List.of(id),List.of(),true);
          if(lease==null)throw new JobDiscoveryTraffic.Stale();
        }
        rememberDelay(job,id,"RETRY_WAIT");
        admitted.add(new CatalogCall(lease,provider,
            new JobDiscoveryTraffic(db,transactions,capacity.forProvider(provider),recovery,lease)));
      }
      return admitted;
    });
    try(var pool=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()){
      var results=new java.util.concurrent.ExecutorCompletionService<CatalogResult>(pool);
      for(var call:calls)results.submit(()->{
        try{return new CatalogResult(call,readProvider(call.lease(),call.provider(),false,call.traffic()),null);}
        catch(RuntimeException failure){return new CatalogResult(call,null,failure);}
      });
      try{
        for(int left=calls.size();left>0;left--){
          var result=results.take().get();
          if(result.failure() instanceof JobDiscoveryTraffic.Stale stale)throw stale;
          if(result.failure() instanceof MeaningAuthority.Denial denial){
            transition(result.call().lease(),()->machine.originDenied(job,denial));
            return;
          }
          boolean last=left==1;
          transition(result.call().lease(),()->recordCatalog(plan,result,last));
        }
      }finally{pool.shutdownNow();}
    }catch(InterruptedException stopped){
      Thread.currentThread().interrupt();
    }catch(java.util.concurrent.ExecutionException unexpected){
      throw new IllegalStateException(INVALID,unexpected.getCause());
    }
  }

  private void recordCatalog(Plan plan,CatalogResult result,boolean last){
    var call=result.call();
    var lease=call.lease();
    var job=lease.job();
    if(result.failure() instanceof JobDiscoveryTraffic.SlotWaitExpired){
      machine.deferSlot(lease);
      plan.states().put(lease.provider(),CatalogState.WAITING);
    }else if(result.failure()!=null && "INTENT_INVALID".equals(ProviderFailurePolicy.exception(result.failure()).code())){
      DiscoveryRecovery.started(db,recovery,lease,true);
      machine.releaseRejected(lease);
      rememberDelay(job,lease.provider(),"REJECTED");
      plan.states().put(lease.provider(),CatalogState.REJECTED);
      plan.remaining().remove(call.provider());
      plan.completed().add(new Step(lease.provider(),List.of(),0,0,0,0,Map.of(),
          new SemanticDiscoveryProvider.SearchDiagnostics("INTENT_INVALID","Il catalogo ha respinto la ricerca.",0,List.of()),null));
    }else if(result.failure()!=null){
      var error=result.failure();
      var decision=error instanceof JobDiscoveryTraffic.ProfileDrift
          ?new ProviderFailurePolicy.Decision(ProviderFailurePolicy.Kind.BLOCKED,"DISCOVERY_CAPACITY_CONFIG_DRIFT",java.time.Duration.ZERO)
          :ProviderFailurePolicy.exception(error);
      if(decision.kind()==ProviderFailurePolicy.Kind.INTERRUPTED)throw new JobDiscoveryTraffic.Stale();
      if("PROVIDER_UNKNOWN".equals(decision.code()))logUnknown(error);
      DiscoveryRecovery.started(db,recovery,lease,true);
      var outcome=finishProvider(lease,decision);
      rememberDelay(job,lease.provider(),decision.kind()==ProviderFailurePolicy.Kind.TRANSIENT
          ?"RETRY_WAIT":outcome.get("state").toString());
      plan.states().put(lease.provider(),CatalogState.WAITING);
      machine.recordFailureRoute(lease,call.traffic().operation());
      machine.release(job);
    }else{
      completeReading(lease,call.provider(),call.traffic(),result.reading());
      plan.remaining().remove(call.provider());
      plan.completed().add(result.reading().step());
      plan.states().put(lease.provider(),CatalogState.ANSWERED);
    }
    if(last)finishRound(job,plan);
    else{
      machine.checkpoint(job,checkpoint(plan,null));
      if(result.reading()!=null && result.reading().step().size()>0)preview(job,plan.completed());
    }
  }

  private void finishRound(Job job,Plan plan){
    machine.checkpoint(job,checkpoint(plan,null));
    if(plan.remaining().isEmpty() && plan.completed().stream().anyMatch(Step::rejected)
        && plan.completed().stream().allMatch(Step::unavailable)){
      machine.stop(job,"INTENT_INVALID");
      return;
    }
    if(plan.remaining().isEmpty()){
      publish(job,plan.completed());
      return;
    }
    // A provider that cooled down during a slow sibling's call belongs to
    // the next round. Its eligibility never reopens this one.
    Denial blocked=null;
    boolean retry=false;
    OffsetDateTime next=null;
    for(var provider:plan.remaining()){
      var denial=machine.admission(job,provider.providerId(),true);
      String state=denial==null?"RETRY_WAIT":denial.state();
      rememberDelay(job,provider.providerId(),state);
      if(!"RETRY_WAIT".equals(state)){blocked=denial;continue;}
      var due=denial==null?null:denial.next();
      if(!retry || due==null || next!=null && due.isBefore(next))next=due;
      retry=true;
    }
    if(discoveryContext(job.row().get("provider_policy")).origin()!=null){
      // A partial V2 search has one request and no adoptable preview.
      if(retry)machine.pauseRound(job,next);
      else machine.pause(job,blocked.state(),blocked.code(),null);
      return;
    }
    if(plan.hasNewCandidates() && frame.enter().state()==DiscoveryFrame.State.ACTIVE){
      // Adoption and the attested completion count belong to an immutable
      // result set. Atomically hand the checkpoint to its next publication.
      if(retry)machine.continueRound(job,next,plan.completed().size());
      publish(job,plan.completed());
    }else if(retry)machine.pauseRound(job,next);
    else if(plan.hasCandidates())publish(job,plan.completed());
    else machine.pause(job,blocked.state(),blocked.code(),null);
  }

  private void rememberDelay(Job job,String provider,String state){
    db.sql("""
        update ouf_sem.discovery_request set provider_policy=jsonb_set(provider_policy,'{catalogWaits}',
          coalesce(provider_policy->'catalogWaits','{}'::jsonb) || jsonb_build_object(cast(? as text),cast(? as text)))
        where request_id=?
        """).param(provider).param(state).param(job.id()).update();
  }

  private void transition(Lease lease,Runnable action){
    transactions.execute(tx->{
      if(!machine.lock(lease.job()))throw new JobDiscoveryTraffic.Stale();
      var deadline=machine.deadline(lease);
      if(deadline==null)throw new JobDiscoveryTraffic.Stale();
      action.run();
      DiscoveryFrame.requireExecution(db);
      if(!db.sql("select clock_timestamp()<cast(? as timestamptz)").param(deadline).query(Boolean.class).single())
        throw new JobDiscoveryTraffic.Stale();
      return null;
    });
  }

  private String checkpoint(Plan plan,Step fallback){
    var payload=new LinkedHashMap<String,Object>();
    if(plan.multipleCatalogs())payload.put("catalogStates",plan.states());
    payload.put("remainingProviders",plan.remaining().stream().map(SemanticDiscoveryProvider::providerId).toList());
    payload.put("completedSteps",plan.completed().stream()
        .filter(item->!DiscoverySourcePolicy.mirrorId(item.provider()) ||
            !(plan.savedMirror() || plan.localFirst() && item.abstains())).toList());
    if(fallback!=null){
      var saved=new MirrorResidual(fallback.checkpointIdentity(),fallback.diagnostics(),fallback.excluded());
      payload.put("mirrorResidual",saved);
      payload.put("searchDiagnostics",Map.of(fallback.provider(),fallback.diagnostics()));
    }
    return write(payload);
  }

  private Reading readProvider(Lease lease,SemanticDiscoveryProvider provider,boolean local,JobDiscoveryTraffic traffic){
    Job job=lease.job();
    if(Thread.currentThread().isInterrupted())
      throw new it.comune.trieste.ouf.semantic.adapters.discovery.BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
    var started=Instant.now();
    boolean gateway=provider instanceof SemanticDiscoveryProvider.GatewayCatalog;
    long remaining=transactions.execute(tx->{
      DiscoveryFrame.requireExecution(db);
      if(machine.deadline(lease)==null)throw new JobDiscoveryTraffic.Stale();
      if(!gateway)DiscoveryRecovery.started(db,recovery,lease,!local);
      return db.sql("""
          select floor(extract(epoch from (busy_until-clock_timestamp()))*1000)::bigint
          from ouf_sem.discovery_dependency where active_request=? and provider_id=? and generation=?
          """).param(job.id()).param(lease.provider()).param(lease.token()).query(Long.class).single();
    });
    if(remaining<=0)throw new JobDiscoveryTraffic.Stale();
    var row=job.row();
    var query=new SemanticDiscoveryProvider.Query(row.get("requested_artifact_type").toString(),row.get("intent").toString(),
        languages(row.get("preferred_languages")),started.plusMillis(remaining),discoveryContext(row.get("provider_policy")));
    if(gateway && query.context().origin()!=null){
      transition(lease,()->DiscoveryRecovery.chargeRound(db,job));
      Runnable check=()->MeaningAuthority.require(owner,job.actor(),query.context());
      traffic.beforeDispatch(check);
      check.run();
    }
    if(gateway && read(row.get("provider_policy").toString()).get("globalSearchOnly") instanceof Map<?,?> limited)
      traffic.globalSearchOnly(Boolean.TRUE.equals(limited.get(lease.provider())));
    var response=provider instanceof NamespaceFilteredDiscoveryProvider filtered
        ?filtered.searchWithNamespaceFilter(query,traffic)
        :new NamespaceFilteredDiscoveryProvider.FilteredResult(provider.searchWithExclusions(query),0);
    if(gateway && query.context().origin()!=null){
      MeaningAuthority.require(owner,job.actor(),query.context());
      if(traffic.optionalFailure()!=null)
        throw new it.comune.trieste.ouf.semantic.adapters.discovery.BoundedGatewayClient.ProviderFailure(traffic.optionalFailure());
    }
    if(gateway)transition(lease,()->DiscoveryRecovery.started(db,recovery,lease,true));
    var result=response.fetched();
    // A local SPARQL limit is a partial answer, including any candidates already found.
    var candidates=new ArrayList<Map<String,Object>>();
    int invalid=result.rdfInvalid(),bound=result.rdfBound();
    if(result.candidates().size()>64)throw new IllegalArgumentException("candidate bound");
    for(var c:result.candidates()){
      if(!DiscoveryText.valid(c.providerId()) || !DiscoveryText.valid(c.providerName())
          || !DiscoveryText.valid(c.mediaType())){invalid++;continue;}
      if((gateway || DiscoverySourcePolicy.mirror(provider)) &&
          (!lease.provider().equals(c.providerId()) || !provider.displayName().equals(c.providerName())))
        throw new IllegalStateException(INVALID);
      SafeRdfParser.Parsed parsed;
      try{parsed=parser.parse(c.content(),c.mediaType());}
      catch(SafeRdfParser.UnsafeRdf rejected){
        if("RDF_SIZE_LIMIT".equals(rejected.getMessage()))bound++;
        else invalid++;
        continue;
      }
      var item=new LinkedHashMap<String,Object>();
      item.put("provider",lease.provider());item.put("name",provider.displayName());item.put("uri",c.canonicalUri());item.put("source",c.sourceLocation());
      item.put("type",c.artifactType());item.put("trust",c.trust());item.put("score",c.score());
      item.put("reasons",c.reasons());item.put("gaps",c.gaps());item.put("hash",parsed.contentHash());
      item.put("labels",c.labels());
      if(!DiscoveryText.valid(json.<com.fasterxml.jackson.databind.JsonNode>valueToTree(item))){
        invalid++;
        continue;
      }
      if(c.ontologyProvenance()!=null)item.put("ontology",Base64.getEncoder().encodeToString(c.ontologyProvenance()));
      item.put("mediaType",c.mediaType());item.put("bytes",Base64.getEncoder().encodeToString(c.content()));candidates.add(item);
    }
    var namespaces=new LinkedHashMap<String,Integer>();
    for(var entry:response.excludedNamespaces().entrySet()){
      if(DiscoveryText.valid(entry.getKey()))namespaces.put(entry.getKey(),entry.getValue());
      else invalid++;
    }
    var diagnostics=result.diagnostics();
    if(diagnostics!=null){
      var safe=diagnostics.lowConfidence().stream().filter(entry->
          DiscoveryText.valid(entry.uri()) && DiscoveryText.valid(entry.confidence())).toList();
      invalid+=diagnostics.lowConfidence().size()-safe.size();
      if(!DiscoveryText.valid(diagnostics.code()) || !DiscoveryText.valid(diagnostics.explanation())){
        invalid++;
        diagnostics=null;
      }else diagnostics=new SemanticDiscoveryProvider.SearchDiagnostics(diagnostics.code(),
          diagnostics.explanation(),diagnostics.sparqlQueries(),safe);
    }
    return new Reading(new Step(lease.provider(),candidates,invalid,bound,result.fetchDenied(),
        response.namespaceExcluded(),namespaces,diagnostics,
        provider instanceof OntopiaMirrorProvider mirror?mirror.checkpointIdentity():null),traffic.optionalFailure());
  }

  private Map<String,Object> finishProvider(Lease lease,ProviderFailurePolicy.Decision decision){
    var outcome=providerFinished(lease.job().id(),lease.job().generation(),lease.provider(),lease.token(),
        decision==null?"SUCCESS":decision.kind().name(),decision==null?null:decision.code(),
        decision==null?0:decision.retrySeconds());
    if(outcome==null)throw new JobDiscoveryTraffic.Stale();
    return outcome;
  }

  private record Identity(String uri,String type) {}

  // The declared order, never latency or trust, chooses the adoptable assertion.
  static List<Map<String,Object>> mergeCandidates(List<Map<String,Object>> assertions,List<String> priority) {
    var groups=new LinkedHashMap<Identity,List<Map<String,Object>>>();
    assertions.stream().sorted(Comparator.comparingInt(c->priority.indexOf(c.get("provider")))).forEach(c->
        groups.computeIfAbsent(new Identity((String)c.get("uri"),(String)c.get("type")),k->new ArrayList<>()).add(c));
    if(groups.size()>256)throw new IllegalArgumentException("candidate bound");
    var candidates=new ArrayList<Map<String,Object>>();
    for(var declarations:groups.values()){
      var primary=new LinkedHashMap<>(declarations.getFirst());
      primary.put("priority",priority.indexOf(primary.get("provider")));
      primary.put("provenance",declarations.stream().map(c->Map.of(
          "providerId",c.get("provider"),"providerName",c.get("name"),"providerTrust",c.get("trust"),
          "sourceLocation",c.get("source"),"rdfSha256",c.get("hash"))).toList());
      if(declarations.size()>1)primary.put("otherDeclarations",declarations.subList(1,declarations.size()));
      candidates.add(primary);
    }
    return candidates;
  }

  private List<Map<String,Object>> candidates(Job job,List<Step> steps){
    var priority=sourcePolicy.select(providers).stream().map(SemanticDiscoveryProvider::providerId).toList();
    boolean external=discoveryContext(job.row().get("provider_policy")).origin()!=null;
    var assertions=new ArrayList<Map<String,Object>>();
    int limit=external?LiveCatalogRegistry.MAX_CATALOGS*LiveCatalogRegistry.MAX_RESULTS:priority.size()*64;
    for(var step:steps){
      if(external && DiscoverySourcePolicy.mirrorId(step.provider()))continue;
      if(step.size()>limit-assertions.size())throw new IllegalArgumentException("declaration bound");
      assertions.addAll(step.candidates());
    }
    return mergeCandidates(assertions,priority);
  }

  private void preview(Job job,List<Step> steps){
    if(!db.sql("select ouf_sem.finish_discovery_job(?,?,'PREVIEW',null,cast(? as jsonb),null)")
        .param(job.id()).param(job.generation()).param(write(candidates(job,steps))).query(Boolean.class).single())
      throw new JobDiscoveryTraffic.Stale();
  }

  static boolean truncated(String code){
    return "RDF_SELECTION_TRUNCATED".equals(code) || "SPARQL_QUERY_BUDGET_EXHAUSTED".equals(code);
  }

  private void publish(Job job,List<Step> steps){
    var candidates=candidates(job,steps);
    var priority=sourcePolicy.select(providers).stream().map(SemanticDiscoveryProvider::providerId).toList();
    steps.sort(Comparator.comparingInt(s->priority.indexOf(s.provider())));
    var sources=new ArrayList<String>();
    var excludedNamespaces=new LinkedHashMap<String,Integer>();
    var searchDiagnostics=new LinkedHashMap<String,SemanticDiscoveryProvider.SearchDiagnostics>();
    int invalid=0,bound=0,fetchDenied=0,namespaceExcluded=0;
    for(var step:steps){
      invalid+=step.invalid();
      bound+=step.bound();
      fetchDenied+=step.denied();
      namespaceExcluded=Math.addExact(namespaceExcluded,step.excluded());
      step.namespaces().forEach((namespace,count)->NamespaceFilteredDiscoveryProvider.countNamespace(excludedNamespaces,namespace,count));
      if(step.diagnostics()!=null)searchDiagnostics.put(step.provider(),step.diagnostics());
      if(!step.unavailable())sources.add(step.provider());
    }
    var diagnostics=new LinkedHashMap<String,Object>();
    boolean external=discoveryContext(job.row().get("provider_policy")).origin()!=null;
    if(external && steps.stream().anyMatch(step->
        step.rejected() || step.diagnostics()!=null &&
        truncated(step.diagnostics().code()))){
      diagnostics.put("noCandidateReason","SEARCH_INCOMPLETE");
    }
    if(namespaceExcluded>0){
      diagnostics.put("namespaceExcluded",namespaceExcluded);
      diagnostics.put("excludedNamespaces",excludedNamespaces);
    }
    if(!searchDiagnostics.isEmpty())diagnostics.put("searchDiagnostics",searchDiagnostics);
    if(candidates.isEmpty() && !diagnostics.containsKey("noCandidateReason")){
      if(searchDiagnostics.values().stream().anyMatch(item->"CANDIDATE_FETCH_DENIED".equals(item.code())))
        diagnostics.put("noCandidateReason","CANDIDATE_FETCH_DENIED");
      else if(fetchDenied==0 && invalid==0 && bound==0
          && (external || searchDiagnostics.values().stream().anyMatch(item->NO_CANDIDATE.equals(item.code())))
          && searchDiagnostics.values().stream().allMatch(item->NO_CANDIDATE.equals(item.code())
              || "IRI_TOO_LONG".equals(item.code()) || OntopiaMirrorProvider.SNAPSHOT_UNAVAILABLE.equals(item.code())))
        diagnostics.put("noCandidateReason",NO_CANDIDATE);
    }
    if(!publish(job.id(),job.generation(),job.actor(),write(candidates),candidates.size(),invalid,bound,fetchDenied,
        diagnostics,write(sources)))throw new JobDiscoveryTraffic.Stale();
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
      if(completed==1){
        db.sql("""
            update ouf_sem.discovery_request
            set provider_policy=(provider_policy-'completedSteps'-'remainingProviders'-'stepDigest'-'roundStarted') || cast(:diagnostics as jsonb)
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
  private static OffsetDateTime retryAt(Object next){
    return next==null?null:next instanceof OffsetDateTime value?value:OffsetDateTime.parse(next.toString());
  }
  private Map<String,Object> read(String value){try{return json.readValue(value,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});}catch(Exception e){throw new IllegalStateException("SEM_DISCOVERY_STATE_INVALID");}}
  private static List<String> languages(Object value){if(value instanceof String[] a)return List.of(a);if(value instanceof java.sql.Array a){try{return List.of((String[])a.getArray());}catch(Exception ignored){return List.of();}}return List.of();}
  private String write(Object v){try{return json.writeValueAsString(v);}catch(Exception e){throw new IllegalArgumentException(e);}}
}

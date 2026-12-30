package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.DiscoveryJobService.SELFCHECK_SUBJECT;
import static it.comune.trieste.ouf.semantic.application.DiscoveryJobService.hash;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaRelease;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.health.application.ReadinessStateHealthIndicator;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** ouf.discovery-selfcheck.v1. Only the scheduled worker consumes these jobs. */
@Component
final class DiscoverySelfcheck {
  private static final String PREFIX="ouf.semantic.discovery.selfcheck.";
  record Result(String state,String cause) {}
  private static final Result OFF=new Result("OFF","DISABLED");
  private static final Result INVALID=new Result("FAILING","CONFIG_INVALID");
  private static final Result DATABASE=new Result("WAITING","DATABASE");
  private final JdbcClient db;
  private final DiscoveryService discovery;
  private final DiscoveryJobService jobs;
  private final TransactionTemplate transactions;
  private final HealthIndicator startup;
  private final ReadinessStateHealthIndicator readiness;
  private final String kind,intent,iri,tenant;
  private final OntopiaMirrorProvider mirror;
  private volatile Result result;

  DiscoverySelfcheck(JdbcClient db,DiscoveryService discovery,DiscoveryJobService jobs,
      TransactionTemplate transactions,@Qualifier("dbHealthIndicator") HealthIndicator startup,
      @org.jspecify.annotations.Nullable ReadinessStateHealthIndicator readiness,OntopiaMirrorProvider mirror,Environment env){
    this.db=db;
    this.discovery=discovery;
    this.jobs=jobs;
    this.transactions=transactions;
    this.startup=startup;
    this.readiness=readiness;
    this.mirror=mirror;
    kind=setting(env,"kind");
    intent=setting(env,"intent");
    iri=setting(env,"iri");
    tenant=setting(env,"tenant");
    if(List.of(kind,intent,iri,tenant).stream().allMatch(String::isEmpty))result=OFF;
    else if(!DiscoverySourcePolicy.supportsSelfcheck(env.getProperty("ouf.semantic.providers.source-policy"))
        || !mirror.enabled() || !DiscoveryJobService.TYPES.contains(kind)
        || !tenant.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}") || !validIri(iri)
        || intent.isBlank() || !intent.equals(intent.strip()) || intent.length()>2000
        || intent.codePoints().anyMatch(Character::isISOControl) || intent.contains("://") || intent.contains("@"))
      result=INVALID;
    else result=new Result("WAITING","STARTUP");
  }

  private static String setting(Environment env,String key){
    try{return env.getProperty(PREFIX+key,"");}
    catch(IllegalArgumentException invalid){return " ";}
  }

  private static boolean validIri(String iri){
    try{
      var uri=URI.create(iri);
      return (iri.startsWith("https://w3id.org/italia/onto/") ||
          iri.startsWith("https://w3id.org/italia/controlled-vocabulary/"))
          && uri.getQuery()==null && uri.normalize().equals(uri) && !iri.endsWith("/");
    }catch(IllegalArgumentException invalid){return false;}
  }

  Result result(){return result;}

  @Scheduled(fixedDelay=2000)
  void poll(){
    if(result==OFF || result==INVALID)return;
    if(readiness==null || !"UP".equals(readiness.health().getStatus().getCode()) ||
        !"UP".equals(startup.health().getStatus().getCode())){
      result=new Result("WAITING","STARTUP");
      return;
    }
    String manifest;
    try{manifest=OntopiaRelease.pin(mirror);}
    catch(IllegalStateException unavailable){result=new Result("WAITING","SNAPSHOT");return;}
    try{
      result=transactions.execute(tx->observe(manifest));
    }catch(ArtifactService.Conflict denied){
      result=DiscoveryFrame.DENIED.equals(denied.getMessage())?new Result("WAITING","FRAME")
          :new Result("FAILING","IDENTITY_CONFLICT");
    }catch(DataAccessException | TransactionException unavailable){
      result=RowModelFailure.temporaryDatabase(unavailable)?DATABASE:new Result("FAILING","DATABASE_ERROR");
    }catch(RuntimeException invalid){
      result=new Result("FAILING","EVIDENCE_INVALID");
    }
  }

  private static final DiscoveryRecoveryPolicy DEFAULTS=DiscoveryRecoveryPolicy.defaults();
  private static final ObjectMapper JSON=new ObjectMapper();
  static String identity(long generation,String frame,String manifest,String kind,String intent,String iri){
    try{return hash(JSON.writeValueAsString(List.of(generation,frame,manifest,kind,intent,iri)));}
    catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException(e);}
  }

  private record Attempt(long number,String state,String recovery,boolean matches,boolean passed,double age) {}

  private Result observe(String manifest){
    long generation=discovery.requireActiveFrame();
    String frame=discovery.configurationDigest();
    String digest=identity(generation,frame,manifest,kind,intent,iri);
    // Serialize the decision as well as insertion. READ COMMITTED sees a concurrent commit
    // in the following statement, including after an ambiguous acknowledgement.
    db.sql("select pg_advisory_xact_lock(hashtextextended(?,0))").param(SELFCHECK_SUBJECT).query().singleRow();
    var last=db.sql("""
        select (r.provider_policy->'selfcheck'->>'attempt')::bigint as attempt,r.state,r.recovery_state,
          r.provider_policy->'selfcheck'->>'digest'=:digest and r.provider_policy->'selfcheck'->>'tenant'=:tenant
            and r.idempotency_key_hash=encode(sha256(convert_to(
              'selfcheck:v1:' || :digest || ':' || (r.provider_policy->'selfcheck'->>'attempt'),'UTF8')),'hex')
            and r.requested_artifact_type=:kind and r.intent=:intent and r.preferred_languages=array['it','en']
            and r.provider_policy->'admittedProviderIds'='["ONTOPIA_MIRROR"]'::jsonb
            and not jsonb_exists(r.provider_policy,'discoveryContext') as matches,
          r.state='SUCCEEDED' and r.worker_generation>0 and exists(
            select from ouf_sem.discovery_candidate c where c.request_id=r.request_id
              and c.provider_id='ONTOPIA_MIRROR' and c.artifact_type=:kind and c.canonical_uri=:iri
              and octet_length(c.content_bytes)>0 and c.content_hash=encode(sha256(c.content_bytes),'hex'))
          and not exists(select from ouf_sem.discovery_candidate c where c.request_id=r.request_id
            and c.provider_id<>'ONTOPIA_MIRROR')
          and exists(select from ouf_sem.discovery_attempt a where a.request_id=r.request_id
            and a.scope_subject=r.created_by_subject and a.provider_id='ONTOPIA_MIRROR'
            and a.request_generation=r.worker_generation and a.outcome='SUCCESS' and a.completed_at is not null)
          and not exists(select from ouf_sem.discovery_attempt a where a.request_id=r.request_id
            and a.provider_id<>'ONTOPIA_MIRROR')
          and not exists(select from ouf_sem.discovery_job_traffic t where t.request_id=r.request_id)
          and exists(select from ouf_sem.audit_event e where e.event_id=r.request_id
            and e.event_type='DISCOVERY_COMPLETED' and e.resource_type='DISCOVERY_REQUEST'
            and e.detail_json->'sourceProviderIds'='["ONTOPIA_MIRROR"]'::jsonb
            and e.resource_id=r.request_id::text and e.subject_ref=r.created_by_subject) as proof,
          extract(epoch from clock_timestamp()-coalesce(r.completed_at,least(r.next_attempt_at,r.budget_deadline),r.created_at)) as age
        from ouf_sem.discovery_request r where r.created_by_subject=:actor
          and r.provider_policy->>'frameDigest'=:frame and r.provider_policy->>'frameGeneration'=cast(:generation as text)
          and r.provider_policy->'selfcheck'->>'digest'=:digest -- another search is another check
        order by attempt desc limit 1
        """).param("actor",SELFCHECK_SUBJECT).param("frame",frame).param("generation",generation)
        .param("tenant",tenant).param("intent",intent).param("digest",digest).param("kind",kind).param("iri",iri)
        .query((rs,n)->new Attempt(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getBoolean(4),rs.getBoolean(5),rs.getDouble(6)))
        .optional();
    long number=1;
    if(last.isPresent()){
      var a=last.get();
      if(!a.matches() || a.number()<1)return new Result("FAILING","CONFIG_DRIFT");
      if("SUCCEEDED".equals(a.state()) && a.passed())return new Result("PASSED","VERIFIED");
      if("PENDING".equals(a.state()) || "RUNNING".equals(a.state()))
        return new Result("WAITING","ACTIVE".equals(a.recovery())?a.state():"RETRY_WAIT");
      String cause="SUCCEEDED".equals(a.state())?"PROOF_MISSING":a.state();
      if(a.age()<delay(a.number(),digest))return new Result("FAILING",cause);
      number=Math.incrementExact(a.number());
    }
    jobs.request(kind,intent,List.of("it","en"),SELFCHECK_SUBJECT,"selfcheck:v1:"+digest+":"+number,
        SemanticDiscoveryProvider.Context.EMPTY,Map.of("digest",digest,"attempt",number,"tenant",tenant));
    return new Result("WAITING","PENDING");
  }

  // Stable jitter across replicas and restarts.
  static double delay(long number,String digest){
    var steps=DEFAULTS.backoffSteps();
    long seconds=steps.get((int)Math.min(number,steps.size())-1).getSeconds();
    double fraction=Integer.parseInt(hash(digest+":"+number).substring(0,4),16)/65535.0;
    return Math.min(DEFAULTS.backoffCap().getSeconds(),seconds*(1+DEFAULTS.jitter()*fraction));
  }
}

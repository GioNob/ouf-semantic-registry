package it.comune.trieste.ouf.semantic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.PrincipalContext.ActorType;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import it.comune.trieste.ouf.authorization.TrustedPrincipal;
import it.comune.trieste.ouf.semantic.adapters.discovery.BoundedGatewayClient.ProviderFailure;
import it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy;
import it.comune.trieste.ouf.semantic.application.*;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.sql.SQLException;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={
    "ouf.semantic.discovery-worker.enabled=false",
    "ouf.semantic.providers.source-policy=MIRROR_THEN_LIVE",
    "ouf.semantic.providers.catalogs=",
    "ouf.semantic.discovery-recovery.operations-tenant=tenant-a",
    "ouf.semantic.discovery-recovery.operator-role=fixture-operator",
    "ouf.semantic.discovery-recovery.budget=70s",
    "ouf.semantic.discovery-recovery.max-attempts=4",
    "ouf.semantic.discovery-recovery.backoff-steps=2s,4s,40s",
    "ouf.semantic.discovery-recovery.backoff-cap=5s"
})
@AutoConfigureMockMvc
@DirtiesContext
@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
class DiscoveryOperationsRuntimeTest {
  private static final IsolatedSemanticDatabase DATABASE=new IsolatedSemanticDatabase();
  private static final String PATH="/api/semantic/v1/operations/discovery";
  private static final String READ="ouf.semantic.discovery.operations.read";
  private static final String RESUME="ouf.semantic.discovery.operations.resume";
  private final String caller="discovery-operations-"+UUID.randomUUID();
  @Autowired MockMvc http;
  @Autowired JdbcClient db;
  @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods=false)
  static class Providers {
    @org.springframework.context.annotation.Bean
    OpsProvider opsProvider(){return new OpsProvider();}
  }
  static class OpsProvider implements SemanticDiscoveryProvider {
    public String providerId(){return "OPS_TEST";}
    public List<Candidate> search(Query query){throw new AssertionError("Only manual workers should poll");}
  }
  @Autowired List<SemanticDiscoveryProvider> inventory;
  @Autowired it.comune.trieste.ouf.semantic.domain.SafeRdfParser parser;
  @Autowired org.springframework.boot.info.BuildProperties build;
  @Autowired ProviderCapacityProfile capacity;
  @org.springframework.beans.factory.annotation.Value("${ouf.semantic.discovery-worker.frame-id:}") String frameId;
  @Autowired ObjectMapper json;
  @Autowired TransactionTemplate tx;
  @Autowired DiscoveryRecoveryPolicy policy;

  @DynamicPropertySource
  static void dedicatedDatabase(DynamicPropertyRegistry properties) throws SQLException {
    DATABASE.register(properties);
  }

  @AfterAll static void releaseDatabase(@Autowired DataSource source) throws SQLException {
    DATABASE.release(source);
  }

  @AfterEach void cancelUnfinishedJobs() {
    db.sql("update ouf_sem.discovery_request set state='CANCELLED',lease_until=null where created_by_subject=:caller and state in ('PENDING','RUNNING')")
        .param("caller",caller).update();
  }

  @Test void drainIsReadOnlyAndRequiresOperationsAuthority() throws Exception {
    http.perform(get(PATH+"/drain").with(auth(Set.of(),ActorType.SERVICE,false))).andExpect(status().isForbidden());
    http.perform(get(PATH+"/drain").with(auth(Set.of(READ),ActorType.SERVICE,false)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("ACTIVE"))
        .andExpect(jsonPath("$.generation").value(0)).andExpect(jsonPath("$.configurationDigest").isString())
        .andExpect(header().string("Cache-Control",org.hamcrest.Matchers.containsString("no-store")));
  }

  @Test void operatorCanSeeAndResumeARejectedRequestIdempotently() throws Exception {
    var calls=new AtomicInteger();
    var provider=new SemanticDiscoveryProvider(){
      public String providerId(){return "OPS_TEST";}
      public List<Candidate> search(Query query){
        if(calls.incrementAndGet()==1)throw new ProviderFailure(ProviderFailurePolicy.http(400,null,Clock.systemUTC()));
        return List.of();
      }
    };
    var worker=worker(provider);
    UUID failed=enqueue(worker);
    assertThat(worker.executeOne()).isOne();
    var jobs=new DiscoveryJobService(db,worker,List.of(provider),json);
    assertThat(jobs.status(failed,caller)).containsEntry("errorCode","SEM_DISCOVERY_PROVIDER_CONFIGURATION_REQUIRED")
        .containsKey("errorMessage").doesNotContainKey("pollAfterSeconds");
    var blocked=dependency();
    UUID incident=(UUID)blocked.get("incident_id");
    long generation=((Number)blocked.get("generation")).longValue();
    assertThat(blocked).containsEntry("state","BLOCKED").containsEntry("budget_deadline",null)
        .containsEntry("next_attempt_at",null);
    http.perform(get(PATH).with(auth(Set.of(),ActorType.HUMAN,true))).andExpect(status().isForbidden());
    String snapshot=http.perform(get(PATH).with(auth(Set.of(READ),ActorType.SERVICE,false)))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    assertThat(snapshot).contains(incident.toString(),"PROVIDER_REQUEST_REJECTED").doesNotContain(caller,"fixture query");
    String command=PATH+"/incidents/"+incident+":resume";
    String body=json.writeValueAsString(Map.of("expectedGeneration",generation,"reason","Adapter corretto"));
    http.perform(post(command).contentType("application/json").content(body).with(auth(Set.of(RESUME),ActorType.HUMAN,false)))
        .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SEM_DISCOVERY_OPERATOR_ROLE_REQUIRED"));
    http.perform(post(command).contentType("application/json").content(body).with(auth(Set.of(RESUME),ActorType.SERVICE,true)))
        .andExpect(status().isForbidden());
    http.perform(post(command).contentType("application/json").content(body).with(auth(Set.of(),ActorType.HUMAN,true)))
        .andExpect(status().isForbidden());
    var allowed=auth(Set.of(RESUME),ActorType.HUMAN,true);
    var result=http.perform(post(command).contentType("application/json").content(body).with(allowed))
        .andExpect(status().isOk()).andExpect(jsonPath("$.incidentId").value(incident.toString()))
        .andReturn().getResponse().getContentAsString();
    assertThat(dependency()).containsEntry("state","HEALTHY").containsEntry("attempts",0)
        .containsEntry("cumulative_attempts",1L).containsEntry("budget_deadline",null).containsEntry("incident_id",incident);
    assertThat(db.sql("select state from ouf_sem.discovery_incident where incident_id=:i")
        .param("i",incident).query(String.class).single()).isEqualTo("OPEN");
    assertThat(db.sql("select * from ouf_sem.discovery_recovery_session where incident_id=:i")
        .param("i",incident).query().singleRow()).containsEntry("actor_subject","fixture-ops").containsEntry("request_id",failed)
        .containsEntry("reason","Adapter corretto").containsEntry("decision_ref","fixture:1:"+RESUME)
        .containsEntry("budget_seconds",70L).containsEntry("attempt_limit",4);
    UUID fresh=enqueue(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(calls).hasValue(2);
    assertThat(jobs.status(fresh,caller)).containsEntry("state","SUCCEEDED");
    assertThat(db.sql("select state from ouf_sem.discovery_incident where incident_id=:i")
        .param("i",incident).query(String.class).single()).isEqualTo("RESOLVED");
    http.perform(post(command).contentType("application/json").content(body).with(allowed))
        .andExpect(status().isOk()).andExpect(content().json(result));
    http.perform(post(command).contentType("application/json").content(body.replace("Adapter corretto","Altra decisione")).with(allowed))
        .andExpect(status().isConflict());
  }

  @Test void configuredBackoffAndBudgetSurviveWorkerReplacement() {
    var calls=new AtomicInteger();
    var provider=new SemanticDiscoveryProvider(){
      public String providerId(){return "OPS_TEST";}
      public List<Candidate> search(Query query){
        if(calls.incrementAndGet()>4)return List.of();
        throw new ProviderFailure(ProviderFailurePolicy.http(503,null,Clock.systemUTC()));
      }
    };
    UUID request=enqueue(worker(provider));
    Object deadline=null;
    for(int count=1;count<=4;count++){
      assertThat(worker(provider).executeOne()).isOne();
      var d=dependency();
      assertThat(d).containsEntry("attempts",count).containsEntry("recovery_attempt_limit",4);
      if(count==1)deadline=d.get("budget_deadline");
      assertThat(d).containsEntry("budget_deadline",deadline);
      if(count==4){
        assertThat(d).containsEntry("state","PAUSED_EXHAUSTED").containsEntry("next_attempt_at",null);
        break;
      }
      var elapsed=db.sql("""
          select extract(epoch from d.next_attempt_at-a.completed_at)::float8
          from ouf_sem.discovery_dependency d join ouf_sem.discovery_attempt a using(scope_subject,provider_id,generation)
          where d.scope_subject=:caller
          """).param("caller",caller).query(Double.class).single();
      double base=List.of(2.0,4.0,5.0).get(count-1);
      assertThat(elapsed).isBetween(base,Math.min(5.0,base*1.2));
      db.sql("update ouf_sem.discovery_dependency set next_attempt_at=clock_timestamp() where scope_subject=:caller")
          .param("caller",caller).update();
      db.sql("update ouf_sem.discovery_request set next_attempt_at=clock_timestamp() where request_id=:r")
          .param("r",request).update();
    }
    assertThat(worker(provider).executeOne()).isZero();
    assertThat(calls).hasValue(4);
    assertThat(db.sql("""
        select state,recovery_state,attempt_count,
          floor(extract(epoch from budget_deadline-budget_started_at))::bigint as budget_seconds
        from ouf_sem.discovery_request where request_id=:r
        """).param("r",request).query().singleRow())
        .containsEntry("state","PENDING").containsEntry("recovery_state","RETRY_WAIT")
        .containsEntry("attempt_count",4).containsEntry("budget_seconds",70L);
    age("48 hours");
    db.sql("update ouf_sem.discovery_request set budget_deadline=now()-interval '24 hours',next_attempt_at=now() where request_id=?")
        .param(request).update();
    assertThat(worker(provider).executeOne()).isOne();
    assertThat(calls).hasValue(5);
    assertThat(db.sql("select state from ouf_sem.discovery_request where request_id=?").param(request)
        .query(String.class).single()).isEqualTo("SUCCEEDED");
    assertThat(db.sql("select state from ouf_sem.discovery_incident where scope_subject=?").param(caller)
        .query(String.class).single()).isEqualTo("RESOLVED");
  }

  private void age(String interval) {
    db.sql("""
        update ouf_sem.discovery_incident i set first_seen_at=first_seen_at-cast(:t as interval),last_seen_at=last_seen_at-cast(:t as interval)
        from ouf_sem.discovery_dependency d where d.incident_id=i.incident_id and d.scope_subject=:caller
        """).param("t",interval).param("caller",caller).update();
  }

  /** Explicit refusals cannot be cleared by aging the incident or by a new job. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"PROVIDER_HTTP_401","PROVIDER_HTTP_403","GATEWAY_TOKEN_INVALID","PROVIDER_HTTP_400"})
  void permanentRefusalIsNotRetriedByTheNextSearch(String cause) {
    var calls=new AtomicInteger();
    var healthy=new java.util.concurrent.atomic.AtomicBoolean();
    var provider=new SemanticDiscoveryProvider(){
      public String providerId(){return "OPS_TEST";}
      public List<Candidate> search(Query query){
        calls.incrementAndGet();
        if(!healthy.get())throw new ProviderFailure(cause);
        return List.of();
      }
    };
    enqueue(worker(provider));
    assertThat(worker(provider).executeOne()).isOne();
    var incident=dependency().get("incident_id");
    assertThat(dependency()).containsEntry("state","BLOCKED");
    // Within the wait a new search is denied without a call.
    enqueue(worker(provider));
    worker(provider).executeOne();
    assertThat(calls).hasValue(1);
    // The operator fence survives repeated submissions.
    for(int i=2;i<5;i++){
      age("1 day");
      enqueue(worker(provider));
      worker(provider).executeOne();
      assertThat(calls).hasValue(1);
      assertThat(dependency()).containsEntry("state","BLOCKED");
      enqueue(worker(provider));
      worker(provider).executeOne();
      assertThat(calls).hasValue(1);
    }
    healthy.set(true);
    age("6 seconds");
    UUID request=enqueue(worker(provider));
    worker(provider).executeOne();
    assertThat(calls).hasValue(1);
    assertThat(new DiscoveryJobService(db,worker(provider),List.of(provider),json).status(request,caller))
        .containsEntry("recoveryState","BLOCKED");
    assertThat(dependency()).containsEntry("state","BLOCKED").containsEntry("incident_id",incident);
  }

  // The idle worker selects across all subjects. Run before other fixtures leave suspended incidents.
  @org.junit.jupiter.api.Order(1)
  @Test void idleProbeAfter25HoursHonoursRetryAfterAndResolvesOnce() throws Exception {
    var calls=new AtomicInteger();
    var entered=new java.util.concurrent.CountDownLatch(1);
    var release=new java.util.concurrent.CountDownLatch(1);
    class Provider implements SemanticDiscoveryProvider, SemanticDiscoveryProvider.HealthProbe {
      public String providerId(){return "OPS_TEST";}
      public List<Candidate> search(Query query){
        if(calls.incrementAndGet()!=1)throw new AssertionError("replayed search");
        throw new ProviderFailure(ProviderFailurePolicy.http(503,"93600",Clock.systemUTC()));
      }
      public void probe(java.time.Instant deadline){
        if(calls.incrementAndGet()==2){
          entered.countDown();
          try{assertThat(release.await(10,TimeUnit.SECONDS)).isTrue();}
          catch(InterruptedException interrupted){throw new AssertionError(interrupted);}
          throw new ProviderFailure(ProviderFailurePolicy.http(503,"7200",Clock.systemUTC()));
        }
      }
    }
    var provider=new Provider();
    var service=worker(provider);
    enqueue(service);
    assertThat(service.executeOne()).isOne();
    var incident=dependency().get("incident_id");
    age("25 hours");
    db.sql("update ouf_sem.discovery_dependency set retry_not_before=retry_not_before-interval '25 hours' where scope_subject=?")
        .param(caller).update();
    assertThat(service.executeOne()).isZero();
    assertThat(calls).hasValue(1);
    db.sql("update ouf_sem.discovery_dependency set retry_not_before=now() where scope_subject=?").param(caller).update();
    try(var pool=Executors.newSingleThreadExecutor()){
      var first=pool.submit(service::executeOne);
      try{
        assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
        assertThat(service.executeOne()).isZero();
        assertThat(calls).hasValue(2);
      }finally{release.countDown();}
      assertThat(first.get(10,TimeUnit.SECONDS)).isZero();
    }
    age("1 hour");
    assertThat(service.executeOne()).isZero();
    assertThat(calls).hasValue(2);
    assertThat(dependency()).containsEntry("state","PAUSED_EXHAUSTED").containsEntry("incident_id",incident);
    db.sql("update ouf_sem.discovery_dependency set retry_not_before=now() where scope_subject=?").param(caller).update();
    assertThat(service.executeOne()).isZero();
    assertThat(service.executeOne()).isZero();
    assertThat(calls).hasValue(3);
    assertThat(dependency()).containsEntry("state","HEALTHY");
    assertThat(db.sql("select state from ouf_sem.discovery_incident where incident_id=?")
        .param(incident).query(String.class).single()).isEqualTo("RESOLVED");
  }

  @org.junit.jupiter.api.Order(2)
  @Test void exhaustedProviderRespectsRetryAfterBeforeItIsAskedAgain() {
    var calls=new AtomicInteger();
    class AvailableAfterOutage implements SemanticDiscoveryProvider, SemanticDiscoveryProvider.HealthProbe {
      public String providerId(){return "OPS_TEST";}
      public List<Candidate> search(Query query){
        if(calls.incrementAndGet()==1)throw new ProviderFailure(ProviderFailurePolicy.http(503,"7200",Clock.systemUTC()));
        return List.of();
      }
      public void probe(java.time.Instant deadline){calls.incrementAndGet();}
    }
    var provider=new AvailableAfterOutage();
    enqueue(worker(provider));
    assertThat(worker(provider).executeOne()).isOne();
    assertThat(dependency()).containsEntry("state","PAUSED_EXHAUSTED");
    age("1 hour");
    enqueue(worker(provider));
    worker(provider).executeOne();
    assertThat(calls).hasValue(1);
    db.sql("update ouf_sem.discovery_dependency set retry_not_before=clock_timestamp() where scope_subject=:caller")
        .param("caller",caller).update();
    UUID request=enqueue(worker(provider));
    worker(provider).executeOne();
    assertThat(calls).hasValue(3); // failed search, successful health check, fresh search
    assertThat(new DiscoveryJobService(db,worker(provider),List.of(provider),json).status(request,caller))
        .containsEntry("state","SUCCEEDED");
  }

  @Test void simultaneousOperatorCommandsGrantOnlyOneBudget() throws Exception {
    var worker=worker(new SemanticDiscoveryProvider(){
      public String providerId(){return "OPS_TEST";}
      public List<Candidate> search(Query query){throw new ProviderFailure("PROVIDER_HTTP_400");}
    });
    enqueue(worker);
    assertThat(worker.executeOne()).isOne();
    var blocked=dependency();
    var incident=(UUID)blocked.get("incident_id");
    var generation=blocked.get("generation");
    String command=PATH+"/incidents/"+incident+":resume";
    // Both requests must see the same policy generation throughout their transactions.
    var operator=auth(Set.of(RESUME),ActorType.HUMAN,true);
    var start=new CyclicBarrier(2);
    try(var pool=Executors.newFixedThreadPool(2)){
      var racing=List.of("Repair one","Repair two").stream().map(reason->pool.submit(()->{
        String body=json.writeValueAsString(Map.of("expectedGeneration",generation,"reason",reason));
        start.await(5,TimeUnit.SECONDS);
        var response=http.perform(post(command).contentType("application/json").content(body)
            .with(operator)).andReturn().getResponse();
        if(response.getStatus()==409)
          assertThat(json.readTree(response.getContentAsByteArray()).path("code").asText()).isEqualTo("SEM_DISCOVERY_RECOVERY_CONFLICT");
        return response.getStatus();
      })).toList();
      assertThat(List.of(racing.get(0).get(10,TimeUnit.SECONDS),racing.get(1).get(10,TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(200,409);
    }
    assertThat(db.sql("select count(*) from ouf_sem.discovery_recovery_session where incident_id=?")
        .param(incident).query(Long.class).single()).isOne();
  }

  @Test void workerCrashAfterResumeKeepsEvidenceWithoutReusingThe400() throws Exception {
    var calls=new AtomicInteger();
    var provider=new SemanticDiscoveryProvider(){
      public String providerId(){return "OPS_TEST";}
      public List<Candidate> search(Query query){
        calls.incrementAndGet();
        throw new ProviderFailure("PROVIDER_HTTP_400");
      }
    };
    var worker=worker(provider);
    enqueue(worker);
    assertThat(worker.executeOne()).isOne();
    var blocked=dependency();
    var incident=(UUID)blocked.get("incident_id");
    long generation=((Number)blocked.get("generation")).longValue();
    var operator=auth(Set.of(RESUME),ActorType.HUMAN,true);
    String command=PATH+"/incidents/"+incident+":resume";
    String body=json.writeValueAsString(Map.of("expectedGeneration",generation,"reason","First repair"));
    http.perform(post(command).contentType("application/json").content(body).with(operator)).andExpect(status().isOk());

    UUID job=enqueue(worker);
    long workerGeneration=DiscoveryFixtures.claim(db,tx,worker,job,policy);
    assertThat(db.sql("select ouf_sem.bind_discovery_owner(?,?,'OPS_TEST')")
        .param(job).param(caller).query(Boolean.class).single()).isTrue();
    assertThat(db.sql("select (ouf_sem.reserve_owner_dependency(?,?,'OPS_TEST','fixture',?,?)->>'admitted')::boolean")
        .param(job).param(workerGeneration).param(policy.budget().getSeconds()).param(policy.maxAttempts())
        .query(Boolean.class).single()).isTrue();
    db.sql("update ouf_sem.discovery_request set lease_until=now(),budget_deadline=now() where request_id=?").param(job).update();
    db.sql("update ouf_sem.discovery_dependency set busy_until=now(),budget_deadline=now() where scope_subject=?").param(caller).update();

    assertThat(worker(provider).executeOne()).isZero();
    assertThat(calls).hasValue(1);
    assertThat(db.sql("select state,recovery_state,attempt_count,worker_generation from ouf_sem.discovery_request where request_id=?")
        .param(job).query().singleRow()).containsEntry("state","PENDING").containsEntry("recovery_state","RETRY_WAIT")
        .containsEntry("attempt_count",1).containsEntry("worker_generation",workerGeneration+1);
    assertThat(db.sql("select outcome,code from ouf_sem.discovery_attempt where request_id=?")
        .param(job).query().singleRow()).containsEntry("outcome","LEASE_EXPIRED").containsEntry("code","PROVIDER_RESULT_UNPROVEN");
    var exhausted=dependency();
    assertThat(exhausted).containsEntry("state","PAUSED_EXHAUSTED").containsEntry("incident_id",incident);
    assertThat(db.sql("select code from ouf_sem.discovery_incident where incident_id=?")
        .param(incident).query(String.class).single()).isEqualTo("PROVIDER_RESULT_UNPROVEN");
    long current=((Number)exhausted.get("generation")).longValue();
    body=json.writeValueAsString(Map.of("expectedGeneration",current,"reason","Second repair"));
    http.perform(post(command).contentType("application/json").content(body).with(operator)).andExpect(status().isOk());
    assertThat(db.sql("select previous_code from ouf_sem.discovery_recovery_session where incident_id=? order by expected_generation")
        .param(incident).query(String.class).list()).containsExactly("PROVIDER_REQUEST_REJECTED","PROVIDER_RESULT_UNPROVEN");
  }

  private DiscoveryService worker(SemanticDiscoveryProvider provider) {
    var configured=inventory.stream().map(p->p instanceof OpsProvider?provider:p).toList();
    var replica=new DiscoveryService(db,configured,parser,json,tx,build,capacity,
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,policy,frameId);
    replica.initializeFrame();
    return replica;
  }

  private UUID enqueue(DiscoveryService worker) {
    return worker.request("CLASS","fixture query",List.of("it"),caller);
  }

  private Map<String,Object> dependency() {
    return db.sql("select * from ouf_sem.discovery_dependency where scope_subject=:caller")
        .param("caller",caller).query().singleRow();
  }

  private static RequestPostProcessor auth(Set<String> capabilities,ActorType type,boolean hasRole) {
    var runtime=TestAuthorization.runtime("fixture-ops",type.name(),capabilities);
    return request->{
      request.getServletContext().setAttribute(it.comune.trieste.ouf.authorization.ServletAuthorization.RUNTIME,runtime);
      var principal=new PrincipalContext("fixture-ops","tenant-a",type,type==ActorType.SERVICE?"fixture-ops":null,
          "fixture-authentication","fixture-issuer","fixture-audience",capabilities,
          new PrincipalContext.IdentityClaims(hasRole?Set.of("fixture-operator"):Set.of(),null,Set.of(),null));
      request.setUserPrincipal(new TrustedPrincipal(principal));
      return request;
    };
  }
}

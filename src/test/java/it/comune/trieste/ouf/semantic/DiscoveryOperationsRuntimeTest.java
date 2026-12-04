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
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={
    "ouf.semantic.discovery-worker.enabled=false",
    "ouf.semantic.providers.schema-gov.enabled=false",
    "ouf.semantic.discovery-recovery.operations-tenant=tenant-a",
    "ouf.semantic.discovery-recovery.operator-role=fixture-operator",
    "ouf.semantic.discovery-recovery.budget=70s",
    "ouf.semantic.discovery-recovery.max-attempts=4",
    "ouf.semantic.discovery-recovery.backoff-steps=2s,4s,40s",
    "ouf.semantic.discovery-recovery.backoff-cap=5s"
})
@AutoConfigureMockMvc
class DiscoveryOperationsRuntimeTest {
  private static final String PATH="/api/semantic/v1/operations/discovery";
  private static final String READ="ouf.semantic.discovery.operations.read";
  private static final String RESUME="ouf.semantic.discovery.operations.resume";
  private final String caller="discovery-operations-"+UUID.randomUUID();
  @Autowired MockMvc http;
  @Autowired JdbcClient db;
  @Autowired SafeRdfParser parser;
  @Autowired ObjectMapper json;
  @Autowired TransactionTemplate tx;
  @Autowired DiscoveryRecoveryPolicy policy;

  @AfterEach void cancelUnfinishedJobs() {
    db.sql("update ouf_sem.discovery_request set state='CANCELLED',lease_until=null where created_by_subject=:caller and state in ('PENDING','RUNNING')")
        .param("caller",caller).update();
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
        calls.incrementAndGet();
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
        select floor(extract(epoch from budget_deadline-budget_started_at))::bigint
        from ouf_sem.discovery_request where request_id=:r
        """).param("r",request).query(Long.class).single()).isEqualTo(70L);
  }

  private DiscoveryService worker(SemanticDiscoveryProvider provider) {
    return new DiscoveryService(db,List.of(provider),parser,json,tx,null,DiscoverySourcePolicy.NATIONAL_THEN_MIRROR,policy);
  }

  private UUID enqueue(DiscoveryService worker) {
    UUID request=worker.request("CLASS","fixture query",List.of("it"),caller);
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1700-01-01' where request_id=:r")
        .param("r",request).update();
    return request;
  }

  private Map<String,Object> dependency() {
    return db.sql("select * from ouf_sem.discovery_dependency where scope_subject=:caller")
        .param("caller",caller).query().singleRow();
  }

  private static RequestPostProcessor auth(Set<String> capabilities,ActorType type,boolean hasRole) {
    return request->{
      TestAuthorization.bind(request,"fixture-ops",type.name(),capabilities);
      var principal=new PrincipalContext("fixture-ops","tenant-a",type,type==ActorType.SERVICE?"fixture-ops":null,
          "fixture-authentication","fixture-issuer","fixture-audience",capabilities,
          new PrincipalContext.IdentityClaims(hasRole?Set.of("fixture-operator"):Set.of(),null,Set.of(),null));
      request.setUserPrincipal(new TrustedPrincipal(principal));
      return request;
    };
  }
}

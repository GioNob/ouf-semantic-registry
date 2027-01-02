package it.comune.trieste.ouf.semantic;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.DiscoveryService;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties={"ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.catalogs="})
@AutoConfigureMockMvc
class DiscoveryAvailabilityRuntimeTest extends DiscoveryInstallation {
  @Autowired it.comune.trieste.ouf.semantic.application.DiscoveryJobService jobs;
  @Autowired TransactionTemplate publicationTx;
  @Autowired JdbcClient db;
  @Autowired ObjectMapper json;
  @Autowired SafeRdfParser parser;
  @Autowired MockMvc http;
  @Autowired DiscoveryService installed;

  @Test void sameDigestHandoffRequiresRestartOnlyAfterActivation() throws Exception {
    installed.initializeFrame();
    String readiness="/actuator/health/readiness";
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(0,30,'fixture')").query(Boolean.class).single()).isTrue();
    http.perform(get(readiness)).andExpect(status().isOk());
    assertThat(installed.executeOne()).isZero();
    http.perform(get(readiness)).andExpect(status().isOk());
    assertThat(db.sql("select ouf_sem.activate_discovery_frame(0,?,'fixture-next')")
        .param(installed.configurationDigest()).query(Boolean.class).single()).isTrue();
    http.perform(get(readiness)).andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.components.discoveryFrame.details.reason").value("SEM_DISCOVERY_GENERATION_CHANGED_RESTART_REQUIRED"));
    http.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    assertThatThrownBy(installed::executeOne).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
  }
  private DiscoveryService service(SemanticDiscoveryProvider... providers){return new DiscoveryService(db,List.of(providers),parser,json,publicationTx);}
  private SemanticDiscoveryProvider provider(boolean enabled,AtomicInteger calls,boolean fail){
    return new SemanticDiscoveryProvider(){
      public String providerId(){return "AVAILABILITY_TEST";}
      public boolean enabled(){return enabled;}
      public List<Candidate> search(Query query){calls.incrementAndGet();if(fail)throw new IllegalStateException("TEST_PROVIDER_FAILED");return List.of();}
    };
  }
  private UUID oldPendingRequest(){
    return queued(service(provider(true,new AtomicInteger(),false)));
  }
  private Map<String,Object> row(UUID id){return db.sql("select state,last_error_code from ouf_sem.discovery_request where request_id=:id").param("id",id).query().singleRow();}
  private UUID queued(DiscoveryService worker){
    return worker.request("CLASS","availability-test",List.of(),"availability-test");
  }
  @ParameterizedTest
  @ValueSource(booleans={false,true})
  void noProviderCompletesWithoutSchedulingOrWaiting(boolean configured){
    var calls=new AtomicInteger();
    var worker=configured?service(provider(false,calls,false)):service();
    worker.initializeFrame();
    var id=worker.request("CLASS","teatro",List.of("it"),"caller");
    assertThat(jobs.status(id,"caller")).containsEntry("state","SUCCEEDED")
        .containsEntry("completedCandidateCount",0).containsEntry("sourceProviderIds",List.of())
        .doesNotContainKeys("errorCode","pollAfterSeconds");
    assertThat(calls).hasValue(0);
  }
  @Test void previouslyQueuedRequestFailsExplicitlyWhenAllProvidersAreDisabled(){
    var calls=new AtomicInteger();UUID id=oldPendingRequest();
    assertThatThrownBy(service(provider(false,calls,false))::executeOne).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    assertThat(row(id)).containsEntry("state","PENDING");
    assertThat(jobs.status(id,"availability-test")).doesNotContainKey("completedCandidateCount");
    assertThat(calls).hasValue(0);
  }
  @Test void previouslyQueuedRequestDoesNotReportSuccessWithAnEmptyProviderList(){
    UUID id=oldPendingRequest();
    assertThatThrownBy(service()::executeOne).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    assertThat(row(id)).containsEntry("state","PENDING");
  }
  @Test void realEmptyProviderResultRemainsDistinctFromDisabledProvider(){
    var calls=new AtomicInteger();
    var worker=service(provider(true,calls,false));
    UUID id=queued(worker);
    assertThat(jobs.candidatesWithState(id,"availability-test")).doesNotContainKey("completedCandidateCount");
    assertThat(worker.executeOne()).isEqualTo(1);
    assertThat(row(id)).containsEntry("state","SUCCEEDED").containsEntry("last_error_code",null);
    assertThat(jobs.status(id,"availability-test")).containsEntry("completedCandidateCount",0);
    assertThat(jobs.candidatesWithState(id,"availability-test")).containsEntry("completedCandidateCount",0)
        .containsEntry("candidates",List.of());
    assertThatThrownBy(()->db.sql("update ouf_sem.audit_event set detail_json='{}' where event_id=:id")
        .param("id",id).update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
    assertThat(calls).hasValue(1);
  }
  @Test void failedProviderDoesNotPublishAnIncompleteCandidateSet(){
    var disabled=new AtomicInteger();var failed=new AtomicInteger();var successful=new AtomicInteger();
    var worker=service(provider(false,disabled,false),provider(true,failed,true),provider(true,successful,false));
    UUID id=queued(worker);
    worker.executeOne();
    assertThat(row(id)).containsEntry("state","FAILED").containsEntry("last_error_code","SEM_DISCOVERY_PROVIDER_IDENTITY_INVALID");
    assertThat(disabled).hasValue(0);assertThat(failed).hasValue(0);assertThat(successful).hasValue(0);
  }
  @Test void failureToPersistCompletionEvidenceRollsBackTheSuccessTransition(){
    var worker=service(provider(true,new AtomicInteger(),false));
    UUID id=queued(worker);
    db.sql("""
        insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id)
        values(:id,'FIXTURE','fixture','FIXTURE','fixture')
        """).param("id",id).update();
    try {
      assertThatThrownBy(worker::executeOne)
          .isInstanceOf(org.springframework.dao.DataAccessException.class);
      assertThat(jobs.status(id,"availability-test")).containsEntry("state","RUNNING")
          .doesNotContainKey("completedCandidateCount");
    } finally {
      db.sql("update ouf_sem.discovery_request set state='CANCELLED',lease_until=null where request_id=:id")
          .param("id",id).update();
    }
  }
  @Test void authorizedNativeRequestCompletesLocally() throws Exception {
    installed.initializeFrame();
    http.perform(post("/api/semantic/v1/discovery-requests").contentType("application/json")
      .content("{\"requestedArtifactType\":\"CLASS\",\"intent\":\"teatro\",\"preferredLanguages\":[\"it\"]}")
      .with(request->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,"reader","SERVICE",Set.of("ouf.semantic.discovery"));return request;}))
      .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("SUCCEEDED"))
      .andExpect(jsonPath("$.attemptCount").value(0)).andExpect(jsonPath("$.sourceProviderIds").isEmpty());
  }
}

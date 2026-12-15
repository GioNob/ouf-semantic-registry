package it.comune.trieste.ouf.semantic;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProvider;
import it.comune.trieste.ouf.semantic.application.*;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={"ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.schema-gov.enabled=false"})
@AutoConfigureMockMvc
class DiscoveryJobRuntimeTest extends DiscoveryInstallation {
  @Autowired JdbcClient db;
  @Autowired ObjectMapper json;
  @Autowired SafeRdfParser parser;
  @Autowired MockMvc http;
  @Autowired TransactionTemplate transactions;
  @Autowired ArtifactService artifacts;
  @Test
  void postgresEvidenceThroughMcpController(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp,
      @Autowired DiscoveryJobService jobs) throws Exception {
    var fixture = new SemanticDiscoveryMcpTest();
    fixture.tmp = temp;
    var expected = json.readTree(java.nio.file.Path.of("contracts/discovery-candidates-page-v1.json").toFile());
    var id = UUID.fromString(expected.required("requestId").textValue());
    String cap = "ouf.semantic.discovery.candidates";
    var raw = fixture.body(cap, "READ", Map.of("requestId", id));
    var signed = fixture.request(raw, cap, "candidates", Set.of(cap));
    var principal = fixture.verifier().verify(signed.getHeader("X-OUF-Semantic-Discovery-Receipt"),
        signed.getRequestURI(), cap, raw);
    var actor = it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation.jobSubject(principal, json);
    // This fixture writes a row without frame identity, as the predecessor does.
    activateLegacy();
    db.sql("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject,
            preferred_languages,completed_at) values(?,'PROPERTY','term','SUCCEEDED',?,array['it'],now())
        """).param(id).param(actor).update();
    db.sql("""
        insert into ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,canonical_uri,source_location,
            artifact_type,provider_trust,score,match_reasons,gaps,normalized_payload,content_hash,media_type,
            content_bytes,expires_at)
        values(?,?,'ONTOPIA_MIRROR','https://example.org/terms/p','https://example.org/terms',
            'PROPERTY','HIGH',0.85,'["TOKEN_MATCH","LABEL_MATCH"]','["DOMAIN_EVIDENCE_MISSING"]','{}',
            encode(sha256(convert_to('fixture','UTF8')),'hex'),'text/turtle',convert_to('fixture','UTF8'),
            '2099-01-01T00:00:00Z')
        """).param(UUID.fromString(expected.at("/candidates/0/candidate_id").textValue())).param(id).update();
    assertThat(fixture.candidatesPage(jobs, json, Map.of("requestId", id, "limit", 4))).isEqualTo(expected);
    assertThat(fixture.candidatesPage(jobs, json, Map.of("requestId", id))).isEqualTo(expected.get("candidates"));
    assertThat(fixture.candidatesPage(jobs, json, Map.of("requestId", id, "includeState", true)).get("candidates"))
        .isEqualTo(expected.get("candidates"));
  }
  private DiscoveryJobService service(boolean enabled){
    var providers=List.of(adapter("JOBS_TEST",enabled));
    return new DiscoveryJobService(db,new DiscoveryService(db,providers,parser,json,transactions),providers,json);
  }
  @Test void noContextVectorFor45AndHistoricalMirrorRow(){
    String actor=unique(),key=unique();
    var request=id(configured(true,true).request("CLASS","teatro",List.of("it","en"),actor,key));
    // SHA-256 of ["CLASS","teatro",["it","en"],["SCHEMA_GOV_IT"]] as read by #85.
    assertThat(db.sql("select request_fingerprint from ouf_sem.discovery_request where request_id=?")
        .param(request).query(String.class).single())
        .isEqualTo("2c59a0b908bc0ae856778cf8187f859bd32571a2d6c1a930284301bf9fde3628");
    db.sql("update ouf_sem.discovery_request set provider_policy='{}',request_fingerprint=? where request_id=?")
        .param("8dac982c0edd0880304a4d4c8f8fafe248288b00d27d2a779a92d4abb8abd399").param(request).update();
    assertThat(configured(false,true).request("CLASS"," teatro ",List.of("IT","en"),actor,key))
        .containsEntry("requestId",request);
  }
  private String unique(){return UUID.randomUUID().toString();}
  private UUID id(Map<String,Object> result){return (UUID)result.get("requestId");}
  private SemanticDiscoveryProvider adapter(String id,boolean enabled){
    return new SemanticDiscoveryProvider(){
      public String providerId(){return id;}
      public boolean enabled(){return enabled;}
      public List<Candidate> search(Query query){throw new AssertionError("Unexpected search");}
    };
  }
  private DiscoveryJobService configured(boolean mirror,boolean national){
    var providers=List.of(adapter(OntopiaMirrorProvider.ID,mirror),adapter(SchemaGovProvider.ID,national));
    return new DiscoveryJobService(db,new DiscoveryService(db,providers,parser,json,transactions),providers,json);
  }
  private String digest(Object value) throws Exception {
    return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
        .digest(json.writeValueAsBytes(value)));
  }
  @ParameterizedTest @org.junit.jupiter.params.provider.EnumSource(DiscoverySourcePolicy.class)
  void rollbackUsesSelectedNonMirrorsEvenWhenDisabledAndReplayUsesStoredIds(DiscoverySourcePolicy selection) throws Exception {
    var providers=List.of(adapter(SchemaGovProvider.ID,true),adapter(OntopiaMirrorProvider.ID,true),
        adapter("JOBS_TEST",false));
    var worker=new DiscoveryService(db,providers,parser,json,transactions,null,selection);
    var jobs=new DiscoveryJobService(db,worker,providers,json);
    String actor=unique(),key=unique();
    var request=id(jobs.request("CLASS","teatro",List.of("it","en"),actor,key));
    List<String> expected=switch(selection){
      case MIRROR_ONLY -> List.of();
      case NATIONAL_ONLY -> List.of("SCHEMA_GOV_IT");
      default -> List.of("JOBS_TEST","SCHEMA_GOV_IT");
    };
    var row=db.sql("""
        select request_fingerprint,(provider_policy->'legacyProviderIds')::text as ids
        from ouf_sem.discovery_request where request_id=?
        """).param(request).query().singleRow();
    assertThat(row.get("request_fingerprint")).isEqualTo(digest(List.of("CLASS","teatro",List.of("it","en"),expected)));
    assertThat(json.readTree((String)row.get("ids"))).isEqualTo(json.valueToTree(expected));
    assertThat(service(false).request("CLASS","teatro",List.of("it","en"),actor,key)).containsEntry("requestId",request);
    db.sql("update ouf_sem.discovery_request set provider_policy=provider_policy-'legacyProviderIds' where request_id=?")
        .param(request).update();
    assertThatThrownBy(()->jobs.request("CLASS","teatro",List.of("it","en"),actor,key))
        .isInstanceOf(ArtifactService.Conflict.class);
  }
  @Test void legacyRowsUseWholeHistoricalSelectionsAndNeverArbitrarySubsets() throws Exception {
    var providers=List.of(adapter(SchemaGovProvider.ID,true),adapter(OntopiaMirrorProvider.ID,false),
        adapter("JOBS_TEST",false));
    var jobs=new DiscoveryJobService(db,new DiscoveryService(db,providers,parser,json,transactions,null,
        DiscoverySourcePolicy.NATIONAL_ONLY),providers,json);
    String actor=unique(),key=unique();
    var request=id(jobs.request("CLASS","teatro",List.of("it","en"),actor,key));
    for(var ids:List.of(List.of("JOBS_TEST","SCHEMA_GOV_IT"),List.of("JOBS_TEST","ONTOPIA_MIRROR","SCHEMA_GOV_IT"))){
      db.sql("update ouf_sem.discovery_request set provider_policy='{}',request_fingerprint=? where request_id=?")
          .param(digest(List.of("CLASS","teatro",List.of("it","en"),ids))).param(request).update();
      assertThat(jobs.request("CLASS","teatro",List.of("it","en"),actor,key)).containsEntry("requestId",request);
    }
    db.sql("update ouf_sem.discovery_request set request_fingerprint=? where request_id=?")
        .param(digest(List.of("CLASS","teatro",List.of("it","en"),List.of("JOBS_TEST")))).param(request).update();
    assertThatThrownBy(()->jobs.request("CLASS","teatro",List.of("it","en"),actor,key))
        .isInstanceOf(ArtifactService.Conflict.class);
  }
  @ParameterizedTest @ValueSource(booleans={false,true})
  void replayAcrossSwitchesAndRollbackTo85(boolean mirror) throws Exception {
    String actor=unique(),key=unique();
    var context=new SemanticDiscoveryProvider.Context(" Scuola ",List.of(" statale ","statale")," gestione ");
    var request=id(configured(mirror,true).request("PROPERTY"," gestione ",List.of("IT","it","en"),actor,key,context));
    var normalized=new SemanticDiscoveryProvider.Context("Scuola",List.of("statale"),"gestione");
    for(var jobs:List.of(configured(!mirror,true),configured(mirror,true),configured(true,false),configured(false,false))){
      assertThat(jobs.request("PROPERTY","gestione",List.of("it","EN"),actor,key,normalized)).containsEntry("requestId",request);
    }
    var stored=db.sql("select request_fingerprint,provider_policy::text as policy from ouf_sem.discovery_request where request_id=?")
        .param(request).query().singleRow();
    // Frozen #85 input for configuration 45, including the optional fifth element.
    assertThat(stored.get("request_fingerprint")).isEqualTo(digest(List.of("PROPERTY","gestione",List.of("it","en"),
        List.of("SCHEMA_GOV_IT"),normalized)));
    var policy=json.readTree((String)stored.get("policy"));
    assertThat(policy.path("requestFingerprint").path("version").asInt()).isEqualTo(2);
    assertThat(policy.path("requestFingerprint").path("sha256").asText())
        .isEqualTo(digest(List.of("PROPERTY","gestione",List.of("it","en"),normalized)));
    assertThat(policy.get("admittedProviderIds")).isEqualTo(json.valueToTree(mirror
        ?List.of("ONTOPIA_MIRROR","SCHEMA_GOV_IT"):List.of("SCHEMA_GOV_IT")));
  }
  @Test void changedArgumentsConflictEvenAfterSwitch() throws Exception {
    String actor=unique(),key=unique();
    var request=id(configured(true,true).request("CLASS","teatro",List.of("it","en"),actor,key));
    var jobs=configured(false,true);
    assertThat(jobs.request("CLASS","teatro",List.of("it","en"),actor,key)).containsEntry("requestId",request);
    http.perform(post("/api/semantic/v1/discovery-requests")
        .with(r->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(r,actor,"SERVICE",Set.of("ouf.semantic.discovery"));return r;})
        .contentType("application/json").content(json.writeValueAsBytes(Map.of("requestedArtifactType","CLASS",
            "intent","teatro","preferredLanguages",List.of("it","en"),"idempotencyKey",key))))
        .andExpect(status().isOk()).andExpect(jsonPath("$.requestId").value(request.toString()));
    for(var body:List.of(List.of("PROPERTY","teatro","it","en"),List.of("CLASS","cinema","it","en"),
        List.of("CLASS","teatro","en","it"))){
      http.perform(post("/api/semantic/v1/discovery-requests")
          .with(r->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(r,actor,"SERVICE",Set.of("ouf.semantic.discovery"));return r;})
          .contentType("application/json").content(json.writeValueAsBytes(Map.of("requestedArtifactType",body.get(0),
              "intent",body.get(1),"preferredLanguages",body.subList(2,4),"idempotencyKey",key))))
          .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SEM_DISCOVERY_IDEMPOTENCY_CONFLICT"));
    }
    assertThatThrownBy(()->jobs.request("CLASS","teatro",List.of("it","en"),actor,key,
        new SemanticDiscoveryProvider.Context(null,List.of(),"nuovo")))
        .isInstanceOf(ArtifactService.Conflict.class).hasMessage("SEM_DISCOVERY_IDEMPOTENCY_CONFLICT");
  }
  @Test void historicalRowsRequireBothOriginalArgumentsAndAKnownHistoricalDigest() throws Exception {
    var context=new SemanticDiscoveryProvider.Context("Scuola",List.of("statale"));
    for(var ids:List.of(List.of("SCHEMA_GOV_IT"),List.of("ONTOPIA_MIRROR"),List.of("ONTOPIA_MIRROR","SCHEMA_GOV_IT"))){
      String actor=unique(),key=unique();
      var jobs=configured(true,true);
      var request=id(jobs.request("PROPERTY","gestione",List.of("it"),actor,key,context));
      db.sql("update ouf_sem.discovery_request set provider_policy=cast(? as jsonb),request_fingerprint=? where request_id=?")
          .param(json.writeValueAsString(Map.of("discoveryContext",context,"namespaceExcluded",1)))
          .param(digest(List.of("PROPERTY","gestione",List.of("it"),ids,context))).param(request).update();
      assertThat(jobs.request("PROPERTY"," gestione ",List.of("IT"),actor,key,context)).containsEntry("requestId",request);
      assertThatThrownBy(()->jobs.request("PROPERTY","gestione",List.of("it"),actor,key))
          .isInstanceOf(ArtifactService.Conflict.class);
      db.sql("update ouf_sem.discovery_request set intent='altro' where request_id=?").param(request).update();
      assertThatThrownBy(()->jobs.request("PROPERTY","gestione",List.of("it"),actor,key,context))
          .isInstanceOf(ArtifactService.Conflict.class);
    }
  }
  @Test void ambiguousOrUnknownEvidenceNeverFallsBackToMatchingLegacyHash() {
    String actor=unique(),key=unique();
    var jobs=configured(false,true);
    var request=id(jobs.request("CLASS","teatro",List.of("it"),actor,key));
    for(String policy:List.of("[]","{\"discoveryContext\":null}","{\"discoveryContext\":{\"extra\":1}}",
        "{\"legacyProviderIds\":[\"SCHEMA_GOV_IT\"]}","{\"requestFingerprint\":null}","{\"requestFingerprint\":{\"version\":3}}",
        "{\"requestFingerprint\":{\"version\":2,\"sha256\":\"bad\"}}","{\"admittedProviderIds\":[]}")){
      db.sql("update ouf_sem.discovery_request set provider_policy=cast(? as jsonb) where request_id=?")
          .param(policy).param(request).update();
      assertThatThrownBy(()->jobs.request("CLASS","teatro",List.of("it"),actor,key))
          .isInstanceOf(ArtifactService.Conflict.class).hasMessage("SEM_DISCOVERY_IDEMPOTENCY_CONFLICT");
    }
    db.sql("update ouf_sem.discovery_request set provider_policy='{}',request_fingerprint=repeat('a',64) where request_id=?")
        .param(request).update();
    assertThatThrownBy(()->jobs.request("CLASS","teatro",List.of("it"),actor,key)).isInstanceOf(ArtifactService.Conflict.class);
  }
  @Test void identicalKeyAndNormalizedQueryReturnsOneJob(){
    String actor=unique(),key=unique();var jobs=service(true);
    UUID first=id(jobs.request("CLASS"," teatro ",List.of("it","en","it"),actor,key));
    assertThat(id(jobs.request("CLASS","teatro",List.of("IT","EN"),actor,key))).isEqualTo(first);
    assertThat(db.sql("select count(*) from ouf_sem.discovery_request where created_by_subject=:a").param("a",actor).query(Long.class).single()).isEqualTo(1);
    assertThat(db.sql("select idempotency_key_hash from ouf_sem.discovery_request where request_id=:id").param("id",first).query(String.class).single()).hasSize(64).isNotEqualTo(key);
  }
  @Test void changedPayloadConflictsAndSameKeyIsScopedToCaller(){
    String actor=unique(),key=unique();var jobs=service(true);UUID first=id(jobs.request("CLASS","teatro",List.of("it"),actor,key));
    assertThatThrownBy(()->jobs.request("CLASS","cinema",List.of("it"),actor,key)).isInstanceOf(ArtifactService.Conflict.class);
    assertThat(id(jobs.request("CLASS","teatro",List.of("it"),unique(),key))).isNotEqualTo(first);
  }
  @Test void contextUsesExistingPolicyJsonAndParticipatesInIdempotency() throws Exception {
    String actor=unique(),key=unique();
    var jobs=service(true);
    var context=new SemanticDiscoveryProvider.Context("Istituzione Scolastica",List.of("statale","paritaria"));
    UUID request=id(jobs.request("PROPERTY","gestione",List.of("it"),actor,key,context));
    var stored=db.sql("select (provider_policy->'discoveryContext')::text from ouf_sem.discovery_request where request_id=:id")
        .param("id",request).query(String.class).single();
    assertThat(json.readValue(stored,SemanticDiscoveryProvider.Context.class)).isEqualTo(context);
    assertThat(jobs.request("PROPERTY","gestione",List.of("IT"),actor,key,context))
        .containsEntry("requestId",request).doesNotContainKey("discoveryContext");
    assertThatThrownBy(()->jobs.request("PROPERTY","gestione",List.of("it"),actor,key))
        .isInstanceOf(ArtifactService.Conflict.class);
  }
  @Test void replayReturnsActualStateEvenIfProviderIsNowDisabled(){
    String actor=unique(),key=unique();UUID request=id(service(true).request("CLASS","teatro",List.of(),actor,key));
    db.sql("update ouf_sem.discovery_request set state='SUCCEEDED',completed_at=transaction_timestamp() where request_id=:id").param("id",request).update();
    assertThat(service(false).request("CLASS","teatro",List.of(),actor,key)).containsEntry("requestId",request)
        .containsEntry("state","SUCCEEDED").doesNotContainKey("completedCandidateCount");
  }
  @Test void workflowActionsFollowDurableJobAndCandidateState() {
    String actor=unique();
    var jobs=service(true);
    var requested=jobs.request("CLASS","teatro",List.of(),actor,unique());
    UUID request=id(requested);
    assertThat(requested).containsEntry("state","PENDING")
        .containsEntry("allowedActions",List.of(WorkflowAction.POLL_DISCOVERY)).containsEntry("pollAfterSeconds",5L);
    assertThat(jobs.candidatesWithState(request,actor)).containsEntry("candidates",List.of())
        .containsEntry("allowedActions",List.of(WorkflowAction.POLL_DISCOVERY));

    db.sql("""
        update ouf_sem.discovery_request set recovery_state='RETRY_WAIT',next_attempt_at=now()+interval '3 minutes'
        where request_id=:id
        """).param("id",request).update();
    assertThat(((Number)jobs.status(request,actor).get("pollAfterSeconds")).longValue()).isBetween(160L,180L);
    db.sql("update ouf_sem.discovery_request set recovery_state='PAUSED_EXHAUSTED' where request_id=:id")
        .param("id",request).update();
    assertThat(jobs.status(request,actor)).containsEntry("allowedActions",List.of(WorkflowAction.NONE))
        .doesNotContainKey("pollAfterSeconds");

    db.sql("update ouf_sem.discovery_request set state='SUCCEEDED',recovery_state='ACTIVE' where request_id=:id")
        .param("id",request).update();
    assertThat(jobs.candidatesWithState(request,actor)).containsEntry("allowedActions",List.of(WorkflowAction.NONE));
    UUID live=UUID.randomUUID(),expired=UUID.randomUUID();
    db.sql("""
        insert into ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,canonical_uri,source_location,
          artifact_type,provider_trust,score,normalized_payload,content_hash,media_type,content_bytes,expires_at)
        values(:live,:id,'JOBS_TEST','urn:live','urn:live','CLASS','HIGH',1,'{}',repeat('a',64),
          'text/turtle',decode('00','hex'),now()+interval '1 hour'),
          (:expired,:id,'JOBS_TEST','urn:expired','urn:expired','CLASS','HIGH',1,'{}',repeat('a',64),
          'text/turtle',decode('00','hex'),now()-interval '1 hour')
        """).param("live",live).param("expired",expired).param("id",request).update();
    assertThat(jobs.status(request,actor)).containsEntry("allowedActions",List.of(WorkflowAction.LIST_CANDIDATES));
    assertThat(jobs.candidatesWithState(request,actor))
        .containsEntry("candidates",jobs.candidates(request,actor))
        .containsEntry("allowedActions",List.of(WorkflowAction.ADOPT_CANDIDATE))
        .containsEntry("adoptableCandidateIds",List.of(live));

    var artifact=artifacts.create(new it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact(
        "urn:adopted:"+live,"CLASS","ouf","Adopted"+live,"owner","authority","1.0.0",Map.of(),Map.of()),
        actor,"HUMAN","test");
    db.sql("update ouf_sem.discovery_candidate set adopted_at=now(),adopted_artifact_id=:a where candidate_id=:id")
        .param("a",artifact.get("artifactId")).param("id",live).update();
    assertThat(jobs.candidatesWithState(request,actor)).containsEntry("adoptableCandidateIds",List.of())
        .containsEntry("allowedActions",List.of(WorkflowAction.NONE));
    assertThat(jobs.candidates(request,actor)).hasSize(1);
    assertThatThrownBy(()->jobs.candidatesWithState(request,unique())).isInstanceOf(NoSuchElementException.class);
  }
  @ParameterizedTest @ValueSource(booleans={false,true})
  void concurrentRetriesCreateExactlyOneJob(boolean mixedConfiguration) throws Exception {
    String actor=unique(),key=unique();
    var first=mixedConfiguration?configured(true,true):service(true);
    var second=mixedConfiguration?configured(false,true):first;
    var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
    try(var pool=Executors.newFixedThreadPool(2)){
      var attempts=new ArrayList<Future<UUID>>();
      for(var jobs:List.of(first,second))attempts.add(pool.submit(()->{
        ready.countDown();
        if(!start.await(5,TimeUnit.SECONDS))throw new AssertionError("Start timeout");
        return transactions.execute(tx->id(jobs.request("CLASS","teatro",List.of("it"),actor,key)));
      }));
      assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue();start.countDown();
      assertThat(attempts.getFirst().get(10,TimeUnit.SECONDS)).isEqualTo(attempts.getLast().get(10,TimeUnit.SECONDS));
    }
    assertThat(db.sql("select count(*) from ouf_sem.discovery_request where created_by_subject=:a").param("a",actor).query(Long.class).single()).isEqualTo(1);
  }
  @Test void otherCallerCannotReadStatusOrCandidatesAndProviderErrorsAreRedacted(){
    String actor=unique();var jobs=service(true);UUID request=id(jobs.request("CLASS","teatro",List.of(),actor,unique()));
    db.sql("update ouf_sem.discovery_request set state='FAILED',last_error_code='https://user:secret@private-provider' where request_id=:id").param("id",request).update();
    assertThat(jobs.status(request,actor)).containsEntry("errorCode","SEM_DISCOVERY_PROVIDER_FAILED");
    assertThat(jobs.status(request,actor).toString()).doesNotContain("secret","private-provider","intent","fingerprint");
    assertThatThrownBy(()->jobs.status(request,unique())).isInstanceOf(NoSuchElementException.class);
    assertThatThrownBy(()->jobs.candidates(request,unique())).isInstanceOf(NoSuchElementException.class);
    assertThatThrownBy(()->jobs.status(UUID.randomUUID(),actor)).isInstanceOf(NoSuchElementException.class);
  }
  @Test void invalidRequestsDoNotCreateJobs(){
    String actor=unique();var jobs=service(true);
    assertThatThrownBy(()->jobs.request("DATATYPE","misura",List.of("it"),actor,unique()))
        .hasMessage("SEM_DISCOVERY_REQUEST_INVALID");
    assertThatThrownBy(()->jobs.request("CLASS","teatro",List.of(),actor,"short")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->jobs.request("CLASS"," ",List.of(),actor,unique())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->jobs.request("CLASS","teatro",List.of("secret?"),actor,unique())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(()->service(false).request("CLASS","teatro",List.of(),actor,unique())).isInstanceOf(DiscoveryService.ProviderUnavailable.class);
    assertThat(db.sql("select count(*) from ouf_sem.discovery_request where created_by_subject=:a").param("a",actor).query(Long.class).single()).isZero();
  }
  @Test void nativeHttpStatusIsCallerScopedAndDoesNotExposeProviderErrorText() throws Exception {
    String actor=unique();UUID request=id(service(true).request("CLASS","teatro",List.of(),actor,unique()));
    for(String path:List.of("/api/semantic/v1/discovery-requests/"+request,"/api/semantic/v1/discovery-requests/"+request+"/candidates")){
      http.perform(get(path).with(r->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(r,"other","SERVICE",Set.of("ouf.semantic.discovery"));return r;}))
        .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SEM_DISCOVERY_REQUEST_NOT_FOUND"));
    }
    http.perform(get("/api/semantic/v1/discovery-requests/"+request).with(r->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(r,actor,"SERVICE",Set.of("ouf.semantic.discovery"));return r;}))
      .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PENDING")).andExpect(jsonPath("$.candidateCount").value(0));
  }
}

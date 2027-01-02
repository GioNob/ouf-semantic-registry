package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogFetchFixture.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.DiscoveryFixtures;
import it.comune.trieste.ouf.semantic.application.DiscoveryJobService;
import it.comune.trieste.ouf.semantic.application.DiscoveryOperations;
import it.comune.trieste.ouf.semantic.application.DiscoveryRecoveryPolicy;
import it.comune.trieste.ouf.semantic.application.DiscoveryService;
import it.comune.trieste.ouf.semantic.application.MeaningAuthority;
import it.comune.trieste.ouf.semantic.application.DiscoverySourcePolicy;
import it.comune.trieste.ouf.semantic.application.ProviderCapacityProfile;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={"ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.catalogs="})
class DiscoveryWorkerFetchRecoveryTest extends it.comune.trieste.ouf.semantic.DiscoveryInstallation {
  private static final String NAMESPACE = "https://w3id.org/italia/onto/CLV/";
  private static final URI BASE = URI.create("https://gateway.invalid");
  private final String actor = "fetch-recovery-" + UUID.randomUUID();
  @Autowired TransactionTemplate publicationTx;
  @Autowired JdbcClient db;
  @Autowired ObjectMapper json;
  @Autowired SafeRdfParser parser;
  @Autowired BuildProperties release;
  @Autowired ProviderCapacityProfile capacity;
  @Autowired DiscoveryRecoveryPolicy recovery;
  @TempDir Path mirrorFixture;

  @Test void exactMirrorHomonymKeepsLiveSearchAcrossRestart() throws Exception {
    var mirror=RowModelMirror.homonym(mirrorFixture.resolve("homonym"));
    var catalog=new LiveCatalogFetchFixture(1,VALID);
    catalog.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    List<SemanticDiscoveryProvider> configured=List.of(catalog.provider,mirror);
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity);
    var jobs=new DiscoveryJobService(db,worker,configured,json);
    var origin=new SemanticDiscoveryProvider.MeaningOrigin("MCP_ONBOARDING_METADATA_V2",UUID.randomUUID(),3,
        "CSV_D235_RESIDUAL_V1","sha256:"+"c".repeat(64),"tenant-a");
    var context=new SemanticDiscoveryProvider.Context(null,List.of(),null,List.of("latitudine"),List.of(),true,origin);
    var id=worker.request("PROPERTY","latitudine",List.of("it"),actor,context);
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1800-01-01' where request_id=?").param(id).update();
    assertThat(worker.executeMirrorOne()).isOne();
    assertThat(jobs.status(id,actor)).containsEntry("state","PENDING");
    catalog.verifySearches(0);
    var restarted=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity);
    restarted.meaningAuthority((scope,c)->MeaningAuthority.State.CURRENT);
    assertThat(restarted.executeOne()).isOne();
    assertThat(jobs.status(id,actor)).containsEntry("state","SUCCEEDED")
        .containsEntry("sourceProviderIds",List.of(OntopiaMirrorProvider.ID,"first"));
    assertThat(restarted.candidates(id)).extracting(c->c.get("canonical_uri"))
        .containsExactly(VALID); // The mirror is a consulted source, never an external candidate.
    catalog.verifySearches(1);
  }

  @Test void checkpointBetweenMirrorAndLiveSurvivesRestartAndConfigurationChange() throws Exception {
    var directory=mirrorFixture.resolve("snapshot");
    OntopiaSnapshotBuilder.write(OntopiaMirrorProviderTest.fixture(),directory);
    var mirror=OntopiaMirrorProviderTest.provider(directory,OntopiaMirrorProviderTest.manifestPin(directory),NAMESPACE);
    var catalog=new LiveCatalogFetchFixture(1,VALID);
    catalog.describe(VALID,"<"+VALID+"> a <urn:property> .");
    List<SemanticDiscoveryProvider> configured=List.of(catalog.provider,mirror);
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity);
    var jobs=new DiscoveryJobService(db,worker,configured,json);
    var residual=queueProperty(worker);
    var local=queueAddress(worker);
    assertThat(worker.executeMirrorOne()).isOne();
    assertThat(jobs.status(residual,actor)).containsEntry("state","PENDING").containsEntry("attemptCount",0);
    assertThat(worker.executeMirrorOne()).isOne();
    assertThat(jobs.status(local,actor)).containsEntry("sourceProviderIds",List.of(OntopiaMirrorProvider.ID));
    assertThat(worker.executeMirrorOne()).isZero();
    catalog.verifySearches(0);
    var restarted=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity);
    assertThat(restarted.executeOne()).isOne();
    assertThat(jobs.status(residual,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",1);
    assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=? and provider_id=?")
        .param(residual).param(OntopiaMirrorProvider.ID).query(Integer.class).single()).isOne();
    catalog.verifySearches(1);
    var successor=new DiscoveryService(db,List.of(mirror),parser,json,publicationTx,release,capacity);
    handoff(restarted,successor);
    successor.initializeFrame();
    assertThat(successor.executeOne()).isZero();
    var next=queueAddress(successor);
    assertThat(successor.executeOne()).isOne();
    assertThat(jobs.status(next,actor)).containsEntry("sourceProviderIds",List.of(OntopiaMirrorProvider.ID))
        .containsEntry("localOnlyReason","LIVE_CATALOG_NOT_CONFIGURED");
    assertThat(jobs.status(residual,actor)).containsEntry("state","SUCCEEDED");
    catalog.verifySearches(1);
  }

  @Test void saturatedCatalogReleasesItsReservationBeforeTheSecondSearch(){
    var first=new LiveCatalogFetchFixture("first",1,"HIGH",VALID);
    var second=new LiveCatalogFetchFixture("second",2,"LOW",VALID);
    first.expectSaturatedSlot();
    var profile=new ProviderCapacityProfile("fixture","live","1",1,1,5,60,1);
    List<SemanticDiscoveryProvider> configured=List.of(first.provider,second.provider);
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx,release,profile);
    var request=queueProperty(worker);
    db.sql("""
        insert into ouf_sem.discovery_provider_capacity(installation,logical_provider,adapter,profile_version)
        values('fixture','first','first','1')
        """).update();
    db.sql("""
        insert into ouf_sem.discovery_provider_slot(installation,logical_provider,cell,reservation,request_id,
          worker_generation,dependency_generation,expires_at,reconcile_at,outcome)
        values('fixture','first',1,gen_random_uuid(),gen_random_uuid(),1,1,
          now()+interval '30 seconds',now()+interval '60 seconds','IN_FLIGHT')
        """).update();
    second.describe(VALID,"<"+VALID+"> a <urn:property> .");
    assertThat(worker.executeOne()).isOne();
    assertThat(new DiscoveryJobService(db,worker,configured,json).status(request,actor))
        .containsEntry("state","SUCCEEDED").containsEntry("sourceProviderIds",List.of("second"));
    assertThat(db.sql("""
        select a.outcome='DEFERRED' and d.active_request is null and d.attempts=0
          and not exists(select from ouf_sem.discovery_provider_owner where request_id=a.request_id)
        from ouf_sem.discovery_attempt a join ouf_sem.discovery_dependency d using(scope_subject,provider_id)
        where a.request_id=? and a.provider_id='first'
        """).param(request).query(Boolean.class).single()).isTrue();
    first.verifySearches(1);
    second.verifySearches(1);
    var jobs=new DiscoveryJobService(db,worker,configured,json);
    var next=(UUID)jobs.status(request,actor).get("continuationRequestId");
    first.describe(VALID,"<"+VALID+"> a <urn:first> .");
    retryDue(next);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(next,actor)).containsEntry("sourceProviderIds",List.of("first","second"));
    first.verifySearches(2);
    second.verifySearches(1);
  }

  @Test void rejectedIntentFailsOnlyOneJob(){
    var gateway=new LiveCatalogFetchFixture(1);
    gateway.failFirstSearch(ProviderFailurePolicy.code("INTENT_INVALID"));
    List<SemanticDiscoveryProvider> providers=List.of(gateway.provider);
    var worker=new DiscoveryService(db,providers,parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,providers,json);
    var first=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(first,actor)).containsEntry("state","FAILED").containsEntry("errorCode","INTENT_INVALID");
    var next=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(next,actor)).containsEntry("state","SUCCEEDED");
    assertThat(db.sql("select count(*) from ouf_sem.discovery_incident where scope_subject=?")
        .param(actor).query(Long.class).single()).isZero();
  }

  @Test void outageRemainsScopedAcrossRestartAndAdoptionRetainsTheSecondDeclaration(){
    var first=new LiveCatalogFetchFixture("first",1,"HIGH",VALID);
    var second=new LiveCatalogFetchFixture("second",2,"LOW",VALID);
    first.failFirstSearch(ProviderFailurePolicy.http(503,"7200",Clock.systemUTC()));
    second.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    List<SemanticDiscoveryProvider> configured=List.of(second.provider,first.provider);
    for(int i=1;i<=2;i++){
      var worker=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity);
      var jobs=new DiscoveryJobService(db,worker,configured,json);
      var request=queueProperty(worker);
      assertThat(worker.executeOne()).isOne();
      assertThat(jobs.status(request,actor)).containsEntry("state","SUCCEEDED").containsKey("catalogWaits");
      var row=jobs.candidatePage(request,actor,5,true,null).candidates().getFirst();
      assertThat(row).containsEntry("providerId","second").containsEntry("providerTrust","LOW")
          .containsEntry("providerName","Catalogo second");
      assertThat(jobs.providerStatus("first",true,actor)).containsEntry("recoveryState","RETRY_WAIT");
      first.verifySearches(1);
      second.verifySearches(i);
      UUID candidate=(UUID)row.get("candidateId");
      if(i==2){
        var artifact=worker.adopt(request,candidate,VALID,NAMESPACE,"lat","owner","authority",actor);
        var revision=db.sql("""
            select lifecycle_status,definition_json #>> '{adoptionProvenance,providerId}' as source,
              definition_json #>> '{adoptionProvenance,providerTrust}' as trust
            from ouf_sem.artifact_revision where artifact_id=?
            """).param(artifact).query().singleRow();
        assertThat(revision).containsEntry("lifecycle_status","DRAFT").containsEntry("source","second")
            .containsEntry("trust","LOW");
      }
    }
  }

  private void handoff(DiscoveryService current,DiscoveryService successor){
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(0,30,'fixture')").query(Boolean.class).single()).isTrue();
    assertThat(current.executeOne()).isZero();
    assertThat(db.sql("select state from ouf_sem.discovery_drain_status").query(String.class).single()).isEqualTo("DRAINED");
    assertThat(db.sql("select ouf_sem.activate_discovery_frame(0,?,'fixture')")
        .param(successor.configurationDigest()).query(Boolean.class).single()).isTrue();
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void credibleMirrorRunsWithZeroGatewayCallsDuringNationalCooldownAndResidualResumes(boolean removeMirror) throws Exception {
    var directory=mirrorFixture.resolve("snapshot");
    OntopiaSnapshotBuilder.write(OntopiaMirrorProviderTest.fixture(),directory);
    var mirror=OntopiaMirrorProviderTest.provider(directory,OntopiaMirrorProviderTest.manifestPin(directory),NAMESPACE);
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.failFirstSearch(ProviderFailurePolicy.http(503,"7200",Clock.systemUTC()));
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    List<SemanticDiscoveryProvider> configured=List.of(mirror,gateway.provider);
    var outagePolicy=new DiscoveryRecoveryPolicy(Duration.ofHours(4),recovery.maxAttempts(),recovery.backoffSteps(),
        recovery.backoffCap(),recovery.jitter(),recovery.workerLease(),recovery.slotRetry());
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity,
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,outagePolicy);
    var jobs=new DiscoveryJobService(db,worker,configured,json);
    UUID residual=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(residual,actor)).containsEntry("recoveryState","RETRY_WAIT")
        .containsEntry("errorCode","SEM_DISCOVERY_DEPENDENCY_PAUSED").containsKey("catalogWaits");
    var incident=jobs.providerStatus("first",true,actor).get("incident_id");
    assertThat(incident).isNotNull();
    assertThat(db.sql("""
        select r.next_attempt_at>=a.started_at+interval '2 hours'
        from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
        where r.request_id=? and a.provider_id=?
        """).param(residual).param("first").query(Boolean.class).single()).isTrue();
    gateway.verifySearches(1);
    gateway.verifyFetches(VALID,0);

    var restarted=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity,
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,outagePolicy);
    for(boolean credible:List.of(true,false)){
      UUID request=credible?queueAddress(restarted):queueProperty(restarted);
      assertThat(restarted.executeOne()).isOne();
      if(credible){
        assertThat(jobs.status(request,actor)).containsEntry("state","SUCCEEDED")
            .containsEntry("sourceProviderIds",List.of(OntopiaMirrorProvider.ID));
        assertThat(jobs.candidates(request,actor)).singleElement().satisfies(c ->
            assertThat(c).containsEntry("provider_id",OntopiaMirrorProvider.ID).containsEntry("canonical_uri",NAMESPACE+"hasAddress"));
        assertThat(jobs.candidatePage(request,actor,5,true,null).candidates()).singleElement()
            .satisfies(candidate->assertThat(candidate).containsEntry("providerId",OntopiaMirrorProvider.ID));
        assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=? and provider_id=?")
            .param(request).param("first").query(Long.class).single()).isZero();
      }else{
        assertThat(jobs.status(request,actor)).containsEntry("state","PENDING").containsEntry("recoveryState","RETRY_WAIT");
        db.sql("update ouf_sem.discovery_request set state='CANCELLED',recovery_state='CANCELLED' where request_id=?")
            .param(request).update();
      }
      gateway.verifySearches(1);
      gateway.verifyFetches(VALID,0);
    }
    assertThat(jobs.providerStatus("first",true,actor)).containsEntry("incident_id",incident);

    db.sql("update ouf_sem.discovery_dependency set next_attempt_at=clock_timestamp()-interval '1 second',retry_not_before=clock_timestamp()-interval '1 second' where scope_subject=? and provider_id=?")
        .param(actor).param("first").update();
    db.sql("update ouf_sem.discovery_request set next_attempt_at=clock_timestamp()-interval '1 second' where request_id=?")
        .param(residual).update();
    var before=jobs.status(residual,actor);
    var resumed=removeMirror?new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx,release,capacity,
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,outagePolicy):restarted;
    if(removeMirror)denied(resumed,residual);
    assertThat(restarted.executeOne()).isOne();
    assertThat(jobs.status(residual,actor)).containsEntry("sourceProviderIds",List.of(OntopiaMirrorProvider.ID,"first"))
        .containsEntry("budgetDeadline",before.get("budgetDeadline")).containsEntry("attemptCount",2)
        .containsEntry("completedCandidateCount",1).containsEntry("state","SUCCEEDED");
    assertThat(jobs.candidatePage(residual,actor,5,true,null).candidates()).singleElement()
        .satisfies(candidate->assertThat(candidate).containsEntry("providerId","first"));
    assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=? and provider_id=?")
        .param(residual).param(OntopiaMirrorProvider.ID).query(Long.class).single()).isOne();
    gateway.verifySearches(2);
    gateway.verifyFetches(VALID,1);
    assertThat(jobs.providerStatus("first",true,actor)).containsEntry("recoveryState","HEALTHY");
  }

  @Test void unstartedJobAlreadyBindsItsFrameButReplayStillWorks() throws Exception {
    var directory=mirrorFixture.resolve("snapshot");
    OntopiaSnapshotBuilder.write(OntopiaMirrorProviderTest.fixture(),directory);
    var mirror=OntopiaMirrorProviderTest.provider(directory,OntopiaMirrorProviderTest.manifestPin(directory),NAMESPACE);
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    var original=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,original,List.of(gateway.provider),json);
    String key=UUID.randomUUID().toString();
    UUID request=(UUID)jobs.request("PROPERTY","indirizzo",List.of("it"),actor,key,CatalogFixture.terms("indirizzo")).get("requestId");
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1800-01-01' where request_id=?").param(request).update();
    List<SemanticDiscoveryProvider> enabled=List.of(mirror,gateway.provider);
    var restarted=new DiscoveryService(db,enabled,parser,json,publicationTx);
    denied(restarted,request);
    var replay=new DiscoveryJobService(db,restarted,enabled,json).request("PROPERTY","indirizzo",List.of("IT"),actor,key,CatalogFixture.terms("indirizzo"));
    assertThat(replay).containsEntry("requestId",request).containsEntry("state","PENDING");
    assertThat(db.sql("select provider_policy->'admittedProviderIds'->>0 from ouf_sem.discovery_request where request_id=?")
        .param(request).query(String.class).single()).isEqualTo("first");
    gateway.verifySearches(0);
  }

  @ParameterizedTest @ValueSource(strings={"newMirror","initialMirror","changedMirror","disabledMirror","removed","firstFailure"})
  void fixedPlanKeepsEveryRequiredSourceAcrossMirrorChanges(String mode) throws Exception {
    var directory=mirrorFixture.resolve("snapshot");
    OntopiaSnapshotBuilder.write(OntopiaMirrorProviderTest.fixture(),directory);
    var mirror=OntopiaMirrorProviderTest.provider(directory,OntopiaMirrorProviderTest.manifestPin(directory),NAMESPACE);
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    var readsA=new AtomicInteger();
    var readsB=new AtomicInteger();
    boolean failA=mode.equals("firstFailure");
    boolean changed=mode.equals("changedMirror");
    boolean disabled=mode.equals("disabledMirror");
    boolean local=mode.equals("initialMirror") || changed || disabled;
    var a=new SemanticDiscoveryProvider(){
      public String providerId(){return "SOURCE_A";}
      public List<Candidate> search(Query query){
        if(readsA.incrementAndGet()==1 && failA)
          throw new BoundedGatewayClient.ProviderFailure(ProviderFailurePolicy.http(503,"60",Clock.systemUTC()));
        return List.of();
      }
    };
    var b=new SemanticDiscoveryProvider(){
      public String providerId(){return "SOURCE_B";}
      public List<Candidate> search(Query query){
        if(readsB.incrementAndGet()==1 && !failA)
          throw new BoundedGatewayClient.ProviderFailure(ProviderFailurePolicy.http(503,"60",Clock.systemUTC()));
        return List.of();
      }
    };
    List<SemanticDiscoveryProvider> initial=local?List.of(mirror,a,b,gateway.provider):List.of(a,b);
    var worker=new DiscoveryService(db,initial,parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,initial,json);
    UUID id=queueAddress(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(id,actor)).containsEntry("recoveryState","RETRY_WAIT").containsEntry("candidateCount",0L);
    assertThat(db.sql("""
        select provider_policy->'remainingProviders'=cast(? as jsonb) from ouf_sem.discovery_request where request_id=?
        """).param(failA?"[\"SOURCE_A\",\"SOURCE_B\"]":"[\"SOURCE_B\"]").param(id).query(Boolean.class).single()).isTrue();
    db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(id).update();
    db.sql("update ouf_sem.discovery_dependency set next_attempt_at=now(),retry_not_before=now() where scope_subject=?")
        .param(actor).update();
    boolean removed=mode.equals("removed");
    var resumedMirror=changed?OntopiaMirrorProviderTest.provider(directory,OntopiaMirrorProviderTest.manifestPin(directory),
        NAMESPACE,"https://w3id.org/italia/onto/POI/"):mirror;
    if(changed)assertThat(resumedMirror.checkpointIdentity()).isNotEqualTo(mirror.checkpointIdentity());
    List<SemanticDiscoveryProvider> after=removed?List.of(mirror,a,gateway.provider):
        disabled?List.of(a,b,gateway.provider):List.of(resumedMirror,a,b,gateway.provider);
    if(!mode.equals("initialMirror"))denied(new DiscoveryService(db,after,parser,json,publicationTx),id);
    assertThat(new DiscoveryService(db,initial,parser,json,publicationTx).executeOne()).isOne();
    gateway.verifySearches(0);
    assertThat(readsA).hasValue(failA?2:1);
    assertThat(readsB).hasValue(failA?1:2);
    assertThat(jobs.status(id,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",2)
          .containsEntry("completedCandidateCount",local?1:0).containsEntry("sourceProviderIds",local
              ?List.of(OntopiaMirrorProvider.ID,a.providerId(),b.providerId()):List.of(a.providerId(),b.providerId()));
  }

  @Test void nationalRetryDeniesMirrorActivationBeforeAnyLocalClaim() throws Exception {
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.failFirstSearch(ProviderFailurePolicy.http(503,"60",Clock.systemUTC()));
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,List.of(gateway.provider),json);
    UUID request=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    var before=jobs.status(request,actor);
    assertThat(before).containsEntry("recoveryState","RETRY_WAIT");
    retryDue(request);
    var mirror=OntopiaMirrorProviderTest.provider(mirrorFixture.resolve("missing"),"0".repeat(64),NAMESPACE);
    var restarted=new DiscoveryService(db,List.of(mirror,gateway.provider),parser,json,publicationTx);
    denied(restarted,request);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(request,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",2)
        .containsEntry("budgetDeadline",before.get("budgetDeadline")).containsEntry("sourceProviderIds",List.of("first"));
    assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=? and provider_id=?")
        .param(request).param(OntopiaMirrorProvider.ID).query(Long.class).single()).isZero();
    gateway.verifySearches(2);
    gateway.verifyFetches(VALID,1);
  }

  @ParameterizedTest @ValueSource(strings={"plain","checkpoint","removed","corrupt"})
  void nationalRetryPublishesSavedSiblingOnlyInOriginalFrame(String mode) throws Exception {
    var reads=new AtomicInteger();
    var other=new SemanticDiscoveryProvider(){
      public String providerId(){return "JOBS_TEST";}
      public List<Candidate> search(Query query){
        reads.incrementAndGet();
        String uri=TEST_NAMESPACE+"local";
        return List.of(new Candidate(uri,uri,"PROPERTY","HIGH",0.9,List.of(),List.of(),
            ("<"+uri+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .").getBytes(UTF_8),"text/turtle"));
      }
    };
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.failFirstSearch(ProviderFailurePolicy.http(503,"60",Clock.systemUTC()));
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var mirror=OntopiaMirrorProviderTest.provider(mirrorFixture.resolve("missing"),"0".repeat(64),NAMESPACE);
    List<SemanticDiscoveryProvider> configured=mode.equals("checkpoint")?List.of(mirror,other,gateway.provider)
        :List.of(other,gateway.provider);
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,configured,json);
    UUID request=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    var before=jobs.status(request,actor);
    assertThat(before).containsEntry("recoveryState","RETRY_WAIT").containsEntry("candidateCount",0L);
    assertThat(reads).hasValue(1);
    retryDue(request);
    if(mode.equals("corrupt")){
      db.sql("""
          update ouf_sem.discovery_request set provider_policy=jsonb_set(provider_policy,
            '{completedSteps,0,candidates}','[]'::jsonb) where request_id=?
          """).param(request).update();
      assertThat(worker.executeOne()).isOne();
      assertThat(jobs.status(request,actor)).containsEntry("recoveryState","BLOCKED")
          .containsEntry("errorCode","SEM_DISCOVERY_STATE_INVALID").containsEntry("candidateCount",0L);
      gateway.verifySearches(1);
      return;
    }
    List<SemanticDiscoveryProvider> after=mode.equals("removed")?List.of(gateway.provider):configured;
    if(mode.equals("removed"))denied(new DiscoveryService(db,after,parser,json,publicationTx),request);
    assertThat(new DiscoveryService(db,configured,parser,json,publicationTx).executeOne()).isOne();
    assertThat(reads).hasValue(1);
    assertThat(db.sql("select jsonb_exists(provider_policy,'completedSteps') from ouf_sem.discovery_request where request_id=?")
        .param(request).query(Boolean.class).single()).isFalse();
    gateway.verifySearches(2);
    assertThat(jobs.status(request,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",2)
        .containsEntry("budgetDeadline",before.get("budgetDeadline")).containsEntry("completedCandidateCount",2)
        .containsEntry("sourceProviderIds",List.of(other.providerId(),"first"));
    assertThat(jobs.candidates(request,actor).stream().map(row->(String)row.get("canonical_uri")).toList())
        .containsExactlyInAnyOrder(TEST_NAMESPACE+"local",VALID);
    assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=? and provider_id=?")
        .param(request).param(OntopiaMirrorProvider.ID).query(Long.class).single()).isEqualTo(mode.equals("checkpoint")?1L:0L);
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void lostWorkerAfterSlotResumeRecoversWithANewLeaseAndOnePublication(boolean lateReturn) throws Exception {
    var stopped=new AssertionError("process lost before publication");
    var fetched=new CountDownLatch(1);
    var releaseParser=new CountDownLatch(1);
    var interrupted=mock(SafeRdfParser.class);
    when(interrupted.parse(any(byte[].class),eq("text/turtle"))).thenAnswer(call->{
      if(!lateReturn)throw stopped;
      fetched.countDown();
      assertThat(releaseParser.await(20,TimeUnit.SECONDS)).isTrue();
      return parser.parse(call.getArgument(0),call.getArgument(1));
    });
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var first=new DiscoveryService(db,List.of(gateway.provider),interrupted,json,publicationTx);
    var jobs=new DiscoveryJobService(db,first,List.of(gateway.provider),json);
    UUID request=queueProperty(first);
    long token=parkNational(first,request);
    var before=jobs.status(request,actor);
    try(var pool=Executors.newFixedThreadPool(2)){
      var lost=pool.submit(first::executeOne);
      try{
        if(lateReturn)assertThat(fetched.await(10,TimeUnit.SECONDS)).isTrue();
        else assertThatThrownBy(()->lost.get(10,TimeUnit.SECONDS))
            .satisfies(error->assertThat(error.getCause()).isSameAs(stopped));
        assertThat(jobs.status(request,actor)).containsEntry("state","RUNNING").containsEntry("attemptCount",1)
            .containsEntry("candidateCount",0L);
        assertThat(db.sql("""
            update ouf_sem.discovery_dependency set busy_until=now()-interval '1 second'
            where active_request=? and request_generation=2 and generation=? and busy_until is not null
            """).param(request).param(token).update()).isOne();
        db.sql("update ouf_sem.discovery_request set lease_until=now()-interval '1 second' where request_id=?")
            .param(request).update();
        var successor=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
        assertThat(pool.submit(successor::executeOne).get(10,TimeUnit.SECONDS)).isOne();
      }finally{releaseParser.countDown();}
      if(lateReturn)assertThat(lost.get(10,TimeUnit.SECONDS)).isOne();
    }
    assertThat(jobs.status(request,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",2)
        .containsEntry("budgetDeadline",before.get("budgetDeadline")).containsEntry("candidateCount",1L);
    assertThat(db.sql("select generation,request_generation,outcome from ouf_sem.discovery_attempt where request_id=? order by generation")
        .param(request).query().listOfRows()).containsExactly(
            Map.<String,Object>of("generation",token,"request_generation",2L,"outcome","LEASE_EXPIRED"),
            Map.<String,Object>of("generation",token+1,"request_generation",3L,"outcome","SUCCESS"));
    assertThat(db.sql("select count(*) from ouf_sem.audit_event where event_id=? and event_type='DISCOVERY_COMPLETED'")
        .param(request).query(Long.class).single()).isOne();
    gateway.verifySearches(2);
  }

  private void denied(DiscoveryService changed,UUID request){
    var before=db.sql("select * from ouf_sem.discovery_request where request_id=?").param(request).query().singleRow();
    assertThatThrownBy(changed::executeOne).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    assertThat(db.sql("select worker_generation,attempt_count,provider_policy,state,budget_deadline from ouf_sem.discovery_request where request_id=?")
        .param(request).query().singleRow()).containsEntry("worker_generation",before.get("worker_generation"))
        .containsEntry("attempt_count",before.get("attempt_count")).containsEntry("provider_policy",before.get("provider_policy"))
        .containsEntry("state",before.get("state")).containsEntry("budget_deadline",before.get("budget_deadline"));
  }

  @Test void parkedNationalOwnerPrecedesAFullOlderBatch(){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    UUID owner=queueProperty(worker);
    parkNational(worker,owner);
    for(int i=0;i<8;i++){
      UUID other=queueProperty(worker);
      db.sql("update ouf_sem.discovery_request set created_at=timestamp '1700-01-01' where request_id=?").param(other).update();
    }
    assertThat(worker.executeOne()).isOne();
    assertThat(db.sql("select state from ouf_sem.discovery_request where request_id=?")
        .param(owner).query(String.class).single()).isEqualTo("SUCCEEDED");
    assertThat(db.sql("select count(*) from ouf_sem.discovery_request where created_by_subject=? and worker_generation=0")
        .param(actor).query(Long.class).single()).isEqualTo(8);
  }

  @Test void noProviderCannotReclaimParkedOwnerAndLegacyFailureIsRetired(){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    UUID id=queueProperty(worker);
    parkNational(worker,id);
    denied(new DiscoveryService(db,List.of(),parser,json,publicationTx),id);
    long generation=DiscoveryFixtures.claim(db,publicationTx,worker,id,recovery);
    assertThat(generation).isEqualTo(2);
    assertThat(db.sql("select ouf_sem.pause_discovery_job(?,?,'BLOCKED','SEM_DISCOVERY_NO_ENABLED_PROVIDER',null)")
        .param(id).param(generation).query(Boolean.class).single()).isTrue();
    assertThat(worker.executeOne()).isZero();
    assertThat(db.sql("select outcome from ouf_sem.discovery_attempt where request_id=?")
        .param(id).query(String.class).single()).isEqualTo("DEFERRED");
    assertThat(db.sql("select count(*) from ouf_sem.discovery_dependency where active_request=?")
        .param(id).query(Long.class).single()).isZero();
    assertThat(db.sql("select count(*) from ouf_sem.discovery_provider_owner where request_id=?")
        .param(id).query(Long.class).single()).isZero();
    gateway.verifySearches(0);
  }

  @Test void emptyQueueRetiresEvenAFutureDeferredDeadlineBeforeHandoff() throws Exception {
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    UUID id=queueProperty(worker);
    long generation=DiscoveryFixtures.claim(db,publicationTx,worker,id,recovery);
    String provider="first";
    deferHistorical(id,provider,reserveHistorical(id,generation,provider,1));
    db.sql("select ouf_sem.pause_discovery_job(?,?,'BLOCKED','PROVIDER_UNKNOWN',null)")
        .param(id).param(generation).query().singleRow();
    assertThat(db.sql("select budget_deadline>now() from ouf_sem.discovery_dependency").query(Boolean.class).single()).isTrue();
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(0,30,'fixture')").query(Boolean.class).single()).isTrue();
    assertThat(worker.executeOne()).isZero();
    assertThat(db.sql("select state from ouf_sem.discovery_drain_status").query(String.class).single()).isEqualTo("DRAINED");
    assertThat(db.sql("select attempts,cumulative_attempts,budget_deadline,incident_id from ouf_sem.discovery_dependency")
        .query().singleRow()).containsEntry("attempts",1).containsEntry("cumulative_attempts",1L)
        .containsEntry("budget_deadline",null).containsEntry("incident_id",null);
    gateway.verifySearches(0);
  }

  @Test void historicalDeferredThenParkedWithoutSendsCannotExhaustTheDependency() throws Exception {
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    install("32");
    UUID first=legacyRequest();
    long generation=claimHistorical(first);
    String provider="first";
    deferHistorical(first,provider,reserveHistorical(first,generation,provider,2));
    db.sql("select ouf_sem.pause_discovery_job(?,?,'BLOCKED','PROVIDER_UNKNOWN',null)")
        .param(first).param(generation).query().singleRow();
    UUID second=legacyRequest();
    parkClaimed(second,claimHistorical(second));
    db.sql("update ouf_sem.discovery_request set recovery_state='PAUSED_EXHAUSTED' where request_id=?").param(second).update();
    upgrade();
    worker.initializeFrame();
    denied(new DiscoveryService(db,List.of(),parser,json,publicationTx),second);
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(0,30,'fixture')").query(Boolean.class).single()).isTrue();
    assertThat(worker.executeOne()).isZero();
    assertThat(db.sql("select state from ouf_sem.discovery_drain_status").query(String.class).single()).isEqualTo("DRAINED");
    assertThat(db.sql("select attempts,cumulative_attempts,budget_deadline,incident_id from ouf_sem.discovery_dependency where scope_subject=?")
        .param(actor).query().singleRow()).containsEntry("attempts",2).containsEntry("cumulative_attempts",2L)
        .containsEntry("budget_deadline",null).containsEntry("incident_id",null);
    gateway.verifySearches(0);
    var next=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    assertThat(db.sql("select ouf_sem.activate_discovery_frame(0,?,'fixture-next')").param(next.configurationDigest())
        .query(Boolean.class).single()).isTrue();
    UUID abandoned=queueProperty(next);
    DiscoveryFixtures.reserveWithoutSending(db,publicationTx,next,abandoned,recovery,provider);
    db.sql("update ouf_sem.discovery_request set lease_until=now(),budget_deadline=now() where request_id=?")
        .param(abandoned).update();
    db.sql("update ouf_sem.discovery_dependency set busy_until=now() where active_request=?").param(abandoned).update();
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(1,30,'fixture')").query(Boolean.class).single()).isTrue();
    assertThat(next.executeOne()).isZero();
    db.sql("update ouf_sem.discovery_frame set deadline=now() where generation=1").update();
    assertThat(db.sql("select ouf_sem.authorize_discovery_return(1,'stop-proof')").query(Boolean.class).single()).isTrue();
    assertThat(next.executeOne()).isZero();
    assertThat(db.sql("select deferred_generation from ouf_sem.discovery_dependency").query(Long.class).single()).isEqualTo(3L);
    assertThat(db.sql("select ouf_sem.activate_discovery_frame(1,'LEGACY','fixture-return')").query(Boolean.class).single()).isTrue();
    UUID legacy=legacyRequest();
    assertThat(reserveHistorical(legacy,claimHistorical(legacy),provider,2)).isEqualTo(4L);
    assertThat(db.sql("select attempts,cumulative_attempts,incident_id from ouf_sem.discovery_dependency where scope_subject=?")
        .param(actor).query().singleRow()).containsEntry("attempts",1).containsEntry("cumulative_attempts",3L)
        .containsEntry("incident_id",null);
  }

  @ParameterizedTest @ValueSource(strings={"stale","missingOwner"})
  void invalidOwnershipCannotPublish(String mode){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    UUID id=queueProperty(worker);
    parkNational(worker,id);
    db.sql(mode.equals("stale")?"update ouf_sem.discovery_attempt set request_generation=request_generation+1 where request_id=?"
        :"delete from ouf_sem.discovery_provider_owner where request_id=?").param(id).update();
    assertThat(worker.executeOne()).isOne();
    assertThat(db.sql("select state,last_error_code from ouf_sem.discovery_request where request_id=?")
        .param(id).query().singleRow()).containsEntry("state","FAILED").containsEntry("last_error_code","SEM_DISCOVERY_STATE_INVALID");
    assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=? and outcome is null")
        .param(id).query(Long.class).single()).isEqualTo(mode.equals("stale")?1L:0L);
    gateway.verifySearches(0);
  }

  @Test
  void concurrentRestartAndLateWorkerPublishEachJobExactlyOnce() throws Exception {
    var reads=new AtomicInteger();
    var sibling=new SemanticDiscoveryProvider(){
      public String providerId(){return "JOBS_TEST";}
      public List<Candidate> search(Query query){
        reads.incrementAndGet();
        String uri=TEST_NAMESPACE+"local";
        return List.of(new Candidate(uri,uri,"PROPERTY","HIGH",0.9,List.of(),List.of(),
            ("<"+uri+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .").getBytes(UTF_8),"text/turtle"));
      }
    };
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var stopped=new CountDownLatch(1);
    var resume=new CountDownLatch(1);
    var delayed=mock(SafeRdfParser.class);
    when(delayed.parse(any(byte[].class),eq("text/turtle"))).thenAnswer(call->{
      byte[] content=call.getArgument(0);
      if(new String(content,UTF_8).contains(VALID)){
        stopped.countDown();
        assertThat(resume.await(40,TimeUnit.SECONDS)).isTrue();
      }
      return parser.parse(content,"text/turtle");
    });
    var first=new DiscoveryService(db,List.of(sibling,gateway.provider),delayed,json,publicationTx);
    List<SemanticDiscoveryProvider> changed=List.of(sibling,gateway.provider);
    var peers=java.util.stream.IntStream.range(0,3)
        .mapToObj(i->new DiscoveryService(db,changed,parser,json,publicationTx)).toList();
    var jobs=new DiscoveryJobService(db,peers.getFirst(),changed,json);
    UUID original=queueProperty(first);
    // Keep the expired owner ahead of the three waiters when making a whole round due.
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1700-01-01' where request_id=?")
        .param(original).update();
    try(var pool=Executors.newFixedThreadPool(4)){
      var late=pool.submit(first::executeOne);
      try{
        assertThat(stopped.await(10,TimeUnit.SECONDS)).isTrue();
        assertThat(jobs.candidates(original,actor)).isEmpty();
        var deadline=jobs.status(original,actor).get("budgetDeadline");
        for(var peer:peers)queueProperty(peer);
        for(int round=0;round<12;round++){
          if(round==1){
            assertThat(db.sql("""
                update ouf_sem.discovery_request set lease_until=now()-interval '1 second'
                where request_id=? and state='RUNNING'
                """).param(original).update()).isOne();
            db.sql("update ouf_sem.discovery_dependency set busy_until=now()-interval '1 second' where active_request=?")
                .param(original).update();
          }
          db.sql("""
              update ouf_sem.discovery_request set next_attempt_at=now()
              where created_by_subject=? and state='PENDING' and recovery_state='RETRY_WAIT'
              """).param(actor).update();
          var barrier=new java.util.concurrent.CyclicBarrier(peers.size());
          var runs=peers.stream().map(peer->pool.submit(()->{
            barrier.await(5,TimeUnit.SECONDS);
            return peer.executeOne();
          })).toList();
          for(var run:runs)run.get(10,TimeUnit.SECONDS);
          if(db.sql("select count(*) from ouf_sem.discovery_request where created_by_subject=? and state='SUCCEEDED'")
              .param(actor).query(Integer.class).single()==4)break;
        }
        assertThat(jobs.status(original,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",2)
            .containsEntry("budgetDeadline",deadline).containsEntry("candidateCount",2L);
      }finally{resume.countDown();}
      assertThat(late.get(10,TimeUnit.SECONDS)).isOne();
    }
    assertThat(reads).hasValue(4);
    gateway.verifySearches(5);
    assertThat(db.sql("""
        select r.state,r.attempt_count,
          (select count(*) from ouf_sem.audit_event e where e.event_id=r.request_id and e.event_type='DISCOVERY_COMPLETED') audits,
          (select count(*) from ouf_sem.discovery_candidate c where c.request_id=r.request_id) candidates
        from ouf_sem.discovery_request r where created_by_subject=? order by attempt_count
        """).param(actor).query().listOfRows()).extracting(row->row.get("state"),row->row.get("attempt_count"),
            row->row.get("audits"),row->row.get("candidates")).containsExactly(
              tuple("SUCCEEDED",1,1L,2L),tuple("SUCCEEDED",1,1L,2L),tuple("SUCCEEDED",1,1L,2L),tuple("SUCCEEDED",2,1L,2L));
    assertThat(db.sql("""
        select (select count(*) from ouf_sem.discovery_attempt where scope_subject=:actor and completed_at is null)
             + (select count(*) from ouf_sem.discovery_provider_owner where scope_subject=:actor)
             + (select count(*) from ouf_sem.discovery_incident where scope_subject=:actor)
             + (select count(*) from ouf_sem.discovery_dependency where scope_subject=:actor and state<>'HEALTHY')
        """).param("actor",actor).query(Long.class).single()).isZero();
  }
  @ParameterizedTest @ValueSource(strings={"crash","laterToken","laterWorker"})
  void historicalClaimExhaustsTheJobButRetiresItsLastCrashedAttempt(String mode) throws Exception {
    install("32");
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,List.of(gateway.provider),json);
    UUID id=legacyRequest();
    String provider="first";
    db.sql("update ouf_sem.discovery_request set recovery_attempt_limit=1 where request_id=?").param(id).update();
    long generation=claimHistorical(id);
    long token=reserveHistorical(id,generation,provider,128);
    db.sql("update ouf_sem.discovery_request set lease_until=now()-interval '1 second' where request_id=?")
        .param(id).update();
    db.sql("update ouf_sem.discovery_dependency set busy_until=now()-interval '1 second' where active_request=?")
        .param(id).update();
    db.sql("select request_id from ouf_sem.claim_discovery_owner_job(array[?]::text[])")
        .param(provider).query(UUID.class).list();
    assertThat(db.sql("""
        select worker_generation,recovery_state,budget_deadline>now() as within_budget
        from ouf_sem.discovery_request where request_id=?
        """).param(id).query().singleRow()).containsEntry("worker_generation",generation+1)
        .containsEntry("recovery_state","PAUSED_EXHAUSTED").containsEntry("within_budget",true);
    upgrade();
    worker.initializeFrame();
    assertThat(db.sql("select configuration_digest from ouf_sem.discovery_frame where state='ACTIVE'").query(String.class).single())
        .isEqualTo("LEGACY");
    assertThatThrownBy(worker::executeOne).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(0,30,'fixture')").query(Boolean.class).single()).isTrue();
    if(!mode.equals("crash")){
      // Exercise the provider token and job generation fences independently.
      boolean laterToken=mode.equals("laterToken");
      String sibling=laterToken?provider:"JOBS_TEST";
      db.sql("""
          insert into ouf_sem.discovery_attempt(scope_subject,provider_id,generation,request_id,request_generation,completed_at,outcome)
          values(?,?,?,?,?,now(),'SUCCESS')
          """).param(actor).param(sibling).param(token+1).param(id).param(laterToken?generation:generation+1).update();
      assertThat(worker.executeOne()).isZero();
      assertThat(db.sql("select active_request from ouf_sem.discovery_dependency where scope_subject=? and provider_id=?")
          .param(actor).param(provider).query(UUID.class).single()).isEqualTo(id);
      assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=? and completed_at is null")
          .param(id).query(Long.class).single()).isOne();
      assertThat(db.sql("select count(*) from ouf_sem.discovery_provider_owner where request_id=?")
          .param(id).query(Long.class).single()).isOne();
      gateway.verifySearches(0);
      db.sql("delete from ouf_sem.discovery_attempt where request_id=? and provider_id=? and generation=?")
          .param(id).param(sibling).param(token+1).update();
    }
    assertThat(worker.executeOne()).isZero();
    assertThat(db.sql("""
        select a.outcome,a.code,a.completed_at is not null as closed,d.active_request,d.request_generation,
          d.busy_until,d.attempts,d.cumulative_attempts,d.budget_deadline is not null as charged
        from ouf_sem.discovery_attempt a join ouf_sem.discovery_dependency d using(scope_subject,provider_id,generation)
        where a.request_id=? and a.generation=?
        """).param(id).param(token).query().singleRow()).containsEntry("outcome","LEASE_EXPIRED")
        .containsEntry("code","PROVIDER_RESULT_UNPROVEN").containsEntry("closed",true).containsEntry("charged",true)
        .containsEntry("attempts",1).containsEntry("cumulative_attempts",1L).containsEntry("active_request",null)
        .containsEntry("request_generation",null).containsEntry("busy_until",null);
    assertThat(db.sql("select count(*) from ouf_sem.discovery_provider_owner where request_id=?")
        .param(id).query(Long.class).single()).isZero();
    assertThat(db.sql("select ouf_sem.activate_discovery_frame(0,?,'fixture')").param(worker.configurationDigest())
        .query(Boolean.class).single()).isTrue();
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    UUID next=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(id,actor)).containsEntry("recoveryState","PAUSED_EXHAUSTED");
    assertThat(jobs.status(next,actor)).containsEntry("state","SUCCEEDED");
    gateway.verifySearches(1);
  }

  @ParameterizedTest @ValueSource(strings={"deadline","limit","repeated","previousRead","cooldown","incident"})
  void historicalDeferredAdmissionDistinguishesContentionFromRealExhaustion(String mode){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,List.of(gateway.provider),json);
    UUID id=queueProperty(worker);
    String provider="first";
    long generation=DiscoveryFixtures.claim(db,publicationTx,worker,id,recovery);
    long first=reserveHistorical(id,generation,"JOBS_TEST",128);
    boolean previous=mode.equals("previousRead");
    boolean repeated=mode.equals("repeated");
    int limit=previous || repeated?2:mode.equals("deadline")?128:1;
    if(repeated)deferHistorical(id,provider,reserveHistorical(id,generation,provider,limit));
    if(previous){
      reserveHistorical(id,generation,provider,limit);
      // V28 retires this expired read as LEASE_EXPIRED on the next reservation.
      db.sql("update ouf_sem.discovery_dependency set busy_until=now() where active_request=? and provider_id=?")
          .param(id).param(provider).update();
    }
    long token=reserveHistorical(id,generation,provider,limit);
    assertThat(db.sql("select ouf_sem.finish_owner_dependency(?,?,'JOBS_TEST',?,'BLOCKED','PROVIDER_UNKNOWN',0)")
        .param(id).param(generation).param(first).query(Boolean.class).single()).isTrue();
    deferHistorical(id,provider,token);
    assertThat(db.sql("select ouf_sem.pause_discovery_job(?,?,'BLOCKED','PROVIDER_UNKNOWN',null)")
        .param(id).param(generation).query(Boolean.class).single()).isTrue();
    db.sql("delete from ouf_sem.discovery_provider_owner where request_id=?").param(id).update();
    if(mode.equals("cooldown"))
      db.sql("update ouf_sem.discovery_dependency set retry_not_before=now()+interval '10 minutes' where scope_subject=? and provider_id=?")
          .param(actor).param(provider).update();
    if(mode.equals("incident"))
      db.sql("""
          update ouf_sem.discovery_dependency d set incident_id=ouf_sem.open_discovery_incident(d,'PROVIDER_HTTP_503',null)
          where scope_subject=? and provider_id=?
          """).param(actor).param(provider).update();
    if(mode.equals("deadline")){
      db.sql("update ouf_sem.discovery_dependency set budget_deadline=budget_deadline-interval '3601 seconds' where scope_subject=? and provider_id=?")
          .param(actor).param(provider).update();
      assertThat(worker.executeOne()).isZero();
      assertThat(jobs.providerStatus(provider,true,actor)).containsEntry("state","RETRY_WAIT")
          .containsEntry("budget_deadline",null).containsEntry("incident_id",null).containsEntry("cumulative_attempts",1L);
    }
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    UUID next=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    boolean pure=mode.equals("limit") || mode.equals("deadline") || repeated;
    gateway.verifySearches(pure?1:0);
    if(pure)assertThat(jobs.status(next,actor)).containsEntry("state","SUCCEEDED");
    else assertThat(jobs.status(next,actor)).containsEntry("recoveryState","RETRY_WAIT");
    assertThat(db.sql("select count(*) from ouf_sem.discovery_incident where scope_subject=? and provider_id=?")
        .param(actor).param(provider).query(Long.class).single()).isEqualTo(pure?0L:1L);
    long charged=previous || repeated?2L:1L;
    assertThat(jobs.providerStatus(provider,true,actor)).containsEntry("cumulative_attempts",charged+(pure?1L:0L));
    assertThat(db.sql("select outcome from ouf_sem.discovery_attempt where request_id=? and provider_id=? and generation=?")
        .param(id).param(provider).param(token).query(String.class).single()).isEqualTo("DEFERRED");
  }

  // Historical closeDependency for a sibling that was never visited.
  private void deferHistorical(UUID id,String provider,long token){
    db.sql("""
        update ouf_sem.discovery_attempt set completed_at=clock_timestamp(),outcome='DEFERRED'
        where request_id=? and provider_id=? and generation=?
        """).param(id).param(provider).param(token).update();
    db.sql("""
        update ouf_sem.discovery_dependency set active_request=null,request_generation=null,busy_until=null
        where active_request=? and provider_id=? and generation=?
        """).param(id).param(provider).param(token).update();
  }

  private UUID legacyRequest(){
    return db.sql("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject)
        values(gen_random_uuid(),'PROPERTY','fixture','PENDING',?) returning request_id
        """).param(actor).query(UUID.class).single();
  }

  @ParameterizedTest @CsvSource({"false,false","false,true","true,false","true,true"})
  void legacyDrainExpiresOnlyARealReadFollowedByDeferred(boolean urgent,boolean realRead) throws Exception {
    install("32");
    UUID id=legacyRequest();
    long generation=claimHistorical(id);
    String provider="first";
    if(realRead){
      reserveHistorical(id,generation,provider,2);
      db.sql("update ouf_sem.discovery_dependency set busy_until=now() where active_request=?").param(id).update();
    }
    deferHistorical(id,provider,reserveHistorical(id,generation,provider,2));
    db.sql("select ouf_sem.pause_discovery_job(?,?,'BLOCKED','PROVIDER_UNKNOWN',null)")
        .param(id).param(generation).query().singleRow();
    db.sql("delete from ouf_sem.discovery_provider_owner where request_id=?").param(id).update();
    upgrade();
    var worker=new DiscoveryService(db,List.of(),parser,json,publicationTx);
    worker.initializeFrame();
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(0,30,'fixture')").query(Boolean.class).single()).isTrue();
    if(realRead){
      assertThat(worker.executeOne()).isZero();
      assertThat(db.sql("select state from ouf_sem.discovery_drain_status").query(String.class).single()).isEqualTo("DRAINING");
    }
    if(urgent){
      db.sql("update ouf_sem.discovery_frame set deadline=now()-interval '1 second'").update();
      assertThat(db.sql("select ouf_sem.authorize_discovery_return(0,'proof')").query(Boolean.class).single()).isTrue();
    }
    db.sql("update ouf_sem.discovery_dependency set budget_deadline=now()-interval '1 second'").update();
    // A restarted #85 runs these in separate transactions, even if its claim is denied.
    var before=db.sql("select * from ouf_sem.discovery_dependency").query().singleRow();
    db.sql("select ouf_sem.reconcile_discovery_slots()").query().singleRow();
    db.sql("select ouf_sem.expire_discovery_dependency()").query().singleRow();
    assertThat(db.sql("select request_id from ouf_sem.claim_discovery_owner_job(array[?]::text[],120,3600,128)")
        .param(provider).query(UUID.class).list()).isEmpty();
    assertThat(db.sql("select * from ouf_sem.discovery_dependency").query().singleRow()).isEqualTo(before);
    assertThat(db.sql("select count(*) from ouf_sem.discovery_incident").query(Long.class).single()).isZero();
    assertThat(worker.executeOne()).isZero();
    assertThat(db.sql("select state from ouf_sem.discovery_drain_status").query(String.class).single()).isEqualTo("DRAINED");
    if(!realRead){
      assertThat(db.sql("""
          select d.state,d.attempts,d.cumulative_attempts,d.budget_deadline,d.deferred_generation=d.generation as proven,
            a.outcome,a.code,a.incident_id from ouf_sem.discovery_dependency d
          join ouf_sem.discovery_attempt a using(scope_subject,provider_id,generation)
          """).query().singleRow()).containsEntry("state","RETRY_WAIT").containsEntry("proven",true)
          .containsEntry("attempts",1).containsEntry("cumulative_attempts",1L).containsEntry("budget_deadline",null)
          .containsEntry("outcome","DEFERRED").containsEntry("code",null).containsEntry("incident_id",null);
      assertThat(db.sql("select count(*) from ouf_sem.discovery_incident").query(Long.class).single()).isZero();
      return;
    }
    assertThat(db.sql("""
        select d.state,d.attempts,d.cumulative_attempts,i.state incident from ouf_sem.discovery_dependency d
        join ouf_sem.discovery_incident i using(incident_id)
        """).query().singleRow()).containsEntry("state","PAUSED_EXHAUSTED").containsEntry("incident","OPEN")
        .containsEntry("attempts",2).containsEntry("cumulative_attempts",2L);
  }

  private long claimHistorical(UUID id){
    var claim=db.sql("select request_id,worker_generation from ouf_sem.claim_discovery_owner_job(array[?]::text[])")
        .param("first").query().singleRow();
    assertThat(claim).containsEntry("request_id",id);
    return ((Number)claim.get("worker_generation")).longValue();
  }

  private long reserveHistorical(UUID id,long generation,String provider,int limit){
    assertThat(db.sql("select ouf_sem.bind_discovery_owner(?,?,?)").param(id).param(actor).param(provider)
        .query(Boolean.class).single()).isTrue();
    return db.sql("select (ouf_sem.reserve_owner_dependency(?,?,?,null,3600,?)->>'generation')::bigint")
        .param(id).param(generation).param(provider).param(limit).query(Long.class).single();
  }

  @ParameterizedTest @ValueSource(strings={"abandoned","competing","stale"})
  void historicalSlotExhaustionWithoutOwnerReleasesTheProvider(String mode){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,List.of(gateway.provider),json);
    UUID id=queueProperty(worker);
    long token=parkNational(worker,id);
    db.sql("""
        update ouf_sem.discovery_request set recovery_state='PAUSED_EXHAUSTED',
          budget_deadline=now()+interval '1 second',next_attempt_at=now()+interval '5 seconds'
        where request_id=?
        """).param(id).update();
    db.sql("delete from ouf_sem.discovery_provider_owner where request_id=?").param(id).update();
    if(mode.equals("competing")){
      UUID other=queueProperty(worker);
      db.sql("update ouf_sem.discovery_request set next_attempt_at=now()+interval '1 hour' where request_id=?")
          .param(other).update();
      db.sql("insert into ouf_sem.discovery_provider_owner values(?,?,?)").param(actor).param("first").param(other).update();
      assertThat(worker.executeOne()).isZero();
      assertThat(db.sql("select active_request from ouf_sem.discovery_dependency where scope_subject=?")
          .param(actor).query(UUID.class).single()).isEqualTo(id);
      assertThat(db.sql("delete from ouf_sem.discovery_provider_owner where request_id=?").param(other).update()).isOne();
    }else if(mode.equals("stale")){
      db.sql("update ouf_sem.discovery_attempt set request_generation=request_generation+1 where request_id=?").param(id).update();
      assertThat(worker.executeOne()).isZero();
      assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=? and completed_at is null")
          .param(id).query(Long.class).single()).isOne();
      db.sql("update ouf_sem.discovery_attempt set request_generation=request_generation-1 where request_id=?").param(id).update();
    }
    assertThat(worker.executeOne()).isZero();
    assertThat(db.sql("""
        select a.outcome,a.code,a.completed_at is not null as closed,d.active_request,d.request_generation,d.busy_until,d.cumulative_attempts
        from ouf_sem.discovery_attempt a join ouf_sem.discovery_dependency d using(scope_subject,provider_id,generation)
        where a.request_id=? and a.generation=?
        """).param(id).param(token).query().singleRow()).containsEntry("outcome","DEFERRED")
        .containsEntry("code","SEM_DISCOVERY_BUDGET_EXHAUSTED").containsEntry("active_request",null)
        .containsEntry("request_generation",null).containsEntry("busy_until",null).containsEntry("cumulative_attempts",1L)
        .containsEntry("closed",true);
    assertThat(jobs.status(id,actor)).containsEntry("recoveryState","PAUSED_EXHAUSTED");
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    UUID next=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(next,actor)).containsEntry("state","SUCCEEDED");
    gateway.verifySearches(1);
  }

  @Test void cancellationOfAParkedJobFencesTheWorkerAndLeavesTheProviderAvailable(){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    UUID id=queueProperty(worker);
    parkNational(worker,id);
    db.sql("""
        update ouf_sem.discovery_request set state='CANCELLED',recovery_state='CANCELLED',
          worker_generation=worker_generation+1,next_attempt_at=now()+interval '2 hours',budget_deadline=timestamp '1700-01-01'
        where request_id=?
        """).param(id).update();
    assertThat(worker.executeOne()).isZero();
    assertThat(db.sql("""
        select r.state,a.outcome,a.code,d.active_request,d.incident_id,d.budget_deadline
        from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
        join ouf_sem.discovery_dependency d using(scope_subject,provider_id,generation) where r.request_id=?
        """).param(id).query().singleRow()).containsEntry("state","CANCELLED").containsEntry("outcome","DEFERRED")
        .containsEntry("code","SEM_DISCOVERY_JOB_CANCELLED")
        .containsEntry("active_request",null).containsEntry("incident_id",null).containsEntry("budget_deadline",null);
    gateway.verifySearches(0);
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    UUID next=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(new DiscoveryJobService(db,worker,List.of(gateway.provider),json).status(next,actor))
        .containsEntry("state","SUCCEEDED").containsEntry("candidateCount",1L);
  }

  // Reproduce the durable V28 slot timeout without occupying a physical slot.
  private long parkNational(DiscoveryService worker,UUID request){
    return parkClaimed(request,DiscoveryFixtures.claim(db,publicationTx,worker,request,recovery));
  }

  private long parkClaimed(UUID request,long generation){
    String provider="first";
    assertThat(db.sql("select ouf_sem.bind_discovery_owner(?,?,?)").param(request).param(actor).param(provider)
        .query(Boolean.class).single()).isTrue();
    long token=db.sql("select (ouf_sem.reserve_owner_dependency(?,?,?,null)->>'generation')::bigint")
        .param(request).param(generation).param(provider).query(Long.class).single();
    db.sql("update ouf_sem.discovery_dependency set busy_until=null where active_request=?").param(request).update();
    db.sql("""
        update ouf_sem.discovery_request set state='PENDING',recovery_state='RETRY_WAIT',lease_until=null,
          last_error_code='SEM_DISCOVERY_PROVIDER_SLOT_BUSY',next_attempt_at=now() where request_id=?
        """).param(request).update();
    return token;
  }

  private void retryDue(UUID request){
    db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(request).update();
    db.sql("update ouf_sem.discovery_dependency set next_attempt_at=now(),retry_not_before=now() where scope_subject=? and provider_id=?")
        .param(actor).param("first").update();
  }

  @ParameterizedTest @ValueSource(strings={"changed","removed","corrupt","mirrorOnly"})
  void absentSnapshotCheckpointAcrossPolicyChanges(String change) throws Exception {
    var mirror=OntopiaMirrorProviderTest.provider(mirrorFixture.resolve("missing"),"0".repeat(64),NAMESPACE);
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.failFirstSearch(ProviderFailurePolicy.http(503,"60",Clock.systemUTC()));
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var worker=new DiscoveryService(db,List.of(mirror,gateway.provider),parser,json,publicationTx);
    UUID request=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    var jobs=new DiscoveryJobService(db,worker,List.of(mirror,gateway.provider),json);
    var waiting=jobs.status(request,actor);
    assertThat(waiting).containsEntry("state","PENDING").containsEntry("recoveryState","RETRY_WAIT");
    retryDue(request);
    var changed=OntopiaMirrorProviderTest.provider(mirrorFixture.resolve("missing"),"1".repeat(64),NAMESPACE);
    if(change.equals("corrupt"))
      db.sql("update ouf_sem.discovery_request set provider_policy=provider_policy || '{\"mirrorResidual\":null}'::jsonb where request_id=?")
          .param(request).update();
    List<SemanticDiscoveryProvider> configured=switch(change){
      case "changed" -> List.of(changed,gateway.provider);
      case "removed" -> List.of(mirror);
      default -> List.of(mirror,gateway.provider);
    };
    // A changed source policy must drain first, but a compatible build can resume the same 503 checkpoint.
    var policy=change.equals("mirrorOnly")?DiscoverySourcePolicy.MIRROR_ONLY:DiscoverySourcePolicy.MIRROR_THEN_LIVE;
    var restarted=new DiscoveryService(db,configured,parser,json,publicationTx,release,policy);
    if(!change.equals("corrupt")){
      denied(restarted,request);
      gateway.verifySearches(1);
      var compatible=new DiscoveryService(db,List.of(mirror,gateway.provider),parser,json,publicationTx,release);
      assertThat(compatible.executeOne()).isOne();
      assertThat(jobs.status(request,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",2)
          .containsEntry("budgetDeadline",waiting.get("budgetDeadline")).containsEntry("sourceProviderIds",List.of("first"));
      assertThat(jobs.candidates(request,actor)).singleElement().satisfies(candidate ->
          assertThat(candidate).containsEntry("provider_id","first").containsEntry("canonical_uri",VALID));
      gateway.verifySearches(2);
      gateway.verifyFetches(VALID,1);
      return;
    }
    assertThat(restarted.executeOne()).isOne();
    String expected="SEM_DISCOVERY_STATE_INVALID";
    assertThat(jobs.status(request,actor)).containsEntry("recoveryState","BLOCKED").containsEntry("errorCode",expected)
        .containsEntry("allowedActions",List.of(it.comune.trieste.ouf.semantic.application.WorkflowAction.NONE));
    assertThat(jobs.candidates(request,actor)).isEmpty();
    gateway.verifySearches(1);
  }

  @Test void onlyAnAbsentReleaseRoutesToTheNationalProvider() throws Exception {
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var absent=OntopiaMirrorProviderTest.provider(mirrorFixture.resolve("missing"),"0".repeat(64),NAMESPACE);
    List<SemanticDiscoveryProvider> configured=List.of(absent,gateway.provider);
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,configured,json);
    UUID request=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(request,actor)).containsEntry("sourceProviderIds",List.of("first"));
    gateway.verifySearches(1);

    var directory=mirrorFixture.resolve("snapshot");
    OntopiaSnapshotBuilder.write(OntopiaMirrorProviderTest.fixture(),directory);
    var rejected=OntopiaMirrorProviderTest.provider(directory,"0".repeat(64),NAMESPACE);
    var invalid=new DiscoveryService(db,List.of(rejected,gateway.provider),parser,json,publicationTx);
    assertThatThrownBy(()->queueProperty(invalid)).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    handoff(worker,invalid);
    UUID second=queueProperty(invalid);
    assertThat(invalid.executeOne()).isOne();
    assertThat(jobs.status(second,actor)).containsEntry("recoveryState","BLOCKED");
    gateway.verifySearches(1);
  }

  @ParameterizedTest
  @ValueSource(booleans={false,true})
  void competingResidualKeepsItsOnlyAttemptUntilTheNationalOwnerReleases(boolean crashBeforeParking) throws Exception {
    var directory=mirrorFixture.resolve("snapshot");
    OntopiaSnapshotBuilder.write(OntopiaMirrorProviderTest.fixture(),directory);
    var mirror=OntopiaMirrorProviderTest.provider(directory,OntopiaMirrorProviderTest.manifestPin(directory),NAMESPACE);
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var entered=new CountDownLatch(1);
    var releaseSearch=new CountDownLatch(1);
    gateway.beforeFirstSearch(()->{
      entered.countDown();
      try{
        assertThat(releaseSearch.await(30,TimeUnit.SECONDS)).isTrue();
      }catch(InterruptedException stopped){
        Thread.currentThread().interrupt();
        throw new AssertionError(stopped);
      }
    });
    List<SemanticDiscoveryProvider> configured=List.of(mirror,gateway.provider);
    var oneAttempt=new DiscoveryRecoveryPolicy(recovery.budget(),1,recovery.backoffSteps(),recovery.backoffCap(),
        0,recovery.workerLease(),Duration.ofSeconds(5));
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity,
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,oneAttempt);
    var jobs=new DiscoveryJobService(db,worker,configured,json);
    UUID first=queueProperty(worker);
    try(var executor=Executors.newSingleThreadExecutor()){
      var firstRun=executor.submit(worker::executeOne);
      UUID second;
      try{
        assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
        second=queueProperty(worker);
        if(crashBeforeParking){
          var stopped=new AssertionError("fixture process stopped after the mirror checkpoint");
          var stoppedTx=spy(publicationTx);
          doAnswer(call->{
            Object result=call.callRealMethod();
            if(db.sql("""
                select jsonb_exists(provider_policy,'mirrorResidual') from ouf_sem.discovery_request where request_id=?
                """).param(second).query(Boolean.class).single())throw stopped;
            return result;
          }).when(stoppedTx).execute(any());
          var stoppedWorker=new DiscoveryService(db,configured,parser,json,stoppedTx,release,capacity,
              DiscoverySourcePolicy.MIRROR_THEN_LIVE,oneAttempt);
          assertThatThrownBy(stoppedWorker::executeOne).isSameAs(stopped);
          assertThat(jobs.status(second,actor)).containsEntry("state","RUNNING").containsEntry("attemptCount",0);
          assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=? and provider_id=?")
              .param(second).param("first").query(Long.class).single()).isZero();
          gateway.verifySearches(1);
          db.sql("update ouf_sem.discovery_request set lease_until=clock_timestamp()-interval '1 second' where request_id=?")
              .param(second).update();
        }
        assertThat(worker.executeOne()).isOne();
        assertThat(jobs.status(second,actor)).containsEntry("attemptCount",0).containsEntry("recoveryState","RETRY_WAIT");
        var parked=db.sql("""
            select budget_deadline, next_attempt_at>clock_timestamp() and
              next_attempt_at<clock_timestamp()+interval '6 seconds' as bounded_wait
            from ouf_sem.discovery_request where request_id=?
            """).param(second).query().singleRow();
        assertThat(parked).containsEntry("bounded_wait",true);
        db.sql("update ouf_sem.discovery_request set next_attempt_at=clock_timestamp() where request_id=?")
            .param(second).update();
        // Once the checkpoint is durable the national owner is known before claim.
        assertThat(worker.executeOne()).isZero();
        assertThat(jobs.status(second,actor)).containsEntry("attemptCount",0).containsEntry("recoveryState","RETRY_WAIT");
        assertThat(db.sql("select budget_deadline from ouf_sem.discovery_request where request_id=?")
            .param(second).query().singleRow()).containsEntry("budget_deadline",parked.get("budget_deadline"));
        gateway.verifySearches(1);
        gateway.verifyFetches(VALID,0);
      }finally{
        releaseSearch.countDown();
      }
      assertThat(firstRun.get(10,TimeUnit.SECONDS)).isOne();
      assertThat(jobs.status(first,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",1);
      db.sql("update ouf_sem.discovery_request set next_attempt_at=clock_timestamp() where request_id=?")
          .param(second).update();
      assertThat(worker.executeOne()).isOne();
      assertThat(jobs.status(second,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",1)
          .containsEntry("sourceProviderIds",List.of(OntopiaMirrorProvider.ID,"first"));
      assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=? and provider_id=?")
          .param(second).param(OntopiaMirrorProvider.ID).query(Long.class).single()).isOne();
      gateway.verifySearches(2);
      gateway.verifyFetches(VALID,2);
    }
  }

  @Test void nationalRdfDenialAfterLocalAbstentionIsReportedInTheCandidatePage() throws Exception {
    var directory=mirrorFixture.resolve("snapshot");
    OntopiaSnapshotBuilder.write(OntopiaMirrorProviderTest.fixture(),directory);
    var mirror=OntopiaMirrorProviderTest.provider(directory,OntopiaMirrorProviderTest.manifestPin(directory),NAMESPACE);
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.reject(VALID,"PROVIDER_HTTP_404");
    List<SemanticDiscoveryProvider> configured=List.of(mirror,gateway.provider);
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,configured,json);
    UUID request=queueProperty(worker);

    assertThat(worker.executeOne()).isOne();
    var status=jobs.status(request,actor);
    assertThat(status).containsEntry("state","SUCCEEDED").containsEntry("candidateCount",0L)
        .containsEntry("sourceProviderIds",List.of(OntopiaMirrorProvider.ID,"first"));
    var diagnostics=json.valueToTree(status.get("searchDiagnostics"));
    assertThat(diagnostics.path(OntopiaMirrorProvider.ID).path("code").asText()).isEqualTo("NO_CREDIBLE_CANDIDATE");
    assertThat(diagnostics.path("first").path("code").asText()).isEqualTo("CANDIDATE_FETCH_DENIED");
    var page=jobs.candidatePage(request,actor,5,true,null);
    assertThat(page.candidates()).isEmpty();
    assertThat(page.reasonCode()).isEqualTo("CANDIDATE_FETCH_DENIED");
    gateway.verifySearches(1);
    gateway.verifyFetches(VALID,1);
  }

  @ParameterizedTest
  @CsvSource({"400", "403"})
  void blockedNationalDoesNotFallBackAndExplicitMirrorOnlyDoesNotCallNational(int status) throws Exception {
    var directory=mirrorFixture.resolve("snapshot");
    OntopiaSnapshotBuilder.write(OntopiaMirrorProviderTest.fixture(),directory);
    var mirror=OntopiaMirrorProviderTest.provider(directory,OntopiaMirrorProviderTest.manifestPin(directory),NAMESPACE);
    var nationalCalls=new AtomicInteger();
    var national=new SemanticDiscoveryProvider(){
      public String providerId(){return "first";}
      public List<Candidate> search(Query query){
        nationalCalls.incrementAndGet();
        var decision=ProviderFailurePolicy.http(status,"35",Clock.systemUTC());
        assertThat(decision.kind()).isEqualTo(ProviderFailurePolicy.Kind.BLOCKED);
        assertThat(decision.retryAfter()).isEqualTo(Duration.ZERO);
        throw new BoundedGatewayClient.ProviderFailure(decision);
      }
    };
    List<SemanticDiscoveryProvider> configured=List.of(national,mirror);
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,configured,json);
    UUID blocked=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(blocked,actor)).containsEntry("recoveryState","BLOCKED").doesNotContainKey("sourceProviderIds");

    var mirrorOnly=new DiscoveryService(db,configured,parser,json,publicationTx,null,DiscoverySourcePolicy.MIRROR_ONLY);
    assertThatThrownBy(()->queueAddress(mirrorOnly)).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    handoff(worker,mirrorOnly);
    UUID request=queueAddress(mirrorOnly);
    assertThat(mirrorOnly.executeOne()).isOne();
    assertThat(jobs.status(request,actor)).containsEntry("sourceProviderIds",List.of(OntopiaMirrorProvider.ID));
    assertThat(nationalCalls).hasValue(1);
  }

  private UUID queueAddress(DiscoveryService worker){
    UUID request=worker.request("PROPERTY","indirizzo",List.of("it"),actor,CatalogFixture.terms("indirizzo"));
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1900-01-01' where request_id=?")
        .param(request).update();
    return request;
  }

  @Test void publishesLocalExclusionsEvenWhenThereAreNoCandidates(){
    var gateway=new LiveCatalogFetchFixture(1,DENIED,DENIED);
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,List.of(gateway.provider),json);
    UUID request=queueProperty(worker);
    db.sql("update ouf_sem.discovery_request set provider_policy=provider_policy || '{\"fixture\":true}' where request_id=?")
        .param(request).update();
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(request,actor)).containsEntry("state","SUCCEEDED").containsEntry("candidateCount",0L)
        .containsEntry("excludedCandidates",Map.of("CANDIDATE_FETCH_DENIED",0,"CANDIDATE_RDF_INVALID",0,
            "CANDIDATE_RDF_BOUND",0,"CANDIDATE_NAMESPACE_EXCLUDED",1));
    assertThat(db.sql("select provider_policy->>'fixture' from ouf_sem.discovery_request where request_id=?")
        .param(request).query(String.class).single()).isEqualTo("true");
    assertThat(db.sql("""
        select (provider_policy->'excludedNamespaces'->>'https://w3id.org/italia/env/onto/place/')::integer
        from ouf_sem.discovery_request where request_id=?
        """).param(request).query(Integer.class).single()).isOne();
    gateway.verifyFetches(DENIED,0);
  }

  @ParameterizedTest
  @CsvSource({
      "429,35,SEM_DISCOVERY_RATE_LIMITED,35",
      "429,'Mon, 23 Nov 2026 12:00:35 GMT',SEM_DISCOVERY_RATE_LIMITED,35",
      "429,1,SEM_DISCOVERY_RATE_LIMITED,5",
      "429,,SEM_DISCOVERY_RATE_LIMITED,5",
      "425,,SEM_DISCOVERY_PROVIDER_FAILED,5",
      "506,35,SEM_DISCOVERY_PROVIDER_FAILED,35",
      "511,35,SEM_DISCOVERY_PROVIDER_FAILED,35",
      "503,,SEM_DISCOVERY_PROVIDER_FAILED,5",
      "timeout,,SEM_DISCOVERY_PROVIDER_FAILED,5"
  })
  void statusAndDurableRetryReflectChannelResponse(String status,String header,String publicCode,int minimum){
    var clock=Clock.fixed(Instant.parse("2026-11-23T12:00:00.250Z"),ZoneOffset.UTC);
    var decision="timeout".equals(status)
        ?ProviderFailurePolicy.exception(new java.net.http.HttpTimeoutException("fixture"))
        :ProviderFailurePolicy.http(Integer.parseInt(status),header,clock);
    var provider=new SemanticDiscoveryProvider(){
      public String providerId(){return "TEST";}
      public List<Candidate> search(Query query){throw new BoundedGatewayClient.ProviderFailure(decision);}
    };
    var worker=new DiscoveryService(db,List.of(provider),parser,json,publicationTx);
    var jobs=new DiscoveryJobService(db,worker,List.of(provider),json);
    UUID request=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(request,actor)).containsEntry("state","PENDING")
        .containsEntry("recoveryState","RETRY_WAIT").containsEntry("errorCode",publicCode);
    assertThat(db.sql("""
        select r.next_attempt_at=d.next_attempt_at
          and r.next_attempt_at>=a.started_at+make_interval(secs=>:minimum)
        from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
        join ouf_sem.discovery_dependency d on d.scope_subject=a.scope_subject and d.provider_id=a.provider_id
        where r.request_id=:r
        """).param("minimum",minimum).param("r",request).query(Boolean.class).single()).isTrue();
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void emptySearchPublishesWithoutSpendingOrResolvingRdfIncident(boolean legacy){
    var outage=new LiveCatalogFetchFixture(1,VALID);
    outage.reject(VALID,"PROVIDER_HTTP_503");
    // Leave one attempt for the route probe. Ordinary searches cannot use exhausted budgets.
    var two=new DiscoveryRecoveryPolicy(recovery.budget(),2,recovery.backoffSteps(),recovery.backoffCap(),
        0,recovery.workerLease(),recovery.slotRetry());
    java.util.function.Function<LiveCatalogFetchFixture,DiscoveryService> worker=g->new DiscoveryService(db,
        List.of(g.provider),parser,json,publicationTx,release,capacity,DiscoverySourcePolicy.MIRROR_THEN_LIVE,two);
    var first=worker.apply(outage);
    queueProperty(first);
    assertThat(first.executeOne()).isOne();
    db.sql("""
        update ouf_sem.discovery_incident set first_seen_at=first_seen_at-interval '2 hours',
          last_seen_at=last_seen_at-interval '2 hours',failed_route=case when ? then null else failed_route end
        where scope_subject=?
        """).param(legacy).param(actor).update();
    db.sql("update ouf_sem.discovery_dependency set next_attempt_at=now(),retry_not_before=now() where scope_subject=?")
        .param(actor).update();
    db.sql("update ouf_sem.discovery_request set state='CANCELLED',recovery_state='CANCELLED' where created_by_subject=?")
        .param(actor).update();
    var empty=new LiveCatalogFetchFixture(1);
    var next=worker.apply(empty);
    for(int i=0;i<2;i++){
      var id=queueProperty(next);
      assertThat(next.executeOne()).isOne();
      assertThat(db.sql("select state from ouf_sem.discovery_request where request_id=?")
          .param(id).query(String.class).single()).isEqualTo("SUCCEEDED");
      assertThat(db.sql("""
          select i.state='OPEN' and i.attempts=1 and d.cumulative_attempts=1
            and d.busy_until is null and d.active_request is null
          from ouf_sem.discovery_dependency d join ouf_sem.discovery_incident i using(incident_id)
          where d.scope_subject=?
          """).param(actor).query(Boolean.class).single()).isTrue();
    }
    empty.verifySearches(2);
    assertThat(first.executeOne()).isZero();
    outage.verifySearches(legacy?2:1);
    outage.verifyFetches(VALID,2);
    // The predecessor admits and an operator can resume only this suspended state.
    assertThat(db.sql("""
        select d.state='PAUSED_EXHAUSTED' and ouf_sem.discovery_operator_recoverable(d.state,i.code)
        from ouf_sem.discovery_dependency d join ouf_sem.discovery_incident i using(incident_id)
        where d.scope_subject=?
        """).param(actor).query(Boolean.class).single()).isTrue();
    if(!legacy){
      assertThat(first.executeOne()).isZero();
      outage.verifyFetches(VALID,2);
      db.sql("update ouf_sem.discovery_incident set last_seen_at=now()-interval '1 hour' where scope_subject=?")
          .param(actor).update();
      var restored=new LiveCatalogFetchFixture(1,VALID);
      restored.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
      var recovered=worker.apply(restored);
      queueProperty(recovered);
      assertThat(recovered.executeOne()).isOne();
      assertThat(db.sql("select state from ouf_sem.discovery_incident where scope_subject=?")
          .param(actor).query(String.class).single()).isEqualTo("RESOLVED");
    }
  }

  @Test void freshJobWaitsForProofAndOriginalResumes(){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.failFirstSearch(ProviderFailurePolicy.http(503,null,Clock.systemUTC()));
    gateway.describe(VALID,"<"+VALID+"> a <urn:property> .");
    var once=new DiscoveryRecoveryPolicy(recovery.budget(),1,recovery.backoffSteps(),recovery.backoffCap(),
        0,recovery.workerLease(),recovery.slotRetry());
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx,release,capacity,
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,once);
    var jobs=new DiscoveryJobService(db,worker,List.of(gateway.provider),json);
    var original=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    var next=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(next,actor)).containsEntry("recoveryState","RETRY_WAIT").containsEntry("attemptCount",0);
    gateway.verifySearches(1);
    db.sql("update ouf_sem.discovery_incident set last_seen_at=now()-interval '2 hours' where scope_subject=?")
        .param(actor).update();
    db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(next).update();
    assertThat(worker.executeOne()).isOne();
    gateway.verifySearches(3);
    assertThat(jobs.status(next,actor)).containsEntry("state","SUCCEEDED");
    assertThat(jobs.status(original,actor)).containsEntry("recoveryState","RETRY_WAIT").containsEntry("attemptCount",1);
    db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(original).update();
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(original,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",2);
  }

  @Test void persistentRdfOutageSurvivesRestartAndIdleProbe(){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.reject(VALID,"PROVIDER_HTTP_503");
    var once=new DiscoveryRecoveryPolicy(recovery.budget(),1,recovery.backoffSteps(),recovery.backoffCap(),
        0,recovery.workerLease(),recovery.slotRetry());
    java.util.function.Supplier<DiscoveryService> restart=()->new DiscoveryService(db,List.of(gateway.provider),
        parser,json,publicationTx,release,capacity,DiscoverySourcePolicy.MIRROR_THEN_LIVE,once);
    var worker=restart.get();
    queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    String incident="select state,failed_route from ouf_sem.discovery_incident where scope_subject=?";
    assertThat(db.sql(incident).param(actor).query().singleRow())
        .containsEntry("state","OPEN").containsEntry("failed_route","fetch");
    db.sql("""
        update ouf_sem.discovery_incident set first_seen_at=first_seen_at-interval '2 hours',
          last_seen_at=last_seen_at-interval '2 hours' where scope_subject=?
        """).param(actor).update();
    db.sql("update ouf_sem.discovery_dependency set retry_not_before=now() where scope_subject=?").param(actor).update();
    assertThat(restart.get().executeOne()).isZero();
    assertThat(db.sql(incident).param(actor).query().singleRow())
        .containsEntry("state","OPEN").containsEntry("failed_route","fetch");
    gateway.verifySearches(1);
    gateway.verifyFetches(VALID,2);
    assertThat(restart.get().executeOne()).isZero();
    gateway.verifyFetches(VALID,2);
    db.sql("update ouf_sem.discovery_incident set last_seen_at=now()-interval '2 hours' where scope_subject=?")
        .param(actor).update();
    db.sql("update ouf_sem.discovery_dependency set retry_not_before=now()+interval '1 hour' where scope_subject=?")
        .param(actor).update();
    assertThat(restart.get().executeOne()).isZero();
    gateway.verifyFetches(VALID,2);
    db.sql("update ouf_sem.discovery_dependency set retry_not_before=now() where scope_subject=?").param(actor).update();
    var restored=new LiveCatalogFetchFixture(1,VALID);
    restored.describe(VALID,"<"+VALID+"> a <urn:property> .");
    var recovered=new DiscoveryService(db,List.of(restored.provider),parser,json,publicationTx,release,capacity,
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,once);
    assertThat(recovered.executeOne()).isZero();
    restored.verifySearches(0);
    restored.verifyFetches(VALID,1);
    assertThat(db.sql(incident).param(actor).query().singleRow()).containsEntry("state","RESOLVED");
    assertThat(db.sql("""
        select state='HEALTHY' and cumulative_attempts=3 and incident_id is null
        from ouf_sem.discovery_dependency where scope_subject=?
        """).param(actor).query(Boolean.class).single()).isTrue();
    var next=queueProperty(recovered);
    assertThat(recovered.executeOne()).isOne();
    assertThat(db.sql("select state from ouf_sem.discovery_request where request_id=?")
        .param(next).query(String.class).single()).isEqualTo("SUCCEEDED");
  }

  @ParameterizedTest @ValueSource(strings={"search","fetch","ontology","blocked"})
  void tlsRecoverySurvivesRestartAndKeepsBudget(String phase){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    String ontology=NAMESPACE;
    String rdf="<"+VALID+"> <http://www.w3.org/2000/01/rdf-schema#isDefinedBy> <"+ontology+"> .";
    var expired=new javax.net.ssl.SSLHandshakeException("fixture");
    expired.initCause(new java.security.cert.CertificateExpiredException());
    var failure=ProviderFailurePolicy.exception(expired);
    switch(phase){
      case "search" -> gateway.failFirstSearch(failure);
      case "fetch" -> gateway.reject(VALID,failure.code());
      case "ontology" -> {
        gateway.describe(VALID,rdf);
        gateway.reject(ontology,failure.code());
      }
      case "blocked" -> gateway.failFirstSearch(new ProviderFailurePolicy.Decision(
          ProviderFailurePolicy.Kind.BLOCKED,"PROVIDER_TLS_UNPROVEN",Duration.ZERO));
    }
    java.util.function.Function<LiveCatalogFetchFixture,DiscoveryService> worker=g->
        new DiscoveryService(db,List.of(g.provider),parser,json,publicationTx);
    var first=worker.apply(gateway);
    var jobs=new DiscoveryJobService(db,first,List.of(gateway.provider),json);
    UUID id=queueProperty(first);
    assertThat(first.executeOne()).isOne();
    var deadline=jobs.status(id,actor).get("budgetDeadline");
    if(phase.equals("blocked"))assertThat(jobs.status(id,actor)).containsEntry("recoveryState","BLOCKED");
    var interrupted=new LiveCatalogFetchFixture(1,VALID);
    interrupted.failFirstSearch(ProviderFailurePolicy.exception(new javax.net.ssl.SSLHandshakeException("fixture")));
    var restarted=worker.apply(interrupted);
    assertThat(restarted.executeOne()).isZero();
    interrupted.verifySearches(0);
    for(int attempt=1;attempt<=2;attempt++){
      var waiting=jobs.status(id,actor);
      assertThat(waiting).containsEntry("state","PENDING").containsEntry("recoveryState","RETRY_WAIT")
          .containsEntry("errorCode","SEM_DISCOVERY_DEPENDENCY_PAUSED")
          .containsEntry("attemptCount",attempt).containsEntry("budgetDeadline",deadline)
          .containsEntry("allowedActions",List.of(it.comune.trieste.ouf.semantic.application.WorkflowAction.POLL_DISCOVERY))
          .containsKeys("pollAfterSeconds","nextAttemptAt");
      assertThat(waiting.get("errorMessage").toString()).contains("in attesa");
      assertThat(db.sql("""
          select r.next_attempt_at>=a.started_at+make_interval(secs=>?)
          from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
          where r.request_id=? order by a.generation desc limit 1
          """).param(attempt==1?5:15).param(id).query(Boolean.class).single()).isTrue();
      db.sql("update ouf_sem.discovery_dependency set next_attempt_at=now(),retry_not_before=now() where scope_subject=?")
          .param(actor).update();
      db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(id).update();
      if(attempt==1)assertThat(restarted.executeOne()).isOne();
    }
    var renewed=new LiveCatalogFetchFixture(1,VALID);
    renewed.describe(VALID,rdf);
    renewed.describe(ontology,"<"+ontology+"> <http://www.w3.org/2000/01/rdf-schema#label> \"CLV\" .");
    assertThat(worker.apply(renewed).executeOne()).isOne();
    assertThat(jobs.status(id,actor)).containsEntry("state","SUCCEEDED").containsEntry("attemptCount",3);
    renewed.verifyFetches(ontology,1);
  }

  @ParameterizedTest @ValueSource(strings={"PROVIDER_HTTP_400","PROVIDER_HTTP_403","PROVIDER_CERTIFICATE_REVOKED"})
  void refusalIsNeverRequeuedByTlsRecovery(String code){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.rejectSearch(code);
    var first=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    UUID id=queueProperty(first);
    assertThat(first.executeOne()).isOne();
    var fresh=new LiveCatalogFetchFixture(1,VALID);
    var restarted=new DiscoveryService(db,List.of(fresh.provider),parser,json,publicationTx);
    assertThat(restarted.executeOne()).isZero();
    fresh.verifySearches(0);
    assertThat(new DiscoveryJobService(db,restarted,List.of(fresh.provider),json).status(id,actor))
        .containsEntry("state","FAILED").containsEntry("recoveryState","BLOCKED")
        .containsEntry("nextAttemptAt",null).doesNotContainKey("pollAfterSeconds");
  }

  @Test void retryAfterBeyondBudgetSchedulesTheSameRequest(){
    var calls=new AtomicInteger();
    var provider=new SemanticDiscoveryProvider(){
      public String providerId(){return "TEST";}
      public List<Candidate> search(Query query){
        calls.incrementAndGet();
        throw new BoundedGatewayClient.ProviderFailure(ProviderFailurePolicy.http(429,"93600",Clock.systemUTC()));
      }
    };
    var worker=new DiscoveryService(db,List.of(provider),parser,json,publicationTx);
    UUID request=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    var jobs=new DiscoveryJobService(db,worker,List.of(provider),json);
    assertThat(jobs.status(request,actor)).containsEntry("state","PENDING")
        .containsEntry("recoveryState","RETRY_WAIT").containsEntry("errorCode","SEM_DISCOVERY_RATE_LIMITED")
        .containsKey("pollAfterSeconds");
    assertThat(db.sql("""
        select d.state='PAUSED_EXHAUSTED' and d.next_attempt_at is null and d.retry_not_before>d.budget_deadline
        from ouf_sem.discovery_dependency d where d.scope_subject=?
        """).param(actor).query(Boolean.class).single()).isTrue();
    assertThat(worker.executeOne()).isZero();
    assertThat(calls).hasValue(1);
  }

  @Test void exhaustedTemporaryStatusesRemainEligibleForGovernedRecovery() {
    upgrade();
    assertThat(db.sql("""
        select bool_and(ouf_sem.discovery_operator_recoverable('PAUSED_EXHAUSTED','PROVIDER_HTTP_' || n))
        from generate_series(400,599) n where n in (408,425,429) or n>=500
        """).query(Boolean.class).single()).isTrue();
  }

  @Test void malformedRetryAfterKeepsThe429VisibleAndResumes(){
    var decision=ProviderFailurePolicy.http(429,"invalid",Clock.fixed(Instant.EPOCH,ZoneOffset.UTC));
    assertThat(decision.kind()).isEqualTo(ProviderFailurePolicy.Kind.TRANSIENT);
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.failFirstSearch(decision);
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx);
    UUID request=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    var jobs=new DiscoveryJobService(db,worker,List.of(gateway.provider),json);
    assertThat(jobs.status(request,actor)).containsEntry("recoveryState","RETRY_WAIT")
        .containsEntry("errorCode","SEM_DISCOVERY_RATE_LIMITED").containsKey("pollAfterSeconds");
    retryDue(request);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(request,actor)).containsEntry("state","SUCCEEDED");
    gateway.verifySearches(2);
  }

  @Test void governedRecoveryResolvesConfigurationIncidentAndPropertyDiscoverySucceeds() throws Exception {
    // Reproduce the 1.0.2 adapter outcome at the provider boundary.
    var legacyProvider=new SemanticDiscoveryProvider(){
      public String providerId(){return "first";}
      public List<Candidate> search(Query query){throw new BoundedGatewayClient.ProviderFailure("PROVIDER_HTTP_400");}
    };
    var oldBuild=new Properties();
    oldBuild.setProperty("version","1.0.2");
    var old=new DiscoveryService(db,List.of(legacyProvider),parser,json,publicationTx,new BuildProperties(oldBuild));
    UUID failed=queueProperty(old);
    assertThat(old.executeOne()).isOne();
    assertThat(db.sql("select state,last_error_code from ouf_sem.discovery_request where request_id=?")
        .param(failed).query().singleRow()).containsEntry("state","FAILED").containsEntry("last_error_code","PROVIDER_REQUEST_REJECTED");
    UUID incident=db.sql("""
        select incident_id from ouf_sem.discovery_incident where scope_subject=? and provider_id='first'
          and state='OPEN' and code='PROVIDER_REQUEST_REJECTED' and opened_worker_version='1.0.2'
        """).param(actor).query(UUID.class).single();

    var gateway=new LiveCatalogFetchFixture(2,DENIED,REMOTE_DENIAL,VALID);
    gateway.reject(REMOTE_DENIAL,"PROVIDER_HTTP_400");
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var worker=new DiscoveryService(db,List.of(gateway.provider),parser,json,publicationTx,release);
    var jobs=new DiscoveryJobService(db,worker,List.of(gateway.provider),json);
    assertThatThrownBy(()->queueProperty(worker)).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    handoff(old,worker);
    UUID stillBlocked=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(stillBlocked,actor)).containsEntry("errorCode","SEM_DISCOVERY_PROVIDER_CONFIGURATION_REQUIRED");
    long generation=db.sql("select generation from ouf_sem.discovery_dependency where incident_id=?")
        .param(incident).query(Long.class).single();
    var operations=new DiscoveryOperations(db,worker);
    var receipt=publicationTx.execute(status->operations.resume(incident,generation,
        "operator","tenant","fixture","decision","Adapter repaired"));
    assertThat(receipt.sessionId()).isNotNull();
    for(boolean recovering:List.of(true,false)){
      UUID request=queueProperty(worker);
      assertThat(worker.executeOne()).isOne();
      assertThat(jobs.status(request,actor)).containsEntry("state","SUCCEEDED").containsEntry("candidateCount",1L)
          .containsEntry("excludedCandidates",Map.of("CANDIDATE_FETCH_DENIED",1,"CANDIDATE_NAMESPACE_EXCLUDED",1,"CANDIDATE_RDF_INVALID",0,"CANDIDATE_RDF_BOUND",0))
          .doesNotContainKey("errorCode");
      assertThat(worker.candidates(request)).singleElement().satisfies(row->
          assertThat(row).containsEntry("canonical_uri",VALID).containsEntry("artifact_type","PROPERTY"));
      assertThat(db.sql("select outcome,version_probe,worker_version,incident_id from ouf_sem.discovery_attempt where request_id=?")
          .param(request).query().singleRow()).containsEntry("outcome","SUCCESS").containsEntry("version_probe",false)
          .containsEntry("worker_version",release.getVersion()).containsEntry("incident_id",recovering?incident:null);
      assertThat(jobs.providerStatus("first",true,actor)).containsEntry("recoveryState","HEALTHY");
      assertThat(db.sql("select state from ouf_sem.discovery_incident where scope_subject=? and provider_id='first'")
          .param(actor).query(String.class).list()).containsExactly("RESOLVED");
    }
  }

  private UUID queueProperty(DiscoveryService worker){
    UUID id=worker.request("PROPERTY","latitudine",List.of("it"),actor,CatalogFixture.terms("latitudine"));
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1800-01-01' where request_id=?")
        .param(id).update();
    return id;
  }

  private LiveCatalogProvider provider(String uri) {
    Duration timeout = Duration.ofSeconds(2);
    var cfg = CatalogFixture.config( BASE, "/search", "/fetch", timeout, timeout,
        8192, 1,List.of("https://w3id.org/italia/onto/"));
    var transport = mock(BoundedGatewayClient.class);
    String bindings = """
        {"results":{"bindings":[{"resource":{"value":"%s"},"label":{"value":"City","xml:lang":"en"}}]}}
        """.formatted(uri);
    when(transport.postForm(eq(BASE), eq(BASE.resolve("/search")), anyString(), eq(timeout),
        eq(8192), anySet(),any())).thenReturn(new BoundedGatewayClient.Response(
            bindings.getBytes(UTF_8), "application/sparql-results+json"));
    URI fetch = BASE.resolve("/fetch?uri=" + URLEncoder.encode(uri, UTF_8));
    String rdf = "<" + uri + "> a <http://www.w3.org/2002/07/owl#Class> .";
    when(transport.get(eq(BASE), eq(fetch), eq(timeout), eq(8192), anySet(),any(),anyString()))
        .thenReturn(new BoundedGatewayClient.Response(rdf.getBytes(UTF_8), "text/turtle"));
    // Both mocked calls take zero time against the shared catalog deadline.
    return new LiveCatalogProvider(cfg, transport, json, Clock.fixed(Instant.now(), ZoneOffset.UTC));
  }

  @Test void documentedInventoryShowsOnlyOperationalColumns() throws Exception {
    var service = new DiscoveryService(db, List.of(provider(NAMESPACE + "City")), parser, json,publicationTx);
    UUID request = service.request("CLASS", "teatro", List.of("it"), actor,CatalogFixture.terms("teatro"));
    String sql = java.nio.file.Files.readString(java.nio.file.Path.of("docs/installation/discovery-queue.sql"));
    var rows = db.sql(sql).query().listOfRows().stream()
        .filter(row -> request.equals(row.get("request_id"))).toList();
    assertThat(rows).singleElement().satisfies(row -> {
      assertThat(row).containsOnlyKeys("owner_scope", "request_id", "state", "recovery_state",
          "attempt_count", "worker_generation", "lease_until", "next_attempt_at",
          "budget_started_at", "budget_deadline");
      assertThat(row).containsEntry("owner_scope", actor).containsEntry("state", "PENDING")
          .containsEntry("recovery_state", "ACTIVE").containsEntry("attempt_count", 0)
          .containsEntry("worker_generation", 0L);
    });
  }

  @Test void restartAfterFetchPublishesOnlyTheRecoveredLiveCatalogCandidate() {
    // Error models abrupt process loss outside the service's provider-failure handler.
    var stopped = new AssertionError("fixture process stopped after fetch");
    var interruptedParser = mock(SafeRdfParser.class);
    when(interruptedParser.parse(any(byte[].class), eq("text/turtle"))).thenThrow(stopped);
    var first = new DiscoveryService(db, List.of(provider(NAMESPACE + "Province")), interruptedParser, json,publicationTx);
    UUID id = first.request("CLASS", "city", List.of("it"), actor,CatalogFixture.terms("city"));
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1800-01-01' where request_id=?")
        .param(id).update();
    assertThatThrownBy(first::executeOne).isSameAs(stopped);
    assertThat(first.candidates(id)).isEmpty();
    assertThat(db.sql("select state, worker_generation from ouf_sem.discovery_request where request_id=?")
        .param(id).query().singleRow()).containsEntry("state", "RUNNING").containsEntry("worker_generation", 1L);

    db.sql("update ouf_sem.discovery_request set lease_until=clock_timestamp()-interval '1 second' where request_id=?")
        .param(id).update();
    db.sql("update ouf_sem.discovery_dependency set busy_until=clock_timestamp()-interval '1 second' where active_request=?")
        .param(id).update();
    var successor = new DiscoveryService(db, List.of(provider(NAMESPACE + "City")), parser, json,publicationTx);
    assertThat(successor.executeOne()).isOne();
    assertThat(db.sql("select state, worker_generation from ouf_sem.discovery_request where request_id=?")
        .param(id).query().singleRow()).containsEntry("state", "SUCCEEDED").containsEntry("worker_generation", 2L);
    assertThat(db.sql("select outcome from ouf_sem.discovery_attempt where request_id=? order by request_generation")
        .param(id).query(String.class).list()).containsExactly("LEASE_EXPIRED", "SUCCESS");
    assertThat(db.sql("select canonical_uri, provider_id from ouf_sem.discovery_candidate where request_id=?")
        .param(id).query().listOfRows()).singleElement().satisfies(row -> assertThat(row)
            .containsEntry("canonical_uri", NAMESPACE + "City").containsEntry("provider_id", "first"));
  }

  @Test void priorityAndBothDeclarationsSurviveDifferentArrivalOrder() throws Exception {
    var extra=TEST_NAMESPACE+"a";
    var first=new LiveCatalogFetchFixture("first",1,"LOW",VALID);
    var second=new LiveCatalogFetchFixture("second",2,"HIGH",2,VALID,extra);
    var releaseFirst=new CountDownLatch(1);
    first.beforeFirstSearch(()->{
      try { assertThat(releaseFirst.await(15,TimeUnit.SECONDS)).isTrue(); }
      catch(InterruptedException stopped){throw new AssertionError(stopped);}
    });
    first.describe(VALID,"<"+VALID+"> a <urn:first> .");
    second.describe(VALID,"<"+VALID+"> a <urn:second> .");
    second.describe(extra,"<"+extra+"> a <urn:second> .");
    List<SemanticDiscoveryProvider> configured=List.of(second.provider,first.provider);
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity);
    var jobs=new DiscoveryJobService(db,worker,configured,json);
    var id=queueProperty(worker);
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
      var running=pool.submit(worker::executeOne);
      try {
        long end=System.nanoTime()+Duration.ofSeconds(10).toNanos();
        while(worker.candidates(id).isEmpty() && System.nanoTime()<end) Thread.sleep(25);
        var page=jobs.candidatePage(id,actor,5,true,null);
        assertThat(page.candidates()).hasSize(2).allSatisfy(c->assertThat(c).containsEntry("state","PENDING"));
        assertThat(jobs.status(id,actor).get("allowedActions").toString()).contains("LIST_CANDIDATES","POLL_DISCOVERY");
        var provisional=(UUID)page.candidates().getFirst().get("candidateId");
        assertThatThrownBy(()->worker.adopt(id,provisional,VALID,NAMESPACE,"lat","owner","authority",actor))
            .isInstanceOf(java.util.NoSuchElementException.class);
        assertThat(page.missingProviderIds()).containsExactly("first");
        assertThat(jobs.status(id,actor).get("catalogWaits").toString()).contains("first");
      } finally {releaseFirst.countDown();}
      assertThat(running.get(10,TimeUnit.SECONDS)).isOne();
    }
    first.verifySearches(1);
    second.verifySearches(1);
    var rows=worker.candidates(id);
    assertThat(rows).extracting(r->r.get("canonical_uri")).containsExactly(VALID,extra);
    assertThat(rows.getFirst()).containsEntry("provider_id","first").containsEntry("provider_trust","LOW");
    var declarations=json.valueToTree(rows.getFirst().get("provenance"));
    assertThat(declarations.findValuesAsText("providerId")).containsExactly("first","second");
    assertThat(declarations.findValuesAsText("providerTrust")).containsExactly("LOW","HIGH");
    assertThat(declarations.findValuesAsText("rdfSha256")).hasSize(2).doesNotHaveDuplicates();
    assertThat(jobs.status(id,actor)).containsEntry("state","SUCCEEDED").containsEntry("candidateCount",2L)
        .containsEntry("sourceProviderIds",List.of("first","second")).doesNotContainKey("catalogWaits");
    var page=jobs.candidatePage(id,actor,1,true,null);
    assertThat(page.candidates().getFirst()).containsEntry("canonicalUri",VALID);
    var cursor=new DiscoveryService.CandidatePosition(page.evidenceVersion(),
        (UUID)page.candidates().getFirst().get("candidateId"),page.evidenceExpiresAt());
    assertThat(jobs.candidatePage(id,actor,1,false,cursor).candidates()).singleElement()
        .satisfies(row->assertThat(row).containsEntry("canonical_uri",extra));
  }

  @Test void twoOutagesCloseEachRoundAndRespectRetryAfterAcrossRestart(){
    java.util.function.Supplier<List<LiveCatalogFetchFixture>> sources=()->List.of(
        new LiveCatalogFetchFixture("first",1,"HIGH",VALID),
        new LiveCatalogFetchFixture("second",2,"LOW",VALID));
    UUID id=null;
    for(int round=1;round<=3;round++){
      var fixtures=sources.get();
      for(var f:fixtures){
        if(round<3)f.failFirstSearch(ProviderFailurePolicy.http(503,round==1?"600":null,Clock.systemUTC()));
        f.describe(VALID,"<"+VALID+"> a <urn:property> .");
      }
      var configured=fixtures.stream().<SemanticDiscoveryProvider>map(f->f.provider).toList();
      var worker=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity);
      if(id==null)id=queueProperty(worker);
      assertThat(worker.executeOne()).isOne();
      var status=new DiscoveryJobService(db,worker,configured,json).status(id,actor);
      assertThat(status).containsEntry("attemptCount",round);
      if(round<3){
        assertThat(status).containsEntry("state","PENDING").containsEntry("recoveryState","RETRY_WAIT")
            .containsEntry("missingProviderIds",List.of("first","second"));
        var waits=catalogRoundWaits(id);
        assertThat(waits).extracting(row->row.get("provider_id")).containsExactly("first","second");
        for(var wait:waits){
          assertThat(wait).containsEntry("round_closed",true).containsEntry("state","RETRY_WAIT")
              .containsEntry("catalog_state","WAITING").containsEntry("catalog_wait","RETRY_WAIT")
              .containsEntry("attempts",round).containsEntry("outcome","TRANSIENT").containsEntry("code","PROVIDER_HTTP_503");
          if(round==1)assertThat(wait).containsEntry("full_retry_after",true).containsEntry("first_due",true);
          else assertThat(wait).containsEntry("second_backoff",true);
        }
        assertThat(worker.executeOne()).isZero();
        var restarted=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity);
        assertThat(restarted.executeOne()).isZero();
        assertThat(catalogRoundWaits(id)).isEqualTo(waits);
        if(round==1){
          // Wake only the job. Admission must restore the same deadline without a new dispatch.
          db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(id).update();
          assertThat(restarted.executeOne()).isOne();
          assertThat(catalogRoundWaits(id)).isEqualTo(waits);
        }
        db.sql("update ouf_sem.discovery_dependency set next_attempt_at=now(),retry_not_before=now() where scope_subject=?")
            .param(actor).update();
        db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(id).update();
      }else assertThat(status).containsEntry("state","SUCCEEDED").containsEntry("candidateCount",1L);
      fixtures.forEach(f->f.verifySearches(1));
    }
  }

  private List<Map<String,Object>> catalogRoundWaits(UUID id){
    // The mock bypasses dispatch, so each 503 is charged and closed in turn.
    // Each hint runs from its own completion. The first eligible catalog wakes the job.
    return db.sql("""
        select a.provider_id,a.started_at,a.completed_at,a.outcome,a.code,d.state,d.attempts,
          d.retry_not_before,d.next_attempt_at,r.next_attempt_at as job_due,r.attempt_count,r.state as job_state,
          r.recovery_state,r.budget_deadline,r.provider_policy->'catalogStates'->>a.provider_id as catalog_state,
          r.provider_policy->'catalogWaits'->>a.provider_id as catalog_wait,
          not (r.provider_policy @> '{"roundStarted":true}'::jsonb)
            and r.provider_policy @> '{"catalogRoundWait":true}'::jsonb as round_closed,
          d.retry_not_before>=a.completed_at+interval '600 seconds'
            and d.next_attempt_at>=d.retry_not_before as full_retry_after,
          r.next_attempt_at=min(d.next_attempt_at) over () as first_due,
          d.next_attempt_at>=a.completed_at+interval '15 seconds'
            and r.next_attempt_at>=a.completed_at+interval '15 seconds' as second_backoff
        from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
        join ouf_sem.discovery_dependency d using(scope_subject,provider_id,generation)
        where r.request_id=? order by a.provider_id
        """).param(id).query().listOfRows();
  }

  @ParameterizedTest @ValueSource(ints={6,7})
  void deniedFetchesDoNotConsumeCandidateSlots(int count){
    var configured=new java.util.ArrayList<SemanticDiscoveryProvider>();
    for(int i=1;i<=count;i++){
      var terms=new java.util.ArrayList<String>();
      for(int n=0;n<(i==count?16:48);n++)terms.add(TEST_NAMESPACE+"a"+n);
      if(i==count)terms.add(VALID);
      var f=new LiveCatalogFetchFixture("catalog"+i,i,"HIGH",16,terms.toArray(String[]::new));
      for(String term:terms){
        if(term.equals(VALID))f.describe(term,"<"+term+"> a <urn:property> .");
        else f.reject(term,"PROVIDER_HTTP_404");
      }
      configured.add(f.provider);
    }
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity);
    var id=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(worker.candidates(id)).singleElement().satisfies(row->assertThat(row).containsEntry("canonical_uri",VALID));
    assertThat(db.sql("select fetch_denied_count from ouf_sem.discovery_request where request_id=? and state='SUCCEEDED'")
        .param(id).query(Integer.class).single()).isEqualTo((count-1)*48+16);
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void longCatalogWaitSurvivesRestartUnlessCancelled(boolean cancel){
    var first=new LiveCatalogFetchFixture("first",1,"HIGH",VALID);
    var second=new LiveCatalogFetchFixture("second",2,"LOW",VALID);
    for(var f:List.of(first,second)){
      f.failFirstSearch(ProviderFailurePolicy.http(503,"10800",Clock.systemUTC()));
      f.describe(VALID,"<"+VALID+"> a <urn:property> .");
    }
    List<SemanticDiscoveryProvider> configured=List.of(first.provider,second.provider);
    var once=new DiscoveryRecoveryPolicy(Duration.ofHours(1),1,recovery.backoffSteps(),recovery.backoffCap(),
        0,recovery.workerLease(),recovery.slotRetry());
    java.util.function.Supplier<DiscoveryService> restart=()->new DiscoveryService(db,configured,parser,json,
        publicationTx,release,capacity,DiscoverySourcePolicy.MIRROR_THEN_LIVE,once);
    var worker=restart.get();
    var id=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    assertThat(db.sql("""
        select state='PENDING' and recovery_state='RETRY_WAIT' and next_attempt_at>budget_deadline
          and attempt_count=1 and not (provider_policy @> '{"roundStarted":true}'::jsonb)
        from ouf_sem.discovery_request where request_id=?
        """).param(id).query(Boolean.class).single()).isTrue();
    if(cancel)db.sql("update ouf_sem.discovery_request set state='CANCELLED',recovery_state='CANCELLED' where request_id=?")
        .param(id).update();
    db.sql("update ouf_sem.discovery_request set budget_deadline=now()-interval '1 second' where request_id=?")
        .param(id).update();
    assertThat(restart.get().executeOne()).isZero();
    // Even an early scheduler wakeup cannot renew the window before Retry-After.
    db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(id).update();
    assertThat(restart.get().executeOne()).isEqualTo(cancel?0:1);
    assertThat(db.sql("select recovery_attempt_limit from ouf_sem.discovery_request where request_id=?")
        .param(id).query(Integer.class).single()).isOne();
    first.verifySearches(1);
    second.verifySearches(1);
    // Advance the database clocks past both Retry-After and the probe interval.
    db.sql("update ouf_sem.discovery_dependency set retry_not_before=now() where scope_subject=?").param(actor).update();
    db.sql("update ouf_sem.discovery_incident set last_seen_at=now()-interval '4 hours',catalog_probe_after=now() where scope_subject=?")
        .param(actor).update();
    db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(id).update();
    var resumed=restart.get();
    assertThat(resumed.executeOne()).isEqualTo(cancel?0:1);
    if(cancel){
      first.verifySearches(1);
      second.verifySearches(1);
    }
    var status=new DiscoveryJobService(db,resumed,configured,json).status(id,actor);
    assertThat(db.sql("select recovery_attempt_limit from ouf_sem.discovery_request where request_id=?")
        .param(id).query(Integer.class).single()).isOne();
    assertThat(db.sql("""
        select count(*) from ouf_sem.discovery_attempt a join ouf_sem.discovery_incident i
          on i.scope_subject=a.scope_subject and i.provider_id=a.provider_id and i.state='RESOLVED'
        where a.request_id=? and a.outcome='SUCCESS' and a.started_at>=i.resolved_at
        """).param(id).query(Long.class).single()).isEqualTo(cancel?0L:1L);
    assertThat(status).containsEntry("state",cancel?"CANCELLED":"SUCCEEDED")
        .containsEntry("attemptCount",cancel?1:2).containsEntry("candidateCount",cancel?0L:1L);
    assertThat(db.sql("select count(*) from ouf_sem.discovery_attempt where request_id=?")
        .param(id).query(Long.class).single()).isEqualTo(cancel?2L:3L);
  }


  @ParameterizedTest @ValueSource(booleans={false,true})
  void rejectedIntentNeverOpensACatalogIncident(boolean bothReject){
    var first=new LiveCatalogFetchFixture("first",1,"HIGH",VALID);
    var second=new LiveCatalogFetchFixture("second",2,"LOW",VALID);
    first.failFirstSearch(ProviderFailurePolicy.code("INTENT_INVALID"));
    if(bothReject)second.failFirstSearch(ProviderFailurePolicy.code("INTENT_INVALID"));
    else second.describe(VALID,"<"+VALID+"> a <urn:property> .");
    List<SemanticDiscoveryProvider> configured=List.of(first.provider,second.provider);
    var worker=new DiscoveryService(db,configured,parser,json,publicationTx,release,capacity);
    var id=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    var status=new DiscoveryJobService(db,worker,configured,json).status(id,actor);
    if(bothReject)assertThat(status).containsEntry("state","FAILED").containsEntry("errorCode","INTENT_INVALID");
    else assertThat(status).containsEntry("state","SUCCEEDED").containsEntry("sourceProviderIds",List.of("second"));
    assertThat(db.sql("select count(*) from ouf_sem.discovery_incident where scope_subject=?")
        .param(actor).query(Long.class).single()).isZero();
  }


  @Test void revocationAfterSearchPreventsRdfDispatch(){
    var catalog=new LiveCatalogFetchFixture(1,VALID);
    var sent=new java.util.ArrayList<String>();
    catalog.withReservations(sent);
    List<SemanticDiscoveryProvider> providers=List.of(catalog.provider);
    var worker=new DiscoveryService(db,providers,parser,json,publicationTx,release,capacity);
    var origin=new SemanticDiscoveryProvider.MeaningOrigin("MCP_ONBOARDING_METADATA_V2",UUID.randomUUID(),3,
        "CSV_D235_RESIDUAL_V1","sha256:"+"c".repeat(64),"tenant-a");
    var context=new SemanticDiscoveryProvider.Context(null,List.of(),null,List.of("latitudine"),List.of(),true,origin);
    worker.meaningAuthority((scope,c)->sent.isEmpty()?MeaningAuthority.State.CURRENT:MeaningAuthority.State.REVOKED);
    var id=worker.request("PROPERTY","latitudine",List.of("it"),actor,context);
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1800-01-01' where request_id=?").param(id).update();
    assertThat(worker.executeOne()).isOne();
    assertThat(sent).containsExactly("search");
    assertThat(new DiscoveryJobService(db,worker,providers,json).status(id,actor))
        .containsEntry("state","FAILED").containsEntry("errorCode","MEANING_ORIGIN_DENIED");
  }

  @ParameterizedTest @ValueSource(strings={"CURRENT","REVOKED","STALE"})
  void meaningWaitRechecksPersistedReceiptAfterRestart(String decision){
    var catalog=new LiveCatalogFetchFixture(1,VALID);
    catalog.describe(VALID,"<"+VALID+"> a <urn:property> .");
    List<SemanticDiscoveryProvider> providers=List.of(catalog.provider);
    var worker=new DiscoveryService(db,providers,parser,json,publicationTx,release,capacity);
    var origin=new SemanticDiscoveryProvider.MeaningOrigin("MCP_ONBOARDING_METADATA_V2",UUID.randomUUID(),3,
        "CSV_D235_RESIDUAL_V1","sha256:"+"c".repeat(64),"tenant-a");
    var context=new SemanticDiscoveryProvider.Context(null,List.of(),null,List.of("latitudine"),List.of(),true,origin);
    worker.meaningAuthority((scope,c)->{throw new MeaningAuthority.Temporary(Duration.ofHours(26));});
    var id=worker.request("PROPERTY","latitudine",List.of("it"),actor,context);
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1800-01-01' where request_id=?").param(id).update();
    assertThat(worker.executeOne()).isOne();
    var jobs=new DiscoveryJobService(db,worker,providers,json);
    assertThat(jobs.status(id,actor)).containsEntry("state","PENDING").containsEntry("recoveryState","RETRY_WAIT");
    assertThat(db.sql("""
        select next_attempt_at>now()+interval '25 hours' and last_error_code='MEANING_VERIFICATION_UNAVAILABLE'
          and not jsonb_exists(provider_policy,'deferredSlots')
        from ouf_sem.discovery_request where request_id=?
        """).param(id).query(Boolean.class).single()).isTrue();
    assertThat(db.sql("""
        select count(*) from ouf_sem.discovery_incident where scope_subject=? and provider_id='OWNER:MEANING' and state='OPEN'
        """).param(actor).query(Long.class).single()).isOne();
    catalog.verifySearches(0);
    var resumed=new DiscoveryService(db,providers,parser,json,publicationTx,release,capacity);
    resumed.meaningAuthority((scope,c)->{
      assertThat(c.origin()).isEqualTo(origin);
      assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
      return MeaningAuthority.State.valueOf(decision);
    });
    db.sql("""
        update ouf_sem.discovery_request set next_attempt_at=now(),attempt_count=128,
          budget_started_at=now()-interval '26 hours',budget_deadline=now()-interval '2 hours' where request_id=?
        """).param(id).update();
    assertThat(resumed.executeOne()).isOne();
    boolean current=decision.equals("CURRENT");
    var status=jobs.status(id,actor);
    assertThat(status).containsEntry("state",current?"SUCCEEDED":"FAILED");
    if(!current)assertThat(status).containsEntry("errorCode",decision.equals("STALE")?
        "MEANING_METADATA_STALE":"MEANING_ORIGIN_DENIED");
    assertThat(db.sql("""
        select count(*) from ouf_sem.discovery_incident where scope_subject=? and provider_id='OWNER:MEANING' and state='OPEN'
        """).param(actor).query(Long.class).single()).isZero();
    catalog.verifySearches(current?1:0);
    catalog.verifyFetches(VALID,current?1:0);
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void residualSearchSurvivesWindowRolloverButNotRevocation(boolean revoked){
    var a=new LiveCatalogFetchFixture("first",1,"HIGH",VALID);
    var b=new LiveCatalogFetchFixture("second",2,"LOW",VALID);
    a.describe(VALID,"<"+VALID+"> a <urn:first> .");
    b.failFirstSearch(ProviderFailurePolicy.http(503,"600",Clock.systemUTC()));
    b.describe(VALID,"<"+VALID+"> a <urn:second> .");
    List<SemanticDiscoveryProvider> providers=List.of(a.provider,b.provider);
    var worker=new DiscoveryService(db,providers,parser,json,publicationTx,release,capacity);
    worker.meaningAuthority((scope,context)->it.comune.trieste.ouf.semantic.application.MeaningAuthority.State.CURRENT);
    var origin=new SemanticDiscoveryProvider.MeaningOrigin("MCP_ONBOARDING_METADATA_V2",UUID.randomUUID(),3,
        "CSV_D235_RESIDUAL_V1","sha256:"+"c".repeat(64),"tenant-a");
    var context=new SemanticDiscoveryProvider.Context(null,List.of(),null,List.of("latitudine"),List.of(),true,origin);
    var id=worker.request("PROPERTY","latitudine",List.of("it"),actor,context);
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1800-01-01' where request_id=?").param(id).update();
    assertThat(worker.executeOne()).isOne();
    var jobs=new DiscoveryJobService(db,worker,providers,json);
    assertThat(jobs.status(id,actor)).containsEntry("state","PENDING").containsEntry("recoveryState","RETRY_WAIT")
        .containsEntry("missingProviderIds",List.of("second")).doesNotContainKey("continuationRequestId");
    db.sql("""
        update ouf_sem.discovery_request set next_attempt_at=now(),attempt_count=128,
          budget_started_at=now()-interval '26 hours',budget_deadline=now()-interval '2 hours' where request_id=?
        """).param(id).update();
    db.sql("update ouf_sem.discovery_dependency set next_attempt_at=now(),retry_not_before=now() where scope_subject=?")
        .param(actor).update();
    var resumed=new DiscoveryService(db,providers,parser,json,publicationTx,release,capacity);
    resumed.meaningAuthority((scope,c)->revoked?it.comune.trieste.ouf.semantic.application.MeaningAuthority.State.REVOKED
        :it.comune.trieste.ouf.semantic.application.MeaningAuthority.State.CURRENT);
    assertThat(resumed.executeOne()).isOne();
    assertThat(jobs.status(id,actor)).containsEntry("state",revoked?"FAILED":"SUCCEEDED");
    a.verifySearches(1);
    b.verifySearches(revoked?1:2);
  }

  @Test void automaticContinuationMergesEvidenceButLeavesAdoptablePublicationStable(){
    String extra=TEST_NAMESPACE+"extra";
    var a=new LiveCatalogFetchFixture("first",1,"HIGH",VALID);
    var b=new LiveCatalogFetchFixture("second",2,"LOW",2,VALID,extra);
    a.describe(VALID,"<"+VALID+"> a <urn:first> .");
    b.failFirstSearch(ProviderFailurePolicy.http(503,"600",Clock.systemUTC()));
    b.describe(VALID,"<"+VALID+"> a <urn:second> .");
    b.describe(extra,"<"+extra+"> a <urn:second> .");
    List<SemanticDiscoveryProvider> providers=List.of(a.provider,b.provider);
    var original=new DiscoveryService(db,providers,parser,json,publicationTx,release,capacity);
    var id=queueProperty(original);
    assertThat(original.executeOne()).isOne();
    var worker=new DiscoveryService(db,providers,parser,json,publicationTx,release,capacity);
    var jobs=new DiscoveryJobService(db,worker,providers,json);
    var first=jobs.candidatesWithState(id,actor);
    assertThat(first).containsEntry("state","SUCCEEDED").containsEntry("completedCandidateCount",1)
        .containsEntry("missingProviderIds",List.of("second"));
    var page=jobs.candidatePage(id,actor,5,true,null);
    var next=page.continuationRequestId();
    assertThat(next).isNotNull().isEqualTo(first.get("continuationRequestId"));
    assertThat(first.get("adoptableCandidateIds")).isEqualTo(List.of(page.candidates().getFirst().get("candidateId")));
    assertThat(jobs.status(next,actor)).containsEntry("state","PENDING").containsEntry("recoveryState","RETRY_WAIT");
    assertThat(db.sql("""
        select provider_policy->'catalogStates'='{"first":"ANSWERED","second":"WAITING"}'::jsonb
          and next_attempt_at>now()+interval '590 seconds'
        from ouf_sem.discovery_request where request_id=?
        """).param(next).query(Boolean.class).single()).isTrue();
    assertThat(worker.executeOne()).isZero();
    db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(next).update();
    db.sql("update ouf_sem.discovery_dependency set next_attempt_at=now(),retry_not_before=now() where scope_subject=?")
        .param(actor).update();
    assertThat(worker.executeOne()).isOne();
    var terms=worker.candidates(next);
    assertThat(terms).extracting(c->c.get("canonical_uri")).containsExactly(VALID,extra);
    assertThat(json.valueToTree(terms.getFirst().get("provenance")).findValuesAsText("providerId"))
        .containsExactly("first","second");
    assertThat(jobs.status(next,actor)).containsEntry("state","SUCCEEDED").containsEntry("completedCandidateCount",2)
        .doesNotContainKeys("catalogWaits","continuationRequestId");
    assertThat(jobs.status(id,actor)).containsEntry("completedCandidateCount",1).containsEntry("candidateCount",1L);
    assertThat(terms.getFirst().get("expires_at")).isEqualTo(worker.candidates(id).getFirst().get("expires_at"));
    a.verifySearches(1);
    b.verifySearches(2);
  }

  @Test void crashWithReservedSiblingResumesOnlyUnsentReadAndFencesLateReturn() throws Exception {
    var a=new LiveCatalogFetchFixture("first",1,"HIGH",VALID);
    var b=new LiveCatalogFetchFixture("second",2,"LOW",TEST_NAMESPACE+"sibling");
    a.describe(VALID,"<"+VALID+"> a <urn:first> .");
    b.describe(TEST_NAMESPACE+"sibling","<"+TEST_NAMESPACE+"sibling> a <urn:second> .");
    var held=spy(b.provider);
    var releaseWorker=new CountDownLatch(1);
    doAnswer(call->{
      assertThat(releaseWorker.await(30,TimeUnit.SECONDS)).isTrue();
      throw new BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
    }).when(held).searchWithNamespaceFilter(any(),any());
    var original=new DiscoveryService(db,List.of(a.provider,held),parser,json,publicationTx,release,capacity);
    var id=queueProperty(original);
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
      var late=pool.submit(original::executeOne);
      try{
        long deadline=System.nanoTime()+Duration.ofSeconds(15).toNanos();
        while(original.candidates(id).isEmpty() && System.nanoTime()<deadline)Thread.sleep(25);
        assertThat(db.sql("""
            select a.code='RESERVED' and r.provider_policy->'catalogStates'='{"first":"ANSWERED","second":"NEVER_SENT"}'::jsonb
            from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
            where request_id=? and provider_id='second'
            """).param(id).query(Boolean.class).single()).isTrue();
        b.verifySearches(0);
        db.sql("update ouf_sem.discovery_request set lease_until=now()-interval '1 second' where request_id=?")
            .param(id).update();
        db.sql("update ouf_sem.discovery_dependency set busy_until=now()-interval '1 second' where active_request=?")
            .param(id).update();
        var resumed=new DiscoveryService(db,List.of(a.provider,b.provider),parser,json,publicationTx,release,capacity);
        assertThat(resumed.executeOne()).isOne();
        assertThat(resumed.candidates(id)).hasSize(2);
      }finally{releaseWorker.countDown();}
      late.get(10,TimeUnit.SECONDS);
    }
    a.verifySearches(1);
    b.verifySearches(1);
    assertThat(db.sql("select count(*) from ouf_sem.audit_event where event_id=? and event_type='DISCOVERY_COMPLETED'")
        .param(id).query(Long.class).single()).isOne();
  }

  @Test void invalidSparqlTextCannotAbortAnIndependentCatalog(){
    var rows=json.createArrayNode();
    for(String field:List.of("label","resource","matchedComment","xml:lang")){
      var row=rows.addObject();
      row.putObject("resource").put("value",VALID);
      row.putObject("label").put("value","latitudine");
      row.withObject("/"+("xml:lang".equals(field)?"label":field))
          .put("xml:lang".equals(field)?field:"value","latitudine\0");
    }
    var a=new LiveCatalogFetchFixture(1,rows);
    var b=new LiveCatalogFetchFixture("second",2,"HIGH",VALID);
    b.describe(VALID,"<"+VALID+"> a <urn:second> .");
    List<SemanticDiscoveryProvider> providers=List.of(a.provider,b.provider);
    var worker=new DiscoveryService(db,providers,parser,json,publicationTx,release,capacity);
    var id=queueProperty(worker);
    b.beforeFirstSearch(()->{
      long end=System.nanoTime()+Duration.ofSeconds(10).toNanos();
      while(System.nanoTime()<end){
        if(db.sql("select provider_policy#>>'{catalogStates,first}'='ANSWERED' from ouf_sem.discovery_request where request_id=?")
            .param(id).query(Boolean.class).single())return;
        java.util.concurrent.locks.LockSupport.parkNanos(25_000_000L);
      }
      fail("The invalid bindings prevented the first checkpoint");
    });
    assertThat(worker.executeOne()).isOne();
    assertThat(worker.candidates(id)).singleElement().satisfies(c->assertThat(c).containsEntry("provider_id","second"));
    assertThat(db.sql("select rdf_invalid_count from ouf_sem.discovery_request where request_id=?")
        .param(id).query(Integer.class).single()).isEqualTo(4);
    a.verifySearches(1);
    b.verifySearches(1);
  }

  @Test void failedAvailabilityChecksBackOffAcrossRestartsWithoutRenewingTheSearch(){
    var once=new DiscoveryRecoveryPolicy(Duration.ofHours(1),1,recovery.backoffSteps(),recovery.backoffCap(),
        0,recovery.workerLease(),recovery.slotRetry());
    var a=new LiveCatalogFetchFixture("first",1,"HIGH",VALID);
    var b=new LiveCatalogFetchFixture("second",2,"LOW",VALID);
    a.rejectSearch("PROVIDER_HTTP_503");
    b.rejectSearch("PROVIDER_HTTP_503");
    java.util.function.Supplier<DiscoveryService> restart=()->new DiscoveryService(db,List.of(a.provider,b.provider),
        parser,json,publicationTx,release,capacity,DiscoverySourcePolicy.MIRROR_THEN_LIVE,once);
    var first=restart.get();
    var id=queueProperty(first);
    assertThat(first.executeOne()).isOne();
    db.sql("update ouf_sem.discovery_dependency set retry_not_before=now()+interval '3 hours' where scope_subject=? and provider_id='second'")
        .param(actor).update();
    for(int seconds:List.of(5,15,60,300,900,900)){
      assertThat(db.sql("""
          select abs(extract(epoch from (catalog_probe_after-last_seen_at))-?)<2
          from ouf_sem.discovery_incident where scope_subject=? and provider_id='first' and state='OPEN'
          """).param(seconds).param(actor).query(Boolean.class).single()).isTrue();
      db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(id).update();
      db.sql("update ouf_sem.discovery_incident set last_seen_at=now()-interval '15 minutes',catalog_probe_after=now() where scope_subject=? and provider_id='first'")
          .param(actor).update();
      assertThat(restart.get().executeOne()).isOne();
      assertThat(db.sql("select recovery_attempt_limit=1 and attempt_count=1 and recovery_state='RETRY_WAIT' from ouf_sem.discovery_request where request_id=?")
          .param(id).query(Boolean.class).single()).isTrue();
    }
    a.verifySearches(7);
    b.verifySearches(1);
  }


  @Test void catalogOwnedByAnotherRequestIsQueriedAfterRelease(){
    var a=new LiveCatalogFetchFixture("first",1,"HIGH",VALID);
    var b=new LiveCatalogFetchFixture("second",2,"LOW",TEST_NAMESPACE+"extra");
    a.describe(VALID,"<"+VALID+"> a <urn:first> .");
    b.describe(TEST_NAMESPACE+"extra","<"+TEST_NAMESPACE+"extra> a <urn:second> .");
    List<SemanticDiscoveryProvider> providers=List.of(a.provider,b.provider);
    var worker=new DiscoveryService(db,providers,parser,json,publicationTx,release,capacity);
    var jobs=new DiscoveryJobService(db,worker,providers,json);
    var holder=queueProperty(worker);
    DiscoveryFixtures.reserveWithoutSending(db,publicationTx,worker,holder,recovery,"second");
    var id=queueProperty(worker);
    assertThat(worker.executeOne()).isOne();
    var first=jobs.status(id,actor);
    assertThat(first).containsEntry("candidateCount",1L).containsEntry("missingProviderIds",List.of("second"));
    var next=(UUID)first.get("continuationRequestId");
    assertThat(json.valueToTree(first.get("catalogStates")).path("second").asText()).isEqualTo("NEVER_SENT");
    b.verifySearches(0);
    db.sql("""
        update ouf_sem.discovery_request set state='CANCELLED',recovery_state='CANCELLED',lease_until=null,
          worker_generation=worker_generation+1 where request_id=?
        """).param(holder).update();
    db.sql("update ouf_sem.discovery_request set next_attempt_at=now() where request_id=?").param(next).update();
    assertThat(worker.executeOne()).isOne();
    assertThat(jobs.status(next,actor)).containsEntry("state","SUCCEEDED").containsEntry("candidateCount",2L);
    a.verifySearches(1);
    b.verifySearches(1);
  }
}

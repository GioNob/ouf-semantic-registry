package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelMirror;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.springframework.context.ApplicationContext;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.DataAccessResourceFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

abstract class SelfcheckInstallation extends IsolatedDiscoveryContext {
  static final String ACTOR="ouf-discovery-selfcheck";
  static final String IRI="https://w3id.org/italia/onto/CLV/Address";
  @TempDir static Path temp;
  @Autowired JdbcClient db;
  @Autowired DiscoveryFrameHealthIndicator health;
  @Autowired DiscoveryJobService jobs;
  @Autowired DiscoveryOperations operations;
  @Autowired ApplicationContext context;

  DiscoverySelfcheck replica(DiscoveryService service){
    return replica(service,jobs);
  }

  DiscoverySelfcheck replica(DiscoveryService service,DiscoveryJobService queue){
    return replica(service,queue,context.getBean(TransactionTemplate.class));
  }

  DiscoverySelfcheck replica(DiscoveryService service,DiscoveryJobService queue,TransactionTemplate tx){
    return new DiscoverySelfcheck(db,service,queue,tx,
        context.getBean("dbHealthIndicator",org.springframework.boot.health.contributor.HealthIndicator.class),
        context.getBean(org.springframework.boot.health.application.ReadinessStateHealthIndicator.class),
        context.getBean(it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider.class),
        context.getEnvironment());
  }

  @DynamicPropertySource static void mirror(DynamicPropertyRegistry p) throws Exception {
    var dir=temp.resolve("mirror");
    RowModelMirror.load(dir, Map.of("Ontologie/CLV/latest/CLV.ttl", """
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        <https://w3id.org/italia/onto/CLV> a owl:Ontology .
        <https://w3id.org/italia/onto/CLV/Address> a owl:Class ; rdfs:label "Indirizzo"@it, "Address"@en .
        """));
    p.add("ouf.semantic.providers.ontopia-mirror.enabled",()->true);
    p.add("ouf.semantic.providers.ontopia-mirror.snapshot-directory",dir::toString);
    p.add("ouf.semantic.providers.ontopia-mirror.manifest-sha256",RowModelMirror.settings(dir)::manifestSha256);
    p.add("ouf.semantic.discovery.selfcheck.kind",()->"CLASS");
    p.add("ouf.semantic.discovery.selfcheck.intent",()->"Indirizzo");
    p.add("ouf.semantic.discovery.selfcheck.iri",()->IRI);
    p.add("ouf.semantic.discovery.selfcheck.tenant",()->"tenant-a");
  }

  void state(String value){
    var result=health.health();
    assertThat(result.getStatus().getCode()).isEqualTo("UP");
    assertThat(result.getDetails()).containsEntry("selfcheck",value);
  }
  int count(){
    return db.sql("select count(*) from ouf_sem.discovery_request where created_by_subject=?")
        .param(ACTOR).query(Integer.class).single();
  }
}

@SpringBootTest(properties={"ouf.semantic.providers.source-policy=MIRROR_THEN_LIVE",
    "spring.config.import=classpath:pairwise-catalog.yml","ouf.semantic.discovery-worker.enabled=false"})
class DiscoveryMixedSelfcheckRuntimeTest extends SelfcheckInstallation {
  @Test void onlyTrafficForThisRequestCountsAgainstTheProof(@Autowired DiscoveryService service) {
    assertThat(context.getBean(it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogRegistry.Inventory.class)
        .entries()).hasSize(1);
    await().atMost(Duration.ofSeconds(20)).untilAsserted(()->assertThat(count()).isOne());
    assertThat(service.executeMirrorOne()).isOne();
    var id=db.sql("""
        select request_id from ouf_sem.discovery_request where created_by_subject=?
          and provider_policy->'admittedProviderIds'='["ONTOPIA_MIRROR"]'::jsonb
          and not jsonb_exists(provider_policy,'discoveryContext')
        """).param(ACTOR).query(UUID.class).single();
    assertThat(jobs.status(id,ACTOR)).containsEntry("state","SUCCEEDED")
        .containsEntry("sourceProviderIds",java.util.List.of("ONTOPIA_MIRROR"))
        .doesNotContainKeys("catalogWaits","localOnlyReason","continuationRequestId");
    var check=replica(service);
    check.poll();
    assertThat(check.result().state()).isEqualTo("PASSED");
    var other=service.request("CLASS","locale",java.util.List.of("it"),"other",
        new it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context(
            null,java.util.List.of(),null,java.util.List.of("locale"),java.util.List.of(),true));
    assertThat(db.sql("select jsonb_array_length(provider_policy->'admittedProviderIds') from ouf_sem.discovery_request where request_id=?")
        .param(other).query(Integer.class).single()).isEqualTo(2);
    String sent="insert into ouf_sem.discovery_traffic_count values(?,'searchSent','','',1)";
    db.sql(sent).param(other).update();
    check.poll();
    assertThat(check.result().state()).isEqualTo("PASSED");
    db.sql(sent).param(id).update();
    check.poll();
    assertThat(check.result().state()).isNotEqualTo("PASSED");
  }
}

@SpringBootTest(properties={"ouf.semantic.providers.source-policy=MIRROR_ONLY",
    "ouf.semantic.discovery-worker.enabled=true","ouf.semantic.discovery-worker.fixed-delay=200ms"})
class DiscoverySelfcheckRuntimeTest extends SelfcheckInstallation {
  @Test void scheduledWorkerPublishesProofAndReplacesDamagedEvidence() {
    await().atMost(Duration.ofSeconds(30)).untilAsserted(()->state("PASSED"));
    assertThat(count()).isOne();
    UUID id=db.sql("""
        select r.request_id from ouf_sem.discovery_request r join ouf_sem.discovery_candidate c using(request_id)
        join ouf_sem.audit_event e on e.event_id=r.request_id cross join ouf_sem.discovery_frame f
        where r.created_by_subject=? and r.state='SUCCEEDED' and r.worker_generation>0
          and r.preferred_languages=array['it','en'] and r.provider_policy->>'frameDigest'=f.configuration_digest
          and (r.provider_policy->>'frameGeneration')::bigint=f.generation
          and r.provider_policy->'requestFingerprint'->>'version'='2'
          and r.request_fingerprint=r.provider_policy->'requestFingerprint'->>'sha256'
          and r.provider_policy->'requestFingerprint'->>'sha256'='81be63ca2eee6578e5da907b494a8d37bafe6c662aa8c9a933559dd60cf78174'
          and e.event_type='DISCOVERY_COMPLETED' and e.resource_id=r.request_id::text
          and c.canonical_uri=? and c.artifact_type='CLASS' and c.provider_id='ONTOPIA_MIRROR'
          and octet_length(c.content_bytes)>0 and c.content_hash=encode(sha256(c.content_bytes),'hex')
        """).param(ACTOR).param(IRI).query(UUID.class).single();
    assertThatThrownBy(()->jobs.candidates(id,"person")).isInstanceOf(NoSuchElementException.class);
    assertThat(operations.snapshot(1).dependencies()).isEmpty();
    assertThat(operations.snapshot(1).truncated()).isFalse();
    var restarted=replica(context.getBean(DiscoveryService.class));
    restarted.poll();
    assertThat(restarted.result().state()).isEqualTo("PASSED");
    assertThat(count()).isOne();
    db.sql("update ouf_sem.discovery_candidate set content_bytes=decode('00','hex') where request_id=?")
        .param(id).update();
    await().atMost(Duration.ofSeconds(30)).untilAsserted(()->{
      assertThat(db.sql("select count(*) from ouf_sem.discovery_request where state='SUCCEEDED' and created_by_subject=?")
          .param(ACTOR).query(Integer.class).single()).isEqualTo(2);
      restarted.poll();
      assertThat(restarted.result().state()).isEqualTo("PASSED");
    });

    assertThat(db.sql("select ouf_sem.begin_discovery_drain(0,30,'fixture')").query(Boolean.class).single()).isTrue();
    await().atMost(Duration.ofSeconds(20)).untilAsserted(()->assertThat(operations.drain().state()).isEqualTo("DRAINED"));
    var next=context.getAutowireCapableBeanFactory().createBean(DiscoveryService.class);
    assertThat(db.sql("select ouf_sem.activate_discovery_frame(0,?,'fixture')")
        .param(next.configurationDigest()).query(Boolean.class).single()).isTrue();
    restarted.poll();
    assertThat(restarted.result().cause()).isEqualTo("FRAME");
    next.initializeFrame();
    var nextJobs=new DiscoveryJobService(db,next,context.getBeanProvider(
        it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.class).orderedStream().toList(),
        context.getBean(com.fasterxml.jackson.databind.ObjectMapper.class));
    replica(next,nextJobs).poll();
    assertThat(db.sql("""
        select count(*) from ouf_sem.discovery_request where created_by_subject=? and state='PENDING'
          and provider_policy->>'frameGeneration'='1' and provider_policy->'selfcheck'->>'attempt'='1'
        """).param(ACTOR).query(Integer.class).single()).isOne();
  }
}

@SpringBootTest(properties={"ouf.semantic.providers.source-policy=MIRROR_ONLY","ouf.semantic.discovery-worker.enabled=false"})
class DiscoverySelfcheckStoppedRuntimeTest extends SelfcheckInstallation {
  @Test void ordinaryPollerIsIndispensableAndSlowWaitKeepsItsIdentity() throws Exception {
    await().atMost(Duration.ofSeconds(20)).untilAsserted(()->assertThat(count()).isOne());
    await().atMost(Duration.ofSeconds(5)).untilAsserted(()->state("WAITING"));
    assertThat(db.sql("""
        update ouf_sem.discovery_request set recovery_state='PAUSED_EXHAUSTED',next_attempt_at=clock_timestamp(),
          attempt_count=128 where state='PENDING' and worker_generation=0 and created_by_subject=?
        """).param(ACTOR).update()).isOne();
    await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4)).untilAsserted(()->assertThat(count()).isOne());
    var service=context.getBean(DiscoveryService.class);
    var real=context.getBean(TransactionTemplate.class);
    var uncertain=replica(service,jobs,new TransactionTemplate(){
      int calls;
      @Override public <T> T execute(TransactionCallback<T> action){
        if(++calls==1)throw new DataAccessResourceFailureException("fixture unavailable");
        T result=real.execute(action);
        if(calls==2)throw new DataAccessResourceFailureException("fixture lost receipt");
        return result;
      }
    });
    uncertain.poll();
    assertThat(uncertain.result().state()).isEqualTo("WAITING");
    assertThat(uncertain.result().cause()).isEqualTo("DATABASE");
    var first=replica(service);
    var other=replica(service);
    first.poll();
    assertThat(first.result().cause()).isEqualTo("RETRY_WAIT");
    db.sql("update ouf_sem.discovery_request set next_attempt_at=clock_timestamp()-interval '48 hours' where recovery_state='PAUSED_EXHAUSTED'").update();
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
      var a=pool.submit(first::poll);
      var b=pool.submit(other::poll);
      a.get();
      b.get();
    }
    assertThat(count()).isOne();
    assertThat(db.sql("""
        select bool_and(idempotency_key_hash=encode(sha256(convert_to(
          'selfcheck:v1:'||(provider_policy->'selfcheck'->>'digest')||':'||(provider_policy->'selfcheck'->>'attempt'),
          'UTF8')),'hex')) from ouf_sem.discovery_request where created_by_subject=?
        """).param(ACTOR).query(Boolean.class).single()).isTrue();
    assertThat(db.sql("""
        select count(*) from ouf_sem.discovery_request where created_by_subject=? and state='PENDING'
        and recovery_state='PAUSED_EXHAUSTED' and attempt_count=128
        """).param(ACTOR).query(Integer.class).single()).isOne();
    db.sql("update ouf_sem.discovery_request set recovery_state='ACTIVE' where created_by_subject=?").param(ACTOR).update();
    for(String terminal:new String[]{"FAILED","CANCELLED","SUCCEEDED"}){
      assertThat(db.sql("""
          update ouf_sem.discovery_request set state=?,completed_at=clock_timestamp()-interval '1 day',
            worker_generation=1 where created_by_subject=? and state='PENDING' and recovery_state='ACTIVE'
          """).param(terminal).param(ACTOR).update()).isOne();
      uncertain.poll();
      replica(service).poll();
    }
    assertThat(count()).isEqualTo(4);
    assertThat(uncertain.result().state()).isEqualTo("WAITING");
  }
}

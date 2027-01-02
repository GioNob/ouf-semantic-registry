package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import it.comune.trieste.ouf.semantic.application.DiscoveryJobService;
import it.comune.trieste.ouf.semantic.application.DiscoveryOperations;
import it.comune.trieste.ouf.semantic.application.DiscoveryRecoveryPolicy;
import it.comune.trieste.ouf.semantic.application.DiscoveryService;
import it.comune.trieste.ouf.semantic.application.DiscoverySourcePolicy;
import it.comune.trieste.ouf.semantic.application.ProviderCapacityProfile;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/** SEM-55F-01..06, PET-semantic-294/307. Only the disposable test sessions
 * resolve clock_timestamp() through a controllable PostgreSQL clock. */
class DiscoveryProviderLeaseTest {
  static final PostgreSQLContainer<?> postgres=new PostgreSQLContainer<>("postgres:17-alpine");
  static final String TERM="https://terms.example.test/a";
  static final String JSON="{\"results\":{\"bindings\":[{\"resource\":{\"value\":\""+TERM+"\"},\"label\":{\"value\":\"term\"}}]}}";
  String searchResponse=JSON;
  final ObjectMapper json=new ObjectMapper();
  final ExecutorService pool=Executors.newCachedThreadPool();
  final AtomicInteger active=new AtomicInteger(),peak=new AtomicInteger(),searches=new AtomicInteger(),fetches=new AtomicInteger();
  final CountDownLatch entered=new CountDownLatch(1), release=new CountDownLatch(1);
  JdbcClient db;
  TransactionTemplate tx;
  HttpServer server;
  LiveCatalogProperties config;

  private String frameState(){
    return db.sql("select state from ouf_sem.discovery_drain_status").query(String.class).single();
  }
  private void drain(){
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(0,30,'fixture-decision')").query(Boolean.class).single()).isTrue();
    assertThat(frameState()).isEqualTo("DRAINING");
  }
  private boolean activate(String digest){
    return db.sql("select ouf_sem.activate_discovery_frame(0,?,'fixture-handoff')").param(digest).query(Boolean.class).single();
  }

  @Test void onlyOneActivationWinsAndOldReplicasAreFencedEvenWithTheSameConfiguration() throws Exception {
    var old=worker();
    assertThat(old.executeOne()).isZero();
    assertThatThrownBy(()->db.sql("select ouf_sem.begin_discovery_drain(0,0,'invalid')").query().singleRow())
        .isInstanceOf(org.springframework.dao.DataAccessException.class);
    assertThat(frameState()).isEqualTo("ACTIVE");
    drain();
    assertThat(old.executeOne()).isZero();
    var start=new CyclicBarrier(2);
    Callable<Boolean> command=()->{start.await(5,TimeUnit.SECONDS);return activate(old.configurationDigest());};
    var first=pool.submit(command);
    var second=pool.submit(command);
    assertThat(List.of(first.get(10,TimeUnit.SECONDS),second.get(10,TimeUnit.SECONDS)))
        .containsExactlyInAnyOrder(true,false);
    assertThat(count("select count(*) from ouf_sem.discovery_frame_event where action='ACTIVATE'")).isOne();
    assertThatThrownBy(old::executeOne).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    assertThat(worker().executeOne()).isZero();
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void bootstrapBindsAnEmptyOrMigratedInstallationBeforeAnyRequest(boolean upgrade){
    if(upgrade){
      var source=new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword());
      var migrations=Flyway.configure().dataSource(source).schemas("ouf_sem").cleanDisabled(false);
      migrations.load().clean();
      migrations.target("32").load().migrate();
      db.sql("""
          insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject)
          values(gen_random_uuid(),'CLASS','old','SUCCEEDED','old')
          """).update();
      migrations.target("33").load().migrate();
    }
    var service=worker();
    service.initializeFrame();
    worker().initializeFrame();
    assertThat(db.sql("select configuration_digest from ouf_sem.discovery_frame where state='ACTIVE' and generation=0")
        .query(String.class).single()).isEqualTo(service.configurationDigest());
    assertThatThrownBy(()->legacyRequest("unauthorized")).hasMessageContaining("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    assertThat(state(queue(service,"admitted"))).isEqualTo("PENDING");
  }

  private UUID legacyRequest(String actor){
    return db.sql("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject)
        values(gen_random_uuid(),'CLASS','term','PENDING',?) returning request_id
        """).param(actor).query(UUID.class).single();
  }

  @Test void gatewayAuthorityChangesDenyClaimEvenWithAnUnchangedFrameId(){
    var cfg=OriginAttestationFixture.routes("/search","/fetch");
    var verifier=new Ed25519RateLimitOriginVerifier(cfg,OriginAttestationFixture.PUBLIC_KEY,"fixture",1,Clock.systemUTC());
    var auth=new GatewayOAuthProperties(true,URI.create("https://issuer.invalid/token"),"client",
        java.nio.file.Path.of("unused"),"read",Duration.ofSeconds(2),Duration.ofSeconds(1),8192);
    var original=authorized(cfg,auth,verifier);
    UUID id=queue(original,"scope");
    db.sql("update ouf_sem.discovery_request set recovery_state='RETRY_WAIT' where request_id=?").param(id).update();
    assertThat(authorized(cfg,auth,verifier).configurationDigest()).isEqualTo(original.configurationDigest());
    for(String change:List.of("client","scope","endpoint","skew","installation","key","disabled")){
      var changed=new GatewayOAuthProperties(true,change.equals("endpoint")?URI.create("https://other.invalid/token"):auth.tokenEndpoint(),
          change.equals("client")?"other":auth.clientId(),auth.clientSecretFile(),change.equals("scope")?"other":auth.scope(),
          auth.requestTimeout(),auth.refreshSkew(),auth.maxResponseBytes());
      RateLimitOriginVerifier evidence=change.equals("disabled")?RateLimitOriginVerifier.UNATTESTED:
          new Ed25519RateLimitOriginVerifier(cfg,change.equals("key")?"58"+"66".repeat(31):OriginAttestationFixture.PUBLIC_KEY,
              change.equals("installation")?"other":"fixture",change.equals("skew")?2:1,Clock.systemUTC());
      var replacement=authorized(cfg,changed,evidence);
      assertThatThrownBy(replacement::executeOne).as(change).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    }
    assertThat(count("select worker_generation from ouf_sem.discovery_request")).isZero();
  }

  private DiscoveryService authorized(LiveCatalogProperties cfg,GatewayOAuthProperties auth,RateLimitOriginVerifier verifier){
    var provider=new LiveCatalogProvider(cfg,json,auth,java.util.Optional.of(verifier));
    return new DiscoveryService(db,List.of(provider),new SafeRdfParser(),json,tx);
  }

  @Test void cooldownCannotConsumeTheBatchAheadOfAnIndependentScope(){
    server.createContext("/search",x->respond(x,true,false,searches.get()==0?429:200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var active=worker();
    queue(active,"cooling");
    assertThat(active.executeOne()).isOne();
    for(int i=0;i<8;i++)queue(active,"cooling");
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1900-01-01'").update();
    UUID other=queue(active,"other");
    assertThat(active.executeOne()).isOne();
    assertThat(state(other)).isEqualTo("SUCCEEDED");
    assertThat(searches).hasValue(2);
    assertThat(count("select count(*) from ouf_sem.discovery_request where worker_generation=0")).isEqualTo(8);
  }

  @Test void freezeRejectsBothProducersAndRechecksBeforeStartingTheSuccessor() throws Exception {
    server.createContext("/search",x->respond(x,true,true,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var active=worker();
    var provider=new LiveCatalogProvider(config,json);
    var keyed=new DiscoveryService(db,List.of(provider),new SafeRdfParser(),json,tx);
    var jobs=new DiscoveryJobService(db,keyed,List.of(provider),json);
    String key=UUID.randomUUID().toString();
    var request=jobs.request("CLASS","term",List.of(),"scope",key,CatalogFixture.terms("term"));
    var running=pool.submit(active::executeOne);
    await(entered);
    try{
      drain();
      assertThat(jobs.request("CLASS","term",List.of(),"scope",key,CatalogFixture.terms("term")).get("requestId")).isEqualTo(request.get("requestId"));
      assertThatThrownBy(()->queue(active,"other")).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
      assertThatThrownBy(()->jobs.request("CLASS","term",List.of(),"scope",UUID.randomUUID().toString()))
          .hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
      assertThat(active.executeOne()).isZero();
      assertThat(frameState()).isEqualTo("DRAINING");
      assertThat(activate("LEGACY")).isFalse();
    }finally{release.countDown();}
    assertThat(running.get(10,TimeUnit.SECONDS)).isOne();
    active.executeOne();
    assertThat(frameState()).isEqualTo("DRAINED");
    assertThat(active.executeOne()).isZero();
    var successor=worker(new ProviderCapacityProfile("default","live","2",1,2,60,300,30));
    db.sql("update ouf_sem.discovery_provider_slot set outcome='UNCERTAIN',ended_at=null").update();
    assertThat(frameState()).isNotEqualTo("DRAINED");
    assertThat(activate(successor.configurationDigest())).isFalse();
    advance(400);
    db.sql("select ouf_sem.reconcile_discovery_slots()").query().singleRow();
    assertThat(activate(successor.configurationDigest())).isTrue();
    assertThat(activate(successor.configurationDigest())).isFalse();
    assertThatThrownBy(active::executeOne).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    var next=queue(successor,"other");
    assertThat(successor.executeOne()).isOne();
    assertThat(state(next)).isEqualTo("SUCCEEDED");
  }

  @Test void timeoutAndUrgentReturnFrom47To85FenceReservationsWithoutLosingEvidence(){
    var active=worker();
    var id=queue(active,"scope");
    var waiting=queue(active,"other");
    db.sql("update ouf_sem.discovery_request set created_at=timestamp '1900-01-01' where request_id=?").param(id).update();
    // Stop immediately before dispatch, leaving a V33 reservation and V27 physical cell.
    var stopped=new AssertionError("fixture crash");
    var crash=worker(new BoundedGatewayClient(config.connectTimeout()){
      @Override Response postForm(URI base,URI uri,String form,Duration timeout,int limit,Set<String> media,DiscoveryTraffic traffic){
        traffic.acquire();
        throw stopped;
      }
    });
    assertThatThrownBy(crash::executeOne).isSameAs(stopped);
    assertThat(count("select count(*) from ouf_sem.discovery_attempt where code='RESERVED'")).isOne();
    drain();
    advance(31);
    assertThat(frameState()).isEqualTo("DRAIN_FAILED");
    assertThat(worker().executeOne()).isZero();
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(0,600,'replay')").query(Boolean.class).single()).isFalse();
    assertThat(activate("LEGACY")).isFalse();
    assertLegacyClaimsDenied();
    assertThat(count("select count(*) from ouf_sem.discovery_request where state in ('PENDING','RUNNING')")).isEqualTo(2);
    assertThat(db.sql("select ouf_sem.authorize_discovery_return(0,'fixture-stop-proof')").query(Boolean.class).single()).isTrue();
    active.executeOne();
    assertThat(frameState()).isEqualTo("DRAIN_FAILED");
    advance(400);
    for(int i=0;i<5;i++)active.executeOne();
    assertThat(frameState()).isEqualTo("DRAINED");
    assertThat(activate("LEGACY")).isTrue();
    assertThat(count("select count(*) from ouf_sem.claim_discovery_owner_job(array['first']::text[])")).isZero();
    assertThat(count("select count(*) from ouf_sem.claim_discovery_job('predecessor',120)")).isZero();
    assertThat(state(id)).isEqualTo("FAILED");
    assertThat(state(waiting)).isEqualTo("FAILED");
    assertThat(count("select count(*) from ouf_sem.discovery_request where intent='term' and attempt_count=0")).isEqualTo(2);
    assertThat(count("select count(*) from ouf_sem.discovery_attempt where outcome='DEFERRED' and completed_at is not null")).isOne();
    assertThat(count("select count(*) from ouf_sem.discovery_terminal_evidence")).isEqualTo(2);
    assertThat(count("select count(*) from ouf_sem.discovery_provider_slot where outcome='RECONCILED'")).isOne();
    assertThat(db.sql("select ouf_sem.publish_discovery_candidates(?,1,'[]',0,0,0)").param(id).query(Boolean.class).single()).isFalse();
    assertThat(searches).hasValue(0);
  }

  private void assertLegacyClaimsDenied(){
    var before=db.sql("select to_jsonb(r)::text from ouf_sem.discovery_request r order by request_id").query().listOfRows();
    // #85 commits both maintenance statements before its four-argument claim.
    db.sql("select ouf_sem.reconcile_discovery_slots()").query().singleRow();
    db.sql("select ouf_sem.expire_discovery_dependency()").query().singleRow();
    assertThat(count("select count(*) from ouf_sem.claim_discovery_owner_job(array['first'],30,60,1)")).isZero();
    assertThat(count("select count(*) from ouf_sem.claim_discovery_job('old',30)")).isZero();
    assertThat(count("select count(*) from ouf_sem.claim_discovery_owner_job(array['first'])")).isZero();
    assertThat(db.sql("select to_jsonb(r)::text from ouf_sem.discovery_request r order by request_id").query().listOfRows()).isEqualTo(before);
  }

  @Test void legacyClaimsCannotEvenSweepExhaustionOutsideAnActiveLegacyFrame(){
    var service=worker();
    var id=queue(service,"exhausted");
    db.sql("update ouf_sem.discovery_request set attempt_count=128 where request_id=?").param(id).update();
    queue(service,"pending");
    assertLegacyClaimsDenied();
    drain();
    assertLegacyClaimsDenied();
    advance(31);
    assertLegacyClaimsDenied();
  }

  @Test void drainExpiresWhileDispatchWaitsForTheJobAfterCharging() throws Exception {
    var charging=new java.util.concurrent.atomic.AtomicBoolean();
    tx=new TransactionTemplate(tx.getTransactionManager()){
      @Override public <T> T execute(TransactionCallback<T> action){
        T result=super.execute(action);
        // Stop between the write-ahead commit and the enqueue transaction.
        if(charging.compareAndSet(true,false)){entered.countDown();await(release);}
        return result;
      }
    };
    var service=worker(new BoundedGatewayClient(config.connectTimeout()){
      @Override Response postForm(URI base,URI uri,String form,Duration timeout,int limit,Set<String> media,DiscoveryTraffic traffic){
        var slot=traffic.acquire();
        charging.set(true);
        return slot.dispatch(timeout,allowed->{
          searches.incrementAndGet();
          throw new AssertionError("dispatch after drain expiry");
        });
      }
    });
    UUID id=queue(service,"scope");
    drain();
    var running=pool.submit(service::executeOne);
    await(entered);
    tx.executeWithoutResult(status->{
      db.sql("select request_id from ouf_sem.discovery_request where request_id=? for update").param(id).query().singleRow();
      release.countDown();
      String waiting="""
          select count(*) from pg_locks where not granted and pg_backend_pid()=any(pg_blocking_pids(pid))
          """;
      long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
      while(count(waiting)==0 && System.nanoTime()<until)
        java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
      assertThat(count(waiting)).isOne();
      assertThat(frameState()).isEqualTo("DRAINING");
      advance(31);
      assertThat(frameState()).isEqualTo("DRAIN_FAILED");
    });
    assertThat(running.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(searches).hasValue(0);
    assertThat(count("""
        select count(*) from ouf_sem.discovery_provider_slot s join ouf_sem.discovery_request r using(request_id)
        join ouf_sem.discovery_dependency d on d.active_request=r.request_id
        where s.outcome='IN_FLIGHT' and r.attempt_count=1 and d.cumulative_attempts=1
          and least(s.expires_at,r.lease_until,d.busy_until)>clock_timestamp()
        """)).isOne();
  }

  @Test void observed429SurvivesDrainTimeoutAndUrgentReturn() throws Exception {
    server.createContext("/search",x->{x.getResponseHeaders().set("Retry-After","3600");respond(x,true,true,429);});
    var service=worker();
    var id=queue(service,"scope");
    drain();
    var sent=pool.submit(service::executeOne);
    await(entered);
    advance(31);
    assertThat(frameState()).isEqualTo("DRAIN_FAILED");
    release.countDown();
    assertThat(sent.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(state(id)).isEqualTo("RUNNING");
    assertThat(count("select count(*) from ouf_sem.discovery_candidate")).isZero();
    assertThat(count("select count(*) from ouf_sem.discovery_dependency where retry_not_before>clock_timestamp()+interval '59 minutes'")).isOne();
    assertThat(db.sql("select ouf_sem.authorize_discovery_return(0,'stop-proof')").query(Boolean.class).single()).isTrue();
    advance(400);
    for(int i=0;i<3;i++)service.executeOne();
    assertThat(activate("LEGACY")).isTrue();
    var next=legacyRequest("scope");
    assertThat(db.sql("select request_id from ouf_sem.claim_discovery_job('old',30)").query(UUID.class).single()).isEqualTo(next);
    assertThat(db.sql("select (ouf_sem.reserve_discovery_dependency(?,1,'first')->>'admitted')::boolean")
        .param(next).query(Boolean.class).single()).isFalse();
    assertThat(searches).hasValue(1);
  }

  @Test void interruptedSlotWaitKeepsTheJobRecoverableDuringDrain() throws Exception {
    server.createContext("/search",x->respond(x,true,true,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var service=worker();
    queue(service,"owner");
    var owner=pool.submit(service::executeOne);
    await(entered);
    var id=queue(service,"waiter");
    drain();
    var thread=new java.util.concurrent.atomic.AtomicReference<Thread>();
    var waiter=pool.submit(()->{
      thread.set(Thread.currentThread());
      service.executeOne();
      return Thread.interrupted();
    });
    awaitWaiters(1);
    thread.get().interrupt();
    assertThat(waiter.get(10,TimeUnit.SECONDS)).isTrue();
    assertThat(state(id)).isEqualTo("RUNNING");
    assertThat(count("select count(*) from ouf_sem.discovery_slot_waiter")).isZero();
    release.countDown();
    assertThat(owner.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(service.executeOne()).isZero();
    assertThat(frameState()).isEqualTo("DRAINING");
    advance(121);
    assertThat(db.sql("select ouf_sem.authorize_discovery_return(0,'stop-proof')").query(Boolean.class).single()).isTrue();
    service.executeOne();
    assertThat(frameState()).isEqualTo("DRAINED");
    assertThat(state(id)).isEqualTo("FAILED");
    assertThat(count("select count(*) from ouf_sem.discovery_terminal_evidence where attempt_count=0")).isOne();
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void oldReplicaCannotGrantRecoveryEvenWhenTheSuccessorHasTheSameDigest(boolean same){
    server.createContext("/search",x->respond(x,true,false,503));
    var previous=workerWithLimit(1);
    queue(previous,"scope");
    assertThat(previous.executeOne()).isOne();
    var incident=db.sql("select incident_id from ouf_sem.discovery_dependency where state='PAUSED_EXHAUSTED'").query(UUID.class).single();
    long generation=count("select generation from ouf_sem.discovery_dependency");
    var stale=new DiscoveryOperations(db,previous);
    advance(10);
    assertThat(legacyResume(incident,generation)).isEmpty();
    drain();
    assertThat(legacyResume(incident,generation)).isEmpty();
    assertThat(candidateResume(incident,generation,previous.configurationDigest(),0)).isEmpty();
    advance(31);
    assertThat(db.sql("select ouf_sem.authorize_discovery_return(0,'stop-proof')").query(Boolean.class).single()).isTrue();
    previous.executeOne();
    var successor=workerWithLimit(same?1:4);
    assertThat(activate(successor.configurationDigest())).isTrue();
    assertThat(legacyResume(incident,generation)).isEmpty();
    assertThat(candidateResume(incident,generation,successor.configurationDigest(),0)).isEmpty();
    assertThat(candidateResume(incident,generation,"f".repeat(64),1)).isEmpty();
    assertThatThrownBy(()->tx.execute(status->stale.resume(incident,generation,"operator","tenant","issuer","decision","repair")))
        .hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    assertThat(count("select count(*) from ouf_sem.discovery_recovery_session")).isZero();
    var current=new DiscoveryOperations(db,successor);
    var receipt=tx.execute(status->current.resume(incident,generation,"operator","tenant","issuer","decision","repair"));
    assertThat(legacyResume(incident,generation)).isEmpty();
    assertThat(tx.execute(status->current.resume(incident,generation,"operator","tenant","issuer","decision","repair"))
        .sessionId()).isEqualTo(receipt.sessionId());
    assertThat(count("select attempt_limit from ouf_sem.discovery_recovery_session")).isEqualTo(same?1L:4L);
  }

  private java.util.Optional<UUID> legacyResume(UUID incident,long generation){
    return db.sql("""
        select ouf_sem.resume_discovery_dependency(?,?,'operator','tenant','issuer','decision','repair',3600,128)
        """).param(incident).param(generation).query(UUID.class).optional();
  }

  private java.util.Optional<UUID> candidateResume(UUID incident,long generation,String digest,long frame){
    return db.sql("""
        select ouf_sem.resume_discovery_dependency(?,?,'operator','tenant','issuer','decision','repair',600,1,?,?)
        """).param(incident).param(generation).param(digest).param(frame).query(UUID.class).optional();
  }

  @Test void legacyAndCandidateRenewalsFollowActivationWithAnUnchangedIncident(){
    server.createContext("/search",x->respond(x,true,false,503));
    var service=workerWithLimit(1);
    queue(service,"scope");
    assertThat(service.executeOne()).isOne();
    UUID incident=db.sql("select incident_id from ouf_sem.discovery_dependency").query(UUID.class).single();
    long generation=count("select generation from ouf_sem.discovery_dependency");
    advance(10);
    drain();
    advance(31);
    assertThat(db.sql("select ouf_sem.authorize_discovery_return(0,'stop-proof')").query(Boolean.class).single()).isTrue();
    service.executeOne();
    assertThat(legacyResume(incident,generation)).isEmpty();
    assertThat(activate("LEGACY")).isTrue();
    assertThat(candidateResume(incident,generation,service.configurationDigest(),1)).isEmpty();
    // Prove the legacy grant, then keep the same exhausted dependency for the handoff.
    tx.executeWithoutResult(status->{
      var session=legacyResume(incident,generation);
      assertThat(session).isPresent();
      assertThat(legacyResume(incident,generation)).isEqualTo(session);
      assertThat(count("select attempt_limit from ouf_sem.discovery_recovery_session")).isEqualTo(128);
      status.setRollbackOnly();
    });
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(1,30,'freeze')").query(Boolean.class).single()).isTrue();
    assertThat(legacyResume(incident,generation)).isEmpty();
    var successor=workerWithLimit(1);
    assertThat(successor.executeOne()).isZero();
    assertThat(db.sql("select ouf_sem.activate_discovery_frame(1,?,'upgrade')")
        .param(successor.configurationDigest()).query(Boolean.class).single()).isTrue();
    assertThat(legacyResume(incident,generation)).isEmpty();
    assertThat(candidateResume(incident,generation,successor.configurationDigest(),2)).isPresent();
    assertThat(count("select attempt_limit from ouf_sem.discovery_recovery_session")).isOne();
  }

  private DiscoveryService workerWithLimit(int limit){
    var policy=new DiscoveryRecoveryPolicy(Duration.ofMinutes(10),limit,List.of(Duration.ofSeconds(5)),
        Duration.ofSeconds(30),0.2,Duration.ofMinutes(2),Duration.ofSeconds(1));
    return new DiscoveryService(db,List.of(new LiveCatalogProvider(config,json)),new SafeRdfParser(),
        json,tx,null,new ProviderCapacityProfile("default","first","1",1,1,60,300,30),
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,policy);
  }

  @Test void onlyAuthorizedReturnRetiresWaitingReadsAndPreservesTheHold(){
    server.createContext("/search",x->{x.getResponseHeaders().set("Retry-After","90000");respond(x,true,false,429);});
    var active=worker();
    UUID id=queue(active,"scope");
    assertThat(active.executeOne()).isOne();
    var before=db.sql("select * from ouf_sem.discovery_dependency").query().singleRow();
    assertThat(before).containsEntry("state","PAUSED_EXHAUSTED").containsEntry("cumulative_attempts",1L);
    assertThat(db.sql("select retry_not_before>budget_deadline from ouf_sem.discovery_dependency")
        .query(Boolean.class).single()).isTrue();
    UUID dependent=queue(active,"scope");
    assertThat(active.executeOne()).isOne();
    assertThat(searches).hasValue(1);
    assertThat(db.sql("""
        select r.attempt_count=0 and r.recovery_state='RETRY_WAIT'
          and r.next_attempt_at>=d.retry_not_before and d.incident_id is not null
        from ouf_sem.discovery_request r join ouf_sem.discovery_dependency d
          on d.scope_subject=r.created_by_subject and d.provider_id='first' where r.request_id=?
        """).param(dependent).query(Boolean.class).single()).isTrue();
    drain();
    active.executeOne();
    assertThat(state(id)).isEqualTo("PENDING");
    assertThat(state(dependent)).isEqualTo("PENDING");
    advance(31);
    assertThat(db.sql("select ouf_sem.authorize_discovery_return(0,'stop-proof')").query(Boolean.class).single()).isTrue();
    active.executeOne();
    active.executeOne();
    assertThat(state(dependent)).isEqualTo("FAILED");
    assertThat(count("select count(*) from ouf_sem.discovery_terminal_evidence")).isEqualTo(2);
    assertThat(count("select count(*) from ouf_sem.discovery_incident where state='OPEN'")).isOne();
    assertThat(frameState()).isEqualTo("DRAINED");
    assertThat(state(id)).isEqualTo("FAILED");
    assertThat(db.sql("select * from ouf_sem.discovery_dependency").query().singleRow()).isEqualTo(before);
    assertThat(count("""
        select count(*) from ouf_sem.discovery_terminal_evidence e join ouf_sem.discovery_incident i using(incident_id)
        where i.state='OPEN' and e.attempt_count=1 and e.recovery_state='RETRY_WAIT'
        """)).isOne();
  }

  @BeforeAll static void startDatabase(){postgres.start();}
  @AfterAll static void stopDatabase(){postgres.stop();}

  @BeforeEach void setup() throws IOException {
    var source=new DriverManagerDataSource(postgres.getJdbcUrl(),postgres.getUsername(),postgres.getPassword());
    var flyway=Flyway.configure().dataSource(source).schemas("ouf_sem").cleanDisabled(false).load();
    flyway.clean();
    flyway.migrate();
    db=JdbcClient.create(source);
    db.sql("create schema if not exists pet_clock").update();
    db.sql("create table if not exists pet_clock.offset_seconds(id boolean primary key, seconds integer not null)").update();
    db.sql("insert into pet_clock.offset_seconds values(true,0) on conflict(id) do update set seconds=0").update();
    db.sql("""
        create or replace function pet_clock.clock_timestamp() returns timestamptz language sql volatile as $$
          select pg_catalog.clock_timestamp()+make_interval(secs=>seconds) from pet_clock.offset_seconds
        $$
        """).update();
    var properties=new java.util.Properties();
    properties.setProperty("options","-c search_path=pet_clock,pg_catalog,public,ouf_sem");
    source.setConnectionProperties(properties);
    tx=new TransactionTemplate(new JdbcTransactionManager(source));
    server=HttpServer.create(new InetSocketAddress("localhost",0),0);
    server.setExecutor(pool);
    server.start();
    config=CatalogFixture.config(URI.create("http://localhost:"+server.getAddress().getPort()),
        "/search","/fetch",Duration.ofSeconds(2),Duration.ofSeconds(20),8192,5,List.of("https://terms.example.test/"));
  }
  @AfterEach void stop(){release.countDown();server.stop(0);pool.shutdownNow();}

  DiscoveryService worker(){return worker(new BoundedGatewayClient(config.connectTimeout()));}
  DiscoveryService worker(BoundedGatewayClient client){
    var adapter=new LiveCatalogProvider(config,client,json,Clock.systemUTC());
    return new DiscoveryService(db,List.of(adapter),new SafeRdfParser(),json,tx);
  }
  DiscoveryService worker(ProviderCapacityProfile profile){
    var adapter=new LiveCatalogProvider(config,new BoundedGatewayClient(config.connectTimeout()),json,Clock.systemUTC());
    return new DiscoveryService(db,List.of(adapter),new SafeRdfParser(),json,tx,null,profile);
  }
  void awaitWaiters(int expected) throws InterruptedException {
    long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
    while(count("select count(*) from ouf_sem.discovery_slot_waiter")!=expected && System.nanoTime()<until)
      Thread.sleep(10);
    assertThat(count("select count(*) from ouf_sem.discovery_slot_waiter")).isEqualTo(expected);
  }
  UUID queue(DiscoveryService worker,String scope){return worker.request("CLASS","term",List.of(),scope,CatalogFixture.terms("term"));}
  int metric(String metric){
    return db.sql("select amount from ouf_sem.discovery_slot_metrics where metric=?").param(metric).query(Integer.class).single();
  }
  String state(UUID id){
    return db.sql("select state from ouf_sem.discovery_request where request_id=?").param(id).query(String.class).single();
  }
  long count(String sql){return db.sql(sql).query(Long.class).single();}
  void advance(int seconds){
    db.sql("update pet_clock.offset_seconds set seconds=seconds+?").param(seconds).update();
    assertThat(db.sql("select clock_timestamp() >= pg_catalog.clock_timestamp()+make_interval(secs=>seconds-1) from pet_clock.offset_seconds")
        .query(Boolean.class).single()).isTrue();
  }
  void respond(HttpExchange exchange,boolean search,boolean hold,int status) throws IOException {
    respond(exchange,search,hold,status,entered);
  }
  void respond(HttpExchange exchange,boolean search,boolean hold,int status,CountDownLatch arrivals) throws IOException {
    peak.accumulateAndGet(active.incrementAndGet(),Math::max);
    try(exchange){
      (search?searches:fetches).incrementAndGet();
      if(hold){arrivals.countDown();await(release);}
      if(status==429 && !exchange.getResponseHeaders().containsKey("Retry-After"))exchange.getResponseHeaders().set("Retry-After","1800");
      exchange.getResponseHeaders().set("Content-Type",search?"application/json":"text/turtle");
      String body=search?searchResponse:"<"+java.net.URLDecoder.decode(exchange.getRequestURI().getRawQuery().substring(4),UTF_8)
          +"> a <urn:fixture:Class> .";
      byte[] bytes=body.getBytes(UTF_8);
      exchange.getResponseHeaders().set("X-OUF-Catalog","first");
      exchange.getResponseHeaders().set("X-OUF-Authority","HIGH");
      exchange.getResponseHeaders().set("X-OUF-RDF-Scope","OUTGOING_ASSERTED_SUBJECT_TRIPLES");
      exchange.sendResponseHeaders(status,bytes.length);
      exchange.getResponseBody().write(bytes);
    }finally{active.decrementAndGet();}
  }
  static void await(CountDownLatch latch){
    try{assertThat(latch.await(10,TimeUnit.SECONDS)).isTrue();}
    catch(InterruptedException e){Thread.currentThread().interrupt();throw new AssertionError(e);}
  }

  @Test @DisplayName("SEM-55F-01 two replicas share one physical slot across scopes and routes")
  void concurrency() throws Exception {
    server.createContext("/search",x->respond(x,true,false,200));
    server.createContext("/fetch",x->respond(x,false,fetches.get()==0,200));
    var first=worker();
    var second=worker();
    UUID a=queue(first,"tenant-a/subject-a");
    var running=pool.submit(first::executeOne);
    await(entered);
    try{
      UUID b=queue(second,"tenant-b/subject-b");
      var waiting=pool.submit(second::executeOne);
      awaitWaiters(1);
      assertThat(metric("slotOccupancy")).isOne();
      assertThat(metric("slotWaits")).isOne();
      assertThat(state(b)).isEqualTo("RUNNING");
      assertThat(count("select sum(amount) from ouf_sem.discovery_job_traffic where metric='searchSent'")).isOne();
      assertThat(count("select count(*) from ouf_sem.discovery_job_traffic where request_id='"+b+"'")).isZero();
      release.countDown();
      assertThat(running.get(10,TimeUnit.SECONDS)).isOne();
      assertThat(waiting.get(10,TimeUnit.SECONDS)).isOne();
      assertThat(state(a)).isEqualTo("SUCCEEDED");
      assertThat(state(b)).isEqualTo("SUCCEEDED");
      assertThat(peak).hasValue(1);
      assertThat(searches).hasValue(2);
      assertThat(fetches).hasValue(2);
      assertThat(count("select acquisitions from ouf_sem.discovery_provider_capacity")).isEqualTo(4);
      assertThat(metric("slotOccupancy")).isZero();
    }finally{release.countDown();}
  }

  @Test void slowOwnerSurvivesStartupAndPollingByAnotherReplica() throws Exception {
    server.createContext("/search",x->respond(x,true,true,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var first=worker();
    var id=queue(first,"slow");
    var running=pool.submit(first::executeOne);
    await(entered);
    try {
      db.sql("update ouf_sem.discovery_execution set started_at=now()-interval '2 days'").update();
      var second=worker();
      second.initializeFrame();
      assertThat(second.executeOne()).isZero();
      assertThat(db.sql("select request_id from ouf_sem.discovery_execution").query(UUID.class).single()).isEqualTo(id);
    } finally {release.countDown();}
    assertThat(running.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(state(id)).isEqualTo("SUCCEEDED");
    assertThat(count("select count(*) from ouf_sem.discovery_execution")).isZero();
  }

  @Test void startupRetiresOnlyUnarchivedMarkersAfterCompletion(){
    server.createContext("/search",x->respond(x,true,false,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var first=worker();
    UUID id=queue(first,"completed");
    assertThat(first.executeOne()).isOne();
    assertThat(state(id)).isEqualTo("SUCCEEDED");
    db.sql("""
        insert into ouf_sem.discovery_execution(execution_id,request_id,worker_generation,frame_generation,stopped_by_decision)
        select gen_random_uuid(),request_id,worker_generation,0,proof from ouf_sem.discovery_request
        cross join (values (null),('prior-stop')) evidence(proof) where request_id=?
        """).param(id).update();
    worker().initializeFrame();
    assertThat(db.sql("select stopped_by_decision from ouf_sem.discovery_execution").query(String.class).single())
        .isEqualTo("prior-stop");
    assertThat(db.sql("select ouf_sem.discovery_quiescent()").query(Boolean.class).single()).isTrue();
  }

  private DiscoveryService mirrorWorker(Path directory,String pin){
    var mirror=OntopiaMirrorProviderTest.provider(directory,pin,OntopiaSnapshot.ONTO);
    return new DiscoveryService(db,List.of(mirror,new LiveCatalogProvider(config,json)),new SafeRdfParser(),json,tx);
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void restartResolvesRejectionsOnceForAllSubjects(boolean missing,@org.junit.jupiter.api.io.TempDir Path temp) throws Exception {
    server.createContext("/search",x->respond(x,true,false,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var directory=temp.resolve("mirror");
    OntopiaSnapshotBuilder.write(OntopiaMirrorProviderTest.fixture(),directory);
    var pin=OntopiaMirrorProviderTest.manifestPin(directory);
    var artifact=directory.resolve(OntopiaSnapshot.ARTIFACT);
    byte[] valid=Files.readAllBytes(artifact);
    Files.writeString(artifact,"invalid");
    var rejected=mirrorWorker(directory,pin);
    UUID failed=queue(rejected,"mirror");
    assertThat(rejected.executeOne()).isOne();
    assertThat(state(failed)).isEqualTo("FAILED");
    advance(901);
    var stillRejected=mirrorWorker(directory,pin);
    queue(stillRejected,"mirror");
    stillRejected.executeOne();
    assertThat(count("select count(*) from ouf_sem.discovery_incident where state='OPEN' and code='ONTOPIA_SNAPSHOT_REJECTED'")).isOne();
    assertThat(count("select count(*) from ouf_sem.discovery_attempt")).isOne();
    queue(rejected,"other");
    rejected.executeOne();
    Files.write(artifact,valid);
    advance(901);
    rejected.executeOne();
    assertThat(count("select count(*) from ouf_sem.discovery_dependency where state='BLOCKED'")).isEqualTo(2);
    long generations=count("select sum(generation) from ouf_sem.discovery_dependency");
    var path=missing?temp.resolve("absent"):directory;
    var first=mirrorWorker(path,pin);
    var second=mirrorWorker(path,pin);
    first.initializeFrame();
    assertThat(first.configurationDigest()).isNotEqualTo(rejected.configurationDigest());
    drain();
    rejected.executeOne();
    assertThat(count("select count(*) from ouf_sem.discovery_incident where state='OPEN'")).isEqualTo(2);
    assertThat(activate(first.configurationDigest())).isTrue();
    var start=new CyclicBarrier(2);
    var one=pool.submit(()->{start.await(5,TimeUnit.SECONDS);return first.executeOne();});
    var two=pool.submit(()->{start.await(5,TimeUnit.SECONDS);return second.executeOne();});
    assertThat(one.get(10,TimeUnit.SECONDS)).isZero();
    assertThat(two.get(10,TimeUnit.SECONDS)).isZero();
    assertThat(count("select sum(generation) from ouf_sem.discovery_dependency where state='HEALTHY'")).isEqualTo(generations+2);
    assertThat(count("select count(*) from ouf_sem.discovery_incident where state='RESOLVED'")).isEqualTo(2);
    assertThat(count("select count(*) from ouf_sem.discovery_attempt")).isEqualTo(2);
    var next=first.request("CLASS","comune",List.of("it"),"mirror",CatalogFixture.terms("comune"));
    assertThat(second.executeOne()).isOne();
    assertThat(state(next)).isEqualTo("SUCCEEDED");
    assertThat(searches).hasValue(missing?1:0);
    assertThat(state(failed)).isEqualTo("FAILED");
  }

  @Test @DisplayName("SEM-55F-02 lost process, uncertain reservation and explicit reconciliation on the original job")
  void crash() throws Exception {
    // Lose the worker after an actual HTTP response, before its release commit.
    server.createContext("/search",x->respond(x,true,false,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var crash=new AssertionError("stopped after dispatch");
    var abandoned=new java.util.concurrent.atomic.AtomicReference<DiscoveryTraffic.Reservation>();
    var first=worker(new BoundedGatewayClient(config.connectTimeout()){
      @Override Response postForm(URI base,URI uri,String form,Duration timeout,int limit,
          Set<String> media,DiscoveryTraffic traffic){
        return super.postForm(base,uri,form,timeout,limit,media,new DiscoveryTraffic(){
          @Override public Reservation acquire(){
            var slot=traffic.acquire();
            abandoned.set(slot);
            return new Reservation(){
              @Override public <T> T dispatch(Duration budget,java.util.function.Function<Duration,T> start){
                return slot.dispatch(budget,start);
              }
              @Override public void finish(Outcome outcome,Duration retryAfter){throw crash;}
            };
          }
          @Override public void sent(Route route,String resource){traffic.sent(route,resource);}
        });
      }
    });
    UUID id=queue(first,"tenant-a/subject-a");
    assertThatThrownBy(first::executeOne).isSameAs(crash);
    // A hard kill skips finally. Restore the exact registration left by the claim.
    db.sql("""
        insert into ouf_sem.discovery_execution(execution_id,request_id,worker_generation,frame_generation)
        select gen_random_uuid(),request_id,worker_generation,0 from ouf_sem.discovery_request where request_id=?
        """).param(id).update();
    worker().initializeFrame();
    assertThat(count("select count(*) from ouf_sem.discovery_execution")).isOne();
    advance(121);
    var changed=worker(new ProviderCapacityProfile("default","live","2",1,2,60,300,30));
    assertThatThrownBy(changed::executeOne).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    var successor=worker();
    var waiting=pool.submit(successor::executeOne);
    awaitWaiters(1);
    assertThat(count("select count(*) from ouf_sem.discovery_execution where worker_generation=1")).isZero();
    assertThat(count("select count(*) from ouf_sem.discovery_provider_capacity where profile_version='1'")).isOne();
    advance(31);
    assertThat(waiting.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(metric("slotOccupancy")).isOne();
    assertThat(metric("slotUncertain")).isOne();
    assertThat(metric("slotWaits")).isOne();
    assertThat(searches).hasValue(1);
    assertThat(count("select count(*) from ouf_sem.discovery_provider_owner")).isOne();
    assertThat(count("select count(*) from ouf_sem.discovery_request")).isOne();
    advance(180);
    db.sql("select ouf_sem.reconcile_discovery_slots()").query().singleRow();
    assertThat(metric("slotOccupancy")).isZero();
    assertThat(db.sql("select outcome from ouf_sem.discovery_provider_slot").query(String.class).single()).isEqualTo("RECONCILED");
    assertThat(successor.executeOne()).isOne();
    assertThat(state(id)).isEqualTo("SUCCEEDED");
    assertThat(count("select count(*) from ouf_sem.discovery_provider_capacity where profile_version='1'")).isOne();
    assertThat(count("select count(*) from ouf_sem.discovery_request")).isOne();
    assertThat(count("select count(*) from ouf_sem.discovery_candidate")).isOne();
    assertThatThrownBy(()->abandoned.get().dispatch(Duration.ofSeconds(1),t->searches.incrementAndGet()))
        .isInstanceOf(RuntimeException.class);
    assertThat(db.sql("select ouf_sem.discovery_quiescent()").query(Boolean.class).single()).isTrue();
    assertThat(searches).hasValue(2);
  }

  @ParameterizedTest(name="SEM-55F-03 stale {0} after claim cannot send or publish")
  @ValueSource(strings={"job","dependency"})
  void staleBeforeTransport(String fence) throws Exception {
    var first=worker(new BoundedGatewayClient(config.connectTimeout(),()->{
      entered.countDown();await(release);return "fixture";
    }));
    server.createContext("/search",x->respond(x,true,false,200));
    UUID id=queue(first,"tenant-a/subject-a");
    var running=pool.submit(first::executeOne);
    await(entered);
    if(fence.equals("job"))advance(121);
    else db.sql("update ouf_sem.discovery_dependency set generation=generation+1").update();
    release.countDown();
    assertThat(running.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(state(id)).isEqualTo("RUNNING");
    assertThat(searches).hasValue(0);
    assertThat(count("select count(*) from ouf_sem.discovery_job_traffic")).isZero();
    assertThat(count("select count(*) from ouf_sem.audit_event where event_type='DISCOVERY_COMPLETED'")).isZero();
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void crashInsideDispatchSlowsTheSameReadEvenBeforeHttpAcceptance(boolean accepted){
    server.createContext("/search",x->{respond(x,true,false,200);entered.countDown();});
    var crash=new AssertionError("lost before dispatch returned");
    var first=worker(new BoundedGatewayClient(config.connectTimeout()){
      @Override Response postForm(URI base,URI uri,String form,Duration timeout,int limit,
          Set<String> media,DiscoveryTraffic traffic){
        return super.postForm(base,uri,form,timeout,limit,media,new DiscoveryTraffic(){
          @Override public Reservation acquire(){
            var slot=traffic.acquire();
            return new Reservation(){
              @Override public <T> T dispatch(Duration budget,java.util.function.Function<Duration,T> start){
                return slot.dispatch(budget,allowed->{
                  if(accepted){
                    start.apply(allowed);
                    await(entered);
                  }
                  throw crash;
                });
              }
              // Simulate process loss, including the absence of a finish callback.
            };
          }
        });
      }
    });
    UUID id=queue(first,"scope-after-send");
    db.sql("update ouf_sem.discovery_request set recovery_attempt_limit=1 where request_id=?").param(id).update();
    assertThatThrownBy(first::executeOne).isSameAs(crash);
    assertThat(searches).hasValue(accepted?1:0);
    assertThat(count("select attempt_count from ouf_sem.discovery_request")).isOne();
    assertThat(count("select cumulative_attempts from ouf_sem.discovery_dependency")).isOne();
    assertThat(count("select count(*) from ouf_sem.discovery_provider_slot where outcome='IN_FLIGHT'")).isOne();
    advance(301); // Both lease and slot have expired, the one-hour job budget has not.
    assertThat(worker().executeOne()).isOne();
    assertThat(db.sql("select recovery_state from ouf_sem.discovery_request").query(String.class).single())
        .isEqualTo("RETRY_WAIT");
    assertThat(db.sql("select outcome,code from ouf_sem.discovery_attempt").query().singleRow())
        .containsEntry("outcome","LEASE_EXPIRED").containsEntry("code","PROVIDER_RESULT_UNPROVEN");
    assertThat(worker().executeOne()).isZero();
    assertThat(searches).hasValue(accepted?1:0);
    assertThat(count("select count(*) from ouf_sem.discovery_provider_owner")).isZero();
    server.createContext("/fetch",x->respond(x,false,false,200));
    advance(901);
    assertThat(worker().executeOne()).isOne();
    assertThat(state(id)).isEqualTo("SUCCEEDED");
    assertThat(count("select attempt_count from ouf_sem.discovery_request")).isEqualTo(2);
  }

  @Test void stoppedBeforeFirstSendDoesNotSpendTheOnlyAttempt(){
    var stopped=new AssertionError("process lost before slot acquisition");
    var client=new BoundedGatewayClient(config.connectTimeout(),()->{throw stopped;});
    var initial=worker(client);
    UUID id=queue(initial,"scope-before-send");
    db.sql("update ouf_sem.discovery_request set recovery_attempt_limit=1 where request_id=?").param(id).update();
    assertThatThrownBy(initial::executeOne).isSameAs(stopped);
    assertThat(count("select attempt_count from ouf_sem.discovery_request")).isZero();
    assertThat(count("select cumulative_attempts from ouf_sem.discovery_dependency")).isZero();
    assertThat(count("select count(*) from ouf_sem.discovery_attempt where code='RESERVED'")).isOne();
    advance(121);
    server.createContext("/search",x->respond(x,true,false,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    assertThat(worker().executeOne()).isOne();
    assertThat(state(id)).isEqualTo("SUCCEEDED");
    assertThat(count("select attempt_count from ouf_sem.discovery_request")).isOne();
    assertThat(count("select cumulative_attempts from ouf_sem.discovery_dependency")).isOne();
    assertThat(db.sql("select outcome from ouf_sem.discovery_attempt order by generation").query(String.class).list())
        .containsExactly("DEFERRED","SUCCESS");
    assertThat(count("select count(*) from ouf_sem.discovery_incident")).isZero();
    assertThat(searches).hasValue(1);
  }

  @Test @DisplayName("SEM-55F-03 late physical response cannot publish candidates")
  void lateResponse() throws Exception {
    server.createContext("/search",x->respond(x,true,false,200));
    server.createContext("/fetch",x->respond(x,false,true,200));
    var first=worker();
    UUID id=queue(first,"tenant-a/subject-a");
    var running=pool.submit(first::executeOne);
    await(entered);
    advance(121);
    release.countDown();
    assertThat(running.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(state(id)).isEqualTo("RUNNING");
    assertThat(count("select count(*) from ouf_sem.discovery_candidate")).isZero();
    assertThat(count("select count(*) from ouf_sem.audit_event where event_type='DISCOVERY_COMPLETED'")).isZero();
    assertThat(metric("slotUncertain")).isOne();
    db.sql("select ouf_sem.reconcile_discovery_slots()").query().singleRow();
    assertThat(metric("slotOccupancy")).isZero(); // positive end evidence, before the maximum horizon
  }

  @Test @DisplayName("SEM-55F-03 subject lease spans final parsing and publication")
  void staleAfterSlotRelease() throws Exception {
    server.createContext("/search",x->respond(x,true,false,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var parser=org.mockito.Mockito.mock(SafeRdfParser.class);
    org.mockito.Mockito.when(parser.parse(org.mockito.ArgumentMatchers.any(byte[].class),
        org.mockito.ArgumentMatchers.eq("text/turtle"))).thenAnswer(call->{
          entered.countDown();await(release);
          return new SafeRdfParser().parse(call.getArgument(0),call.getArgument(1));
        });
    var provider=new LiveCatalogProvider(config,new BoundedGatewayClient(config.connectTimeout()),json,Clock.systemUTC());
    var first=new DiscoveryService(db,List.of(provider),parser,json,tx);
    UUID id=queue(first,"tenant-a/subject-a");
    var running=pool.submit(first::executeOne);
    await(entered);
    try{
      assertThat(metric("slotOccupancy")).isZero();
      assertThat(db.sql("select active_request from ouf_sem.discovery_dependency").query(UUID.class).single()).isEqualTo(id);
      var second=worker();
      UUID waiting=queue(second,"tenant-a/subject-a");
      assertThat(second.executeOne()).isZero();
      assertThat(db.sql("select attempt_count from ouf_sem.discovery_request where request_id=?")
          .param(waiting).query(Integer.class).single()).isZero();
      db.sql("update ouf_sem.discovery_dependency set generation=generation+1").update();
    }finally{release.countDown();}
    assertThat(running.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(state(id)).isEqualTo("RUNNING");
    assertThat(count("select count(*) from ouf_sem.discovery_candidate")).isZero();
    assertThat(count("select count(*) from ouf_sem.audit_event where event_type='DISCOVERY_COMPLETED'")).isZero();
  }

  @Test @DisplayName("SEM-55F-04 known 429 releases capacity and resumes the same logical owner")
  void backoff(){
    server.createContext("/search",x->respond(x,true,false,searches.get()==0?429:200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var worker=worker();
    UUID id=queue(worker,"tenant-a/subject-a");
    assertThat(worker.executeOne()).isOne();
    assertThat(db.sql("""
        select r.next_attempt_at >= a.started_at+interval '30 minutes' and r.next_attempt_at=d.next_attempt_at and d.retry_not_before<=d.next_attempt_at
          and r.lease_until is null and d.busy_until is null and r.recovery_state='RETRY_WAIT'
        from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
        join ouf_sem.discovery_dependency d using(scope_subject,provider_id) where r.request_id=?
        """).param(id).query(Boolean.class).single()).isTrue();
    assertThat(metric("slotOccupancy")).isZero();
    assertThat(metric("slotUncertain")).isZero();
    var successor=worker();
    assertThat(successor.executeOne()).isZero();
    assertThat(db.sql("select count(*) from ouf_sem.discovery_provider_owner where request_id=?")
        .param(id).query(Long.class).single()).isOne();
    advance(1801);
    assertThat(successor.executeOne()).isOne();
    assertThat(state(id)).isEqualTo("SUCCEEDED");
    assertThat(count("select count(*) from ouf_sem.discovery_request")).isOne();
    assertThat(count("select count(*) from ouf_sem.discovery_provider_owner")).isZero();
    assertThat(count("select amount from ouf_sem.discovery_job_traffic where metric='http429' and origin='UNKNOWN'")).isOne();
  }

  @Test
  void largeRetryAfterKeepsTheHoldWithReadableJobAndCandidatePage() {
    server.createContext("/search",exchange->{
      try(exchange){
        searches.incrementAndGet();
        exchange.getResponseHeaders().set("Retry-After",Long.toString(Long.MAX_VALUE));
        exchange.sendResponseHeaders(429,-1);
      }
    });
    var provider=new LiveCatalogProvider(config,new BoundedGatewayClient(config.connectTimeout()),json,Clock.systemUTC());
    List<SemanticDiscoveryProvider> providers=List.of(provider);
    var worker=new DiscoveryService(db,providers,new SafeRdfParser(),json,tx);
    var jobs=new DiscoveryJobService(db,worker,providers,json);
    String actor="tenant-a/subject-a", key="large-retry-after-key";
    var request=jobs.request("CLASS","term",List.of(),actor,key,CatalogFixture.terms("term"));
    var id=(UUID)request.get("requestId");

    assertThat(worker.executeOne()).isOne();
    assertThat(db.sql("""
        select r.recovery_state='RETRY_WAIT' and isfinite(r.next_attempt_at)
          and d.state='PAUSED_EXHAUSTED' and d.next_attempt_at is null and not isfinite(d.retry_not_before)
        from ouf_sem.discovery_request r join ouf_sem.discovery_dependency d on d.scope_subject=r.created_by_subject
        where r.request_id=? and d.provider_id='first'
        """).param(id).query(Boolean.class).single()).isTrue();
    var status=jobs.status(id,actor);
    assertThat(status).containsEntry("state","PENDING").containsEntry("recoveryState","RETRY_WAIT")
        .containsEntry("errorCode","SEM_DISCOVERY_RATE_LIMITED");
    assertThat(jobs.request("CLASS","term",List.of(),actor,key,CatalogFixture.terms("term"))).isEqualTo(status);
    var page=jobs.candidatePage(id,actor,1,false,null);
    assertThat(page.recoveryState()).isEqualTo(DiscoveryJobService.RecoveryState.RETRY_WAIT);
    assertThat(page.candidates()).isEmpty();
    assertThat(worker.executeOne()).isZero();
    assertThat(searches).hasValue(1);
  }

  @Test void sameReadAndOneIncidentAfter48HoursWithoutAProbe(){
    var calls=new AtomicInteger();
    var provider=new SemanticDiscoveryProvider(){
      public String providerId(){return "first";}
      public List<Candidate> search(Query query){
        if(calls.incrementAndGet()<=193)throw new BoundedGatewayClient.ProviderFailure("PROVIDER_HTTP_503");
        return List.of();
      }
    };
    java.util.function.Supplier<DiscoveryService> restart=()->new DiscoveryService(db,List.of(provider),new SafeRdfParser(),
        json,tx,null,new ProviderCapacityProfile("default","first","1",1,1,60,300,30),
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,new DiscoveryRecoveryPolicy(Duration.ofHours(24),1,
            List.of(Duration.ofSeconds(5)),Duration.ofMinutes(15),0,Duration.ofMinutes(2),Duration.ofSeconds(1)));
    var id=queue(restart.get(),"scope");
    for(int i=0;i<=192;i++){
      assertThat(restart.get().executeOne()).isOne();
      assertThat(calls).hasValue(i+1);
      assertThat(state(id)).isEqualTo("PENDING");
      assertThat(count("select count(*) from ouf_sem.discovery_incident where state='OPEN'")).isOne();
      assertThat(count("select count(*) from ouf_sem.discovery_request where recovery_state='RETRY_WAIT' and next_attempt_at between clock_timestamp()+interval '14 minutes' and clock_timestamp()+interval '15 minutes'")).isOne();
      advance(900);
    }
    assertThat(restart.get().executeOne()).isOne();
    assertThat(state(id)).isEqualTo("SUCCEEDED");
    assertThat(count("select count(*) from ouf_sem.discovery_incident")).isOne();
    assertThat(count("select count(*) from ouf_sem.discovery_incident where state='RESOLVED'")).isOne();
    assertThat(count("select count(*) from ouf_sem.discovery_recovery_session")).isZero();
    assertThat(count("select cumulative_attempts from ouf_sem.discovery_dependency")).isEqualTo(194);
  }

  @ParameterizedTest @CsvSource({"false,2","true,2","false,3601","false,172800"})
  @DisplayName("SEM-55F-01 denied GET consumes no fetch quota")
  void deniedFetch(boolean waitExceedsBudget,int downtime) throws Exception {
    var fetchReady=new CountDownLatch(1);
    var allowFetch=new CountDownLatch(1);
    var credentials=new AtomicInteger();
    var client=new BoundedGatewayClient(config.connectTimeout(),()->{
      if(credentials.incrementAndGet()==2){fetchReady.countDown();await(allowFetch);}
      return "fixture";
    });
    var a=waitExceedsBudget?new DiscoveryService(db,List.of(new LiveCatalogProvider(config,client,json,Clock.systemUTC())),
        new SafeRdfParser(),json,tx,null,new ProviderCapacityProfile("default","first","1",1,1,60,300,30),
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,
        new DiscoveryRecoveryPolicy(Duration.ofSeconds(100),128,List.of(Duration.ofSeconds(5)),
            Duration.ofSeconds(900),0,Duration.ofSeconds(120),Duration.ofSeconds(120))):worker(client);
    server.createContext("/search",x->respond(x,true,searches.get()>0,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    UUID original=queue(a,"tenant-a/subject-a");
    db.sql("update ouf_sem.discovery_request set attempt_count=127 where request_id=?").param(original).update();
    var first=pool.submit(a::executeOne);
    await(fetchReady); // A is between search and required GET, with no physical slot.
    assertThat(metric("slotOccupancy")).isZero();
    var b=waitExceedsBudget?a:worker();
    queue(b,"tenant-b/subject-b");
    var second=pool.submit(b::executeOne);
    await(entered);
    try{
      db.sql("update ouf_sem.discovery_request set lease_until=least(lease_until,clock_timestamp()+interval '65 seconds') where request_id=?")
          .param(original).update();
      allowFetch.countDown();
      awaitWaiters(1);
      assertThat(db.sql("""
          select w.wait_until=r.lease_until-interval '60 seconds' and w.wait_until<w.started_at+interval '30 seconds'
          from ouf_sem.discovery_slot_waiter w join ouf_sem.discovery_request r using(request_id) where r.request_id=?
          """).param(original).query(Boolean.class).single()).isTrue();
      advance(6);
      assertThat(first.get(10,TimeUnit.SECONDS)).isOne();
      assertThat(fetches).hasValue(0);
      assertThat(state(original)).isEqualTo("PENDING");
      assertThat(new DiscoveryJobService(db,a,List.of(),json).status(original,"tenant-a/subject-a"))
          .containsEntry("errorCode","SEM_DISCOVERY_PROVIDER_SLOT_BUSY");
      assertThat(metric("slotWaits")).isOne();
      assertThat(count("select count(*) from ouf_sem.discovery_incident where code='SEM_DISCOVERY_PROVIDER_SLOT_BUSY' and state='OPEN'")).isOne();
      assertThat(count("select count(*) from ouf_sem.discovery_fetch_traffic")).isZero();
      assertThat(db.sql("""
          select r.attempt_count=128 and r.recovery_state='RETRY_WAIT' and r.last_error_code='SEM_DISCOVERY_PROVIDER_SLOT_BUSY'
            and r.next_attempt_at between clock_timestamp()+interval '14 minutes' and clock_timestamp()+interval '15 minutes'
            and a.completed_at is null and a.outcome is null and d.active_request=r.request_id
            and d.busy_until is null and r.lease_until is null and d.attempts=1
          from ouf_sem.discovery_request r join ouf_sem.discovery_attempt a using(request_id)
          join ouf_sem.discovery_dependency d using(scope_subject,provider_id) where r.request_id=?
          """).param(original).query(Boolean.class).single()).isTrue();
    }finally{allowFetch.countDown();release.countDown();}
    assertThat(second.get(10,TimeUnit.SECONDS)).isOne();
    advance(downtime);
    if(downtime<900){
      assertThat(a.executeOne()).isZero();
      advance(900-downtime);
    }
    assertThat(a.executeOne()).isOne();
    assertThat(state(original)).isEqualTo("SUCCEEDED");
    assertThat(count("select count(*) from ouf_sem.discovery_incident where code='SEM_DISCOVERY_PROVIDER_SLOT_BUSY' and state='RESOLVED'")).isOne();
    assertThat(db.sql("select attempt_count from ouf_sem.discovery_request where request_id=?")
        .param(original).query(Integer.class).single()).isEqualTo(128);
    assertThat(db.sql("select cumulative_attempts from ouf_sem.discovery_dependency where active_request is null and scope_subject=?")
        .param("tenant-a/subject-a").query(Long.class).single()).isOne();
  }

  @Test @DisplayName("D-141 legacy publication is possible only after the occupied frame is drained")
  void predecessorCanFinishAfterHandoff() throws Exception {
    server.createContext("/search",x->respond(x,true,true,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var candidate=worker();
    queue(candidate,"tenant-a/subject-a");
    var first=pool.submit(candidate::executeOne);
    await(entered);
    try{
      assertThat(metric("slotOccupancy")).isOne();
      assertLegacyClaimsDenied();
      drain();
      assertThat(activate("LEGACY")).isFalse();
    }finally{release.countDown();}
    assertThat(first.get(10,TimeUnit.SECONDS)).isOne();
    candidate.executeOne();
    assertThat(activate("LEGACY")).isTrue();
    UUID prior=legacyRequest("tenant-b/subject-b");
    assertThat(db.sql("select request_id from ouf_sem.claim_discovery_job('predecessor',120)")
        .query(UUID.class).single()).isEqualTo(prior);
    long token=db.sql("select (ouf_sem.reserve_discovery_dependency(?,1,'first','1.0.3')->>'generation')::bigint")
        .param(prior).query(Long.class).single();
    db.sql("insert into ouf_sem.discovery_traffic_count values(?,'searchSent','','',1)").param(prior).update();
    assertThat(db.sql("select ouf_sem.finish_discovery_dependency(?,1,'first',?,'SUCCESS',null,0)")
        .param(prior).param(token).query(Boolean.class).single()).isTrue();
    assertThat(db.sql("select ouf_sem.publish_discovery_candidates(?,1,'[]',0,0,0)").param(prior).query(Boolean.class).single()).isTrue();
    assertThat(db.sql("select amount from ouf_sem.discovery_job_traffic where request_id=? and metric='searchSent'")
        .param(prior).query(Long.class).single()).isOne();
  }

  @Test @DisplayName("SEM-55F-05 four jobs each finish one search and five GETs in FIFO order on two replicas")
  void fairPhysicalSends() throws Exception {
    // Check every grant against the oldest durable intent, including a newcomer
    // racing to reacquire immediately after its previous GET.
    db.sql("""
        create function ouf_sem.pet_fifo() returns trigger language plpgsql as $$
        declare head uuid;
        begin
          select id into head from ouf_sem.discovery_slot_waiter order by ticket limit 1;
          if head is not null and head<>new.reservation then raise exception 'PET_FIFO_OVERTAKE'; end if;
          return new;
        end $$
        """).update();
    db.sql("""
        create trigger pet_fifo after insert or update of reservation on ouf_sem.discovery_provider_slot
        for each row execute function ouf_sem.pet_fifo()
        """).update();
    searchResponse=json.writeValueAsString(java.util.Map.of("results",java.util.Map.of("bindings",
        java.util.stream.IntStream.range(0,5).mapToObj(i->java.util.Map.of("resource",java.util.Map.of("value",TERM+i),
            "label",java.util.Map.of("value","term"))).toList())));
    server.createContext("/search",x->respond(x,true,searches.get()==0,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var replicas=List.of(worker(),worker());
    var runs=new java.util.ArrayList<Future<Integer>>();
    var jobs=new java.util.ArrayList<UUID>();
    try {
      for(int i=0;i<4;i++){
        var replica=replicas.get(i%2);
        jobs.add(queue(replica,"scope-"+i));
        runs.add(pool.submit(replica::executeOne));
        if(i==0)await(entered);
        else awaitWaiters(i);
      }
      assertThat(db.sql("select request_id from ouf_sem.discovery_slot_waiter order by ticket").query(UUID.class).list())
          .containsExactlyElementsOf(jobs.subList(1,4));
    } finally {release.countDown();}
    for(var run:runs)assertThat(run.get(30,TimeUnit.SECONDS)).isOne();
    assertThat(peak).hasValue(1);
    assertThat(searches).hasValue(4);
    assertThat(fetches).hasValue(20);
    assertThat(metric("slotWaits")).isGreaterThanOrEqualTo(3);
    assertThat(count("select count(*) from ouf_sem.discovery_slot_waiter")).isZero();
    assertThat(count("select count(*) from ouf_sem.discovery_request where state='SUCCEEDED' and worker_generation=1 and attempt_count=1")).isEqualTo(4);
    assertThat(count("select count(*) from ouf_sem.discovery_candidate")).isEqualTo(20);
    assertThat(count("select count(*) from ouf_sem.discovery_job_traffic where metric='searchSent' and amount=1")).isEqualTo(4);
    assertThat(count("select count(*) from ouf_sem.discovery_job_traffic where metric='getSent' and amount=5")).isEqualTo(4);
    assertThat(count("select sum(amount) from ouf_sem.discovery_job_traffic where metric='getRepeated'")).isZero();
  }

  @Test @DisplayName("SEM-55F-06 drain A before B, including later GETs from the A worker")
  void profileRollout() throws Exception {
    server.createContext("/search",x->respond(x,true,searches.get()==0,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var a=worker(new ProviderCapacityProfile("default","logical","A",1,1,60,300,30));
    var b=worker(new ProviderCapacityProfile("default","logical","B",1,2,60,300,30));
    UUID original=queue(a,"scope-a");
    var first=pool.submit(a::executeOne);
    await(entered);
    var deadline=db.sql("select budget_deadline from ouf_sem.discovery_request where request_id=?")
        .param(original).query(java.time.OffsetDateTime.class).single();
    try{
      assertThatThrownBy(()->queue(b,"scope-b")).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
      drain();
      assertThat(metric("slotOccupancy")).isOne();
      assertThat(activate(b.configurationDigest())).isFalse();
    }finally{release.countDown();}
    assertThat(first.get(10,TimeUnit.SECONDS)).isOne();
    a.executeOne();
    assertThat(activate(b.configurationDigest())).isTrue();
    UUID next=queue(b,"scope-b");
    assertThat(b.executeOne()).isOne();
    assertThat(count("select count(*) from ouf_sem.discovery_provider_capacity where profile_version='B'")).isOne();
    assertThat(state(original)).isEqualTo("SUCCEEDED");
    assertThat(state(next)).isEqualTo("SUCCEEDED");
    assertThat(db.sql("select budget_deadline from ouf_sem.discovery_request where request_id=?")
        .param(original).query(java.time.OffsetDateTime.class).single()).isEqualTo(deadline);
    assertThat(count("select count(*) from ouf_sem.discovery_request where attempt_count=1")).isEqualTo(2);
    assertThat(count("select count(*) from ouf_sem.discovery_incident")).isZero();
  }

  @Test @DisplayName("SEM-55F-05 a cancelled head cannot dispatch or hold the FIFO")
  void cancelledWaiter() throws Exception {
    server.createContext("/search",x->respond(x,true,searches.get()==0,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var worker=worker();
    queue(worker,"scope-holder");
    var holder=pool.submit(worker::executeOne);
    await(entered);
    UUID revoked=queue(worker,"scope-revoked");
    var head=pool.submit(worker::executeOne);
    awaitWaiters(1);
    UUID next=queue(worker,"scope-next");
    var follower=pool.submit(worker::executeOne);
    try {
      awaitWaiters(2);
      db.sql("""
          update ouf_sem.discovery_request set state='CANCELLED',recovery_state='CANCELLED',
            worker_generation=worker_generation+1,lease_until=null where request_id=?
          """).param(revoked).update();
      assertThat(head.get(8,TimeUnit.SECONDS)).isOne();
      awaitWaiters(1);
    } finally {release.countDown();}
    assertThat(holder.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(follower.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(state(next)).isEqualTo("SUCCEEDED");
    assertThat(state(revoked)).isEqualTo("CANCELLED");
    assertThat(db.sql("select count(*) from ouf_sem.discovery_job_traffic where request_id=?")
        .param(revoked).query(Long.class).single()).isZero();
  }

  @ParameterizedTest(name="SEM-55F-06 inconsistent {0} blocks only its scope")
  @ValueSource(strings={"installation","logical","values"})
  void inconsistentConfiguration(String mismatch){
    server.createContext("/search",x->respond(x,true,false,200));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var first=worker(new ProviderCapacityProfile("default","logical","A",1,1,60,300,30));
    queue(first,"scope-a");
    assertThat(first.executeOne()).isOne();
    var changed=worker(new ProviderCapacityProfile(mismatch.equals("installation")?"other":"default",
        mismatch.equals("logical")?"other":"logical","A",1,mismatch.equals("values")?2:1,60,300,30));
    assertThatThrownBy(()->queue(changed,"scope-b")).hasMessage("SEM_DISCOVERY_FRAME_NOT_DRAINED");
    drain();
    first.executeOne();
    assertThat(activate(changed.configurationDigest())).isTrue();
    UUID id=queue(changed,"scope-b");
    assertThat(changed.executeOne()).isOne();
    assertThat(new DiscoveryJobService(db,changed,List.of(),json).status(id,"scope-b"))
        .containsEntry("errorCode","DISCOVERY_CAPACITY_CONFIG_DRIFT");
    assertThat(db.sql("""
        select recovery_state='BLOCKED' and last_error_code='DISCOVERY_CAPACITY_CONFIG_DRIFT'
        from ouf_sem.discovery_request where request_id=?
        """).param(id).query(Boolean.class).single()).isTrue();
    assertThat(count("select count(*) from ouf_sem.discovery_provider_capacity")).isOne();
    assertThat(searches).hasValue(1);
  }

  @Test @DisplayName("SEM-55F-01 configured capacity admits two concurrent replicas and defers the third")
  void configuredCapacity() throws Exception {
    var both=new CountDownLatch(2);
    server.createContext("/search",x->respond(x,true,true,200,both));
    server.createContext("/fetch",x->respond(x,false,false,200));
    var profile=new ProviderCapacityProfile("default","logical","1",1,2,120,300,30);
    var a=worker(profile);var b=worker(profile);var c=worker(profile);
    queue(a,"tenant-a/subject-a");queue(b,"tenant-a/subject-b");
    var first=pool.submit(a::executeOne);var second=pool.submit(b::executeOne);
    try{
      await(both);
      UUID third=queue(c,"tenant-b/subject-c");
      assertThat(c.executeOne()).isOne();
      assertThat(state(third)).isEqualTo("PENDING");
      assertThat(metric("slotOccupancy")).isEqualTo(2);
      assertThat(metric("slotWaits")).isOne();
    }finally{release.countDown();}
    assertThat(first.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(second.get(10,TimeUnit.SECONDS)).isOne();
    assertThat(peak).hasValue(2);
    assertThat(searches).hasValue(2);
    assertThat(metric("slotOccupancy")).isZero();
  }

  @Test void installationBoundsAreValidated(){
    assertThatThrownBy(()->new ProviderCapacityProfile("","logical","1",1,1,120,300,30)).isInstanceOf(IllegalArgumentException.class);
    for(int bad:List.of(0,33))
      assertThatThrownBy(()->new ProviderCapacityProfile("default","logical","1",1,bad,120,300,30)).isInstanceOf(IllegalArgumentException.class);
    for(int bad:List.of(0,121))
      assertThatThrownBy(()->new ProviderCapacityProfile("default","logical","1",1,1,bad,300,30)).isInstanceOf(IllegalArgumentException.class);
    for(int bad:List.of(119,86401))
      assertThatThrownBy(()->new ProviderCapacityProfile("default","logical","1",1,1,120,bad,30)).isInstanceOf(IllegalArgumentException.class);
    for(int bad:List.of(0,121))
      assertThatThrownBy(()->new ProviderCapacityProfile("default","logical","1",1,1,60,300,bad)).isInstanceOf(IllegalArgumentException.class);
  }
}

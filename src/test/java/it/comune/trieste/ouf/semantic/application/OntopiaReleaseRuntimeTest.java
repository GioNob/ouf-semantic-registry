package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.OntopiaReleaseTest.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.boot.availability.*;
import org.springframework.boot.health.actuate.endpoint.HttpCodeStatusMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"ouf.semantic.row-model.live-catalog=true",
    "ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.catalogs="})
abstract class OntopiaRuntimeFixture extends IsolatedDiscoveryContext {
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  @Autowired DiscoveryService discovery;
  @TempDir Path temp;
  static final String TENANT = "d180";
  final Clock clock = Clock.systemUTC();

  RowModelOutbox queue() { return new RowModelOutbox(db, tx, TENANT, "e".repeat(64), clock); }
  OntopiaPublication publisher(Path dir) throws Exception {
    return new OntopiaPublication(db, discovery, RowModelMirror.settings(dir), "D-180");
  }

  RowModelCatalog worker(Path dir, int epoch, RowModelOutbox queue) throws Exception {
    return worker(dir, epoch, queue, publisher(dir));
  }

  RowModelCatalog worker(Path dir, int epoch, RowModelOutbox queue, OntopiaPublication publisher) throws Exception {
    var config = RowModelMirror.settings(dir);
    var mirror = new OntopiaMirrorProvider(config, true);
    var base = JSON.createObjectNode().put("version","v1").put("publicationSetId",new UUID(0,0).toString());
    base.put("turtle","").putArray("valueMaps");
    var catalog = Files.writeString(temp.resolve("catalog"), canonical(base));
    var pins = Files.writeString(temp.resolve("release"), JSON.createObjectNode().put("epoch",epoch)
        .put("catalogHash",hash(base)).put("mirrorManifestSha256",config.manifestSha256()).toString());
    return new RowModelCatalog(pins,catalog,config,queue,mirror,new RowModelCatalogAttempts(db,tx,TENANT,clock),
        new LiveCatalog(db,TENANT,publisher));
  }

  UUID member(UUID set, String iri) {
    return db.queryForObject("select revision_id from ouf_sem.semantic_publication_member where publication_set_id=? and semantic_id=?",
        UUID.class,set,iri);
  }

  Map<String,Object> publication(Path dir) throws Exception {
    return new OntopiaPublicationStatus(db, RowModelMirror.settings(dir), true, TENANT).read();
  }

  void serving(RowModelCatalog catalog, RowModelCatalog.Release release) {
    var app = mock(ApplicationAvailability.class);
    when(app.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
    var health = new RowModelRemoteConfiguration().readinessStateHealthIndicator(catalog, app);
    assertThat(HttpCodeStatusMapper.DEFAULT.getStatusCode(health.health().getStatus())).isEqualTo(200);
    assertThat(catalog.snapshot().revision()).isEqualTo(release.revision());
  }


}

class OntopiaRetirementRuntimeTest extends OntopiaRuntimeFixture {
  @Autowired GovernanceService governance;
  @Autowired SemanticReadService reads;

  @Test void retiringPredecessorKeepsTheSuccessorSearchable() throws Exception {
    var first=temp.resolve("first");
    RowModelMirror.load(first,TTL);
    var initial=worker(first,1,queue());
    var gateway=mock(RowModelGateway.class);
    queue().deliver(gateway,initial.poll().revision());
    var published=initial.poll();
    queue().deliver(gateway,published.revision());
    var before=member(published.view().catalog().publicationSetId(),A+"focale");
    var second=temp.resolve("second");
    RowModelMirror.load(second,TTL.replace("Focale","Focale aggiornata"));
    var after=member(worker(second,2,queue()).poll().view().catalog().publicationSetId(),A+"focale");
    assertThat(after).isNotEqualTo(before);
    var id=db.queryForObject("select artifact_id from ouf_sem.artifact_revision where revision_id=?",UUID.class,before);
    assertThat(governance.retiredRevision(id)).isEqualTo(before);
    governance.lifecycle(before,"RETIRED","reviewer","HUMAN","fixture","fixture");
    assertThat(db.queryForObject("select lifecycle_status from ouf_sem.artifact_revision where revision_id=?",
        String.class,before)).isEqualTo("RETIRED");
    assertThat(reads.search(A+"focale","ACTIVE",5,null,null,null,null))
        .extracting(row->row.get("revision_id")).contains(after);
  }
}

class OntopiaReleaseRuntimeTest extends OntopiaRuntimeFixture {
  // The actual Onboarding call is in the outbox, after admission. Every retry
  // must announce the very same set and event, even across a window change.
  private void onboardingReturnsAfter48Hours(RowModelCatalog worker, RowModelCatalog.Release release) {
    var gateway = mock(RowModelGateway.class);
    var start = clock.instant();
    var now = new java.util.concurrent.atomic.AtomicReference<>(start);
    var events = new HashSet<String>();
    doAnswer(call -> {
      events.add(read(call.getArgument(0,byte[].class)).required("eventId").asText());
      if (now.get().isBefore(start.plus(Duration.ofHours(48)))) throw new RowModelGateway.Unavailable(Duration.ZERO);
      return null;
    }).when(gateway).catalogChanged(any());
    for (int step=0; step<=160; step++) {
      now.set(start.plusSeconds(step * 1080L));
      var queue = new RowModelOutbox(db,tx,TENANT,"e".repeat(64),Clock.fixed(now.get(),ZoneOffset.UTC));
      var current = worker.poll().revision();
      assertThat(current).isEqualTo(release.revision());
      queue.deliver(gateway,current);
      assertThat(queue.pending()).isEqualTo(step < 160 ? 1 : 0);
    }
    verify(gateway,times(161)).catalogChanged(any());
    assertThat(events).hasSize(1);
    assertThat(db.queryForObject("select count(*) from ouf_sem.ontopia_release",Integer.class)).isOne();
  }

  private void emptyExclusionsAndDurableRejection(RowModelGateway gateway) throws Exception {
    var dir = temp.resolve("clean");
    RowModelMirror.load(dir, LiveCatalogTest.TURTLE + """
        @prefix cv: <https://w3id.org/italia/controlled-vocabulary/test/> .
        @prefix clv: <https://w3id.org/italia/onto/CLV/> .
        cv:item a <http://www.w3.org/2004/02/skos/core#Concept> ; clv:hasIdentifier cv:id .
        cv:id clv:identifierType "test" ; <https://w3id.org/italia/onto/l0/identifier> "001" .
        """);
    assertThat(publication(dir)).isEqualTo(Map.of("status","PENDING"));
    var corrected = worker(dir,4,queue());

    var published = corrected.poll();
    serving(corrected, published);
    assertThat(db.queryForObject("""
        select count(*) from ouf_sem.semantic_publication_member where publication_set_id=? and semantic_id in (?,?)
        """, Integer.class, published.view().catalog().publicationSetId(),
        "https://w3id.org/italia/controlled-vocabulary/test/item",
        "https://w3id.org/italia/controlled-vocabulary/test/id")).isZero();
    assertThat(publication(dir)).isEqualTo(Map.of("status","PUBLISHED","incidentOpen",false,"commit","a".repeat(40),
        "manifestSha256",RowModelMirror.settings(dir).manifestSha256(),
        "classes",2L,"properties",2L,"relations",0L,"excluded",List.of()));
    var changed = temp.resolve("changed");
    RowModelMirror.load(changed, TTL.replace("Focale","Successiva"));
    var attempts = new RowModelCatalogAttempts(db,tx,TENANT,clock);
    var pin = new RowModelCatalog.Pins(4,"sha256:"+"b".repeat(64),RowModelMirror.settings(changed).manifestSha256());
    attempts.failed(attempts.begin(pin.toString()),pin.toString());
    assertThat(publication(changed)).isEqualTo(Map.of("status","REJECTED","reason","CATALOG_REJECTED"));
    var other = temp.resolve("other");
    RowModelMirror.load(other, TTL.replace("Focale","Nuova"));
    assertThat(publication(other)).isEqualTo(Map.of("status","PENDING"));
    db.update("update ouf_sem.row_model_catalog_load set state='EXHAUSTED',rejected_pin=null where tenant_id=?",TENANT);
    assertThat(publication(other)).containsEntry("status","WAITING").containsEntry("reason","CATALOG_PAUSED")
        .containsEntry("incidentOpen",true).containsKey("retryAt");
  }

  @Test void restartFencesRollbackDeltaHistoryAndOneNotification() throws Exception {
    var first = temp.resolve("first");
    RowModelMirror.load(first, TTL);
    assertThat(publication(first)).isEqualTo(Map.of("status","PENDING"));
    assertThat(db.queryForObject("select ouf_sem.begin_discovery_drain(0,60,'fixture')", Boolean.class)).isTrue();
    assertThat(discovery.executeOne()).isZero();
    assertThat(db.queryForObject("select state from ouf_sem.discovery_drain_status", String.class)).isEqualTo("DRAINED");
    discovery = new DiscoveryService(org.springframework.jdbc.core.simple.JdbcClient.create(db),
        List.of(new OntopiaMirrorProvider(RowModelMirror.settings(first), true)),
        new it.comune.trieste.ouf.semantic.domain.SafeRdfParser(), JSON, tx);
    discovery.initializeFrame();
    var replica = worker(first,1,queue());
    var base = replica.poll();
    serving(replica, base);
    assertThat(replica.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.WAITING_FOR_FRAME);
    assertThat(queue().pending()).isZero();
    assertThat(db.queryForObject("select ouf_sem.activate_discovery_frame(0,?,'fixture')",
        Boolean.class,discovery.configurationDigest())).isTrue();

    var attempts = new RowModelCatalogAttempts(db,tx,TENANT,clock).publication(publisher(first).identity(),1);
    var lost = attempts.begin("test");
    assertThat(replica.poll()).isSameAs(base);
    assertThat(replica.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.FOLLOWING);
    serving(replica,base);
    db.update("update ouf_sem.ontopia_publication_attempt set next_at=now() where token=?",lost.token());
    var broken = spy(queue());
    doAnswer(call -> {
      call.callRealMethod();
      throw new RowModelCatalog.Temporary();
    }).when(broken).observePublication(any());
    var interrupted = worker(first,1,broken);
    assertThat(interrupted.poll().revision()).isEqualTo(base.revision());
    serving(interrupted,base);
    var retry = db.queryForObject("select next_at from ouf_sem.ontopia_publication_attempt",
        java.sql.Timestamp.class);
    assertThat(publication(first)).isEqualTo(Map.of("status","WAITING","incidentOpen",false,"reason","PUBLICATION_PAUSED",
        "retryAt",retry.toInstant().toString()));
    assertThat(db.queryForObject("select count(*) from ouf_sem.semantic_publication_set",Integer.class)).isZero();
    assertThat(queue().pending()).isZero();
    assertThat(db.queryForObject("select attempts from ouf_sem.ontopia_publication_attempt",Integer.class)).isEqualTo(2);
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_catalog_load",Integer.class)).isZero();
    // Both former limits have passed. Restarts and concurrent polls see the same open incident.
    db.update("""
        update ouf_sem.ontopia_publication_attempt set next_at=now(), attempts=170,
          deadline=now()-interval '24 hours', failing_since=now()-interval '48 hours'
        """);
    var since = db.queryForObject("select failing_since from ouf_sem.ontopia_publication_attempt",java.sql.Timestamp.class).toInstant();
    var delayed = worker(first,1,broken);
    assertThat(delayed.poll().revision()).isEqualTo(base.revision());
    serving(delayed,base);
    assertThat(delayed.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PAUSED);
    assertThat(db.queryForObject("""
        select state='PAUSED' and attempts=171 and failing_since=? and next_at > now()+interval '14 minutes'
        from ouf_sem.ontopia_publication_attempt
        """,Boolean.class,java.sql.Timestamp.from(since))).isTrue();
    assertThat(worker(first,1,queue()).poll().revision()).isEqualTo(base.revision());
    assertThat(publication(first)).containsEntry("incidentOpen",true);
    db.update("update ouf_sem.ontopia_publication_attempt set next_at=now()");
    var leader = spy(publisher(first));
    var preparing = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    doAnswer(call -> {
      preparing.countDown();
      assertThat(resume.await(15,TimeUnit.SECONDS)).isTrue();
      return call.callRealMethod();
    }).when(leader).prepare(any(),any(),any());
    var primary = worker(first,1,queue(),leader);
    RowModelCatalog.Release release;
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var pending = pool.submit(primary::poll);
      try {
        assertThat(preparing.await(10,TimeUnit.SECONDS)).isTrue();
        assertThat(publication(first)).containsEntry("incidentOpen",true);
        serving(primary,base);
        assertThat(replica.poll()).isSameAs(base);
        serving(replica,base);
      } finally { resume.countDown(); }
      release = pending.get(30,TimeUnit.SECONDS);
    }
    serving(primary,release);
    serving(replica,release);
    assertThat(replica.poll().evaluator().table().property(B+"inversa").domains()).containsExactly(A+"Strumento");
    assertThat(db.queryForObject("select attempts from ouf_sem.ontopia_release",Integer.class)).isEqualTo(172);
    assertThat(publication(first)).containsEntry("incidentOpen",false);
    assertThat(db.queryForObject("select count(*) from ouf_sem.ontopia_publication_attempt",Integer.class)).isZero();
    assertThatThrownBy(() -> attempts.publish(lost, () -> fail("expired worker"))).isInstanceOf(RowModelCatalog.Temporary.class);
    var set = release.view().catalog().publicationSetId();
    var before = member(set, A+"focale");
    assertThat(release.evaluator().table().property(B+"inversa").domains()).containsExactly(A+"Strumento");
    assertThat(worker(first,1,queue()).poll().view()).isEqualTo(release.view());
    assertThat(queue().pending()).isOne();
    onboardingReturnsAfter48Hours(primary,release);
    var gateway = mock(RowModelGateway.class);

    var second = temp.resolve("second");
    RowModelMirror.load(second, TTL.replace("Focale", "Focale aggiornata")
        .replace("m:alternativa", "m:nuova") + "m:locale a owl:Class .");
    db.update("""
        insert into ouf_sem.semantic_artifact(artifact_id,semantic_id,artifact_type,namespace,local_name,
          owner_ref,authority_ref,origin_kind) values(gen_random_uuid(),?,'CLASS',?,'locale','owner','owner','LOCAL')
        """,B+"locale", B);
    assertThat(publication(second)).isEqualTo(Map.of("status","PENDING"));
    var change = worker(second,2,queue());

    var next = change.poll();
    assertThat(publication(second)).isEqualTo(Map.of("status","PUBLISHED","incidentOpen",false,"commit","a".repeat(40),
        "manifestSha256",RowModelMirror.settings(second).manifestSha256(),
        "classes",3L,"properties",6L,"relations",0L,"excluded",List.of(
            Map.of("iri",B+"ciclo","reason","Dominio mancante"),
            Map.of("iri",B+"incompleta","reason","Codominio mancante"),
            Map.of("iri",B+"locale","reason","IRI già presente nel catalogo"),
            Map.of("iri",B+"orfana","reason","Dominio mancante"))));
    assertThat(publication(first)).doesNotContainEntry("status","PUBLISHED");
    var updated = next.view().catalog().publicationSetId();
    assertThat(updated).isNotEqualTo(set);
    assertThat(member(updated,A+"focale")).isNotEqualTo(before);
    assertThat(member(updated,A+"Strumento")).isEqualTo(member(set,A+"Strumento"));
    assertThat(member(updated,B+"nuova")).isNotNull();
    assertThat(db.queryForObject("select lifecycle_status from ouf_sem.artifact_revision where revision_id=?",
        String.class,member(set,B+"alternativa"))).isEqualTo("RETIRED");
    assertThat(db.queryForObject("select content_bytes from ouf_sem.revision_rdf_snapshot where revision_id=?",
        byte[].class,before)).isNotEmpty();
    assertThat(db.queryForObject("select outcome from ouf_sem.ontopia_result where publication_set_id=? and semantic_id=?",
        String.class,updated,B+"locale")).isEqualTo("CONFLICT");
    assertThat(db.queryForObject("select count(*) from ouf_sem.approval_decision",Integer.class)).isZero();
    assertThat(db.queryForObject("select count(*) from ouf_sem.semantic_publication_set",Integer.class)).isEqualTo(2);
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_live_catalog",Integer.class)).isEqualTo(2);
    assertThat(queue().pending()).isOne();
    queue().deliver(gateway, next.revision());
    assertThat(queue().pending()).isZero();
    var rollback = worker(first,3,queue());
    assertThatThrownBy(rollback::poll).isInstanceOf(RowModelCatalog.Updating.class);
    assertThat(queue().pending()).isZero();
    assertThat(publication(first)).containsEntry("status","REJECTED").containsEntry("reason","ONTOPIA_SUPERSEDED")
        .containsEntry("incidentOpen",false).containsKey("retryAt");
    assertThatThrownBy(rollback::snapshot).isInstanceOf(RowModelCatalog.Updating.class);
    db.update("update ouf_sem.ontopia_publication_attempt set next_at=now()");
    var restarted = worker(first,3,queue());
    assertThatThrownBy(restarted::poll).isInstanceOf(RowModelCatalog.Updating.class);
    assertThat(restarted.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.REJECTED);
    assertThat(db.queryForObject("select attempts from ouf_sem.ontopia_publication_attempt",Integer.class)).isEqualTo(2);
    assertThat(db.queryForObject("select count(*) from ouf_sem.ontopia_release",Integer.class)).isEqualTo(2);
    emptyExclusionsAndDurableRejection(gateway);
  }

  // Measured on request, alone: it needs a database without publications.
  @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="mirror.db.dir", matches=".+")
  void measurePostgres() throws Exception {
    var before = size();
    long start = System.nanoTime();
    var w = worker(Path.of(System.getProperty("mirror.db.dir")),100,queue());
    long loaded = System.nanoTime();
    w.poll();
    assertThat(w.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PUBLISHED);
    System.out.printf("D180 Postgres load %.3fs publish %.3fs database delta %d bytes%n",
        (loaded-start)/1e9,(System.nanoTime()-loaded)/1e9,size()-before);
  }

  private long size() {
    return db.queryForObject("select pg_database_size(current_database())",Long.class);
  }
}

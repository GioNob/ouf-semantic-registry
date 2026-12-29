package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.OntopiaReleaseTest.A;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.JSON;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

abstract class OntopiaSwitchFixture extends OntopiaRuntimeFixture {
  @Autowired SemanticReadService reads;
  @Autowired ReferenceBatchService batches;
  @Autowired ProposalCommandService commands;
  @Autowired GovernanceService governance;
  static final String LOCAL = A+"Locale", NEW = A+"nuova";
  final RowModelGateway gateway = mock(RowModelGateway.class);

  static String key() { return UUID.randomUUID().toString(); }
  static UUID id(Object value) { return UUID.fromString(value.toString()); }

  UUID approvedClass() {
    var revision = id(commands.create(TENANT,"author","HUMAN",key(),
        new CreateArtifact(LOCAL,"CLASS",A,"Locale","owner","authority","1.0.0",
            Map.of("it","Definizione locale"),Map.of()),"fixture").get("revisionId"));
    var validation = commands.validate(TENANT,"author",key(),revision,0);
    var review = commands.review(TENANT,"author","HUMAN",key(),revision,0,
        id(validation.get("validation_run_id")),"fixture");
    var decision = governance.decide(id(review.get("challengeId")),"APPROVED","reviewer","HUMAN","fixture","fixture");
    governance.publish(revision,id(decision.get("decisionId")),key(),(String)review.get("targetContentHash"),
        "author","HUMAN","fixture");
    return revision;
  }

  void activate(Path dir, long prior) throws Exception {
    assertThat(db.queryForObject("select ouf_sem.begin_discovery_drain(?,60,'fixture')",Boolean.class,prior)).isTrue();
    assertThat(discovery.executeOne()).isZero();
    var successor = new DiscoveryService(JdbcClient.create(db),
        List.of(new OntopiaMirrorProvider(RowModelMirror.settings(dir),true)),new SafeRdfParser(),JSON,tx,
        null,ProviderCapacityProfile.defaults(),DiscoverySourcePolicy.MIRROR_ONLY,DiscoveryRecoveryPolicy.defaults(),
        "fixture",true,"D-180");
    successor.initializeFrame();
    assertThat(db.queryForObject("select ouf_sem.activate_discovery_frame(?,?,'fixture')",
        Boolean.class,prior,successor.configurationDigest())).isTrue();
    assertThatThrownBy(discovery::requireActiveFrame).hasMessage(DiscoveryFrame.DENIED);
    discovery = successor;
    assertThat(discovery.requireActiveFrame()).isEqualTo(prior+1);
  }

  UUID published(RowModelCatalog worker) {
    var release = worker.poll();
    assertThat(worker.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PUBLISHED);
    assertThat(queue().pending()).isOne();
    queue().deliver(gateway,release.revision());
    assertThat(queue().pending()).isZero();
    return release.view().catalog().publicationSetId();
  }

}

class OntopiaLossRuntimeTest extends OntopiaSwitchFixture {
  @Test void brokenCopiesKeepThePublishedSetAndItsCsvReferences() throws Exception {
    var first=temp.resolve("active");
    RowModelMirror.load(first,LiveCatalogTest.TURTLE);
    activate(first,0);
    var original=published(worker(first,1,queue()));
    for (String iri : List.of(A+"Strumento",A+"focale")) {
      db.update("""
          insert into ouf_sem.semantic_consumer_reference(consumer_type,consumer_id,semantic_id,revision_id,publication_set_id)
          values ('PRACTICE',?,?,?,?)
          """,iri,iri,member(original,iri),original);
    }
    int epoch=1;
    for (var reason : List.of("ONTOPIA_AMBIGUOUS_IDENTITY","ONTOPIA_REMOVAL_UNPROVEN","ONTOPIA_ABNORMAL_LOSS")) {
      var dir=temp.resolve(reason);
      var ttl=LiveCatalogTest.TURTLE;
      switch (reason) {
        case "ONTOPIA_AMBIGUOUS_IDENTITY" -> RowModelMirror.load(dir,ttl+"x:Strumento a owl:DatatypeProperty .");
        case "ONTOPIA_REMOVAL_UNPROVEN" -> RowModelMirror.load(dir,Map.of(
            "Ontologie/Fixture/v1.0/other.ttl",ttl.replace("Strumento","Nuovo")));
        default -> RowModelMirror.load(dir,ttl.replace("Strumento","Nuovo").replace("focale","altra"));
      }
      activate(dir,epoch++);
      var replacement=worker(dir,epoch,queue());
      assertThatThrownBy(replacement::poll).isInstanceOf(RowModelCatalog.Updating.class);
      assertThatThrownBy(replacement::snapshot).isInstanceOf(RowModelCatalog.Updating.class);
      assertThat(publication(dir)).containsEntry("status","REJECTED").containsEntry("reason",reason);
      if (reason.equals("ONTOPIA_ABNORMAL_LOSS")) assertThat(publication(dir)).containsEntry("incidentOpen",true);
      assertThat(queue().pending()).isZero();
      assertThat(db.queryForObject("select publication_set_id from ouf_sem.row_model_live_catalog",UUID.class))
          .isEqualTo(original);
      for(String iri : List.of(A+"Strumento",A+"focale"))
        assertThat(reads.exact(iri,member(original,iri),original).status()).isEqualTo("ACTIVE");
    }
  }

}

class OntopiaReturnRuntimeTest extends OntopiaSwitchFixture {
  private UUID resumeOnce(Path first) throws Exception {
    var broken = spy(queue());
    doAnswer(call -> {
      call.callRealMethod();
      throw new RowModelCatalog.Temporary();
    }).when(broken).observePublication(any());
    var interrupted = worker(first,3,broken);
    assertThatThrownBy(interrupted::poll).isInstanceOf(RowModelCatalog.Updating.class);
    assertThat(interrupted.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PAUSED);
    assertThat(publication(first)).containsEntry("status","WAITING");
    assertThat(queue().pending()).isZero();
    assertThat(db.queryForObject("select count(*) from ouf_sem.ontopia_release",Integer.class)).isEqualTo(2);
    assertThat(db.update("update ouf_sem.ontopia_publication_attempt set next_at=now() where frame_generation=3")).isOne();
    var leader = spy(publisher(first));
    var preparing = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    doAnswer(call -> {
      preparing.countDown();
      assertThat(resume.await(15,TimeUnit.SECONDS)).isTrue();
      return call.callRealMethod();
    }).when(leader).prepare(any(),any(),any());
    var primary = worker(first,3,queue(),leader);
    var follower = worker(first,3,queue());
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var pending = pool.submit(primary::poll);
      try {
        assertThat(preparing.await(10,TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(follower::poll).isInstanceOf(RowModelCatalog.Updating.class);
        assertThat(follower.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.FOLLOWING);
      } finally { resume.countDown(); }
      var release = pending.get(30,TimeUnit.SECONDS);
      assertThat(primary.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PUBLISHED);
      assertThat(queue().pending()).isOne();
      queue().deliver(gateway,release.revision());
      assertThat(follower.poll().revision()).isEqualTo(release.revision());
      assertThat(worker(first,3,queue()).poll().revision()).isEqualTo(release.revision());
      assertThat(queue().pending()).isZero();
      assertThat(db.queryForObject("select attempts from ouf_sem.ontopia_release where frame_generation=3",
          Integer.class)).isEqualTo(2);
      return release.view().catalog().publicationSetId();
    }
  }

  @Test void governedReturnKeepsThePracticePinAndOnlyOffersTheCurrentRevision() throws Exception {
    var first = temp.resolve("first");
    var second = temp.resolve("second");
    RowModelMirror.load(first,LiveCatalogTest.TURTLE);
    RowModelMirror.load(second,LiveCatalogTest.TURTLE + """
        x:Locale a owl:Class ; rdfs:label "Identità già approvata"@it ; rdfs:isDefinedBy x: .
        x:nuova a owl:DatatypeProperty ; rdfs:label "Nuova"@it ; rdfs:isDefinedBy x: ;
          rdfs:domain x:Strumento ; rdfs:range <http://www.w3.org/2001/XMLSchema#integer> .
        """);
    var local = approvedClass();
    activate(first,0);
    var original = published(worker(first,1,queue()));
    activate(second,1);
    var change = worker(second,2,queue());

    var updated = published(change);
    assertThat(change.snapshot().evaluator().second().revision(LOCAL)).isEqualTo(local);
    assertThat(publication(second)).containsEntry("excluded",List.of(Map.of("iri",LOCAL,
        "reason","Resta la revisione del Comune. OntoPiA propone lo stesso IRI")));
    var pin = member(updated,NEW);
    var history = reads.resolve(NEW,pin,updated);
    assertThat(history).containsEntry("status","ACTIVE").containsKey("rdf_snapshot");
    db.update("""
        insert into ouf_sem.semantic_consumer_reference(consumer_type,consumer_id,semantic_id,revision_id,publication_set_id)
        values ('PRACTICE','fixture',?,?,?)
        """,NEW,pin,updated);

    // Higher installed epoch, still the outgoing frame. Its rejection must survive but not poison generation 3.
    var early = worker(first,3,queue());
    assertThatThrownBy(early::poll).isInstanceOf(RowModelCatalog.Updating.class);
    assertThat(publication(first)).containsEntry("reason","ONTOPIA_SUPERSEDED");
    var retired = new RowModelCatalogAttempts(db,tx,TENANT,clock).publication(publisher(first).identity(),2);
    db.update("update ouf_sem.ontopia_publication_attempt set failing_since=now()-interval '24 hours'");
    assertThat(publication(first)).containsEntry("incidentOpen",true).containsEntry("reason","ONTOPIA_SUPERSEDED");
    activate(first,2);
    assertThatThrownBy(() -> retired.begin("pins")).hasMessage(DiscoveryFrame.DENIED);
    assertThat(publication(first)).containsEntry("status","PENDING");
    var returned = resumeOnce(first);
    assertThat(returned).isNotEqualTo(original);
    assertThat(db.queryForObject("""
        select count(*) from ouf_sem.ontopia_publication_attempt
        where frame_generation=2 and state='SUPERSEDED' and token is null and rejected_pin='ONTOPIA_SUPERSEDED'
        """,Integer.class)).isOne();
    assertThat(db.queryForObject("""
        select count(*) from ouf_sem.ontopia_result where publication_set_id=? and previous_revision=?
          and outcome='RETIRED' and reason='REMOVED' and consumer_count=1
        """,Integer.class,returned,pin)).isOne();
    assertThat(reads.resolve(NEW,pin,updated)).containsEntry("status","RETIRED")
        .containsEntry("definition",history.get("definition")).containsEntry("rdf_snapshot",history.get("rdf_snapshot"))
        .containsEntry("publication_checksum",history.get("publication_checksum"));
    assertThat(batches.resolve(List.of(new ReferenceBatchService.Pin(NEW,pin,updated))).results().getFirst())
        .containsEntry("outcome","RESOLVED");
    assertThatThrownBy(() -> reads.resolve(NEW,pin,returned)).isInstanceOf(NoSuchElementException.class);
    assertThatThrownBy(() -> reads.exact(NEW,pin,updated)).isInstanceOf(NoSuchElementException.class);
    assertThat(reads.publishedTerms(List.of(pin)).missing()).containsExactly(pin);
    assertThat(reads.search(NEW,"ACTIVE",20,"PROPERTY",A,null,null))
        .noneMatch(row -> NEW.equals(row.get("semantic_id")));

    activate(second,3);
    var forward = worker(second,4,queue());

    var again = published(forward);
    var fresh = member(again,NEW);
    assertThat(fresh).isNotEqualTo(pin);
    assertThat(reads.exact(NEW,fresh,again).status()).isEqualTo("ACTIVE");
    assertThat(reads.resolve(NEW,pin,updated)).containsEntry("status","RETIRED");
    assertThat(reads.publishedTerms(List.of(pin,fresh)).missing()).containsExactly(pin);
    assertThat(db.queryForObject("""
        select count(*) from ouf_sem.semantic_consumer_reference
        where consumer_id='fixture' and revision_id=? and publication_set_id=?
        """,Integer.class,pin,updated)).isOne();
    for (var set : List.of(original,updated,returned,again)) {
      assertThat(member(set,LOCAL)).isEqualTo(local);
      assertThat(member(set,A+"Strumento")).isEqualTo(member(original,A+"Strumento"));
    }
    assertThat(db.queryForObject("select count(*) from ouf_sem.approval_decision where decision='APPROVED'",
        Integer.class)).isOne();
    assertThat(db.queryForList("""
        select frame_generation from ouf_sem.ontopia_release join ouf_sem.semantic_publication_set
        using(publication_set_id) order by publication_no
        """,Long.class)).containsExactly(1L,2L,3L,4L);
  }
}

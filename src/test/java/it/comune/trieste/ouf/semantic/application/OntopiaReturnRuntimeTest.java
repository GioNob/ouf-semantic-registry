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

class OntopiaTextRuntimeTest extends OntopiaSwitchFixture {
  @Test void nulInPublisherKeepsOnlyItsOwnOldRevisionAcrossRestart() throws Exception {
    var first=temp.resolve("first");
    var second=temp.resolve("bad-text");
    RowModelMirror.load(first,LiveCatalogTest.TURTLE);
    RowModelMirror.load(second,LiveCatalogTest.TURTLE.replace("Focale","Lunghezza focale")
        + "x:Strumento dct:publisher \"Ente\\u0000Test\" .");
    activate(first,0);
    var original=published(worker(first,1,queue()));
    activate(second,1);
    var mixed=published(worker(second,2,queue()));
    assertThat(member(mixed,A+"Strumento")).isEqualTo(member(original,A+"Strumento"));
    assertThat(member(mixed,A+"focale")).isNotEqualTo(member(original,A+"focale"));
    var status=publication(second);
    assertThat(JSON.valueToTree(status).at("/retained/0/reason").asText()).contains("non rappresentabile");
    assertThat(worker(second,2,queue()).poll().view().catalog().publicationSetId()).isEqualTo(mixed);
    assertThat(publication(second)).isEqualTo(status);
    assertThat(queue().pending()).isZero();
  }
}

class OntopiaWarningOrderRuntimeTest extends OntopiaSwitchFixture {
  @Test void privateUseCannotChangePublicWarnings() throws Exception {
    var first=temp.resolve("first");
    var second=temp.resolve("second");
    RowModelMirror.load(first,LiveCatalogTest.TURTLE);
    var mirror=RowModelMirror.load(second,LiveCatalogTest.TURTLE
        + "x:Occultazione a owl:DatatypeProperty . x:Strumento a owl:DatatypeProperty .");
    activate(first,0);
    var original=published(worker(first,1,queue()));
    activate(second,1);
    var publisher=publisher(second);
    var settings=RowModelMirror.settings(second);
    var plan=publisher.prepare(new RowModelCatalog.Pins(2,"a".repeat(64),settings.manifestSha256()),
        new LiveCatalog(db,TENANT,publisher).latest(),mirror);
    var reader=new OntopiaPublicationStatus(db,settings,true,TENANT);
    // Compare the same release twice, with the same visible revision identifiers.
    var before=warnings(reader,publisher,plan);
    String iri=A+"Strumento";
    db.update("""
        insert into ouf_sem.semantic_consumer_reference(consumer_type,consumer_id,semantic_id,revision_id,publication_set_id)
        values ('PRACTICE','private',?,?,?)
        """,iri,member(original,iri),original);
    assertThat(warnings(reader,publisher,plan)).isEqualTo(before);
    assertThat(before.getFirst()).containsEntry("retainedTruncated",false);
    assertThat(JSON.valueToTree(before.getFirst()).path("retained").findValuesAsText("iri"))
        .containsExactly(A+"Occultazione",iri);
    assertThat(before.getLast()).containsEntry("retainedTruncated",true);
    assertThat(JSON.valueToTree(before.getLast()).path("retained").findValuesAsText("iri"))
        .hasSize(10_000).contains(A+"Occultazione").doesNotContain(iri);
  }

  private List<Map<String,Object>> warnings(OntopiaPublicationStatus reader, OntopiaPublication publisher,
      OntopiaPublication.Plan plan) {
    return tx.execute(status -> {
      publisher.publish(plan,1);
      var small=reader.read();
      // Pad the projection only, putting Strumento immediately beyond the public limit.
      db.update("""
          insert into ouf_sem.ontopia_result(publication_set_id,semantic_id,outcome,reason,
              previous_revision,revision_id,consumer_count)
          select publication_set_id,'https://a.example/'||n,outcome,reason,previous_revision,revision_id,0
          from ouf_sem.ontopia_result cross join generate_series(1,9999) n
          where publication_set_id=? and semantic_id=?
          """,plan.set(),A+"Occultazione");
      var full=reader.read();
      status.setRollbackOnly();
      return List.of(small,full);
    });
  }
}

class OntopiaRetentionRuntimeTest extends OntopiaSwitchFixture {
  @Test void retainedAcrossRestartLocalPublicationReturnAndProvenRemoval() throws Exception {
    var first=temp.resolve("first");
    var second=temp.resolve("ambiguous");
    var third=temp.resolve("unproven");
    var last=temp.resolve("removed");
    var ttl=LiveCatalogTest.TURTLE;
    var old=RowModelMirror.load(first,ttl);
    RowModelMirror.load(second,ttl.replace("Focale","Lunghezza focale")+"""
        @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
        x:Strumento a owl:DatatypeProperty .
        x:elenco a skos:ConceptScheme .
        x:voce a skos:Concept, x:Strumento ; skos:inScheme x:elenco ; skos:notation "NUOVO" .
        """);
    RowModelMirror.load(third,Map.of("Ontologie/Fixture/v1.0/other.ttl",ttl.replace("Strumento","Nuovo")));
    RowModelMirror.load(last,ttl.replace("Strumento","Nuovo"));
    String iri=A+"Strumento";
    activate(first,0);
    var initial=worker(first,1,queue());
    var original=published(initial);
    var pin=member(original,iri);
    var file=OntopiaRelease.prepare(old).get(iri);
    db.update("""
        insert into ouf_sem.semantic_consumer_reference(consumer_type,consumer_id,semantic_id,revision_id,publication_set_id)
        values ('PRACTICE','csv',?,?,?)
        """,iri,pin,original);
    var epoch=initial.snapshot().pins().epoch();
    activate(second,1);
    var next=worker(second,2,queue());
    var mixed=published(next);
    assertThat(next.snapshot().pins().epoch()).isGreaterThan(epoch);
    assertThat(member(mixed,iri)).isEqualTo(pin);
    assertThat(member(mixed,A+"focale")).isNotEqualTo(member(original,A+"focale"));
    var status=publication(second);
    assertThat(status).containsEntry("classes",2L).containsEntry("incidentOpen",true).containsEntry("excluded",List.of());
    var warning=JSON.valueToTree(status).at("/retained/0");
    assertThat(warning.path("name").asText()).isEqualTo("Strumento");
    assertThat(warning.path("reason").asText()).contains("ambigui");
    assertThat(warning.path("manifestSha256").asText()).isEqualTo(OntopiaRelease.pin(old));
    assertThat(warning.path("fileSha256").asText()).isEqualTo(file.fileHash());
    assertThat(warning.path("sourceLocation").asText()).isEqualTo(file.candidate().sourceLocation());
    assertThat(reads.exact(iri,pin,mixed).status()).isEqualTo("ACTIVE");
    var restarted=worker(second,2,queue()).poll();
    assertThat(restarted.revision()).isEqualTo(next.snapshot().revision());
    assertThat(queue().pending()).isZero();
    for (var release : List.of(next.snapshot(),restarted)) {
      release.evaluator().second().checkClass(iri);
      assertThat(release.evaluator().table().property(iri)).isNull();
      assertThat(release.evaluator().table().csvTerms(iri,List.of(A+"focale"),null)).hasSize(2);
    }
    // The range comes from the retained class. Both indexes belong to the incoming set.
    assertThat(restarted.evaluator().second().schemes(A+"osservataCon")).anyMatch(s ->
        s.rangeIri().equals(iri) && s.schemeIri().equals(A+"elenco"));
    var config=new RowModelNegotiation(true,List.of(),false,true,List.of(),false,true);
    new CodelistV2Worker(db,tx,TENANT,config).advance(restarted);
    var store=new CodelistV2Store(db,TENANT);
    for (boolean thirdFormat : List.of(false,true)) {
      var index=store.index(A+"elenco",restarted.view().generation(),thirdFormat);
      assertThat(index.manifest().path("publicationSetId").asText()).isEqualTo(mixed.toString());
      assertThat(index.manifest().path("generation").asText()).isEqualTo("sha256:"+restarted.view().generation());
      assertThat(index.pages().getFirst().at("/concepts/0/iri").asText()).isEqualTo(A+"voce");
    }

    approvedClass();
    var local=published(next);
    assertThat(member(local,iri)).isEqualTo(pin);
    assertThat(next.snapshot().evaluator().second().revision(iri)).isEqualTo(pin);
    // Same preservation predicate as the installer after an independent municipal publication.
    assertThat(db.queryForObject("""
        select not exists(select from ouf_sem.semantic_publication_member required
          join ouf_sem.ontopia_revision owned using(revision_id)
          where required.publication_set_id=? and not exists(
            select from ouf_sem.semantic_publication_member current_member
            join ouf_sem.artifact_revision v using(revision_id)
            join ouf_sem.artifact_active_revision ar using(artifact_id,revision_id)
            where current_member.publication_set_id=? and current_member.semantic_id=required.semantic_id
              and current_member.revision_id=required.revision_id and v.lifecycle_status='ACTIVE'))
        """,Boolean.class,mixed,local)).isTrue();

    activate(first,2);
    var back=published(worker(first,3,queue()));
    assertThat(member(back,iri)).isEqualTo(pin);
    assertThat(publication(first)).containsEntry("incidentOpen",false).doesNotContainKey("retained");
    activate(second,3);
    published(worker(second,4,queue()));
    activate(third,4);
    var missing=worker(third,5,queue());
    var still=published(missing);
    assertThat(member(still,iri)).isEqualTo(pin);
    assertThat(missing.snapshot().evaluator().table().hasClass(iri)).isTrue();
    assertThat(db.queryForMap("""
        select outcome,reason,source_path,source_hash,source_set_id from ouf_sem.ontopia_result
        where publication_set_id=? and semantic_id=?
        """,still,iri)).containsEntry("outcome","RETAINED").containsEntry("reason","ONTOPIA_REMOVAL_UNPROVEN")
        .containsEntry("source_path",file.sourceFile()).containsEntry("source_hash",file.fileHash()).containsEntry("source_set_id",back);
    activate(last,5);
    var removed=published(worker(last,6,queue()));
    assertThat(publication(last)).containsEntry("incidentOpen",false).doesNotContainKey("retained");
    assertThat(reads.resolve(iri,pin,original)).containsEntry("status","RETIRED");
    assertThat(reads.resolve(iri,pin,mixed)).containsEntry("status","RETIRED");
    assertThatThrownBy(()->reads.resolve(iri,pin,removed)).isInstanceOf(NoSuchElementException.class);
    assertThat(batches.resolve(List.of(new ReferenceBatchService.Pin(iri,pin,original))).results().getFirst())
        .containsEntry("outcome","RESOLVED");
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
    for (var problem : List.of("twoRetained","retainedAndRemoved","twoRemoved")) {
      var dir=temp.resolve(problem);
      var ttl=LiveCatalogTest.TURTLE;
      switch (problem) {
        case "retainedAndRemoved" -> RowModelMirror.load(dir,ttl.replace("focale","altra")+"x:Strumento a owl:DatatypeProperty .");
        case "twoRetained" -> RowModelMirror.load(dir,Map.of(
            "Ontologie/Fixture/v1.0/other.ttl",ttl.replace("Strumento","Nuovo").replace("focale","altra")));
        default -> RowModelMirror.load(dir,ttl.replace("Strumento","Nuovo").replace("focale","altra"));
      }
      activate(dir,epoch++);
      var replacement=worker(dir,epoch,queue());
      assertThatThrownBy(replacement::poll).isInstanceOf(RowModelCatalog.Updating.class);
      assertThatThrownBy(replacement::snapshot).isInstanceOf(RowModelCatalog.Updating.class);
      assertThat(publication(dir)).containsEntry("status","REJECTED").containsEntry("reason","ONTOPIA_ABNORMAL_LOSS")
          .containsEntry("incidentOpen",true);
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

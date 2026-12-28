package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ColumnMeasureTest.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.JSON;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={"ouf.semantic.row-model.live-catalog=true","ouf.semantic.column-meaning-enabled=true",
    "ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.schema-gov.enabled=false"})
class ColumnPublicationRuntimeTest extends IsolatedDiscoveryContext {
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  @Autowired DiscoveryService discovery;

  private void publish(OntopiaPublication publisher, OntopiaPublication.Plan plan) {
    tx.executeWithoutResult(status -> {
      publisher.boundTransaction();
      db.query("select ouf_sem.lock_publication()",rs -> {});
      publisher.publish(plan,1);
    });
  }

  @Test void sameManifestNewRulesAndActiveVisibility(@TempDir Path temp) throws Exception {
    var dir=temp.resolve("release");
    RowModelMirror.load(dir,ColumnMeaningTest.GRAPH);
    var settings=RowModelMirror.settings(dir);
    var mirror=new OntopiaMirrorProvider(settings,true);
    var old=new OntopiaPublication(db,discovery,settings,"D-180");
    var next=new OntopiaPublication(db,discovery,settings,"D-180",true);
    var live=new LiveCatalog(db,"columns",old);
    var pins=new RowModelCatalog.Pins(1,"a".repeat(64),settings.manifestSha256());
    var first=old.prepare(pins,live.latest(),mirror);
    publish(old,first);
    assertThat(old.prepare(pins,live.latest(),mirror)).isNull();
    assertThat(next.identity()).isNotEqualTo(old.identity());
    var upgraded=next.prepare(pins,live.latest(),mirror);
    assertThat(upgraded.set()).isNotEqualTo(first.set());
    publish(next,upgraded);
    assertThat(next.prepare(pins,live.latest(),mirror)).isNull();
    assertThat(old.prepare(pins,live.latest(),mirror)).isNull();
    assertThat(db.queryForList("select distinct admission_rules from ouf_sem.ontopia_release order by admission_rules",String.class))
        .containsExactly(OntopiaPublication.ORIGINAL,OntopiaPublication.COLUMNS);
    assertThat(next.proofs(first.set())).doesNotContainKey(GENERICS.identifier());
    assertThat(old.proofs(upgraded.set())).doesNotContainKey(GENERICS.identifier());
    var proof=next.proofs(upgraded.set()).get(GENERICS.identifier());
    assertThat(proof.unrestricted()).isTrue();
    var catalog=mock(RowModelCatalog.class);
    when(catalog.live()).thenReturn(true);
    var view=new RowModelCatalog.View(new RowModelCatalog.Catalog("v1",upgraded.set(),"hash"),"generation");
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(pins,view,new byte[0],null));
    try (var search=new ColumnSearch(db,JSON,Optional.of(catalog),GENERICS.name(),GENERICS.identifier(),false)) {
      var key=search.key(upgraded.set(),id -> true);
      assertThat(key.revisions()).containsKey(GENERICS.name()).containsEntry(GENERICS.identifier(),proof.revision());
      assertThat(search.key(first.set(),id -> true).revisions()).doesNotContainKey(GENERICS.identifier());
      var root=OntopiaReleaseTest.B+"Opera";
      var query=new ColumnMeaning.Request(upgraded.set(),root,2,5,List.of(intent("identifier")));
      var hits=search.load(key).search(query).results().getFirst().hits();
      assertThat(hits).extracting(ColumnMeaning.Hit::revisionId).contains(proof.revision());
      var hidden=db.queryForObject("select artifact_id from ouf_sem.semantic_artifact where semantic_id=?",
          UUID.class,GENERICS.identifier());
      var limited=search.key(upgraded.set(),id -> !hidden.equals(id));
      assertThat(search.load(limited).search(query).results().getFirst().hits())
          .noneMatch(h -> h.path().contains(GENERICS.identifier()));
      assertThatThrownBy(() -> search.search(new ColumnMeaning.Request(first.set(),root,2,5,query.intents()),id -> true))
          .isInstanceOf(RowModelRemote.Stale.class);
    }
  }

  @Test void activeVocabulariesReachTheProposalsAndTheirVerification(@TempDir Path temp) throws Exception {
    var dir=temp.resolve("release");
    var mirror=ColumnVocabularyTest.mirror(dir);
    var settings=RowModelMirror.settings(dir);
    var publisher=new OntopiaPublication(db,discovery,settings,"D-180",true);
    var hash="sha256:"+"a".repeat(64);
    var pins=new RowModelCatalog.Pins(1,hash,settings.manifestSha256());
    var plan=publisher.prepare(pins,new LiveCatalog(db,"vocabularies",publisher).latest(),mirror);
    publish(publisher,plan);
    var catalog=mock(RowModelCatalog.class);
    when(catalog.live()).thenReturn(true);
    var evaluator=new RowModelAssessmentService(new RowModelAssessmentService(mirror,hash,true),publisher.proofs(plan.set()));
    var view=new RowModelCatalog.View(new RowModelCatalog.Catalog("v1",plan.set(),hash),evaluator.generation());
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(pins,view,new byte[0],evaluator));
    var query=new ColumnMeaning.Request(plan.set(),ColumnVocabularyTest.F+"Faro",3,5,List.of(intent("porto")));
    var link=List.of(ColumnVocabularyTest.F+"haApprodo",ColumnVocabularyTest.F+"haPorto");
    try (var search=new ColumnSearch(db,JSON,Optional.of(catalog),GENERICS.name(),GENERICS.identifier(),true);
         var disabled=new ColumnSearch(db,JSON,Optional.of(catalog),GENERICS.name(),GENERICS.identifier(),false)) {
      var key=search.key(plan.set(),id -> true);
      assertThat(search.load(key).search(query).results().getFirst().hits().getFirst().path()).isEqualTo(link);
      assertThat(disabled.load(key).search(query).results().getFirst().hits()).isNotEmpty().noneMatch(h -> h.path().equals(link));
    }
    // The proposal is what the assessment of a text column turns into a vocabulary to verify.
    var profile=new TableDiscovery.Profile("p",1,"table:0","b".repeat(64),"d".repeat(64));
    var column=new TableDiscovery.TargetProfile(0,"row",TableDiscovery.DataType.STRING,3L,0L,null);
    var context=new TableDiscovery.AssessContext(profile,"a".repeat(64),ColumnVocabularyTest.F+"Faro","c".repeat(64),column,null,null);
    var request=new TableDiscovery.AssessRequest("a",1L,new TableDiscovery.CandidateRef(null,null,UUID.randomUUID()),
        new TableDiscovery.Target(0,"row",link,new TableDiscovery.Transform("IDENTITY",1,JSON.createObjectNode())));
    var result=AssessmentRules.evaluate(evaluator.table(),request,context,evaluator.table().property(link.getLast()),true,
        null,evaluator.second(),List.of());
    assertThat(result.verdict()).as("%s",result).isEqualTo(TableDiscovery.Verdict.FIT);
    assertThat(result.evidence()).extracting(TableDiscovery.Evidence::code).contains("CODELIST_RESOLUTION_REQUIRED");
  }
}

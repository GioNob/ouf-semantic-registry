package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ReferenceCandidatesTest.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.JSON;
import static org.junit.jupiter.api.Assertions.*;

import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={"ouf.semantic.reference-definitions.enabled=true","OUF_SEM_REVIEW_BATCH_ENABLED=true",
    "ouf.authorization.ths.public-origin=https://ths.example.org","ouf.semantic.discovery-worker.enabled=false",
    "ouf.semantic.providers.catalogs="})
class ReferenceCandidatesRuntimeTest extends IsolatedDiscoveryContext {
  @Autowired ReferenceRevisions revisions;
  @Autowired ProposalCommandService commands;
  @Autowired ReviewBatchGovernance ths;
  @Autowired ReviewBatchObservation observations;
  @Autowired PlatformTransactionManager transactions;
  @Autowired JdbcClient db;
  private static String key() { return UUID.randomUUID().toString(); }
  private static UUID id(Object value) { return UUID.fromString(value.toString()); }
  private Map<String,Object> create(CreateArtifact body) {
    return commands.create("tenant-a","author","HUMAN",key(),body,"fixture");
  }
  private UUID review(UUID revision) {
    var run=commands.validate("tenant-a","author",key(),revision,0);
    assertEquals("PASS",run.get("status"));
    String ctx=key().replace("-","").repeat(2);
    var add=new Review(null,null,null,"ADD",ctx,null,new Item(revision,0L,id(run.get("validation_run_id"))));
    var batch=id(commands.reviewBatch("tenant-a","author","HUMAN",key(),add,"fixture").get("reviewBatchId"));
    commands.reviewBatch("tenant-a","author","HUMAN",key(),new Review(null,null,null,"SUBMIT",ctx,batch,null),"fixture");
    assertEquals("UNDER_REVIEW",read(batch));
    return batch;
  }
  private String read(UUID batch) {
    return observations.read("tenant-a","author",null,batch,0,null).get("state").toString();
  }
  private ReviewBatchGovernance.Decision approval(UUID batch,UUID revision) {
    return new ReviewBatchGovernance.Decision(ths.card(batch).get("target_content_hash").toString(),
        List.of(new ReviewBatchGovernance.Choice(1,revision,"APPROVED",null)));
  }
  private Map<String,Object> decide(UUID batch,ReviewBatchGovernance.Decision decision) {
    return ths.decide(batch,decision,"reviewer","HUMAN","fixture","fixture");
  }
  private UUID publish(String kind,String name,String label,Map<String,Object> doc) {
    UUID revision=id(create(new CreateArtifact(NS+name,kind,NS,name,"owner","authority","1.0.0",
        Map.of("it",label),doc)).get("revisionId"));
    var batch=review(revision);
    decide(batch,approval(batch,revision));
    return revision;
  }

  @Test void noSeedConcurrentHumanPreparationRollbackAndLostReply() throws Exception {
    publish("CLASS","camera","Telecamera",Map.of());
    publish("CLASS","cabinet","Armadio",Map.of());
    String type="http://www.w3.org/2001/XMLSchema#string";
    publish("PROPERTY","powerCabinetCode","Codice armadio",Map.of("domainRefs",List.of(NS+"camera"),"datatype",type));
    publish("PROPERTY","cabinetCode","Codice",Map.of("domainRefs",List.of(NS+"cabinet"),"datatype",type));
    publish("RELATIONSHIP","supplies","Alimenta",Map.of("domainRefs",List.of(NS+"cabinet"),"rangeRefs",List.of(NS+"camera")));
    UUID relation=publish("RELATIONSHIP","suppliedBy","è alimentata da",Map.of("domainRefs",List.of(NS+"camera"),
        "rangeRefs",List.of(NS+"cabinet"),"inverseRef",NS+"supplies"));
    var query=ReferenceCandidates.parse(fixture("path"));
    var page=revisions.candidates(query,"scope",(artifact,revision)->true);
    assertEquals(fixture("proposable"),page);
    assertTrue(revisions.candidates(query,"scope",(a,r)->!relation.equals(r)).path("items").isEmpty());
    var command=JSON.treeToValue(fixture("create"),CreateArtifact.class);
    var gate=new CyclicBarrier(2);
    Callable<Map<String,Object>> request=()->{ gate.await(10,TimeUnit.SECONDS); return create(command); };
    UUID revision,artifact;
    try(var pool=Executors.newFixedThreadPool(2)) {
      var one=pool.submit(request);
      var two=pool.submit(request);
      var receipt=one.get(30,TimeUnit.SECONDS);
      revision=id(receipt.get("revisionId"));
      artifact=id(receipt.get("artifactId"));
      assertEquals(revision,id(two.get(30,TimeUnit.SECONDS).get("revisionId")));
    }
    assertThrows(ReferenceDefinitionV1.Invalid.class,()->commands.create(
        "tenant-a","different","HUMAN",key(),command,"fixture"));
    assertThrows(GovernanceService.Forbidden.class,()->commands.create(
        "tenant-a","author","SERVICE",key(),command,"fixture"));
    var batch=review(revision);
    var expected=ReferenceDefinitionV1.materialize(command.definition(),artifact,1,revision);
    assertEquals(expected.definition(),JSON.valueToTree(ths.card(batch)).at("/items/0/definition_json"));
    var approved=approval(batch,revision);
    assertThrows(ReferenceDefinitionV1.Invalid.class,()->new TransactionTemplate(transactions).executeWithoutResult(status->{
      db.sql("update ouf_sem.semantic_artifact set retired_at=now() where semantic_id=?").param(NS+"suppliedBy").update();
      decide(batch,approved);
    }));
    assertEquals("UNDER_REVIEW",read(batch));
    var selector=new ReferenceDefinitionV1.Selector(artifact,1);
    new TransactionTemplate(transactions).executeWithoutResult(status->{
      decide(batch,approved);
      assertEquals(expected,revisions.active(selector));
      status.setRollbackOnly();
    });
    assertEquals("UNDER_REVIEW",read(batch));
    assertThrows(ReferenceDefinitionV1.Invalid.class,()->revisions.active(selector));
    decide(batch,approved); // committed, caller loses the response
    assertEquals("DECIDED",read(batch));
    assertEquals(expected,revisions.active(selector));
    var publication=ths.card(batch);
    assertEquals(JSON.valueToTree(publication).at("/items/0/publicationSetId"),
        JSON.valueToTree(decide(batch,approved)).path("publicationSetId"));
    assertThrows(ReferenceDefinitionV1.Invalid.class,()->create(command));
    assertEquals(1,db.sql("select count(*) from ouf_sem.artifact_revision where artifact_id=?")
        .param(artifact).query(Integer.class).single());
    var active=revisions.candidates(query,"scope",(a,r)->true);
    assertEquals(1,active.path("items").size());
    assertEquals(expected.definitionHash(),active.at("/items/0/definitionHash").asText());
    publish("CLASS","specialized","Classe specifica",Map.of("superClassRefs",List.of(NS+"camera")));
    UUID property=publish("PROPERTY","alternative","Numero",
        Map.of("domainRefs",List.of(NS+"specialized"),"datatype",type));
    var specific=fixture("request").put("recordType",NS+"specialized");
    specific.putArray("properties").add(NS+"alternative");
    var search=ReferenceCandidates.parse(specific);
    var rows=revisions.candidates(search,"scope",(a,r)->true).path("items");
    assertEquals(List.of("PROPOSABLE"),rows.findValuesAsText("state"));
    assertEquals("HUMAN_MAPPING",rows.at("/0/evidence").asText());
    assertEquals(NS+"specialized",rows.at("/0/draft/domain").asText());
    assertTrue(revisions.candidates(search,"scope",(a,r)->!property.equals(r)).path("items").isEmpty());
    new TransactionTemplate(transactions).executeWithoutResult(status->{
      db.sql("update ouf_sem.semantic_artifact set retired_at=now() where artifact_id=?").param(artifact).update();
      assertFalse(revisions.candidates(query,"scope",(a,r)->true).path("items").findValuesAsText("state").contains("ACTIVE"));
      status.setRollbackOnly();
    });
  }
}

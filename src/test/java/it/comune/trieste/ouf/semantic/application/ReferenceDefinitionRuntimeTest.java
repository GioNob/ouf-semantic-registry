package it.comune.trieste.ouf.semantic.application;

import static org.junit.jupiter.api.Assertions.*;

import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties={"ouf.semantic.reference-definitions.enabled=true",
    "ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.catalogs="})
@Transactional
class ReferenceDefinitionRuntimeTest extends IsolatedDiscoveryContext {
  private static final String NS="https://v.invalid/";
  @Autowired JdbcClient db;
  @Autowired ArtifactService artifacts;
  @Autowired ValidationService validation;
  @Autowired GovernanceService governance;
  @Autowired ChangeGovernanceService changes;
  @Autowired ReferenceRevisions revisions;
  @Autowired SemanticReadService reads;

  private Map<String,Object> create(String name,String version,Map<String,Object> fields) {
    return artifacts.create(new CreateArtifact(NS+name,fields.isEmpty()?"CLASS":"RELATIONSHIP",NS,name,
        "owner","authority",version,Map.of("it","Prova"),fields),"author","HUMAN","fixture");
  }

  private UUID publish(UUID revision, String classification) {
    var run=validation.validate(revision,"author");
    assertEquals("PASS",run.get("status"));
    String hash=run.get("validated_content_hash").toString();
    var challenge=governance.challenge(revision,hash,Duration.ofMinutes(5),"author","HUMAN","fixture");
    var decision=(UUID)governance.decide((UUID)challenge.get("challengeId"),"APPROVED","reviewer","HUMAN",
        "fixture","fixture").get("decisionId");
    if (classification!=null) {
      var impact=db.sql("select change_id,computed_classification from ouf_sem.impact_report where to_revision_id=?")
          .param(revision).query().singleRow();
      assertEquals(classification,impact.get("computed_classification"));
      if ("BREAKING".equals(classification)) {
        var proposal=changes.propose((UUID)impact.get("change_id"),List.of(),"fixture","author");
        changes.decide((UUID)proposal.get("migration_proposal_id"),"APPROVED","reviewer","HUMAN","fixture");
      }
    }
    var key=UUID.randomUUID().toString();
    var published=governance.publish(revision,decision,key,hash,"publisher","HUMAN","fixture");
    assertEquals(published,governance.publish(revision,decision,key,hash,"publisher","HUMAN","fixture"));
    return (UUID)published.get("publicationSetId");
  }


  @Test void draftApprovalInstallationSuccessionAndHistoricalEvidence() throws Exception {
    for (String name : List.of("a","b","c"))
      publish((UUID)create(name,"1.0.0",Map.of()).get("revisionId"),null);
    var edit=ReferenceDefinitionTest.sample();
    edit.remove(List.of("definitionId","version","revisionId"));
    Map<String,Object> fields=RowModelJson.JSON.convertValue(edit,Map.class);
    var created=create("r","1.0.0",fields);
    UUID id=(UUID)created.get("artifactId"), first=(UUID)created.get("revisionId");
    var selector=new ReferenceDefinitionV1.Selector(id,1);
    assertThrows(ReferenceDefinitionV1.Invalid.class,() -> revisions.active(selector));
    fields.put("maxIn",2);
    artifacts.patch(first,"\"0\"",new PatchRevision(null,fields),"author","HUMAN","fixture");
    artifacts.patch(first,"\"1\"",new PatchRevision(Map.of("it","Relazione"),null),"author","HUMAN","fixture");
    UUID set=publish(first,null);
    var current=revisions.active(selector);
    assertEquals(2,current.definition().get("maxIn").intValue());
    assertEquals(first.toString(),current.definition().get("revisionId").textValue());
    assertEquals(current.definitionHash(),artifacts.get(id).get("definitionHash"));
    assertTrue(artifacts.search(NS+"r","ACTIVE",5,"RELATIONSHIP",NS,NS+"a",NS+"b").stream()
        .anyMatch(row -> id.equals(row.get("artifact_id"))));

    UUID source=ontologyFixture();
    fields.put("origin","ontopia");
    fields.put("iri",NS+"adopted");
    fields.put("inverseIri",NS+"other");
    UUID second=(UUID)create("r","2.0.0",fields).get("revisionId");
    assertEquals(current,revisions.active(selector));
    UUID secondSet=publish(second,"NON_BREAKING");
    assertThrows(ReferenceDefinitionV1.Invalid.class,() -> revisions.active(selector));
    assertEquals("ontopia",revisions.active(new ReferenceDefinitionV1.Selector(id,2)).definition().get("origin").asText());
    var detail=artifacts.get(id);
    assertEquals(first,detail.get("predecessorRevisionId"));
    assertEquals(source,detail.get("ontologyRevisionId"));
    assertEquals(List.of("p1"),detail.get("compatibleProfiles"));

    fields.put("origin","ouf");
    fields.put("iri",NS+"r");
    fields.put("range",NS+"c");
    fields.put("maxOut",0);
    publish((UUID)create("r","3.0.0",fields).get("revisionId"),"BREAKING");
    assertEquals(List.of(),artifacts.get(id).get("compatibleProfiles"));
    assertEquals(current.definitionHash(),reads.resolve(NS+"r",first,set).get("definitionHash"));
    assertEquals(first,artifacts.historical(id,"1",current.definitionHash()).get("revision_id"));
    assertThrows(ReferenceDefinitionV1.Invalid.class,() -> artifacts.historical(id,"2",current.definitionHash()));
    assertEquals(source,reads.resolve(NS+"r",second,secondSet).get("ontologyRevisionId"));
  }

  // Seed the immutable adoption boundary locally. Approval and publication are real.
  private UUID ontologyFixture() {
    UUID artifact=UUID.randomUUID(), revision=UUID.randomUUID(), origin=UUID.randomUUID(), snapshot=UUID.randomUUID();
    db.sql("""
        insert into ouf_sem.semantic_artifact(artifact_id,semantic_id,artifact_type,namespace,local_name,
          owner_ref,authority_ref,origin_kind) values(?,?,'RELATIONSHIP',?,'adopted','owner','authority','EXTERNAL')
        """).param(artifact).param(NS+"adopted").param(NS).update();
    db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,artifact_id,revision_no,lifecycle_status,semantic_version,
          label_json,definition_json,created_by_subject) values(?,?,1,'DRAFT','1.0.0','{"it":"Prova"}',
          '{"domainRefs":["https://v.invalid/a"],"rangeRefs":["https://v.invalid/b"]}','author')
        """).param(revision).param(artifact).update();
    db.sql("""
        insert into ouf_sem.external_semantic_origin(origin_id,artifact_id,canonical_uri,provider_id,upstream_status)
        values(?,?,?,?,'ACTIVE')
        """).param(origin).param(artifact).param(NS+"adopted").param(OntopiaMirrorProvider.ID).update();
    byte[] rdf="""
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        <https://v.invalid/adopted> a owl:ObjectProperty ; rdfs:label "Prova"@it ;
          rdfs:domain <https://v.invalid/a> ; rdfs:range <https://v.invalid/b> .
        """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    db.sql("""
        insert into ouf_sem.immutable_semantic_snapshot(snapshot_id,origin_id,content_hash,media_type,content_bytes,retrieved_at)
        values(?,?,encode(sha256(?),'hex'),'text/turtle',?,now())
        """).param(snapshot).param(origin).param(rdf).param(rdf).update();
    db.sql("insert into ouf_sem.revision_adoption values(?,?)").param(revision).param(snapshot).update();
    publish(revision,null);
    return revision;
  }
}

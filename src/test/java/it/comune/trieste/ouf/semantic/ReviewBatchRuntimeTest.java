package it.comune.trieste.ouf.semantic;

import it.comune.trieste.ouf.semantic.application.DiscoveryFixtures;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.PatchRevision;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Item;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Review;
import it.comune.trieste.ouf.semantic.application.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={"ouf.authorization.ths.public-origin=https://ths.example.org","ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.schema-gov.enabled=false","OUF_SEM_REVIEW_BATCH_ENABLED=true","ouf.semantic.review-batch.max-collecting-items=4096"})
@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext
@org.junit.jupiter.api.Timeout(value=90,unit=TimeUnit.SECONDS,threadMode=org.junit.jupiter.api.Timeout.ThreadMode.SAME_THREAD)
class ReviewBatchRuntimeTest {
  private static final IsolatedSemanticDatabase DATABASE=new IsolatedSemanticDatabase();
  @org.springframework.test.context.DynamicPropertySource
  static void dedicatedDatabase(org.springframework.test.context.DynamicPropertyRegistry properties) throws Exception {
    DATABASE.register(properties);
    // Interrupting the JUnit thread alone cannot cancel a PostgreSQL lock wait.
    properties.add("spring.datasource.hikari.connection-init-sql",
        ()->"set lock_timeout='10s'; set statement_timeout='30s'");
  }
  @org.junit.jupiter.api.AfterAll static void releaseDatabase(@Autowired javax.sql.DataSource source) throws Exception {
    DATABASE.release(source);
  }
  @Autowired it.comune.trieste.ouf.semantic.application.DiscoveryService frameService;
  @Autowired ProposalCommandService commands;
  @Autowired ProposalObservation single;
  @Autowired ArtifactService artifacts;
  @Autowired GovernanceService governance;
  @Autowired ReviewBatchGovernance ths;
  @Autowired ReviewBatchObservation observations;
  @Autowired ReviewBatchCard cards;
  @Autowired JdbcClient db;
  @Autowired ObjectMapper json;
  @Autowired org.springframework.test.web.servlet.MockMvc http;
  @Autowired PlatformTransactionManager transactions;
  private final String actor="review-batch-"+UUID.randomUUID();
  private final String tenant="tenant-a";
  private String key(){return UUID.randomUUID().toString();}
  private String context(){return key().replace("-","").repeat(2);}
  private UUID id(Object value){return UUID.fromString(value.toString());}
  private Item draft() {
    String name="Term"+key().replace("-","");
    var body=new CreateArtifact("https://example.org/"+name,"CLASS","https://example.org/",name,"owner","authority",
        "1.0.0",Map.of("it","Termine"),Map.of());
    var created=commands.create(tenant,actor,"HUMAN",key(),body,"fixture");
    return validate(id(created.get("revisionId")),0);
  }
  private Item validate(UUID r,long version) {
    var run=commands.validate(tenant,actor,key(),r,version);
    assertThat(run).containsEntry("status","PASS");
    return new Item(r,version,id(run.get("validation_run_id")));
  }
  private UUID command(String key,String action,String ctx,UUID batch,Item item) {
    return id(commands.reviewBatch(tenant,actor,"HUMAN",key,new Review(null,null,null,action,ctx,batch,item),"test").get("reviewBatchId"));
  }
  private UUID add(String ctx,Item item){return command(key(),"ADD",ctx,null,item);}
  private void submit(String ctx,UUID batch){assertThat(command(key(),"SUBMIT",ctx,batch,null)).isEqualTo(batch);}
  private Map<String,Object> read(UUID batch){return observations.read(tenant,actor,null,batch,0,null);}
  @SuppressWarnings("unchecked")
  private List<Map<String,Object>> rows(Map<String,Object> result){return (List<Map<String,Object>>)result.get("items");}
  private ReviewBatchGovernance.Decision decision(UUID batch,String... outcomes){
    var card=ths.card(batch);
    var choices=new ArrayList<Map<String,Object>>();
    for(var item:rows(card)) {
      int position=(Integer)item.get("position");
      String outcome=outcomes.length==1?outcomes[0]:outcomes[position-1];
      var choice=new HashMap<String,Object>(Map.of("revisionId",item.get("revision_id"),"position",position,"decision",outcome));
      if(outcome.equals("CHANGES_REQUESTED"))choice.put("comment","Verificare la definizione");
      choices.add(choice);
    }
    return ths.parse(json.valueToTree(Map.of("expectedContentHash",card.get("target_content_hash"),"items",choices)));
  }
  private Map<String,Object> decide(UUID batch,ReviewBatchGovernance.Decision decision){
    return ths.decide(batch,decision,"reviewer","HUMAN","fixture","test");
  }
  @Test void collectionReceiptsOwnershipMoveRemoveAndSinglePath() {
    Item item=draft();String first=context(),second=context(),k=key();
    UUID original=command(k,"ADD",first,null,item);
    assertThat(command(k,"ADD",first,null,item)).isEqualTo(original);
    assertThat(commands.receiptIdentity(tenant,actor,k).reviewBatchId()).isEqualTo(original);
    assertThatThrownBy(()->command(k,"ADD",second,null,item)).hasMessage("IDEMPOTENCY_KEY_REUSE");
    var request=new Review(null,null,null,"ADD",second,null,item);
    assertThatThrownBy(()->commands.reviewBatch(tenant,actor,"SERVICE",key(),request,"test")).hasMessage("SEM_HUMAN_REQUIRED");
    assertThatThrownBy(()->commands.reviewBatch(tenant,"other","HUMAN",key(),request,"test")).hasMessage("SEM_REVIEW_BATCH_ITEM_NOT_OWNED");
    UUID moved=add(second,item);
    assertThat(read(original)).containsEntry("state","DISCARDED");
    assertThat(observations.read(tenant,actor,first,null,0,null)).containsEntry("state","NONE");
    assertThat(observations.read(tenant,actor,second,null,0,null)).containsEntry("reviewBatchId",moved);
    assertThatThrownBy(()->observations.read(tenant,"other",null,moved,0,null)).hasMessage("SEM_REVIEW_BATCH_NOT_FOUND");
    String removeKey=key();
    var removal=new Item(item.revisionId(),null,null);
    assertThat(command(removeKey,"REMOVE",second,null,removal)).isEqualTo(moved);
    assertThat(command(removeKey,"REMOVE",second,null,removal)).isEqualTo(moved);
    assertThat(read(moved)).containsEntry("state","DISCARDED");
    UUID last=add(second,item);
    commands.review(tenant,actor,"HUMAN",key(),item.revisionId(),0,item.validationRunId(),"test");
    assertThat(read(last)).containsEntry("state","DISCARDED");
  }
  @Test void mixedDecisionsAreExplicitAtomicImmutableAndReplayableOnlyByReviewer() {
    String ctx=context();Item yes=draft(),changes=draft(),no=draft();
    UUID batch=add(ctx,yes);add(ctx,changes);add(ctx,no);
    var submitKey=key();
    assertThat(command(submitKey,"SUBMIT",ctx,batch,null)).isEqualTo(batch);
    assertThat(command(submitKey,"SUBMIT",ctx,batch,null)).isEqualTo(batch);
    UUID member=id(rows(ths.card(batch)).getFirst().get("challengeId"));
    assertThat(governance.card(member)).containsEntry("reviewBatchId",batch);
    assertThat(json.valueToTree(single.current(yes.revisionId())).at("/currentChallenge/challengeId").asText()).isEqualTo(batch.toString());
    assertThatThrownBy(()->governance.decide(member,"APPROVED","reviewer","HUMAN","fixture","test")).hasMessage("SEM_REVIEW_BATCH_DECISION_REQUIRED");
    assertThatThrownBy(()->ths.rejectPublish(member)).hasMessage("SEM_REVIEW_BATCH_DECISION_REQUIRED");
    assertThatThrownBy(()->ths.rejectPublish(batch)).hasMessage("SEM_REVIEW_BATCH_DECISION_REQUIRED");
    assertThatThrownBy(()->add(ctx,yes)).hasMessage("SEM_REVIEW_BATCH_ITEM_UNDER_REVIEW");
    var choices=decision(batch,"APPROVED","CHANGES_REQUESTED","REJECTED");
    assertThatThrownBy(()->decide(batch,new ReviewBatchGovernance.Decision(choices.expectedContentHash(),choices.items().subList(0,2))))
        .hasMessage("SEM_REQUEST_INVALID");
    assertThatThrownBy(()->decide(batch,new ReviewBatchGovernance.Decision("0".repeat(64),choices.items()))).hasMessage("SEM_REVIEW_BATCH_STALE_CARD");
    var result=decide(batch,choices);
    assertThat(decide(batch,choices)).isEqualTo(result);
    assertThatThrownBy(()->ths.decide(batch,choices,"other","HUMAN","fixture","test")).hasMessage("SEM_REVIEW_BATCH_ALREADY_DECIDED");
    assertThatThrownBy(()->decide(batch,decision(batch,"REJECTED"))).hasMessage("SEM_REVIEW_BATCH_ALREADY_DECIDED");
    assertThat(result.get("counts")).isEqualTo(Map.of("approved",1,"published",1,"changesRequested",1,"rejected",1));
    for(String field:List.of("published","changesRequested","rejected")) assertThat(json.valueToTree(result).at("/counts/"+field).asInt()).isOne();
    var observed=read(batch);var items=rows(observed);
    assertThat(items.get(0)).containsKey("publication").doesNotContainKey("reviewFeedback");
    assertThat(items.get(1)).containsEntry("rowVersion",1L).containsKey("reviewFeedback").doesNotContainKey("publication");
    assertThatThrownBy(()->db.sql("update ouf_sem.review_batch_item set comment='changed' where review_batch_id=:id").param("id",batch).update())
        .isInstanceOf(org.springframework.dao.DataAccessException.class);
    assertThatThrownBy(()->db.sql("delete from ouf_sem.review_batch where review_batch_id=:id").param("id",batch).update())
        .isInstanceOf(org.springframework.dao.DataAccessException.class);
    long edited=db.sql("select ouf_sem.edit_draft(:r,1,'{\"it\":\"Definizione rivista\"}'::jsonb,null)")
        .param("r",changes.revisionId()).query(Long.class).single();
    var revised=validate(changes.revisionId(),edited);
    var next=add(ctx,revised);submit(ctx,next);
    var nextCard=json.valueToTree(ths.card(next));
    assertThat(nextCard.at("/items/0/label_json/it").asText()).isEqualTo("Definizione rivista");
    var prior=nextCard.at("/items/0/supersedes");
    assertThat(prior.path("reviewBatchId").asText()).isEqualTo(batch.toString());
    assertThat(prior.path("comment").asText()).isEqualTo("Verificare la definizione");
    assertThat(prior.at("/previous/label_json/it").asText()).isEqualTo("Termine");
    assertThat(read(batch)).isEqualTo(observed);
  }

  private void shortSubmit(UUID batch,String ttl) {
    db.sql("select ouf_sem.submit_review_batch(:id,cast(:rows as jsonb),cast(:ttl as interval),:actor,'test')")
        .param("id",batch).param("rows",cards.prepare(batch,100).rows()).param("ttl",ttl).param("actor",actor).query().singleRow();
  }
  private void waitForExpiry(UUID batch) {
    db.sql("""
        select pg_sleep(greatest(0,extract(epoch from expires_at-clock_timestamp())+0.02)::double precision)
        from ouf_sem.review_batch where review_batch_id=:id
        """).param("id",batch).query().singleRow();
  }
  @Test void versionPatchAsFirstCommandAfterExpiryClosesEveryChallenge() {
    String ctx=context();
    Item edited=draft(),other=draft();
    UUID batch=add(ctx,edited);
    add(ctx,other);
    shortSubmit(batch,"100 milliseconds");
    waitForExpiry(batch);

    var result=artifacts.patch(edited.revisionId(),"\"0\"",new PatchRevision(null,null,"1.1.0"),actor,"HUMAN","test");
    assertThat(result).containsEntry("etag","\"1\"");
    assertThat(db.sql("select state from ouf_sem.review_batch where review_batch_id=:id")
        .param("id",batch).query(String.class).single()).isEqualTo("EXPIRED");
    var members=db.sql("""
        select r.revision_id,r.row_version,r.semantic_version from ouf_sem.review_batch_item i
        join ouf_sem.approval_challenge c using(challenge_id)
        join ouf_sem.artifact_revision r on r.revision_id=i.revision_id
        where i.review_batch_id=:id and c.status='EXPIRED' and r.lifecycle_status='DRAFT' and not i.live
        """).param("id",batch).query().listOfRows();
    assertThat(members).containsExactlyInAnyOrder(
        Map.of("revision_id",edited.revisionId(),"row_version",1L,"semantic_version","1.1.0"),
        Map.of("revision_id",other.revisionId(),"row_version",0L,"semantic_version","1.0.0"));
  }
  @Test void expiredBatchReturnsAllDraftsAndCanResubmitOnceWithoutRevalidation() throws Exception {
    String ctx=context();Item one=draft(),two=draft();
    Item stale=draft();UUID batch=add(ctx,one);add(ctx,two);add(ctx,stale);shortSubmit(batch,"100 milliseconds");
    waitForExpiry(batch);
    assertThat(read(batch)).containsEntry("state","EXPIRED");
    // Touching one member from the single validation path expires the entire batch.
    validate(one.revisionId(),0);
    assertThat(db.sql("select count(*) from ouf_sem.approval_challenge c join ouf_sem.review_batch_item i using(challenge_id) where i.review_batch_id=:id and c.status='EXPIRED'")
        .param("id",batch).query(Integer.class).single()).isEqualTo(3);
    db.sql("update ouf_sem.artifact_revision set row_version=row_version+1 where revision_id=:r").param("r",stale.revisionId()).update();
    var collection=add(ctx,two);
    var unrelated=draft();add(ctx,unrelated);
    String retryKey=key();
    var next=command(retryKey,"RESUBMIT",ctx,batch,null);
    assertThat(command(retryKey,"RESUBMIT",ctx,batch,null)).isEqualTo(next);
    assertThat(rows(read(batch)).get(2)).containsEntry("notReadyReason","ROW_VERSION_CHANGED");
    assertThat(read(collection)).containsEntry("state","COLLECTING").containsEntry("itemCount",1);
    assertThat(rows(read(collection)).getFirst()).containsEntry("revisionId",unrelated.revisionId());
    assertThat(read(next)).containsEntry("itemCount",2).containsEntry("state","UNDER_REVIEW");
    assertThat(read(batch)).containsEntry("successorBatchId",next).containsEntry("allowedActions",List.of("NONE"));
    assertThatThrownBy(()->command(key(),"RESUBMIT",ctx,batch,null)).hasMessage("SEM_REVIEW_BATCH_ALREADY_RESUBMITTED");
  }
  @Test void dependencyConflictAndInjectedPublicationFailureRollBackEveryRow() {
    String ctx=context();var one=draft();var two=draft();UUID batch=add(ctx,one);add(ctx,two);
    db.sql("""
        insert into ouf_sem.semantic_dependency(source_revision_id,dependency_type,target_semantic_id)
        select :source,'USES_CLASS',a.semantic_id from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id)
        where r.revision_id=:target
        """).param("source",one.revisionId()).param("target",two.revisionId()).update();
    submit(ctx,batch);
    assertThatThrownBy(()->decide(batch,decision(batch,"APPROVED","REJECTED"))).hasMessage("SEM_REVIEW_BATCH_DEPENDENCY_NOT_APPROVED");
    // The failing member insert occurs after challenge decisions and activation.
    var approval=decision(batch,"APPROVED");
    var tx=new TransactionTemplate(transactions);
    assertThatThrownBy(()->tx.executeWithoutResult(status->{
      db.sql("""
          create function ouf_sem.fixture_fail_batch_publication() returns trigger language plpgsql as $$
          begin raise exception 'fixture publication failure'; end $$
          """).update();
      db.sql("""
          create trigger fail_batch_publication before insert on ouf_sem.semantic_publication_member
          for each statement execute function ouf_sem.fixture_fail_batch_publication()
          """).update();
      decide(batch,approval);
    })).isInstanceOf(org.springframework.dao.DataAccessException.class).hasStackTraceContaining("fixture publication failure");
    assertThat(read(batch)).containsEntry("state","UNDER_REVIEW");
    assertThat(db.sql("""
        select count(*) from ouf_sem.approval_decision d join ouf_sem.review_batch_item i using(challenge_id)
        where i.review_batch_id=:id
        """).param("id",batch).query(Integer.class).single()).isZero();
    assertThat(decide(batch,approval)).containsKey("publicationSetId");
  }

  @Test void duplicateArtifactAndReadinessErrorsHaveTypedFields() {
    String ctx=context();Item first=draft();
    UUID batch=add(ctx,first);
    UUID another=db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,revision_no,artifact_id,lifecycle_status,semantic_version,label_json,created_by_subject)
        select gen_random_uuid(),2,artifact_id,'DRAFT','2.0.0',label_json,created_by_subject from ouf_sem.artifact_revision where revision_id=:r
        returning revision_id
        """).param("r",first.revisionId()).query(UUID.class).single();
    var duplicate=validate(another,0);
    assertThatThrownBy(()->add(ctx,duplicate)).isInstanceOfSatisfying(ReviewBatchProblem.class,e->
        assertThat(e.fields().get("revisionId")).isEqualTo(another));
    db.sql("update ouf_sem.artifact_revision set row_version=1 where revision_id=:r").param("r",first.revisionId()).update();
    assertThatThrownBy(()->submit(ctx,batch)).isInstanceOfSatisfying(ReviewBatchProblem.class,e->{
      assertThat(e.getMessage()).isEqualTo("SEM_REVIEW_BATCH_ITEMS_NOT_READY");
      assertThat(e.fields().get("items")).isEqualTo(List.of(Map.of("revisionId",first.revisionId(),"reason","ROW_VERSION_CHANGED","rowVersion",1L)));
    });
    var updated=validate(first.revisionId(),1);add(ctx,updated);
    db.sql("""
        insert into ouf_sem.semantic_dependency(source_revision_id,dependency_type,target_semantic_id)
        values(:r,'USES_CLASS',:missing)
        """).param("r",first.revisionId()).param("missing","urn:fixture:"+key()).update();
    assertThat(rows(read(batch)).getFirst()).containsEntry("notReadyReason","UNRESOLVED_DEPENDENCY");
    assertThatThrownBy(()->submit(ctx,batch)).hasMessage("SEM_REVIEW_BATCH_ITEMS_NOT_READY");
    db.sql("update ouf_sem.artifact_revision set label_json='{}' where revision_id=:r").param("r",first.revisionId()).update();
    assertThat(rows(read(batch)).getFirst()).containsEntry("notReadyReason","VALIDATION_NOT_CURRENT");
  }

  private PrincipalContext principal() {
    return new PrincipalContext(actor,tenant,PrincipalContext.ActorType.HUMAN,"gateway","1","issuer","audience",
        Set.of("ouf.semantic.discovery"));
  }
  private UUID discovery(UUID request,String intent) {
    DiscoveryFixtures.completed(db,frameService,request,"CLASS",intent,SemanticDiscoveryDelegation.jobSubject(principal(),json));
    return request;
  }
  private UUID candidate(UUID request,String uri) {
    UUID candidate=UUID.randomUUID();
    String rdf="<"+uri+"> a <http://www.w3.org/2002/07/owl#Class> ; "
        +"<http://purl.org/dc/terms/publisher> <https://example.org/publisher> .";
    db.sql("""
        insert into ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,canonical_uri,source_location,artifact_type,
          provider_trust,score,normalized_payload,discovery_labels,content_hash,media_type,content_bytes,expires_at)
        values(:id,:req,'TEST',:uri,:uri,'CLASS','HIGH',1,'{}','{"it":"Luogo"}',
          encode(public.digest(convert_to(:rdf,'UTF8'),'sha256'),'hex'),'text/turtle',convert_to(:rdf,'UTF8'),now()+interval '1 hour')
        """).param("id",candidate).param("req",request).param("uri",uri).param("rdf",rdf).update();
    return candidate;
  }
  private Item adopt(UUID request,UUID candidate) {
    var receipt=commands.adopt(principal(),candidate.toString(),request,candidate);
    return validate(id(receipt.get("revisionId")),((Number)receipt.get("expectedRowVersion")).longValue());
  }
  @Test void anotherCandidateFromSameDiscoveryRequestPointsToFrozenPriorReview() {
    UUID request=discovery(UUID.randomUUID(),"Intento del file");
    UUID other=discovery(new UUID(0,UUID.randomUUID().getLeastSignificantBits()),"Altro file");
    String ctx=context(),prefix="https://example.org/"+key()+"/";
    var first=adopt(request,candidate(request,prefix+"Prima"));
    UUID third=discovery(UUID.randomUUID(),"Altra colonna");
    var unrelated=adopt(third,candidate(third,prefix+"Altra"));
    var batch=add(ctx,unrelated);add(ctx,first);
    // The second file reuses the very same snapshot before the card is submitted.
    var reused=adopt(other,candidate(other,prefix+"Prima"));
    assertThat(reused.revisionId()).isEqualTo(first.revisionId());
    add(ctx,first);
    submit(ctx,batch);
    assertThat(rows(read(batch)).get(1)).containsEntry("discoveryRequestId",request);
    assertThat(rows(ths.card(batch)).get(1)).containsEntry("discoveryIntent","Intento del file");
    decide(batch,decision(batch,"CHANGES_REQUESTED"));
    UUID chosen=candidate(request,prefix+"Seconda");
    var second=adopt(request,chosen);
    adopt(other,candidate(other,prefix+"Seconda"));
    var next=add(ctx,second);submit(ctx,next);
    var replay=commands.adopt(principal(),chosen.toString(),request,chosen);
    assertThat(replay).containsEntry("challengeId",next.toString())
        .containsEntry("trustedApprovalRef","ths://semantic-approval-challenges/"+next);
    assertThat(replay.get("reviewUrl")).isEqualTo(json.valueToTree(single.current(second.revisionId())).at("/currentChallenge/reviewUrl").asText());
    var row=json.valueToTree(ths.card(next)).at("/items/0");
    assertThat(row.at("/supersedes/reviewBatchId").asText()).isEqualTo(batch.toString());
    assertThat(row.at("/supersedes/position").asInt()).isEqualTo(2);
    assertThat(row.at("/supersedes/previous/semantic_id").asText()).endsWith("/Prima");
    assertThat(row.path("semantic_id").asText()).endsWith("/Seconda");
    assertThat(row.at("/adoptionProvenance/providerId").asText()).isEqualTo("TEST");
    assertThat(row.path("discoveryIntent").asText()).isEqualTo("Intento del file");
  }
  @Test void ambiguousPreexistingAdoptionReceiptsDoNotAttributeAnotherFilesIntent() {
    String uri="https://example.org/"+key()+"/Term";
    UUID first=discovery(UUID.randomUUID(),"Primo file"),second=discovery(UUID.randomUUID(),"Secondo file");
    var item=adopt(first,candidate(first,uri));
    assertThat(adopt(second,candidate(second,uri)).revisionId()).isEqualTo(item.revisionId());
    String ctx=context();UUID batch=add(ctx,item);submit(ctx,batch);
    assertThat(rows(read(batch)).getFirst()).doesNotContainKey("discoveryRequestId");
    assertThat(rows(ths.card(batch)).getFirst()).doesNotContainKey("discoveryIntent");
  }
  private String semanticId(UUID revision) {
    return db.sql("select a.semantic_id from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id) where revision_id=:r")
        .param("r",revision).query(String.class).single();
  }
  private byte[] getCardBytes(UUID batch) throws Exception {
    var result=http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
        "/api/trusted-human/v1/semantic-approval-challenges/"+batch)
        .with(request->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,actor,"HUMAN",Set.of("ouf.semantic.review"));return request;}))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
    return result.getResponse().getContentAsByteArray();
  }
  private ObjectNode getCard(UUID batch) throws Exception {
    return (ObjectNode)json.readTree(getCardBytes(batch));
  }
  private Item typed(String type,String namespace,String name,String version,Map<String,Object> definition) {
    var body=new CreateArtifact(namespace+name,type,namespace,name,"owner","authority",version,Map.of("it",name),definition);
    return validate(id(commands.create(tenant,actor,"HUMAN",key(),body,"test").get("revisionId")),0);
  }
  private Map<String,Object> datatype(String component) {
    return Map.of("description",Map.of("it","Coordinata"),"components",List.of(
        Map.of("name",component,"type","decimal","required",true,"cardinality","ONE","labels",Map.of("it",component))));
  }
  @Test void getCardMatchesThsFixtureIncludingDraftDependencyAndFrozenPrevious() throws Exception {
    String ctx=context(),ns="https://example.org/"+key()+"/";
    var active=typed("DATATYPE",ns,"Coordinate","1.0.0",datatype("lat"));
    UUID published=add(ctx,active);submit(ctx,published);decide(published,decision(published,"APPROVED"));
    var updated=typed("DATATYPE",ns,"Coordinate","1.1.0",datatype("lon"));
    UUID prior=add(ctx,updated);submit(ctx,prior);decide(prior,decision(prior,"CHANGES_REQUESTED"));
    UUID request=discovery(UUID.randomUUID(),"Intento del file");
    var one=adopt(request,candidate(request,ns+"State"));
    var outside=draft();
    String external=semanticId(outside.revisionId());
    var property=typed("PROPERTY",ns,"hasState","1.0.0",Map.of("domainRefs",List.of(external),"rangeRefs",List.of(ns+"State")));
    UUID batch=add(ctx,one);add(ctx,property);add(ctx,validate(updated.revisionId(),1));
    db.sql("update ouf_sem.review_batch_item set request_id=:req where review_batch_id=:id and revision_id=:r")
        .param("req",request).param("id",batch).param("r",property.revisionId()).update();
    submit(ctx,batch);
    // The owner returns the card. Onboarding supplies the CSRF envelope.
    var expected=(ObjectNode)fixture("batch-card-example.json").required("card").deepCopy();
    var actual=getCard(batch);
    assertThat(actual.remove("reviewUrl").asText()).isEqualTo("https://ths.example.org/trusted-human/semantic/?challenge="+batch);
    expected.put("challenge_id",batch.toString()).put("trustedApprovalRef","ths://semantic-approval-challenges/"+batch);
    for(String field:List.of("created_at","expires_at")) {
      String value=actual.required(field).textValue();
      java.time.Instant.parse(value);
      expected.put(field,value);
    }
    expected.put("target_content_hash",db.sql("select content_hash from ouf_sem.review_batch where review_batch_id=:id")
        .param("id",batch).query(String.class).single());
    int position=0;
    for(var entry:List.of(one,property,updated)) {
      var row=(ObjectNode)expected.path("items").get(position++);
      var base=db.sql("""
          select a.*,r.revision_no,r.semantic_version,r.row_version,r.label_json::text labels,
            r.definition_json::text definition,r.description_json::text description,i.challenge_id
          from ouf_sem.review_batch_item i join ouf_sem.artifact_revision r using(revision_id)
          join ouf_sem.semantic_artifact a on a.artifact_id=r.artifact_id where i.review_batch_id=:id and i.revision_id=:r
          """).param("id",batch).param("r",entry.revisionId()).query().singleRow();
      for(String name:List.of("artifact_id","namespace","local_name","owner_ref","authority_ref","semantic_id","semantic_version"))
        row.put(name,base.get(name).toString());
      row.put("challengeId",base.get("challenge_id").toString()).put("revision_id",entry.revisionId().toString());
      row.put("revision_no",((Number)base.get("revision_no")).intValue()).put("row_version",((Number)base.get("row_version")).intValue());
      row.set("label_json",json.readTree((String)base.get("labels")));
      row.set("description_json",json.readTree((String)base.get("description")));
      row.set("definition_json",json.readTree((String)base.get("definition")));
      if(position<3) row.put("discoveryIntent","Intento del file");
      if(position==1) row.set("adoptionProvenance",row.at("/definition_json/adoptionProvenance"));
      if(position==2) ((ObjectNode)row.at("/externalDependencies/0")).put("semanticId",external);
      if(position==3) {
        var singleCard=governance.card(id(base.get("challenge_id")));
        JsonNode review=json.valueToTree(singleCard.get("datatypeReview"));
        assertThat(review.required("versionePrecedente").asText()).isEqualTo("1.0.0");
        assertThat(review.at("/componenti/0/nome").asText()).isEqualTo("lon");
        assertThat(review.required("differenze").size()).isEqualTo(2);
        row.set("datatypeReview",review);
        row.set("validationFindings",json.valueToTree(singleCard.get("validationFindings")));
        var supersedes=(ObjectNode)row.required("supersedes");
        supersedes.put("reviewBatchId",prior.toString()).put("position",1).put("comment","Verificare la definizione");
        var previous=(ObjectNode)supersedes.required("previous");
        for(String field:List.of("semantic_id","label_json","description_json","definition_json")) previous.set(field,row.required(field));
      }
    }
    assertThat(actual).isEqualTo(expected);
  }
  @Test void replacingAnActiveRevisionKeepsEveryOtherActiveArtifact() {
    var original=draft();var first=context();UUID initial=add(first,original);submit(first,initial);
    decide(initial,decision(initial,"APPROVED"));
    var replacement=db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,revision_no,artifact_id,lifecycle_status,semantic_version,created_by_subject,label_json)
        select gen_random_uuid(),2,artifact_id,'DRAFT','2.0.0',created_by_subject,label_json from ouf_sem.artifact_revision
        where revision_id=:r returning revision_id
        """).param("r",original.revisionId()).query(UUID.class).single();
    db.sql("select ouf_sem.compute_impact(:old,:new,:a)").param("old",original.revisionId()).param("new",replacement)
        .param("a",actor).query().singleRow();
    String ctx=context();var batch=add(ctx,validate(replacement,0));add(ctx,draft());submit(ctx,batch);
    assertThat(json.valueToTree(ths.card(batch)).at("/items/0/replacesActiveRevision/revisionNo").asInt()).isOne();
    var result=decide(batch,decision(batch,"APPROVED"));
    assertThat(db.sql("""
        select revision_id from ouf_sem.semantic_publication_member where publication_set_id=:s and revision_id in (:ids)
        """).param("s",result.get("publicationSetId")).param("ids",List.of(original.revisionId(),replacement)).query(UUID.class).list())
        .containsExactly(replacement);
    assertThat(result.get("manifestHash")).isEqualTo(db.sql("""
        select encode(public.digest(string_agg(semantic_id||':'||revision_id,'|' order by semantic_id)::bytea,'sha256'),'hex')
        from ouf_sem.semantic_publication_member where publication_set_id=:s
        """).param("s",result.get("publicationSetId")).query(String.class).single());
  }
  private com.fasterxml.jackson.databind.JsonNode post(String path,Object payload,Set<String> caps,int expected) throws Exception {
    var result=http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
        .with(request->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,actor,"HUMAN",caps);return request;})
        .header("Idempotency-Key",key()).contentType("application/json").content(json.writeValueAsBytes(payload)))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().is(expected)).andReturn();
    return json.readTree(result.getResponse().getContentAsByteArray());
  }
  private JsonNode fixture(String name) throws Exception {
    try(var stream=Objects.requireNonNull(getClass().getResourceAsStream("/review-batch/"+name))) {
      return json.readTree(stream);
    }
  }
  @Test void singleInvalidDecisionHasPredecessorValidationBodyBeforePermissions() throws Exception {
    String id=key(),base="/api/trusted-human/v1/semantic-approval-challenges/";
    var body=Map.of("decision","PENDING");
    // This unchanged predecessor endpoint has the identical @Pattern constraint.
    var expected=(ObjectNode)post(base+"migration-proposals/"+id+"/decision",body,Set.of("ouf.semantic.review"),400);
    var actual=(ObjectNode)post(base+id+"/decision",body,Set.of("ouf.semantic.review"),400);
    for(var error:List.of(expected,actual)) error.remove(List.of("instance","correlationId"));
    assertThat(actual.required("code").asText()).isEqualTo("SEM_REQUEST_INVALID");
    assertThat(actual.at("/violations/0/field").asText()).isEqualTo("decision");
    assertThat(actual).isEqualTo(expected);
  }
  @Test void singleDecisionRejectsJsonDeclaredAsPlainText() throws Exception {
    Item item=draft();
    var challenge=commands.review(tenant,actor,"HUMAN",key(),item.revisionId(),0,item.validationRunId(),"test");
    UUID challengeId=id(challenge.get("challengeId"));
    String path="/api/trusted-human/v1/semantic-approval-challenges/"+challengeId+"/decision";
    var caps=Set.of("ouf.semantic.approve");
    http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
        .with(request->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,actor,"HUMAN",caps);return request;})
        .contentType("text/plain").content("{\"decision\":\"APPROVED\"}"))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnsupportedMediaType());
    assertThat(governance.card(challengeId)).containsEntry("status","OPEN").doesNotContainKey("approvalDecisionId");
  }
  @Test void httpProblemsAreFlatAndEveryRequiredPermissionIsChecked() throws Exception {
    String ctx=context();Item one=draft();UUID batch=add(ctx,one);add(ctx,draft());add(ctx,draft());submit(ctx,batch);
    var review="/api/semantic/v1/proposal-commands/review";var read="/api/semantic/v1/proposal-commands/read";
    var readCaps=Set.of("ouf.semantic.proposal.read","ouf.semantic.approval.request");
    var receiptKey=key();
    var receiptCtx=context();UUID byReceipt=command(receiptKey,"ADD",receiptCtx,null,draft());
    var receipt=post(read,Map.of("commandKey",receiptKey,"includeState",true),readCaps,200);
    assertThat(receipt.path("reviewBatchId").asText()).isEqualTo(byReceipt.toString());
    var unchanged=post(read,Map.of("commandKey",receiptKey,"expectedVersion",receipt.path("version").asText()),readCaps,200);
    assertThat(unchanged.path("changed").booleanValue()).isFalse();
    assertThat(unchanged.has("items")).isFalse();
    var submit=Map.of("batchAction","SUBMIT","reviewContextRef",ctx,"reviewBatchId",batch);
    var conflict=post(review,submit,Set.of("ouf.semantic.approval.request"),409);
    assertThat(conflict.path("code").asText()).isEqualTo("SEM_REVIEW_BATCH_NOT_COLLECTING");
    assertThat(conflict.path("reviewBatchId").asText()).isEqualTo(batch.toString());
    assertThat(conflict.path("state").asText()).isEqualTo("UNDER_REVIEW");
    post(read,Map.of("reviewContextRef",ctx,"itemsOffset",0),readCaps,400);
    for(Object offset:List.of(-1,4096,1.5,"1")) post(read,Map.of("reviewBatchId",batch,"itemsOffset",offset),readCaps,400);
    var observation=post(read,Map.of("reviewBatchId",batch,"itemsOffset",4095),readCaps,200);
    assertThat(observation.path("items").size()).isZero();
    assertThat(observation.path("itemCount").isIntegralNumber()).isTrue();
    var route="/api/trusted-human/v1/semantic-approval-challenges/"+batch+"/decision";
    var fixture=fixture("batch-decision-example.json");
    var choices=(ObjectNode)fixture.required("request").deepCopy();
    var card=json.valueToTree(ths.card(batch));
    choices.put("expectedContentHash",card.required("target_content_hash").asText());
    for(JsonNode row:choices.required("items")) {
      var actual=card.path("items").get(row.path("position").asInt()-1);
      ((ObjectNode)row).put("revisionId",actual.required("revision_id").asText());
    }
    var all=Set.of("ouf.semantic.approve","ouf.semantic.publish","ouf.semantic.reject");
    http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(route)
        .with(request->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,actor,"HUMAN",all);return request;})
        .contentType("application/json").content(" ".repeat(61440)+json.writeValueAsString(choices)))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
    post(route,choices,Set.of("ouf.semantic.approve","ouf.semantic.reject"),403);
    post(route,choices,Set.of("ouf.semantic.approve","ouf.semantic.publish"),403);
    assertThat(read(batch)).containsEntry("state","UNDER_REVIEW");
    var explicitNull=choices.deepCopy();
    ((ObjectNode)explicitNull.at("/items/0")).putNull("comment");
    assertThat(post(route,explicitNull,all,400).path("code").asText()).isEqualTo("SEM_REQUEST_INVALID");
    var response=post(route,choices,all,200);
    var expected=(ObjectNode)fixture.required("response").deepCopy();
    expected.put("reviewBatchId",batch.toString());
    UUID set=id(response.required("publicationSetId").asText());
    expected.put("publicationSetId",set.toString());
    expected.put("manifestHash",db.sql("select checksum from ouf_sem.semantic_publication_set where publication_set_id=:id")
        .param("id",set).query(String.class).single());
    for(JsonNode item:expected.required("items")) {
      var actual=card.path("items").get(item.path("position").asInt()-1);
      ((ObjectNode)item).set("revisionId",actual.required("revision_id"));
      if(item.get("publication") instanceof ObjectNode publication) {
        publication.put("publicationSetId",set.toString());
        publication.set("semanticId",actual.required("semantic_id"));
        publication.set("revisionId",actual.required("revision_id"));
        publication.set("semanticVersion",actual.required("semantic_version"));
      }
    }
    assertThat(response).isEqualTo(expected);
    assertThat(post(route,choices,all,200)).isEqualTo(expected);
  }

  @Test void nativeIrisUseCodePointsAndLongTermsCanBeApprovedSingly() throws Exception {
    String ctx=context(),namespace="https://example.org/"+key()+"/";
    for(int length:List.of(1024,1025,2048)) {
      String iri=namespace+"?😀"+"&".repeat(length-namespace.length()-2);
      var body=new CreateArtifact(iri,"CLASS",namespace,"Term"+length,"owner","authority","1.0.0",Map.of("it","Termine"),Map.of());
      var item=validate(id(commands.create(tenant,actor,"HUMAN",key(),body,"fixture").get("revisionId")),0);
      if(length==1024) {
        assertThat(rows(read(add(ctx,item))).getFirst()).containsEntry("semanticId",iri);
        continue;
      }
      assertUnsupportedAdd(ctx,item,"CLASS","SEMANTIC_ID_TOO_LONG");
      if(length==2048) {
        assertThat(publishSingly(item)).containsEntry("semantic_id",iri);
      }
    }
  }
  private void assertUnsupportedAdd(String ctx,Item item,String artifactType,String reason) throws Exception {
    var error=post("/api/semantic/v1/proposal-commands/review",Map.of("batchAction","ADD","reviewContextRef",ctx,"item",item),
        Set.of("ouf.semantic.approval.request"),409);
    assertThat(error.required("code").textValue()).isEqualTo("SEM_REVIEW_BATCH_ITEM_TYPE_UNSUPPORTED");
    assertThat(error.required("reason").textValue()).isEqualTo(reason);
    assertThat(error.required("revisionId").textValue()).isEqualTo(item.revisionId().toString());
    assertThat(error.required("validationRunId").textValue()).isEqualTo(item.validationRunId().toString());
    assertThat(error.required("expectedRowVersion").isIntegralNumber()).isTrue();
    assertThat(error.required("expectedRowVersion").longValue()).isEqualTo(item.expectedRowVersion());
    assertThat(error.required("artifactType").textValue()).isEqualTo(artifactType);
  }
  private Map<String,Object> publishSingly(Item item) {
    var challenge=commands.review(tenant,actor,"HUMAN",key(),item.revisionId(),item.expectedRowVersion(),item.validationRunId(),"test");
    UUID challengeId=id(challenge.get("challengeId"));
    var card=governance.card(challengeId);
    var approved=governance.decide(challengeId,"APPROVED",actor,"HUMAN","fixture","test");
    governance.publish(item.revisionId(),id(approved.get("decisionId")),key(),(String)challenge.get("targetContentHash"),actor,"HUMAN","test");
    assertThat(json.valueToTree(single.current(item.revisionId())).required("state").textValue()).isEqualTo("ACTIVE");
    return card;
  }
  @org.junit.jupiter.api.Tag("native-version-page-size")
  @Test void admittedNativeVersionsFitPublishedPage(org.junit.jupiter.api.TestReporter reporter) throws Exception {
    String ctx=context(),version="&".repeat(127)+"😀";
    UUID batch=null;
    for(int i=0;i<10;i++) {
      String ns="https://example.org/"+key()+"/",iri=ns+"?"+"&".repeat(1023-ns.length());
      var body=new CreateArtifact(iri,"CLASS",ns,"Term"+i,"owner","authority",version,Map.of("it","Termine"),Map.of());
      var item=validate(id(commands.create(tenant,actor,"HUMAN",key(),body,"fixture").get("revisionId")),0);
      batch=add(ctx,item);
    }
    submit(ctx,batch);
    decide(batch,decision(batch,"APPROVED"));
    var page=post("/api/semantic/v1/proposal-commands/read",Map.of("reviewBatchId",batch),
        Set.of("ouf.semantic.proposal.read","ouf.semantic.approval.request"),200);
    assertThat(page.at("/items/9/publication/semanticVersion").asText()).isEqualTo(version);
    int bytes=goBytes(json.writeValueAsString(page));
    reporter.publishEntry("nativeVersionPageGoBytes",Integer.toString(bytes));
    assertThat(bytes).isLessThanOrEqualTo(100*1024);
  }
  @Test void addRejects129CharacterVersionIncludingOnRefresh() throws Exception {
    String ctx=context(),ns="https://example.org/"+key()+"/",version="1.0.0+"+"x".repeat(123);
    var longVersion=typed("CLASS",ns,"Long",version,Map.of());
    assertUnsupportedAdd(ctx,longVersion,"CLASS","SEMANTIC_VERSION_TOO_LONG");
    var initial=draft();
    UUID batch=add(ctx,initial);
    artifacts.patch(initial.revisionId(),"\"0\"",new PatchRevision(
        Map.of("it","Prova"),null,version),actor,"HUMAN","test");
    var refreshed=validate(initial.revisionId(),1);
    assertUnsupportedAdd(ctx,refreshed,"CLASS","SEMANTIC_VERSION_TOO_LONG");
    assertThat(db.sql("select validation_run_id from ouf_sem.review_batch_item where review_batch_id=:b and revision_id=:r")
        .param("b",batch).param("r",initial.revisionId()).query(UUID.class).single()).isEqualTo(initial.validationRunId());
    assertThat(publishSingly(refreshed)).containsEntry("semantic_version",version);
  }
  private static int goBytes(String serialized) {
    int bytes=serialized.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    for(int cp:serialized.codePoints().toArray()) bytes+=switch(cp){case '<','>','&'->5;case 0x2028,0x2029->3;default->0;};
    return bytes;
  }
  @Test void serializedOwnerPageRetainsEscapedFeedbackAndFitsConsumerBudget() throws Exception {
    String ctx=context();UUID batch=seedCollection(ctx,10);
    db.sql("""
        with members as (select artifact_id,row_number() over(order by revision_id) n from ouf_sem.review_batch_item
          where review_batch_id=:id)
        update ouf_sem.semantic_artifact a set semantic_id='https://'||chr(96+m.n::int)||'/?'||repeat('&',1013)
        from members m where a.artifact_id=m.artifact_id
        """).param("id",batch).update();
    submit(ctx,batch);
    var card=ths.card(batch);
    var choices=rows(card).stream().map(row->Map.of("position",row.get("position"),"revisionId",row.get("revision_id"),
        "decision","CHANGES_REQUESTED","comment","&".repeat(500))).toList();
    decide(batch,ths.parse(json.valueToTree(Map.of("expectedContentHash",card.get("target_content_hash"),"items",choices))));
    var owner=post("/api/semantic/v1/proposal-commands/read",Map.of("reviewBatchId",batch),
        Set.of("ouf.semantic.proposal.read","ouf.semantic.approval.request"),200);
    assertThat(owner.path("items").size()).isEqualTo(10);
    assertThat(owner.has("publicationSetId")).isFalse();
    assertThat(goBytes(json.writeValueAsString(owner))).isBetween(90000,102400);
    assertThat(owner.at("/items/9/reviewFeedback/comment").asText()).isEqualTo("&".repeat(500));
  }
  @Test void fullCollectionOnlyRejectsNewMembersAndUnsupportedTypeHasSinglePathFields() throws Exception {
    String ctx=context();UUID full=seedCollection(ctx,4096);
    Item outside=draft();
    var path="/api/semantic/v1/proposal-commands/review";var caps=Set.of("ouf.semantic.approval.request");
    var limit=post(path,Map.of("batchAction","ADD","reviewContextRef",ctx,"item",outside),caps,409);
    assertThat(limit.path("code").asText()).isEqualTo("SEM_REVIEW_BATCH_COLLECTING_LIMIT");
    assertThat(limit.path("reviewBatchId").asText()).isEqualTo(full.toString());
    assertThat(limit.path("reviewContextRef").asText()).isEqualTo(ctx);
    db.sql("""
        update ouf_sem.semantic_artifact set artifact_type='ONTOLOGY' where artifact_id=(
        select artifact_id from ouf_sem.artifact_revision where revision_id=:r)
        """).param("r",outside.revisionId()).update();
    var bad=post(path,Map.of("batchAction","ADD","reviewContextRef",context(),"item",outside),caps,409);
    assertThat(bad.path("code").asText()).isEqualTo("SEM_REVIEW_BATCH_ITEM_TYPE_UNSUPPORTED");
    assertThat(bad.path("revisionId").asText()).isEqualTo(outside.revisionId().toString());
    assertThat(bad.path("expectedRowVersion").isIntegralNumber()).isTrue();
    assertThat(bad.path("validationRunId").asText()).isEqualTo(outside.validationRunId().toString());
    assertThat(bad.path("reason").asText()).isEqualTo("ARTIFACT_TYPE");
    assertThat(bad.path("artifactType").asText()).isEqualTo("ONTOLOGY");
  }
  @Test void expiredBatchWithNoAvailableRevisionKeepsItsHistory() throws Exception {
    var ctx=context();Item one=draft();UUID batch=add(ctx,one);shortSubmit(batch,"100 milliseconds");
    waitForExpiry(batch);
    var singleReview=commands.review(tenant,actor,"HUMAN",key(),one.revisionId(),0,one.validationRunId(),"test");
    assertThat(singleReview).containsKey("challengeId");
    assertThatThrownBy(()->command(key(),"RESUBMIT",ctx,batch,null)).hasMessage("SEM_REVIEW_BATCH_EMPTY");
    assertThat(read(batch)).containsEntry("allowedActions",List.of("NONE")).doesNotContainKey("successorBatchId");
    assertThat(rows(read(batch)).getFirst()).containsEntry("itemState","NOT_READY").containsEntry("notReadyReason","NOT_DRAFT");
  }
  @Test void commentAndRowConstraintsRejectIncompleteOrOversizeChoices() {
    String hash="a".repeat(64);var r=UUID.randomUUID();
    for(String comment:List.of("         abc","a".repeat(501),"Prima\nseconda riga","\u00a0".repeat(12))) {
      var item=Map.of("position",1,"revisionId",r,"decision","CHANGES_REQUESTED","comment",comment);
      assertThatThrownBy(()->ths.parse(json.valueToTree(Map.of("expectedContentHash",hash,"items",List.of(item)))))
          .hasMessage("SEM_REQUEST_INVALID");
    }
    var repeated=Map.of("position",1,"revisionId",r,"decision","APPROVED");
    assertThatThrownBy(()->ths.parse(json.valueToTree(Map.of("expectedContentHash",hash,"items",List.of(repeated,repeated)))))
        .hasMessage("SEM_REQUEST_INVALID");
    var big=new ArrayList<Map<String,Object>>();
    for(int i=1;i<=20;i++) big.add(Map.of("position",i,"revisionId",UUID.randomUUID(),"decision","REJECTED","comment","😀".repeat(500)));
    assertThatThrownBy(()->ths.parse(json.valueToTree(Map.of("expectedContentHash",hash,"items",big)))).hasMessage("SEM_REQUEST_INVALID");
  }

  private UUID seedCollection(String ctx,int size) {
    return seedCollection(ctx,size,0);
  }
  private UUID seedCollection(String ctx,int size,int definitionBytes) {
    UUID batch=db.sql("""
        insert into ouf_sem.review_batch(tenant_id,principal_id,context_ref) values(:t,:a,:c) returning review_batch_id
        """).param("t",tenant).param("a",actor).param("c",ctx).query(UUID.class).single();
    String prefix="https://example.org/"+batch+"/";
    db.sql("""
        insert into ouf_sem.semantic_artifact(artifact_id,semantic_id,artifact_type,namespace,local_name,owner_ref,authority_ref,origin_kind)
        select gen_random_uuid(),:prefix||g,'CLASS',:prefix,'Term'||g,'owner','authority','NATIVE' from generate_series(1,:n) g
        """).param("prefix",prefix).param("n",size).update();
    db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,artifact_id,revision_no,lifecycle_status,semantic_version,created_by_subject,label_json,definition_json)
        select gen_random_uuid(),artifact_id,1,'DRAFT','1.0.0',:actor,'{"it":"Termine"}',jsonb_build_object('note',repeat('x',:bytes))
        from ouf_sem.semantic_artifact where namespace=:prefix
        """).param("prefix",prefix).param("actor",actor).param("bytes",definitionBytes).update();
    db.sql("""
        insert into ouf_sem.validation_run(validation_run_id,revision_id,status,error_count,warning_count,validated_row_version,
          validated_content_hash,validator_version,created_by_subject)
        select gen_random_uuid(),r.revision_id,'PASS',0,0,r.row_version,
          encode(public.digest(convert_to(r.label_json::text||r.description_json::text||r.definition_json::text,'UTF8'),'sha256'),'hex'),
          'fixture',:actor from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id) where a.namespace=:prefix
        """).param("actor",actor).param("prefix",prefix).update();
    db.sql("""
        insert into ouf_sem.review_batch_item(review_batch_id,revision_id,artifact_id,added_at,expected_row_version,validation_run_id)
        select :id,r.revision_id,r.artifact_id,transaction_timestamp(),0,v.validation_run_id from ouf_sem.artifact_revision r
        join ouf_sem.semantic_artifact a using(artifact_id) join ouf_sem.validation_run v using(revision_id) where a.namespace=:prefix
        """).param("id",batch).param("prefix",prefix).update();
    return batch;
  }
  @Test void submitSplitsBySerializedCardBytesAndPreservesTheCompleteTail() throws Exception {
    String ctx=context();
    // Compute the available definition bytes in a valid signed-transport CLASS envelope.
    String ns="https://example.org/"+key()+"/",commandKey=key();
    var args=json.valueToTree(new CreateArtifact(ns+"100","CLASS",ns,"Term100","owner","authority",
        "1.0.0",Map.of("it","Termine"),Map.of("note","")));
    ((ObjectNode)args).put("commandKey",commandKey);
    var envelope=Map.of("Owner","semantic","CapabilityID","ouf.semantic.propose",
        "GatewayBindingRef","capability://ouf.semantic.propose","OperationClass","COMMAND",
        "IdempotencyKey",commandKey,"Identity",Map.of("PrincipalID",actor,"TenantID",tenant,"ActorType","HUMAN"),"Arguments",args);
    int textBytes=65536-json.writeValueAsBytes(envelope).length;
    ((ObjectNode)args.path("definition")).put("note","x".repeat(textBytes));
    assertThat(json.writeValueAsBytes(envelope).length).isEqualTo(65536);
    UUID prior=seedCollection(ctx,100,textBytes);submit(ctx,prior);
    var originals=rows(ths.card(prior)).stream().map(row->id(row.get("revision_id"))).toList();
    assertThat(originals).hasSize(100);
    decide(prior,decision(prior,"CHANGES_REQUESTED"));
    UUID next=add(ctx,validate(originals.getFirst(),1));
    for(UUID revision:originals.subList(1,100)) add(ctx,validate(revision,1));
    submit(ctx,next);
    byte[] openBytes=getCardBytes(next);
    assertThat(openBytes.length).isLessThanOrEqualTo(8388608);
    var open=json.readTree(openBytes);
    var observation=read(next);
    int count=open.required("itemCount").intValue();
    assertThat(count).isBetween(1,99);
    assertThat(observation).containsEntry("remainingCount",100-count);
    long measured=65536;
    for(JsonNode row:open.required("items")) {
      assertThat(row.at("/definition_json/note").textValue()).hasSize(textBytes);
      assertThat(row.at("/supersedes/previous/definition_json/note").textValue()).hasSize(textBytes);
      measured+=4096+json.writeValueAsBytes(row).length;
    }
    assertThat(measured).isLessThanOrEqualTo(8388608L);
    // All rows have the same payload. Position and generated local names vary by a few bytes.
    assertThat(measured+4096+json.writeValueAsBytes(open.at("/items/0")).length-16).isGreaterThan(8388608L);

    var choices=new ArrayList<Map<String,Object>>();
    int commentBudget=32768;
    for(JsonNode row:open.required("items")) {
      // Spend the available UTF-8 budget on four-byte scalars, keeping 500 per remaining row.
      int extra=commentBudget-500*(count-choices.size());
      int wide=Math.min(500,extra/3);
      String comment="😀".repeat(wide)+"&".repeat(500-wide);
      commentBudget-=500+3*wide;
      choices.add(Map.of("position",row.required("position"),"revisionId",row.required("revision_id"),
          "decision","CHANGES_REQUESTED","comment",comment));
    }
    post("/api/trusted-human/v1/semantic-approval-challenges/"+next+"/decision",
        Map.of("expectedContentHash",open.required("target_content_hash"),"items",choices),Set.of("ouf.semantic.reject"),200);
    byte[] decidedBytes=getCardBytes(next);
    assertThat(decidedBytes.length).isLessThanOrEqualTo(8388608);
    var decided=json.readTree(decidedBytes);
    assertThat(decided.required("status").asText()).isEqualTo("DECIDED");
    UUID rest=id(observation.get("remainingBatchId"));
    assertThat(read(rest)).containsEntry("state","COLLECTING").containsEntry("itemCount",100-count);
    submit(ctx,rest);
    var all=new ArrayList<UUID>();
    for(var card:List.of(open,getCard(rest)))
      for(var row:card.required("items")) all.add(id(row.required("revision_id").asText()));
    assertThat(all).containsExactlyElementsOf(originals);
  }

  @Test void nativeClassWithFourMiBDefinitionFitsOnlyWithoutFrozenPrevious() throws Exception {
    // Native CLASS has a JSON object input and a jsonb column, without a compact definition size constraint.
    String ctx=context(),ns="https://example.org/"+key()+"/";
    var body=new CreateArtifact(ns+"Large","CLASS",ns,"Large","owner","authority","1.0.0",
        Map.of("it","Large"),Map.of("note","x".repeat(4*1024*1024)));
    var nativeDraft=post("/api/semantic/v1/artifacts",body,Set.of("ouf.semantic.propose"),201);
    var item=validate(id(nativeDraft.required("revisionId").asText()),0);
    UUID first=add(ctx,item);submit(ctx,first);
    var row=getCard(first).at("/items/0");
    assertThat(row.at("/definition_json/note").textValue()).hasSize(4*1024*1024);
    assertThat(row.has("supersedes")).isFalse();
    assertThat(json.writeValueAsBytes(row).length+65536+4096).isLessThanOrEqualTo(8388608);
    decide(first,decision(first,"CHANGES_REQUESTED"));
    var revised=validate(item.revisionId(),1);
    UUID other=add(context(),revised);
    assertUnsupportedAdd(ctx,revised,"CLASS","CARD_ROW_TOO_LARGE");
    assertThat(read(other)).containsEntry("state","COLLECTING").containsEntry("itemCount",1);
    assertThat(observations.read(tenant,actor,ctx,null,0,null)).containsEntry("reviewBatchId",first);
    publishSingly(revised);
  }

  @Test void refreshChargesAnInternalDependencyAsExternalAtTheAdmissionBoundary() throws Exception {
    String ns="https://example.org/"+key()+"/",ctx=context();
    String targetName="x".repeat(1024-ns.length());
    var target=typed("CLASS",ns,targetName,"1.0.0",Map.of());
    String targetId=semanticId(target.revisionId());
    var definition=new HashMap<String,Object>();
    definition.put("domainRefs",List.of(targetId));
    definition.put("note","");
    var source=typed("PROPERTY",ns,"Source","1.0.0",definition);
    // Put the source first to keep it in the prefix even when the entire card would be too big.
    UUID batch=add(ctx,source);
    add(ctx,target);
    var row=(ObjectNode)json.readTree(cards.prepare(batch,2).rows()).get(0);
    assertThat(row.required("dependsOnPositions").get(0).intValue()).isEqualTo(2);
    assertThat(row.required("externalDependencies").size()).isZero();
    row.put("position",100);
    row.putArray("dependsOnPositions");
    row.putArray("externalDependencies").addObject().put("semanticId",targetId).put("state","UNDER_REVIEW");
    int noteBytes=8388608-65536-4096-json.writeValueAsBytes(row).length;
    definition.put("note","x".repeat(noteBytes+1));
    artifacts.patch(source.revisionId(),"\"0\"",new PatchRevision(
        Map.of("it","Source"),definition),actor,"HUMAN","test");
    var revised=validate(source.revisionId(),1);
    assertUnsupportedAdd(ctx,revised,"PROPERTY","CARD_ROW_TOO_LARGE");
    assertThat(db.sql("select validation_run_id from ouf_sem.review_batch_item where review_batch_id=:b and revision_id=:r")
        .param("b",batch).param("r",source.revisionId()).query(UUID.class).single()).isEqualTo(source.validationRunId());
    // One byte less reaches the inclusive limit with both reserves and the external warning.
    definition.put("note","x".repeat(noteBytes));
    artifacts.patch(source.revisionId(),"\"1\"",new PatchRevision(
        Map.of("it","Source"),definition),actor,"HUMAN","test");
    assertThat(add(ctx,validate(source.revisionId(),2))).isEqualTo(batch);
  }

  @Test @Transactional void databaseOrderAndOffPageVersionAtMaximumCollection() {
    String ctx=context();UUID batch=seedCollection(ctx,4096);
    var ids=db.sql("select revision_id from ouf_sem.review_batch_item where review_batch_id=:id order by revision_id")
        .param("id",batch).query(UUID.class).list();
    var first=read(batch);
    var last=observations.read(tenant,actor,null,batch,4095,null);
    assertThat(first).containsEntry("itemCount",4096).containsEntry("nextItemsOffset",10);
    assertThat(last).containsEntry("version",first.get("version")).doesNotContainKey("nextItemsOffset");
    assertThat(rows(first).stream().map(x->x.get("revisionId")).toList()).isEqualTo(ids.subList(0,10));
    assertThat(rows(last).getFirst()).containsEntry("revisionId",ids.getLast());
    db.sql("update ouf_sem.artifact_revision set row_version=row_version+1 where revision_id=:r").param("r",stale.revisionId()).update();
    var collection=add(ctx,two);
    var unrelated=draft();add(ctx,unrelated);
    String retryKey=key();
    var next=command(retryKey,"RESUBMIT",ctx,batch,null);
    assertThat(command(retryKey,"RESUBMIT",ctx,batch,null)).isEqualTo(next);
    assertThat(rows(read(batch)).get(2)).containsEntry("notReadyReason","ROW_VERSION_CHANGED");
    assertThat(read(collection)).containsEntry("state","COLLECTING").containsEntry("itemCount",1);
    assertThat(rows(read(collection)).getFirst()).containsEntry("revisionId",unrelated.revisionId());
    assertThat(read(next)).containsEntry("itemCount",2).containsEntry("state","UNDER_REVIEW");
    assertThat(read(batch)).containsEntry("successorBatchId",next).containsEntry("allowedActions",List.of("NONE"));
    assertThatThrownBy(()->command(key(),"RESUBMIT",ctx,batch,null)).hasMessage("SEM_REVIEW_BATCH_ALREADY_RESUBMITTED");
  }
  @Test void dependencyConflictAndInjectedPublicationFailureRollBackEveryRow() {
    String ctx=context();var one=draft();var two=draft();UUID batch=add(ctx,one);add(ctx,two);
    db.sql("""
        insert into ouf_sem.semantic_dependency(source_revision_id,dependency_type,target_semantic_id)
        select :source,'USES_CLASS',a.semantic_id from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id)
        where r.revision_id=:target
        """).param("source",one.revisionId()).param("target",two.revisionId()).update();
    submit(ctx,batch);
    assertThatThrownBy(()->decide(batch,decision(batch,"APPROVED","REJECTED"))).hasMessage("SEM_REVIEW_BATCH_DEPENDENCY_NOT_APPROVED");
    // The failing member insert occurs after challenge decisions and activation.
    var approval=decision(batch,"APPROVED");
    var tx=new TransactionTemplate(transactions);
    assertThatThrownBy(()->tx.executeWithoutResult(status->{
      db.sql("""
          create function ouf_sem.fixture_fail_batch_publication() returns trigger language plpgsql as $$
          begin raise exception 'fixture publication failure'; end $$
          """).update();
      db.sql("""
          create trigger fail_batch_publication before insert on ouf_sem.semantic_publication_member
          for each statement execute function ouf_sem.fixture_fail_batch_publication()
          """).update();
      decide(batch,approval);
    })).isInstanceOf(org.springframework.dao.DataAccessException.class).hasStackTraceContaining("fixture publication failure");
    assertThat(read(batch)).containsEntry("state","UNDER_REVIEW");
    assertThat(db.sql("""
        select count(*) from ouf_sem.approval_decision d join ouf_sem.review_batch_item i using(challenge_id)
        where i.review_batch_id=:id
        """).param("id",batch).query(Integer.class).single()).isZero();
    assertThat(decide(batch,approval)).containsKey("publicationSetId");
  }

  @Test void duplicateArtifactAndReadinessErrorsHaveTypedFields() {
    String ctx=context();Item first=draft();
    UUID batch=add(ctx,first);
    UUID another=db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,revision_no,artifact_id,lifecycle_status,semantic_version,label_json,created_by_subject)
        select gen_random_uuid(),2,artifact_id,'DRAFT','2.0.0',label_json,created_by_subject from ouf_sem.artifact_revision where revision_id=:r
        returning revision_id
        """).param("r",first.revisionId()).query(UUID.class).single();
    var duplicate=validate(another,0);
    assertThatThrownBy(()->add(ctx,duplicate)).isInstanceOfSatisfying(ReviewBatchProblem.class,e->
        assertThat(e.fields().get("revisionId")).isEqualTo(another));
    db.sql("update ouf_sem.artifact_revision set row_version=1 where revision_id=:r").param("r",first.revisionId()).update();
    assertThatThrownBy(()->submit(ctx,batch)).isInstanceOfSatisfying(ReviewBatchProblem.class,e->{
      assertThat(e.getMessage()).isEqualTo("SEM_REVIEW_BATCH_ITEMS_NOT_READY");
      assertThat(e.fields().get("items")).isEqualTo(List.of(Map.of("revisionId",first.revisionId(),"reason","ROW_VERSION_CHANGED","rowVersion",1L)));
    });
    var updated=validate(first.revisionId(),1);add(ctx,updated);
    db.sql("""
        insert into ouf_sem.semantic_dependency(source_revision_id,dependency_type,target_semantic_id)
        values(:r,'USES_CLASS',:missing)
        """).param("r",first.revisionId()).param("missing","urn:fixture:"+key()).update();
    assertThat(rows(read(batch)).getFirst()).containsEntry("notReadyReason","UNRESOLVED_DEPENDENCY");
    assertThatThrownBy(()->submit(ctx,batch)).hasMessage("SEM_REVIEW_BATCH_ITEMS_NOT_READY");
    db.sql("update ouf_sem.artifact_revision set label_json='{}' where revision_id=:r").param("r",first.revisionId()).update();
    assertThat(rows(read(batch)).getFirst()).containsEntry("notReadyReason","VALIDATION_NOT_CURRENT");
  }

  private PrincipalContext principal() {
    return new PrincipalContext(actor,tenant,PrincipalContext.ActorType.HUMAN,"gateway","1","issuer","audience",
        Set.of("ouf.semantic.discovery"));
  }
  private UUID discovery(UUID request,String intent) {
    DiscoveryFixtures.completed(db,frameService,request,"CLASS",intent,SemanticDiscoveryDelegation.jobSubject(principal(),json));
    return request;
  }
  private UUID candidate(UUID request,String uri) {
    UUID candidate=UUID.randomUUID();
    String rdf="<"+uri+"> a <http://www.w3.org/2002/07/owl#Class> ; "
        +"<http://purl.org/dc/terms/publisher> <https://example.org/publisher> .";
    db.sql("""
        insert into ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,canonical_uri,source_location,artifact_type,
          provider_trust,score,normalized_payload,discovery_labels,content_hash,media_type,content_bytes,expires_at)
        values(:id,:req,'TEST',:uri,:uri,'CLASS','HIGH',1,'{}','{"it":"Luogo"}',
          encode(public.digest(convert_to(:rdf,'UTF8'),'sha256'),'hex'),'text/turtle',convert_to(:rdf,'UTF8'),now()+interval '1 hour')
        """).param("id",candidate).param("req",request).param("uri",uri).param("rdf",rdf).update();
    return candidate;
  }
  private Item adopt(UUID request,UUID candidate) {
    var receipt=commands.adopt(principal(),candidate.toString(),request,candidate);
    return validate(id(receipt.get("revisionId")),((Number)receipt.get("expectedRowVersion")).longValue());
  }
  @Test void anotherCandidateFromSameDiscoveryRequestPointsToFrozenPriorReview() {
    UUID request=discovery(UUID.randomUUID(),"Intento del file");
    UUID other=discovery(new UUID(0,UUID.randomUUID().getLeastSignificantBits()),"Altro file");
    String ctx=context(),prefix="https://example.org/"+key()+"/";
    var first=adopt(request,candidate(request,prefix+"Prima"));
    UUID third=discovery(UUID.randomUUID(),"Altra colonna");
    var unrelated=adopt(third,candidate(third,prefix+"Altra"));
    var batch=add(ctx,unrelated);add(ctx,first);
    // The second file reuses the very same snapshot before the card is submitted.
    var reused=adopt(other,candidate(other,prefix+"Prima"));
    assertThat(reused.revisionId()).isEqualTo(first.revisionId());
    add(ctx,first);
    submit(ctx,batch);
    assertThat(rows(read(batch)).get(1)).containsEntry("discoveryRequestId",request);
    assertThat(rows(ths.card(batch)).get(1)).containsEntry("discoveryIntent","Intento del file");
    decide(batch,decision(batch,"CHANGES_REQUESTED"));
    UUID chosen=candidate(request,prefix+"Seconda");
    var second=adopt(request,chosen);
    adopt(other,candidate(other,prefix+"Seconda"));
    var next=add(ctx,second);submit(ctx,next);
    var replay=commands.adopt(principal(),chosen.toString(),request,chosen);
    assertThat(replay).containsEntry("challengeId",next.toString())
        .containsEntry("trustedApprovalRef","ths://semantic-approval-challenges/"+next);
    assertThat(replay.get("reviewUrl")).isEqualTo(json.valueToTree(single.current(second.revisionId())).at("/currentChallenge/reviewUrl").asText());
    var row=json.valueToTree(ths.card(next)).at("/items/0");
    assertThat(row.at("/supersedes/reviewBatchId").asText()).isEqualTo(batch.toString());
    assertThat(row.at("/supersedes/position").asInt()).isEqualTo(2);
    assertThat(row.at("/supersedes/previous/semantic_id").asText()).endsWith("/Prima");
    assertThat(row.path("semantic_id").asText()).endsWith("/Seconda");
    assertThat(row.at("/adoptionProvenance/providerId").asText()).isEqualTo("TEST");
    assertThat(row.path("discoveryIntent").asText()).isEqualTo("Intento del file");
  }
  @Test void ambiguousPreexistingAdoptionReceiptsDoNotAttributeAnotherFilesIntent() {
    String uri="https://example.org/"+key()+"/Term";
    UUID first=discovery(UUID.randomUUID(),"Primo file"),second=discovery(UUID.randomUUID(),"Secondo file");
    var item=adopt(first,candidate(first,uri));
    assertThat(adopt(second,candidate(second,uri)).revisionId()).isEqualTo(item.revisionId());
    String ctx=context();UUID batch=add(ctx,item);submit(ctx,batch);
    assertThat(rows(read(batch)).getFirst()).doesNotContainKey("discoveryRequestId");
    assertThat(rows(ths.card(batch)).getFirst()).doesNotContainKey("discoveryIntent");
  }
  private String semanticId(UUID revision) {
    return db.sql("select a.semantic_id from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id) where revision_id=:r")
        .param("r",revision).query(String.class).single();
  }
  private byte[] getCardBytes(UUID batch) throws Exception {
    var result=http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
        "/api/trusted-human/v1/semantic-approval-challenges/"+batch)
        .with(request->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,actor,"HUMAN",Set.of("ouf.semantic.review"));return request;}))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
    return result.getResponse().getContentAsByteArray();
  }
  private ObjectNode getCard(UUID batch) throws Exception {
    return (ObjectNode)json.readTree(getCardBytes(batch));
  }
  private Item typed(String type,String namespace,String name,String version,Map<String,Object> definition) {
    var body=new CreateArtifact(namespace+name,type,namespace,name,"owner","authority",version,Map.of("it",name),definition);
    return validate(id(commands.create(tenant,actor,"HUMAN",key(),body,"test").get("revisionId")),0);
  }
  private Map<String,Object> datatype(String component) {
    return Map.of("description",Map.of("it","Coordinata"),"components",List.of(
        Map.of("name",component,"type","decimal","required",true,"cardinality","ONE","labels",Map.of("it",component))));
  }
  @Test void getCardMatchesThsFixtureIncludingDraftDependencyAndFrozenPrevious() throws Exception {
    String ctx=context(),ns="https://example.org/"+key()+"/";
    var active=typed("DATATYPE",ns,"Coordinate","1.0.0",datatype("lat"));
    UUID published=add(ctx,active);submit(ctx,published);decide(published,decision(published,"APPROVED"));
    var updated=typed("DATATYPE",ns,"Coordinate","1.1.0",datatype("lon"));
    UUID prior=add(ctx,updated);submit(ctx,prior);decide(prior,decision(prior,"CHANGES_REQUESTED"));
    UUID request=discovery(UUID.randomUUID(),"Intento del file");
    var one=adopt(request,candidate(request,ns+"State"));
    var outside=draft();
    String external=semanticId(outside.revisionId());
    var property=typed("PROPERTY",ns,"hasState","1.0.0",Map.of("domainRefs",List.of(external),"rangeRefs",List.of(ns+"State")));
    UUID batch=add(ctx,one);add(ctx,property);add(ctx,validate(updated.revisionId(),1));
    db.sql("update ouf_sem.review_batch_item set request_id=:req where review_batch_id=:id and revision_id=:r")
        .param("req",request).param("id",batch).param("r",property.revisionId()).update();
    submit(ctx,batch);
    // The owner returns the card. Onboarding supplies the CSRF envelope.
    var expected=(ObjectNode)fixture("batch-card-example.json").required("card").deepCopy();
    var actual=getCard(batch);
    assertThat(actual.remove("reviewUrl").asText()).isEqualTo("https://ths.example.org/trusted-human/semantic/?challenge="+batch);
    expected.put("challenge_id",batch.toString()).put("trustedApprovalRef","ths://semantic-approval-challenges/"+batch);
    for(String field:List.of("created_at","expires_at")) {
      String value=actual.required(field).textValue();
      java.time.Instant.parse(value);
      expected.put(field,value);
    }
    expected.put("target_content_hash",db.sql("select content_hash from ouf_sem.review_batch where review_batch_id=:id")
        .param("id",batch).query(String.class).single());
    int position=0;
    for(var entry:List.of(one,property,updated)) {
      var row=(ObjectNode)expected.path("items").get(position++);
      var base=db.sql("""
          select a.*,r.revision_no,r.semantic_version,r.row_version,r.label_json::text labels,
            r.definition_json::text definition,r.description_json::text description,i.challenge_id
          from ouf_sem.review_batch_item i join ouf_sem.artifact_revision r using(revision_id)
          join ouf_sem.semantic_artifact a on a.artifact_id=r.artifact_id where i.review_batch_id=:id and i.revision_id=:r
          """).param("id",batch).param("r",entry.revisionId()).query().singleRow();
      for(String name:List.of("artifact_id","namespace","local_name","owner_ref","authority_ref","semantic_id","semantic_version"))
        row.put(name,base.get(name).toString());
      row.put("challengeId",base.get("challenge_id").toString()).put("revision_id",entry.revisionId().toString());
      row.put("revision_no",((Number)base.get("revision_no")).intValue()).put("row_version",((Number)base.get("row_version")).intValue());
      row.set("label_json",json.readTree((String)base.get("labels")));
      row.set("description_json",json.readTree((String)base.get("description")));
      row.set("definition_json",json.readTree((String)base.get("definition")));
      if(position<3) row.put("discoveryIntent","Intento del file");
      if(position==1) row.set("adoptionProvenance",row.at("/definition_json/adoptionProvenance"));
      if(position==2) ((ObjectNode)row.at("/externalDependencies/0")).put("semanticId",external);
      if(position==3) {
        var singleCard=governance.card(id(base.get("challenge_id")));
        JsonNode review=json.valueToTree(singleCard.get("datatypeReview"));
        assertThat(review.required("versionePrecedente").asText()).isEqualTo("1.0.0");
        assertThat(review.at("/componenti/0/nome").asText()).isEqualTo("lon");
        assertThat(review.required("differenze").size()).isEqualTo(2);
        row.set("datatypeReview",review);
        row.set("validationFindings",json.valueToTree(singleCard.get("validationFindings")));
        var supersedes=(ObjectNode)row.required("supersedes");
        supersedes.put("reviewBatchId",prior.toString()).put("position",1).put("comment","Verificare la definizione");
        var previous=(ObjectNode)supersedes.required("previous");
        for(String field:List.of("semantic_id","label_json","description_json","definition_json")) previous.set(field,row.required(field));
      }
    }
    assertThat(actual).isEqualTo(expected);
  }
  @Test void replacingAnActiveRevisionKeepsEveryOtherActiveArtifact() {
    var original=draft();var first=context();UUID initial=add(first,original);submit(first,initial);
    decide(initial,decision(initial,"APPROVED"));
    var replacement=db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,revision_no,artifact_id,lifecycle_status,semantic_version,created_by_subject,label_json)
        select gen_random_uuid(),2,artifact_id,'DRAFT','2.0.0',created_by_subject,label_json from ouf_sem.artifact_revision
        where revision_id=:r returning revision_id
        """).param("r",original.revisionId()).query(UUID.class).single();
    db.sql("select ouf_sem.compute_impact(:old,:new,:a)").param("old",original.revisionId()).param("new",replacement)
        .param("a",actor).query().singleRow();
    String ctx=context();var batch=add(ctx,validate(replacement,0));add(ctx,draft());submit(ctx,batch);
    assertThat(json.valueToTree(ths.card(batch)).at("/items/0/replacesActiveRevision/revisionNo").asInt()).isOne();
    var result=decide(batch,decision(batch,"APPROVED"));
    assertThat(db.sql("""
        select revision_id from ouf_sem.semantic_publication_member where publication_set_id=:s and revision_id in (:ids)
        """).param("s",result.get("publicationSetId")).param("ids",List.of(original.revisionId(),replacement)).query(UUID.class).list())
        .containsExactly(replacement);
    assertThat(result.get("manifestHash")).isEqualTo(db.sql("""
        select encode(public.digest(string_agg(semantic_id||':'||revision_id,'|' order by semantic_id)::bytea,'sha256'),'hex')
        from ouf_sem.semantic_publication_member where publication_set_id=:s
        """).param("s",result.get("publicationSetId")).query(String.class).single());
  }
  private com.fasterxml.jackson.databind.JsonNode post(String path,Object payload,Set<String> caps,int expected) throws Exception {
    var result=http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
        .with(request->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,actor,"HUMAN",caps);return request;})
        .header("Idempotency-Key",key()).contentType("application/json").content(json.writeValueAsBytes(payload)))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().is(expected)).andReturn();
    return json.readTree(result.getResponse().getContentAsByteArray());
  }
  private JsonNode fixture(String name) throws Exception {
    try(var stream=Objects.requireNonNull(getClass().getResourceAsStream("/review-batch/"+name))) {
      return json.readTree(stream);
    }
  }
  @Test void singleInvalidDecisionHasPredecessorValidationBodyBeforePermissions() throws Exception {
    String id=key(),base="/api/trusted-human/v1/semantic-approval-challenges/";
    var body=Map.of("decision","PENDING");
    // This unchanged predecessor endpoint has the identical @Pattern constraint.
    var expected=(ObjectNode)post(base+"migration-proposals/"+id+"/decision",body,Set.of("ouf.semantic.review"),400);
    var actual=(ObjectNode)post(base+id+"/decision",body,Set.of("ouf.semantic.review"),400);
    for(var error:List.of(expected,actual)) error.remove(List.of("instance","correlationId"));
    assertThat(actual.required("code").asText()).isEqualTo("SEM_REQUEST_INVALID");
    assertThat(actual.at("/violations/0/field").asText()).isEqualTo("decision");
    assertThat(actual).isEqualTo(expected);
  }
  @Test void singleDecisionRejectsJsonDeclaredAsPlainText() throws Exception {
    Item item=draft();
    var challenge=commands.review(tenant,actor,"HUMAN",key(),item.revisionId(),0,item.validationRunId(),"test");
    UUID challengeId=id(challenge.get("challengeId"));
    String path="/api/trusted-human/v1/semantic-approval-challenges/"+challengeId+"/decision";
    var caps=Set.of("ouf.semantic.approve");
    http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
        .with(request->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,actor,"HUMAN",caps);return request;})
        .contentType("text/plain").content("{\"decision\":\"APPROVED\"}"))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnsupportedMediaType());
    assertThat(governance.card(challengeId)).containsEntry("status","OPEN").doesNotContainKey("approvalDecisionId");
  }
  @Test void httpProblemsAreFlatAndEveryRequiredPermissionIsChecked() throws Exception {
    String ctx=context();Item one=draft();UUID batch=add(ctx,one);add(ctx,draft());add(ctx,draft());submit(ctx,batch);
    var review="/api/semantic/v1/proposal-commands/review";var read="/api/semantic/v1/proposal-commands/read";
    var readCaps=Set.of("ouf.semantic.proposal.read","ouf.semantic.approval.request");
    var receiptKey=key();
    var receiptCtx=context();UUID byReceipt=command(receiptKey,"ADD",receiptCtx,null,draft());
    var receipt=post(read,Map.of("commandKey",receiptKey,"includeState",true),readCaps,200);
    assertThat(receipt.path("reviewBatchId").asText()).isEqualTo(byReceipt.toString());
    var unchanged=post(read,Map.of("commandKey",receiptKey,"expectedVersion",receipt.path("version").asText()),readCaps,200);
    assertThat(unchanged.path("changed").booleanValue()).isFalse();
    assertThat(unchanged.has("items")).isFalse();
    var submit=Map.of("batchAction","SUBMIT","reviewContextRef",ctx,"reviewBatchId",batch);
    var conflict=post(review,submit,Set.of("ouf.semantic.approval.request"),409);
    assertThat(conflict.path("code").asText()).isEqualTo("SEM_REVIEW_BATCH_NOT_COLLECTING");
    assertThat(conflict.path("reviewBatchId").asText()).isEqualTo(batch.toString());
    assertThat(conflict.path("state").asText()).isEqualTo("UNDER_REVIEW");
    post(read,Map.of("reviewContextRef",ctx,"itemsOffset",0),readCaps,400);
    for(Object offset:List.of(-1,4096,1.5,"1")) post(read,Map.of("reviewBatchId",batch,"itemsOffset",offset),readCaps,400);
    var observation=post(read,Map.of("reviewBatchId",batch,"itemsOffset",4095),readCaps,200);
    assertThat(observation.path("items").size()).isZero();
    assertThat(observation.path("itemCount").isIntegralNumber()).isTrue();
    var route="/api/trusted-human/v1/semantic-approval-challenges/"+batch+"/decision";
    var fixture=fixture("batch-decision-example.json");
    var choices=(ObjectNode)fixture.required("request").deepCopy();
    var card=json.valueToTree(ths.card(batch));
    choices.put("expectedContentHash",card.required("target_content_hash").asText());
    for(JsonNode row:choices.required("items")) {
      var actual=card.path("items").get(row.path("position").asInt()-1);
      ((ObjectNode)row).put("revisionId",actual.required("revision_id").asText());
    }
    var all=Set.of("ouf.semantic.approve","ouf.semantic.publish","ouf.semantic.reject");
    http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(route)
        .with(request->{it.comune.trieste.ouf.authorization.TestAuthorization.bind(request,actor,"HUMAN",all);return request;})
        .contentType("application/json").content(" ".repeat(61440)+json.writeValueAsString(choices)))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
    post(route,choices,Set.of("ouf.semantic.approve","ouf.semantic.reject"),403);
    post(route,choices,Set.of("ouf.semantic.approve","ouf.semantic.publish"),403);
    assertThat(read(batch)).containsEntry("state","UNDER_REVIEW");
    var explicitNull=choices.deepCopy();
    ((ObjectNode)explicitNull.at("/items/0")).putNull("comment");
    assertThat(post(route,explicitNull,all,400).path("code").asText()).isEqualTo("SEM_REQUEST_INVALID");
    var response=post(route,choices,all,200);
    var expected=(ObjectNode)fixture.required("response").deepCopy();
    expected.put("reviewBatchId",batch.toString());
    UUID set=id(response.required("publicationSetId").asText());
    expected.put("publicationSetId",set.toString());
    expected.put("manifestHash",db.sql("select checksum from ouf_sem.semantic_publication_set where publication_set_id=:id")
        .param("id",set).query(String.class).single());
    for(JsonNode item:expected.required("items")) {
      var actual=card.path("items").get(item.path("position").asInt()-1);
      ((ObjectNode)item).set("revisionId",actual.required("revision_id"));
      if(item.get("publication") instanceof ObjectNode publication) {
        publication.put("publicationSetId",set.toString());
        publication.set("semanticId",actual.required("semantic_id"));
        publication.set("revisionId",actual.required("revision_id"));
        publication.set("semanticVersion",actual.required("semantic_version"));
      }
    }
    assertThat(response).isEqualTo(expected);
    assertThat(post(route,choices,all,200)).isEqualTo(expected);
  }

  @Test void nativeIrisUseCodePointsAndLongTermsCanBeApprovedSingly() throws Exception {
    String ctx=context(),namespace="https://example.org/"+key()+"/";
    for(int length:List.of(1024,1025,2048)) {
      String iri=namespace+"?😀"+"&".repeat(length-namespace.length()-2);
      var body=new CreateArtifact(iri,"CLASS",namespace,"Term"+length,"owner","authority","1.0.0",Map.of("it","Termine"),Map.of());
      var item=validate(id(commands.create(tenant,actor,"HUMAN",key(),body,"fixture").get("revisionId")),0);
      if(length==1024) {
        assertThat(rows(read(add(ctx,item))).getFirst()).containsEntry("semanticId",iri);
        continue;
      }
      assertUnsupportedAdd(ctx,item,"CLASS","SEMANTIC_ID_TOO_LONG");
      if(length==2048) {
        assertThat(publishSingly(item)).containsEntry("semantic_id",iri);
      }
    }
  }
  private void assertUnsupportedAdd(String ctx,Item item,String artifactType,String reason) throws Exception {
    var error=post("/api/semantic/v1/proposal-commands/review",Map.of("batchAction","ADD","reviewContextRef",ctx,"item",item),
        Set.of("ouf.semantic.approval.request"),409);
    assertThat(error.required("code").textValue()).isEqualTo("SEM_REVIEW_BATCH_ITEM_TYPE_UNSUPPORTED");
    assertThat(error.required("reason").textValue()).isEqualTo(reason);
    assertThat(error.required("revisionId").textValue()).isEqualTo(item.revisionId().toString());
    assertThat(error.required("validationRunId").textValue()).isEqualTo(item.validationRunId().toString());
    assertThat(error.required("expectedRowVersion").isIntegralNumber()).isTrue();
    assertThat(error.required("expectedRowVersion").longValue()).isEqualTo(item.expectedRowVersion());
    assertThat(error.required("artifactType").textValue()).isEqualTo(artifactType);
  }
  private Map<String,Object> publishSingly(Item item) {
    var challenge=commands.review(tenant,actor,"HUMAN",key(),item.revisionId(),item.expectedRowVersion(),item.validationRunId(),"test");
    UUID challengeId=id(challenge.get("challengeId"));
    var card=governance.card(challengeId);
    var approved=governance.decide(challengeId,"APPROVED",actor,"HUMAN","fixture","test");
    governance.publish(item.revisionId(),id(approved.get("decisionId")),key(),(String)challenge.get("targetContentHash"),actor,"HUMAN","test");
    assertThat(json.valueToTree(single.current(item.revisionId())).required("state").textValue()).isEqualTo("ACTIVE");
    return card;
  }
  @org.junit.jupiter.api.Tag("native-version-page-size")
  @Test void admittedNativeVersionsFitPublishedPage(org.junit.jupiter.api.TestReporter reporter) throws Exception {
    String ctx=context(),version="&".repeat(127)+"😀";
    UUID batch=null;
    for(int i=0;i<10;i++) {
      String ns="https://example.org/"+key()+"/",iri=ns+"?"+"&".repeat(1023-ns.length());
      var body=new CreateArtifact(iri,"CLASS",ns,"Term"+i,"owner","authority",version,Map.of("it","Termine"),Map.of());
      var item=validate(id(commands.create(tenant,actor,"HUMAN",key(),body,"fixture").get("revisionId")),0);
      batch=add(ctx,item);
    }
    submit(ctx,batch);
    decide(batch,decision(batch,"APPROVED"));
    var page=post("/api/semantic/v1/proposal-commands/read",Map.of("reviewBatchId",batch),
        Set.of("ouf.semantic.proposal.read","ouf.semantic.approval.request"),200);
    assertThat(page.at("/items/9/publication/semanticVersion").asText()).isEqualTo(version);
    int bytes=goBytes(json.writeValueAsString(page));
    reporter.publishEntry("nativeVersionPageGoBytes",Integer.toString(bytes));
    assertThat(bytes).isLessThanOrEqualTo(100*1024);
  }
  @Test void addRejects129CharacterVersionIncludingOnRefresh() throws Exception {
    String ctx=context(),ns="https://example.org/"+key()+"/",version="1.0.0+"+"x".repeat(123);
    var longVersion=typed("CLASS",ns,"Long",version,Map.of());
    assertUnsupportedAdd(ctx,longVersion,"CLASS","SEMANTIC_VERSION_TOO_LONG");
    var initial=draft();
    UUID batch=add(ctx,initial);
    artifacts.patch(initial.revisionId(),"\"0\"",new PatchRevision(
        Map.of("it","Prova"),null,version),actor,"HUMAN","test");
    var refreshed=validate(initial.revisionId(),1);
    assertUnsupportedAdd(ctx,refreshed,"CLASS","SEMANTIC_VERSION_TOO_LONG");
    assertThat(db.sql("select validation_run_id from ouf_sem.review_batch_item where review_batch_id=:b and revision_id=:r")
        .param("b",batch).param("r",initial.revisionId()).query(UUID.class).single()).isEqualTo(initial.validationRunId());
    assertThat(publishSingly(refreshed)).containsEntry("semantic_version",version);
  }
  private static int goBytes(String serialized) {
    int bytes=serialized.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    for(int cp:serialized.codePoints().toArray()) bytes+=switch(cp){case '<','>','&'->5;case 0x2028,0x2029->3;default->0;};
    return bytes;
  }
  @Test void serializedOwnerPageRetainsEscapedFeedbackAndFitsConsumerBudget() throws Exception {
    String ctx=context();UUID batch=seedCollection(ctx,10);
    db.sql("""
        with members as (select artifact_id,row_number() over(order by revision_id) n from ouf_sem.review_batch_item
          where review_batch_id=:id)
        update ouf_sem.semantic_artifact a set semantic_id='https://'||chr(96+m.n::int)||'/?'||repeat('&',1013)
        from members m where a.artifact_id=m.artifact_id
        """).param("id",batch).update();
    submit(ctx,batch);
    var card=ths.card(batch);
    var choices=rows(card).stream().map(row->Map.of("position",row.get("position"),"revisionId",row.get("revision_id"),
        "decision","CHANGES_REQUESTED","comment","&".repeat(500))).toList();
    decide(batch,ths.parse(json.valueToTree(Map.of("expectedContentHash",card.get("target_content_hash"),"items",choices))));
    var owner=post("/api/semantic/v1/proposal-commands/read",Map.of("reviewBatchId",batch),
        Set.of("ouf.semantic.proposal.read","ouf.semantic.approval.request"),200);
    assertThat(owner.path("items").size()).isEqualTo(10);
    assertThat(owner.has("publicationSetId")).isFalse();
    assertThat(goBytes(json.writeValueAsString(owner))).isBetween(90000,102400);
    assertThat(owner.at("/items/9/reviewFeedback/comment").asText()).isEqualTo("&".repeat(500));
  }
  @Test void fullCollectionOnlyRejectsNewMembersAndUnsupportedTypeHasSinglePathFields() throws Exception {
    String ctx=context();UUID full=seedCollection(ctx,4096);
    Item outside=draft();
    var path="/api/semantic/v1/proposal-commands/review";var caps=Set.of("ouf.semantic.approval.request");
    var limit=post(path,Map.of("batchAction","ADD","reviewContextRef",ctx,"item",outside),caps,409);
    assertThat(limit.path("code").asText()).isEqualTo("SEM_REVIEW_BATCH_COLLECTING_LIMIT");
    assertThat(limit.path("reviewBatchId").asText()).isEqualTo(full.toString());
    assertThat(limit.path("reviewContextRef").asText()).isEqualTo(ctx);
    db.sql("""
        update ouf_sem.semantic_artifact set artifact_type='ONTOLOGY' where artifact_id=(
        select artifact_id from ouf_sem.artifact_revision where revision_id=:r)
        """).param("r",outside.revisionId()).update();
    var bad=post(path,Map.of("batchAction","ADD","reviewContextRef",context(),"item",outside),caps,409);
    assertThat(bad.path("code").asText()).isEqualTo("SEM_REVIEW_BATCH_ITEM_TYPE_UNSUPPORTED");
    assertThat(bad.path("revisionId").asText()).isEqualTo(outside.revisionId().toString());
    assertThat(bad.path("expectedRowVersion").isIntegralNumber()).isTrue();
    assertThat(bad.path("validationRunId").asText()).isEqualTo(outside.validationRunId().toString());
    assertThat(bad.path("reason").asText()).isEqualTo("ARTIFACT_TYPE");
    assertThat(bad.path("artifactType").asText()).isEqualTo("ONTOLOGY");
  }
  @Test void expiredBatchWithNoAvailableRevisionKeepsItsHistory() throws Exception {
    var ctx=context();Item one=draft();UUID batch=add(ctx,one);shortSubmit(batch,"100 milliseconds");
    waitForExpiry(batch);
    var singleReview=commands.review(tenant,actor,"HUMAN",key(),one.revisionId(),0,one.validationRunId(),"test");
    assertThat(singleReview).containsKey("challengeId");
    assertThatThrownBy(()->command(key(),"RESUBMIT",ctx,batch,null)).hasMessage("SEM_REVIEW_BATCH_EMPTY");
    assertThat(read(batch)).containsEntry("allowedActions",List.of("NONE")).doesNotContainKey("successorBatchId");
    assertThat(rows(read(batch)).getFirst()).containsEntry("itemState","NOT_READY").containsEntry("notReadyReason","NOT_DRAFT");
  }
  @Test void commentAndRowConstraintsRejectIncompleteOrOversizeChoices() {
    String hash="a".repeat(64);var r=UUID.randomUUID();
    for(String comment:List.of("         abc","a".repeat(501),"Prima\nseconda riga","\u00a0".repeat(12))) {
      var item=Map.of("position",1,"revisionId",r,"decision","CHANGES_REQUESTED","comment",comment);
      assertThatThrownBy(()->ths.parse(json.valueToTree(Map.of("expectedContentHash",hash,"items",List.of(item)))))
          .hasMessage("SEM_REQUEST_INVALID");
    }
    var repeated=Map.of("position",1,"revisionId",r,"decision","APPROVED");
    assertThatThrownBy(()->ths.parse(json.valueToTree(Map.of("expectedContentHash",hash,"items",List.of(repeated,repeated)))))
        .hasMessage("SEM_REQUEST_INVALID");
    var big=new ArrayList<Map<String,Object>>();
    for(int i=1;i<=20;i++) big.add(Map.of("position",i,"revisionId",UUID.randomUUID(),"decision","REJECTED","comment","😀".repeat(500)));
    assertThatThrownBy(()->ths.parse(json.valueToTree(Map.of("expectedContentHash",hash,"items",big)))).hasMessage("SEM_REQUEST_INVALID");
  }

  private UUID seedCollection(String ctx,int size) {
    return seedCollection(ctx,size,0);
  }
  private UUID seedCollection(String ctx,int size,int definitionBytes) {
    UUID batch=db.sql("""
        insert into ouf_sem.review_batch(tenant_id,principal_id,context_ref) values(:t,:a,:c) returning review_batch_id
        """).param("t",tenant).param("a",actor).param("c",ctx).query(UUID.class).single();
    String prefix="https://example.org/"+batch+"/";
    db.sql("""
        insert into ouf_sem.semantic_artifact(artifact_id,semantic_id,artifact_type,namespace,local_name,owner_ref,authority_ref,origin_kind)
        select gen_random_uuid(),:prefix||g,'CLASS',:prefix,'Term'||g,'owner','authority','NATIVE' from generate_series(1,:n) g
        """).param("prefix",prefix).param("n",size).update();
    db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,artifact_id,revision_no,lifecycle_status,semantic_version,created_by_subject,label_json,definition_json)
        select gen_random_uuid(),artifact_id,1,'DRAFT','1.0.0',:actor,'{"it":"Termine"}',jsonb_build_object('note',repeat('x',:bytes))
        from ouf_sem.semantic_artifact where namespace=:prefix
        """).param("prefix",prefix).param("actor",actor).param("bytes",definitionBytes).update();
    db.sql("""
        insert into ouf_sem.validation_run(validation_run_id,revision_id,status,error_count,warning_count,validated_row_version,
          validated_content_hash,validator_version,created_by_subject)
        select gen_random_uuid(),r.revision_id,'PASS',0,0,r.row_version,
          encode(public.digest(convert_to(r.label_json::text||r.description_json::text||r.definition_json::text,'UTF8'),'sha256'),'hex'),
          'fixture',:actor from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id) where a.namespace=:prefix
        """).param("actor",actor).param("prefix",prefix).update();
    db.sql("""
        insert into ouf_sem.review_batch_item(review_batch_id,revision_id,artifact_id,added_at,expected_row_version,validation_run_id)
        select :id,r.revision_id,r.artifact_id,transaction_timestamp(),0,v.validation_run_id from ouf_sem.artifact_revision r
        join ouf_sem.semantic_artifact a using(artifact_id) join ouf_sem.validation_run v using(revision_id) where a.namespace=:prefix
        """).param("id",batch).param("prefix",prefix).update();
    return batch;
  }
  @Test void submitSplitsBySerializedCardBytesAndPreservesTheCompleteTail() throws Exception {
    String ctx=context();
    // Compute the available definition bytes in a valid signed-transport CLASS envelope.
    String ns="https://example.org/"+key()+"/",commandKey=key();
    var args=json.valueToTree(new CreateArtifact(ns+"100","CLASS",ns,"Term100","owner","authority",
        "1.0.0",Map.of("it","Termine"),Map.of("note","")));
    ((ObjectNode)args).put("commandKey",commandKey);
    var envelope=Map.of("Owner","semantic","CapabilityID","ouf.semantic.propose",
        "GatewayBindingRef","capability://ouf.semantic.propose","OperationClass","COMMAND",
        "IdempotencyKey",commandKey,"Identity",Map.of("PrincipalID",actor,"TenantID",tenant,"ActorType","HUMAN"),"Arguments",args);
    int textBytes=65536-json.writeValueAsBytes(envelope).length;
    ((ObjectNode)args.path("definition")).put("note","x".repeat(textBytes));
    assertThat(json.writeValueAsBytes(envelope).length).isEqualTo(65536);
    UUID prior=seedCollection(ctx,100,textBytes);submit(ctx,prior);
    var originals=rows(ths.card(prior)).stream().map(row->id(row.get("revision_id"))).toList();
    assertThat(originals).hasSize(100);
    decide(prior,decision(prior,"CHANGES_REQUESTED"));
    UUID next=add(ctx,validate(originals.getFirst(),1));
    for(UUID revision:originals.subList(1,100)) add(ctx,validate(revision,1));
    submit(ctx,next);
    byte[] openBytes=getCardBytes(next);
    assertThat(openBytes.length).isLessThanOrEqualTo(8388608);
    var open=json.readTree(openBytes);
    var observation=read(next);
    int count=open.required("itemCount").intValue();
    assertThat(count).isBetween(1,99);
    assertThat(observation).containsEntry("remainingCount",100-count);
    long measured=65536;
    for(JsonNode row:open.required("items")) {
      assertThat(row.at("/definition_json/note").textValue()).hasSize(textBytes);
      assertThat(row.at("/supersedes/previous/definition_json/note").textValue()).hasSize(textBytes);
      measured+=4096+json.writeValueAsBytes(row).length;
    }
    assertThat(measured).isLessThanOrEqualTo(8388608L);
    // All rows have the same payload. Position and generated local names vary by a few bytes.
    assertThat(measured+4096+json.writeValueAsBytes(open.at("/items/0")).length-16).isGreaterThan(8388608L);

    var choices=new ArrayList<Map<String,Object>>();
    int commentBudget=32768;
    for(JsonNode row:open.required("items")) {
      // Spend the available UTF-8 budget on four-byte scalars, keeping 500 per remaining row.
      int extra=commentBudget-500*(count-choices.size());
      int wide=Math.min(500,extra/3);
      String comment="😀".repeat(wide)+"&".repeat(500-wide);
      commentBudget-=500+3*wide;
      choices.add(Map.of("position",row.required("position"),"revisionId",row.required("revision_id"),
          "decision","CHANGES_REQUESTED","comment",comment));
    }
    post("/api/trusted-human/v1/semantic-approval-challenges/"+next+"/decision",
        Map.of("expectedContentHash",open.required("target_content_hash"),"items",choices),Set.of("ouf.semantic.reject"),200);
    byte[] decidedBytes=getCardBytes(next);
    assertThat(decidedBytes.length).isLessThanOrEqualTo(8388608);
    var decided=json.readTree(decidedBytes);
    assertThat(decided.required("status").asText()).isEqualTo("DECIDED");
    UUID rest=id(observation.get("remainingBatchId"));
    assertThat(read(rest)).containsEntry("state","COLLECTING").containsEntry("itemCount",100-count);
    submit(ctx,rest);
    var all=new ArrayList<UUID>();
    for(var card:List.of(open,getCard(rest)))
      for(var row:card.required("items")) all.add(id(row.required("revision_id").asText()));
    assertThat(all).containsExactlyElementsOf(originals);
  }

  @Test void nativeClassWithFourMiBDefinitionFitsOnlyWithoutFrozenPrevious() throws Exception {
    // Native CLASS has a JSON object input and a jsonb column, without a compact definition size constraint.
    String ctx=context(),ns="https://example.org/"+key()+"/";
    var body=new CreateArtifact(ns+"Large","CLASS",ns,"Large","owner","authority","1.0.0",
        Map.of("it","Large"),Map.of("note","x".repeat(4*1024*1024)));
    var nativeDraft=post("/api/semantic/v1/artifacts",body,Set.of("ouf.semantic.propose"),201);
    var item=validate(id(nativeDraft.required("revisionId").asText()),0);
    UUID first=add(ctx,item);submit(ctx,first);
    var row=getCard(first).at("/items/0");
    assertThat(row.at("/definition_json/note").textValue()).hasSize(4*1024*1024);
    assertThat(row.has("supersedes")).isFalse();
    assertThat(json.writeValueAsBytes(row).length+65536+4096).isLessThanOrEqualTo(8388608);
    decide(first,decision(first,"CHANGES_REQUESTED"));
    var revised=validate(item.revisionId(),1);
    UUID other=add(context(),revised);
    assertUnsupportedAdd(ctx,revised,"CLASS","CARD_ROW_TOO_LARGE");
    assertThat(read(other)).containsEntry("state","COLLECTING").containsEntry("itemCount",1);
    assertThat(observations.read(tenant,actor,ctx,null,0,null)).containsEntry("reviewBatchId",first);
    publishSingly(revised);
  }

  @Test void refreshChargesAnInternalDependencyAsExternalAtTheAdmissionBoundary() throws Exception {
    String ns="https://example.org/"+key()+"/",ctx=context();
    String targetName="x".repeat(1024-ns.length());
    var target=typed("CLASS",ns,targetName,"1.0.0",Map.of());
    String targetId=semanticId(target.revisionId());
    var definition=new HashMap<String,Object>();
    definition.put("domainRefs",List.of(targetId));
    definition.put("note","");
    var source=typed("PROPERTY",ns,"Source","1.0.0",definition);
    // Put the source first to keep it in the prefix even when the entire card would be too big.
    UUID batch=add(ctx,source);
    add(ctx,target);
    var row=(ObjectNode)json.readTree(cards.prepare(batch,2).rows()).get(0);
    assertThat(row.required("dependsOnPositions").get(0).intValue()).isEqualTo(2);
    assertThat(row.required("externalDependencies").size()).isZero();
    row.put("position",100);
    row.putArray("dependsOnPositions");
    row.putArray("externalDependencies").addObject().put("semanticId",targetId).put("state","UNDER_REVIEW");
    int noteBytes=8388608-65536-4096-json.writeValueAsBytes(row).length;
    definition.put("note","x".repeat(noteBytes+1));
    artifacts.patch(source.revisionId(),"\"0\"",new PatchRevision(
        Map.of("it","Source"),definition),actor,"HUMAN","test");
    var revised=validate(source.revisionId(),1);
    assertUnsupportedAdd(ctx,revised,"PROPERTY","CARD_ROW_TOO_LARGE");
    assertThat(db.sql("select validation_run_id from ouf_sem.review_batch_item where review_batch_id=:b and revision_id=:r")
        .param("b",batch).param("r",source.revisionId()).query(UUID.class).single()).isEqualTo(source.validationRunId());
    // One byte less reaches the inclusive limit with both reserves and the external warning.
    definition.put("note","x".repeat(noteBytes));
    artifacts.patch(source.revisionId(),"\"1\"",new PatchRevision(
        Map.of("it","Source"),definition),actor,"HUMAN","test");
    assertThat(add(ctx,validate(source.revisionId(),2))).isEqualTo(batch);
  }

  @Test @Transactional void databaseOrderAndOffPageVersionAtMaximumCollection() {
    String ctx=context();UUID batch=seedCollection(ctx,4096);
    var ids=db.sql("select revision_id from ouf_sem.review_batch_item where review_batch_id=:id order by revision_id")
        .param("id",batch).query(UUID.class).list();
    var first=read(batch);
    var last=observations.read(tenant,actor,null,batch,4095,null);
    assertThat(first).containsEntry("itemCount",4096).containsEntry("nextItemsOffset",10);
    assertThat(last).containsEntry("version",first.get("version")).doesNotContainKey("nextItemsOffset");
    assertThat(rows(first).stream().map(x->x.get("revisionId")).toList()).isEqualTo(ids.subList(0,10));
    assertThat(rows(last).getFirst()).containsEntry("revisionId",ids.getLast());
    // ReviewBatchPageTest traverses all 410 pages. Each database read recomputes
    // readiness and the digest for all 4096 rows, so check page boundaries here.
    for(int offset:List.of((Integer)first.get("nextItemsOffset"),2040,4080,4090)) {
      var page=observations.read(tenant,actor,null,batch,offset,null);
      assertThat(page).containsEntry("version",first.get("version")).containsEntry("itemsOffset",offset);
      int end=Math.min(offset+10,ids.size());
      assertThat(rows(page).stream().map(item->item.get("revisionId")).toList()).isEqualTo(ids.subList(offset,end));
      if(end<ids.size()) assertThat(page).containsEntry("nextItemsOffset",end);
      else assertThat(page).doesNotContainKey("nextItemsOffset");
    }
    db.sql("update ouf_sem.artifact_revision set row_version=row_version+1 where revision_id=:id").param("id",ids.getLast()).update();
    var changed=read(batch);
    assertThat(changed).doesNotContainEntry("version",first.get("version"));
    assertThat(rows(first)).isEqualTo(rows(changed));
  }
  @Test void hundredRowsAgainstTenThousandActiveTerms(org.junit.jupiter.api.TestReporter reporter) {
    String ctx=context();UUID batch=seedCollection(ctx,103);
    String prefix="https://example.org/"+key()+"/";
    db.sql("""
        insert into ouf_sem.semantic_artifact(artifact_id,semantic_id,artifact_type,namespace,local_name,owner_ref,authority_ref,origin_kind)
        select gen_random_uuid(),:p||g,'CLASS',:p,'Place'||g,'owner','authority','NATIVE' from generate_series(1,10000) g
        """).param("p",prefix).update();
    db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,artifact_id,revision_no,lifecycle_status,semantic_version,created_by_subject,published_at)
        select gen_random_uuid(),artifact_id,1,'ACTIVE','1.0.0',:a,now() from ouf_sem.semantic_artifact where namespace=:p
        """).param("p",prefix).param("a",actor).update();
    db.sql("""
        insert into ouf_sem.artifact_active_revision select r.artifact_id,r.revision_id,now(),:a from ouf_sem.artifact_revision r
        join ouf_sem.semantic_artifact a using(artifact_id) where a.namespace=:p
        """).param("p",prefix).param("a",actor).update();
    // Seed the manifest that exposes those active terms to predecessor readers.
    new TransactionTemplate(transactions).executeWithoutResult(tx->{
      UUID prior=UUID.randomUUID();
      db.sql("""
          insert into ouf_sem.semantic_publication_set values(:id,nextval('ouf_sem.publication_no_seq'),
          encode(public.digest(cast(:id as text)::bytea,'sha256'),'hex'),now(),:actor,'BUILDING')
          """).param("id",prior).param("actor",actor).update();
      db.sql("""
          insert into ouf_sem.semantic_publication_member select :id,a.semantic_id,r.revision_id
          from ouf_sem.artifact_active_revision r join ouf_sem.semantic_artifact a using(artifact_id)
          """).param("id",prior).update();
      db.sql("""
          update ouf_sem.semantic_publication_set set status='PUBLISHED',checksum=(
          select encode(public.digest(string_agg(semantic_id||':'||revision_id,'|' order by semantic_id)::bytea,'sha256'),'hex')
          from ouf_sem.semantic_publication_member where publication_set_id=:id) where publication_set_id=:id
          """).param("id",prior).update();
    });
    long started=System.nanoTime();
    submit(ctx,batch);
    var observation=read(batch);
    var submitTime=Duration.ofNanos(System.nanoTime()-started);
    reporter.publishEntry("submitMillis",Long.toString(submitTime.toMillis()));
    assertThat(submitTime).isLessThanOrEqualTo(Duration.ofSeconds(1));
    assertThat(observation).containsEntry("remainingCount",3).containsEntry("itemCount",100);
    assertThat(read(id(observation.get("remainingBatchId")))).containsEntry("state","COLLECTING").containsEntry("itemCount",3);
    started=System.nanoTime();
    assertThat(rows(ths.card(batch))).hasSize(100);
    var cardTime=Duration.ofNanos(System.nanoTime()-started);
    reporter.publishEntry("cardMillis",Long.toString(cardTime.toMillis()));
    assertThat(cardTime).isLessThanOrEqualTo(Duration.ofSeconds(3));
    var choices=decision(batch,"APPROVED");started=System.nanoTime();
    var result=decide(batch,choices);
    var decisionTime=Duration.ofNanos(System.nanoTime()-started);
    reporter.publishEntry("decisionMillis",Long.toString(decisionTime.toMillis()));
    assertThat(decisionTime).isLessThanOrEqualTo(Duration.ofSeconds(3));
    assertThat(db.sql("""
        select count(*) from ((select revision_id from ouf_sem.semantic_publication_member where publication_set_id=:s
          except select revision_id from ouf_sem.artifact_active_revision)
        union all (select revision_id from ouf_sem.artifact_active_revision except select revision_id
          from ouf_sem.semantic_publication_member where publication_set_id=:s)) delta
        """).param("s",result.get("publicationSetId")).query(Integer.class).single()).isZero();
  }

  private List<Object> together(Supplier<?> first,Supplier<?> second) throws Exception {
    var ready=new CyclicBarrier(2);
    Set<Integer> backends=ConcurrentHashMap.newKeySet();
    try(var pool=Executors.newFixedThreadPool(2)) {
      var futures=new ArrayList<Future<Object>>();
      for(var command:List.of(first,second)) futures.add(pool.submit(()->{
        try {
          return new TransactionTemplate(transactions).execute(tx->{
            backends.add(db.sql("select pg_backend_pid()").query(Integer.class).single());
            db.sql("set local lock_timeout='5s'").update();
            try {ready.await(5,TimeUnit.SECONDS);} catch(Exception failure){throw new AssertionError(failure);}
            return command.get();
          });
        } catch(GovernanceService.Conflict | ReviewBatchProblem error){return error.getMessage();}
      }));
      var results=List.of(futures.get(0).get(12,TimeUnit.SECONDS),futures.get(1).get(12,TimeUnit.SECONDS));
      assertThat(backends).hasSize(2);
      return results;
    }
  }
  @Test void submitAndAddSerializeWithoutLosingEitherRevision() throws Exception {
    String ctx=context();UUID batch=add(ctx,draft());var later=draft();
    var outcomes=together(()->command(key(),"SUBMIT",ctx,batch,null),()->add(ctx,later));
    assertThat(outcomes.get(0)).isEqualTo(batch);
    assertThat(outcomes.get(1)).isInstanceOf(UUID.class);
    UUID destination=(UUID)outcomes.get(1);
    if(batch.equals(destination)) assertThat(read(batch)).containsEntry("itemCount",2);
    else {
      assertThat(read(batch)).containsEntry("itemCount",1);
      assertThat(read(destination)).containsEntry("itemCount",1).containsEntry("state","COLLECTING");
    }
  }
  private static void await(CountDownLatch latch) {
    try { assertThat(latch.await(8,TimeUnit.SECONDS)).isTrue(); }
    catch(InterruptedException e) {Thread.currentThread().interrupt();throw new AssertionError(e);}
  }
  @Test void resubmitWhileDecisionDeprecatesHistoricalActiveRevision() throws Exception {
    String ctx=context(),other=context();var historical=draft();var busy=draft();var available=draft();
    UUID expired=add(ctx,historical);add(ctx,busy);add(ctx,available);shortSubmit(expired,"1 millisecond");
    waitForExpiry(expired);
    var initial=add(other,historical);submit(other,initial);decide(initial,decision(initial,"APPROVED"));
    UUID replacement=db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,revision_no,artifact_id,lifecycle_status,semantic_version,created_by_subject,label_json)
        select gen_random_uuid(),2,artifact_id,'DRAFT','2.0.0',created_by_subject,label_json from ouf_sem.artifact_revision
        where revision_id=:r returning revision_id
        """).param("r",historical.revisionId()).query(UUID.class).single();
    db.sql("select ouf_sem.compute_impact(:old,:new,:a)").param("old",historical.revisionId()).param("new",replacement)
        .param("a",actor).query().singleRow();
    var incoming=add(other,validate(replacement,0));add(other,busy);submit(other,incoming);
    var approval=decision(incoming,"APPROVED");
    var decisionLocked=new CountDownLatch(1);var successorReady=new CountDownLatch(1);var published=new CountDownLatch(1);
    var outcomes=together(()->{
      await(decisionLocked);
      UUID successor=command(key(),"RESUBMIT",ctx,expired,null);
      successorReady.countDown();
      await(published);
      return successor;
    },()->{
      db.sql("select review_batch_id from ouf_sem.review_batch where review_batch_id=:id for update")
          .param("id",incoming).query(UUID.class).single();
      db.sql("""
          select r.revision_id from ouf_sem.review_batch_item i join ouf_sem.artifact_revision r using(revision_id)
          where i.review_batch_id=:id order by r.revision_id for update of r
          """).param("id",incoming).query(UUID.class).list();
      decisionLocked.countDown();
      await(successorReady);
      var result=decide(incoming,approval);
      published.countDown();
      return result;
    });
    assertThat(read((UUID)outcomes.getFirst())).containsEntry("itemCount",1);
    assertThat(json.valueToTree(single.current(historical.revisionId())).required("state").textValue()).isEqualTo("DEPRECATED");
  }
  @Test void memberDecisionRacesBatchAndOnlyBatchCanPublish() throws Exception {
    var ctx=context();UUID batch=add(ctx,draft());submit(ctx,batch);
    var approved=decision(batch,"APPROVED");
    UUID member=id(rows(ths.card(batch)).getFirst().get("challengeId"));
    var result=together(()->decide(batch,approved),()->governance.decide(member,"APPROVED","reviewer","HUMAN","fixture","test"));
    assertThat(result.get(0)).isInstanceOf(Map.class);
    assertThat(result.get(1)).isEqualTo("SEM_REVIEW_BATCH_DECISION_REQUIRED");
  }
  @Test void elapsedAuthorityWinsConcurrentDecisionAndSinglePreparation() throws Exception {
    var ctx=context();Item item=draft();UUID batch=add(ctx,item);add(ctx,draft());shortSubmit(batch,"150 milliseconds");
    var decision=decision(batch,"APPROVED");waitForExpiry(batch);
    var result=together(()->decide(batch,decision),()->validate(item.revisionId(),0));
    assertThat(result.get(0)).isEqualTo("APPROVAL_CHALLENGE_NOT_OPEN");
    assertThat(result.get(1)).isInstanceOf(Item.class);
    assertThat(read(batch)).containsEntry("state","EXPIRED");
    assertThat(db.sql("select count(*) from ouf_sem.review_batch_item where review_batch_id=:id and live")
        .param("id",batch).query(Integer.class).single()).isZero();
  }
  @Test void authorityExpiresWhileDecisionWaitsForPublicationLock() throws Exception {
    var ctx=context();UUID batch=add(ctx,draft());
    shortSubmit(batch,"5 seconds");
    var approve=decision(batch,"APPROVED");
    var tx=new TransactionTemplate(transactions);
    try(var pool=Executors.newSingleThreadExecutor()) {
      var pending=tx.execute(status->{
        db.sql("select ouf_sem.lock_publication()").query().singleRow();
        int blocker=db.sql("select pg_backend_pid()").query(Integer.class).single();
        var worker=pool.submit(()->{
          try{decide(batch,approve);return "DECIDED";}
          catch(GovernanceService.Conflict conflict){return conflict.getMessage();}
        });
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        boolean blocked=false;
        while(System.nanoTime()<deadline && !blocked) {
          blocked=db.sql("""
              select exists(select from pg_locks l where l.locktype='advisory' and not l.granted and :pid=any(pg_blocking_pids(l.pid)))
              """).param("pid",blocker).query(Boolean.class).single();
          if(!blocked) java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
        assertThat(blocked).isTrue();
        db.sql("""
            select pg_sleep(greatest(0,extract(epoch from expires_at-clock_timestamp())+0.02)::double precision)
            from ouf_sem.review_batch where review_batch_id=:id
            """).param("id",batch).query().singleRow();
        return worker;
      });
      assertThat(Objects.requireNonNull(pending).get(5,TimeUnit.SECONDS)).isEqualTo("APPROVAL_CHALLENGE_NOT_OPEN");
    }
    assertThat(read(batch)).containsEntry("state","EXPIRED").doesNotContainKey("publicationSetId");
  }
  @Test void concurrentSingleAndBatchPublicationHaveOneCompleteLatestManifest() throws Exception {
    String ctx=context();Item one=draft(),two=draft();UUID batch=add(ctx,one);submit(ctx,batch);
    var approve=decision(batch,"APPROVED");
    var challenge=commands.review(tenant,actor,"HUMAN",key(),two.revisionId(),0,two.validationRunId(),"test");
    UUID singleId=id(challenge.get("challengeId"));
    var approved=governance.decide(singleId,"APPROVED","reviewer","HUMAN","fixture","test");
    var results=together(()->decide(batch,approve),()->governance.publish(two.revisionId(),id(approved.get("decisionId")),
        key(),(String)challenge.get("targetContentHash"),"reviewer","HUMAN","test"));
    assertThat(results).allMatch(Map.class::isInstance);
    assertThat(db.sql("""
        select count(*) from ouf_sem.semantic_publication_member where publication_set_id=(
        select publication_set_id from ouf_sem.semantic_publication_set order by publication_no desc limit 1)
        and revision_id in (:ids)
        """).param("ids",List.of(one.revisionId(),two.revisionId())).query(Integer.class).single()).isEqualTo(2);
  }
}

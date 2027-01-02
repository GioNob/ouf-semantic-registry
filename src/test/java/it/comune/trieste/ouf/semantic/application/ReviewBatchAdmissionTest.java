package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Item;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Review;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.simple.JdbcClient;

class ReviewBatchAdmissionTest {
  @Test void completeGroupRejectsDifferentChoicesBeforeTouchingMembers() {
    var id=UUID.randomUUID();
    var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    when(db.sql(contains("review_batch where")).param("id",id).query().singleRow())
        .thenReturn(java.util.Map.of("state","UNDER_REVIEW","require_complete",true,"content_hash","a".repeat(64)));
    var locks=mock(ReviewBatchLocks.class);
    var service=new ReviewBatchGovernance(db,new ObjectMapper(),locks,null,null);
    var decision=new ReviewBatchGovernance.Decision("a".repeat(64),java.util.List.of(
        new ReviewBatchGovernance.Choice(1,UUID.randomUUID(),"APPROVED",null),
        new ReviewBatchGovernance.Choice(2,UUID.randomUUID(),"REJECTED",null)));
    assertThatThrownBy(()->service.decide(id,decision,"reviewer","HUMAN","fixture","test"))
        .hasMessage("SEM_REVIEW_BATCH_UNITARY_DECISION_REQUIRED");
    verifyNoInteractions(locks);
  }

  @Test void completeSubmissionAcceptsExactAddMembersAndBindsTheObservedDigest() throws Exception {
    var mapper=new ObjectMapper();
    var member=new Item(UUID.randomUUID(),0L,UUID.randomUUID());
    var body=mapper.createObjectNode().put("batchAction","SUBMIT").put("reviewContextRef","f".repeat(64))
        .put("reviewBatchId",UUID.randomUUID().toString()).put("requireComplete",true)
        .put("expectedItemCount",1).put("expectedBatchVersion","a".repeat(64));
    body.putArray("expectedItems").add(mapper.valueToTree(member));
    var type=it.comune.trieste.ouf.semantic.api.ProposalCommandApi.ReviewBody.class;
    var request=(Review)mapper.treeToValue(body,type);
    request.validateShape();
    assertThat(mapper.valueToTree(request).path("expectedItems")).isEqualTo(body.get("expectedItems"));
    var legacy=new Review(null,null,null,"SUBMIT",request.reviewContextRef(),request.reviewBatchId(),null);
    assertThat(mapper.valueToTree(legacy).size()).isEqualTo(7);
    var legacyBody=body.deepCopy().retain("batchAction","reviewBatchId","reviewContextRef");
    var decoded=(Review)mapper.treeToValue(legacyBody,type);
    decoded.validateShape();
    assertThat(decoded).isEqualTo(legacy);
    for(var field:java.util.List.of("validationRunId","expectedRowVersion","revisionId")) {
      var malformed=body.deepCopy();
      var row=(com.fasterxml.jackson.databind.node.ObjectNode)malformed.at("/expectedItems/0");
      row.remove(field);
      assertThatThrownBy(()->((Review)mapper.treeToValue(malformed,type)).validateShape()).isInstanceOf(Exception.class);
    }
    for(var invalid:java.util.List.of(body.deepCopy().put("expectedBatchVersion",7),
        body.deepCopy().put("expectedItemCount","1"),body.deepCopy().put("requireComplete","true"),
        body.deepCopy().putNull("expectedItems"),body.deepCopy().put("batchAction","ADD"))) {
      assertThatThrownBy(()->((Review)mapper.treeToValue(invalid,type)).validateShape()).isInstanceOf(Exception.class);
    }
    body.withArray("expectedItems").add(mapper.valueToTree(member));
    body.put("expectedItemCount",2);
    assertThatThrownBy(()->((Review)mapper.treeToValue(body,type)).validateShape()).isInstanceOf(Exception.class);
  }

  @Test void manifestIsAnUnorderedSetOfTriplesAndNeverAllowsAPartialCard() throws Exception {
    var mapper=new ObjectMapper();
    var first=new Item(UUID.randomUUID(),2L,UUID.randomUUID());
    var second=new Item(UUID.randomUUID(),3L,UUID.randomUUID());
    var batch=UUID.randomUUID();
    var ctx="a".repeat(64);
    var body=mapper.createObjectNode().put("batchAction","SUBMIT").put("reviewBatchId",batch.toString())
        .put("reviewContextRef",ctx);
    body.set("expectedItems",mapper.valueToTree(java.util.List.of(second,first)));
    var request=mapper.treeToValue(body,Review.class);
    request.validateShape();
    ReviewBatchService.checkManifest(request,java.util.List.of(first,second),false);
    for(Item changed:java.util.List.of(new Item(first.revisionId(),3L,first.validationRunId()),
        new Item(first.revisionId(),2L,UUID.randomUUID()),new Item(UUID.randomUUID(),2L,first.validationRunId()))) {
      assertThatThrownBy(()->ReviewBatchService.checkManifest(request,java.util.List.of(changed,second),false))
          .isInstanceOfSatisfying(ReviewBatchProblem.class,e->{
            assertThat(e.status().value()).isEqualTo(409);
            assertThat(e.fields().get("missingItems")).isEqualTo(java.util.List.of(first));
            assertThat(e.fields().get("extraItems")).isEqualTo(java.util.List.of(changed));
          });
    }
    assertThatThrownBy(()->ReviewBatchService.checkManifest(request,java.util.List.of(first,second),true))
        .hasMessage("SEM_REVIEW_BATCH_CHANGED");
    var db=mock(JdbcClient.class);
    var locks=mock(ReviewBatchLocks.class);
    var cards=mock(ReviewBatchCard.class);
    var service=new ReviewBatchService(db,locks,new ReviewBatchProperties(true,2,java.time.Duration.ofHours(1),100),cards,null);
    when(locks.lockMembers(batch)).thenReturn(2);
    var query=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(db.sql(anyString())).thenReturn(query);
    when(query.query()).thenReturn(result);
    when(result.listOfRows()).thenReturn(java.util.List.of(java.util.Map.of("state","COLLECTING","context_ref",ctx)));
    var items=mock(JdbcClient.MappedQuerySpec.class);
    when(query.query(any(org.springframework.jdbc.core.RowMapper.class))).thenReturn(items);
    when(items.list()).thenReturn(java.util.List.of(first),java.util.List.of(first,second));
    assertThatThrownBy(()->service.command("tenant","actor",request,"test")).hasMessage("SEM_REVIEW_BATCH_CHANGED");
    verifyNoInteractions(cards);
    when(cards.prepare(batch,2)).thenReturn(new ReviewBatchCard.Prepared(1,"[]"));
    assertThatThrownBy(()->service.command("tenant","actor",request,"test"))
        .isInstanceOfSatisfying(ReviewBatchProblem.class,e->{
          assertThat(e.status().value()).isEqualTo(422);
          assertThat(e.getMessage()).isEqualTo("SEM_REVIEW_BATCH_TOO_LARGE");
        });
    verify(db,never()).sql(contains("submit_review_batch("));
  }

  @Test void addClassAndPropertyWithOneContextWithoutAnAnalysisLookup() throws Exception {
    var db = mock(JdbcClient.class);
    var locks = mock(ReviewBatchLocks.class);
    var cards = mock(ReviewBatchCard.class);
    var service = new ReviewBatchService(db, locks,
        new ReviewBatchProperties(true, 100, java.time.Duration.ofMinutes(15), 100), cards, null);
    var context = "f".repeat(64);
    var batch = UUID.randomUUID();
    when(locks.revision(any(), eq("tenant"), eq("mapper"), eq(context), eq(true)))
        .thenReturn(new ReviewBatchLocks.Locked(null, batch));
    when(cards.fitsAtAdd(eq(batch), any())).thenReturn(true);
    var query = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
    var rows = mock(JdbcClient.ResultQuerySpec.class);
    var duplicate = mock(JdbcClient.MappedQuerySpec.class);
    var count = mock(JdbcClient.MappedQuerySpec.class);
    when(db.sql(anyString())).thenReturn(query);
    when(query.query()).thenReturn(rows);
    when(query.query(Boolean.class)).thenReturn(duplicate);
    when(duplicate.single()).thenReturn(false);
    when(query.query(Integer.class)).thenReturn(count);
    when(count.single()).thenReturn(0, 1);
    for (String type : java.util.List.of("CLASS", "PROPERTY")) {
      var revision = UUID.randomUUID();
      when(rows.listOfRows()).thenReturn(java.util.List.of(java.util.Map.<String,Object>of(
          "artifact_id", UUID.randomUUID(), "created_by_subject", "mapper", "lifecycle_status", "DRAFT",
          "row_version", 0L, "valid", true, "artifact_type", type, "id_length", 45, "version_length", 5)));
      var body = new ObjectMapper().readValue("""
          {"batchAction":"ADD","reviewContextRef":"%s","commandKey":"%s",
           "item":{"revisionId":"%s","expectedRowVersion":0,"validationRunId":"%s"}}
          """.formatted(context, UUID.randomUUID(), revision, UUID.randomUUID()),
          it.comune.trieste.ouf.semantic.api.ProposalCommandApi.ReviewBody.class);
      var add = (Review) body;
      add.validateShape();
      assertThat(service.command("tenant", "mapper", add, "test")).isEqualTo(batch);
      verify(cards).fitsAtAdd(batch, revision);
    }
    verify(query, times(2)).update();
    verify(query, times(2)).param("ctx", context);
  }
  @Test void decisionRequiresAtLeastOneEntryAndAllSixCanPassTogether() throws Exception {
    var db=mock(JdbcClient.class);
    var id=UUID.randomUUID();
    var query=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var result=mock(JdbcClient.ResultQuerySpec.class);
    when(db.sql(anyString())).thenReturn(query);
    when(query.query()).thenReturn(result);
    var existing=mock(JdbcClient.MappedQuerySpec.class);
    when(query.query(String.class)).thenReturn(existing);
    when(existing.list()).thenReturn(java.util.List.of());
    var terms=new ObjectMapper().readTree(getClass().getResourceAsStream("/review-batch/term-details.json")).get("terms");
    var rows=new java.util.ArrayList<java.util.Map<String,Object>>();
    for (var term:terms) {
      var kind=term.path("artifactType").asText();
      var member=new java.util.HashMap<String,Object>();
      member.put("artifact_type",kind);
      member.put("revision_id",UUID.randomUUID());
      member.put("scheme",kind.equals("VOCABULARY") ? "urn:fixture:"+term.path("name").asText()
          : term.at("/definition/vocabularyRef").textValue());
      rows.add(member);
    }
    when(result.listOfRows()).thenReturn(rows);
    ReviewBatchService.requireWholeEnums(db,id,(i,r)->true);
    assertThatThrownBy(()->ReviewBatchService.requireWholeEnums(db,id,(i,r)->i!=3 && i!=4))
        .hasMessage("SEM_REVIEW_BATCH_ENUM_INCOMPLETE");
    rows.removeIf(member->"CONCEPT".equals(member.get("artifact_type")));
    assertThatThrownBy(()->ReviewBatchService.requireWholeEnums(db,id,(i,r)->true))
        .hasMessage("SEM_REVIEW_BATCH_ENUM_INCOMPLETE");
    when(existing.list()).thenReturn(java.util.List.of("urn:fixture:Materiali"));
    ReviewBatchService.requireWholeEnums(db,id,(i,r)->true);
  }

  @Test void submitCannotSeparateAnEnumFromItsLastConcept() {
    var db = mock(JdbcClient.class);
    var locks = mock(ReviewBatchLocks.class);
    var cards = mock(ReviewBatchCard.class);
    var service = new ReviewBatchService(db,locks,
        new ReviewBatchProperties(true,3,java.time.Duration.ofMinutes(15),100),cards,null);
    var id = UUID.randomUUID();
    var context = "f".repeat(64);
    when(locks.lockMembers(id)).thenReturn(4);
    when(cards.prepare(id,3)).thenReturn(new ReviewBatchCard.Prepared(3,"[]"));
    var query = mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var result = mock(JdbcClient.ResultQuerySpec.class);
    when(db.sql(anyString())).thenReturn(query);
    when(query.query()).thenReturn(result);
    var members = java.util.stream.IntStream.range(0,4)
        .mapToObj(i -> java.util.Map.<String,Object>of("scheme","urn:ouf:palette","revision_id",UUID.randomUUID())).toList();
    when(result.listOfRows()).thenReturn(java.util.List.of(java.util.Map.of("state","COLLECTING","context_ref",context)),
        java.util.List.of());
    var groups = mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    var enums = mock(JdbcClient.ResultQuerySpec.class);
    when(db.sql(contains("vocabularyRef"))).thenReturn(groups);
    when(groups.query()).thenReturn(enums);
    when(enums.listOfRows()).thenReturn(members);
    var submit = new Review(null,null,null,"SUBMIT",context,id,null);
    assertThatThrownBy(() -> service.command("tenant","mapper",submit,"test"))
        .hasMessage("SEM_REVIEW_BATCH_ENUM_INCOMPLETE");
    verify(db,never()).sql(contains("submit_review_batch("));
  }

  @Test void defaultConfigurationRejectsHumanAddBeforeWritingBatchOrReceipt() {
    new ApplicationContextRunner()
        .withPropertyValues("spring.config.location=classpath:/application.yml", "spring.profiles.active=")
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withUserConfiguration(ReviewBatchProperties.Binding.class)
        .run(context -> {
          var db = mock(JdbcClient.class);
          var batches = mock(ReviewBatchService.class);
          var commands = new ProposalCommandService(db, new ObjectMapper(), mock(ArtifactService.class),
              mock(ValidationService.class), mock(GovernanceService.class), mock(InterchangeService.class),
              mock(CandidateAdoptionService.class), batches, context.getBean(ReviewBatchProperties.class),
              mock(ReviewBatchLocks.class), mock(ProposalObservation.class), mock(DiscoveryAssessmentService.class));
          var item = new Item(UUID.randomUUID(), 0L, UUID.randomUUID());
          var request = new Review(null, null, null, "ADD", "a".repeat(64), null, item);

          assertThatThrownBy(() -> commands.reviewBatch("tenant-a", "reviewer", "HUMAN", "add-item", request, "test"))
              .isInstanceOf(GovernanceService.Forbidden.class).hasMessage("SEM_REVIEW_BATCH_DISABLED");
          verifyNoInteractions(db, batches);
        });
  }
}

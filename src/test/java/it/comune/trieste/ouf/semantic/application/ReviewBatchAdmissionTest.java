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
  @Test void addClassAndPropertyWithOneContextWithoutAnAnalysisLookup() throws Exception {
    var db = mock(JdbcClient.class);
    var locks = mock(ReviewBatchLocks.class);
    var cards = mock(ReviewBatchCard.class);
    var service = new ReviewBatchService(db, locks,
        new ReviewBatchProperties(true, 100, java.time.Duration.ofMinutes(15), 100), cards);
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
        new ReviewBatchProperties(true,3,java.time.Duration.ofMinutes(15),100),cards);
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

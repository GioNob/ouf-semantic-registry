package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Item;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Review;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.simple.JdbcClient;

class ReviewBatchAdmissionTest {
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

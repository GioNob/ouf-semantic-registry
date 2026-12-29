package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.api.RowModelApi;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = RowModelApi.class, properties = {
    "ouf.semantic.row-model.enabled=true", "ouf.semantic.row-model.remote-enabled=true",
    "ouf.semantic.row-model.v2-enabled=true", "ouf.iam.enabled=true"})
@ContextConfiguration(classes = {RowModelApi.class, RowModelAssessmentHttpTest.Metrics.class, it.comune.trieste.ouf.semantic.api.RequestObservabilityFilter.class})
@EnableConfigurationProperties(RowModelNegotiation.class)
@ImportAutoConfiguration(Jackson2AutoConfiguration.class)
class RowModelAssessmentHttpTest {
  @org.springframework.boot.test.context.TestConfiguration
  static class Metrics {
    @org.springframework.context.annotation.Bean io.micrometer.core.instrument.MeterRegistry meters() {
      return new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    }
  }
  @Autowired MockMvc mvc;
  @MockitoBean RowModelRemote remote;
  @MockitoBean RowModelRemoteProperties settings;
  @MockitoBean SemanticReadService reads;

  @Test void bootAndReplicaFixtureReturnTheAssessmentReceiptAsJson() throws Exception {
    var tenant = UUID.randomUUID().toString();
    var http = new RowModelV2Test.AssessmentHttp(tenant);
    when(settings.tenant()).thenReturn(tenant);
    when(settings.onboardingClient()).thenReturn("owner");
    var command = JSON.writeValueAsBytes(JSON.createObjectNode().put("practiceRef", UUID.randomUUID().toString()));
    var receipt = JSON.createObjectNode().put("state", "PASS").put("version", 4)
        .put("receiptRef", UUID.randomUUID().toString());
    receipt.putObject("next").put("action", "DONE");
    when(remote.assess(eq(command), eq(tenant), any())).thenAnswer(call -> {
      assertThat(OwnerDeadline.limit(java.time.Duration.ofMinutes(1)))
          .isPositive().isLessThanOrEqualTo(java.time.Duration.ofSeconds(45));
      return receipt;
    }).thenReturn(receipt);

    var boot = http.post(mvc, command);
    assertThat(boot.getStatus()).isEqualTo(200);
    assertThat(read(boot.getContentAsByteArray())).isEqualTo(receipt);
    var standalone = http.post(remote, command);
    assertThat(standalone.getStatus()).isEqualTo(200);
    assertThat(read(standalone.getContentAsByteArray())).isEqualTo(receipt);
  }
}

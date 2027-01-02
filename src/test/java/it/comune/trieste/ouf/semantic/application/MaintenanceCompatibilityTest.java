package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.info.BuildProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

class MaintenanceCompatibilityTest {
  static BuildProperties build(String version) {
    var properties = new Properties();
    properties.setProperty("version",version);
    return new BuildProperties(properties);
  }

  private String frame(String version, String authority, String configuration) {
    var provider = new SemanticDiscoveryProvider() {
      public String providerId() { return "fixture"; }
      public String configurationIdentity() { return configuration; }
      public List<Candidate> search(Query query) { throw new AssertionError(); }
    };
    return new DiscoveryService(mock(JdbcClient.class),List.of(provider),new SafeRdfParser(),
        new ObjectMapper(),mock(TransactionTemplate.class),build(version),ProviderCapacityProfile.defaults(),
        DiscoverySourcePolicy.MIRROR_THEN_LIVE,DiscoveryRecoveryPolicy.defaults(),authority).configurationDigest();
  }

  @Test void compatibleBuildsShareTheFrameButCannotChangeAuthorityOrSources() {
    var first = frame("1.0.3","installation","provider-a");
    assertThat(frame("1.0.4","installation","provider-a")).isEqualTo(first);
    assertThat(frame("1.0.4","other","provider-a")).isNotEqualTo(first);
    assertThat(frame("1.0.4","installation","provider-b")).isNotEqualTo(first);
    assertThatThrownBy(() -> frame("invalid version","installation","provider-a"))
        .hasMessage("DISCOVERY_WORKER_VERSION_INVALID");
  }

  @Test void reviewDecisionHasAFixedDigestAcrossSerializers() {
    var id = new UUID(0,1);
    var choice = new ReviewBatchGovernance.Choice(1,id,"APPROVED",null);
    var decision = new ReviewBatchGovernance.Decision("a".repeat(64),List.of(choice));
    var digest = ReviewBatchGovernance.decisionDigest(decision);
    assertThat(digest).isEqualTo("24c1f2d52c36ebccab17fb702bbb65d052490687990a8795cc65b57fb4a94a1d");
    assertThat(ReviewBatchGovernance.decisionDigest(new ReviewBatchGovernance.Decision("b".repeat(64),List.of(choice))))
        .isNotEqualTo(digest);
    var changed = new ReviewBatchGovernance.Choice(1,id,"REJECTED",null);
    assertThat(ReviewBatchGovernance.decisionDigest(new ReviewBatchGovernance.Decision("a".repeat(64),List.of(changed))))
        .isNotEqualTo(digest);
  }
}

package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProviderFailurePolicyTest {
  @ParameterizedTest
  @ValueSource(longs={2147483647L,2147483648L,Long.MAX_VALUE})
  void capsLargeValidRetryAfterWithoutChangingTransientClassification(long seconds) {
    var decision=ProviderFailurePolicy.http(429,Long.toString(seconds),Clock.systemUTC());
    assertThat(decision.kind()).isEqualTo(ProviderFailurePolicy.Kind.TRANSIENT);
    assertThat(decision.code()).isEqualTo("PROVIDER_HTTP_429");
    assertThat(decision.retryAfter()).isEqualTo(Duration.ofSeconds(Integer.MAX_VALUE));
  }

  @Test
  void capsBeforeRoundingAndPreservesOrdinaryRetryAfter() {
    var limit=Duration.ofSeconds(Integer.MAX_VALUE);
    assertThat(ProviderFailurePolicy.boundedRetryAfter(limit.plusNanos(1))).isEqualTo(limit);
    var ordinary=Duration.ofSeconds(3600).plusNanos(1);
    assertThat(ProviderFailurePolicy.boundedRetryAfter(ordinary)).isEqualTo(ordinary);
  }
}

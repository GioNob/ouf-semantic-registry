package it.comune.trieste.ouf.semantic.application;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("ouf.semantic.discovery-recovery")
public record DiscoveryRecoveryPolicy(
    @DefaultValue(DiscoveryRecoveryPolicy.BUDGET) Duration budget,
    @DefaultValue(DiscoveryRecoveryPolicy.ATTEMPTS) int maxAttempts,
    @DefaultValue({DiscoveryRecoveryPolicy.INITIAL, DiscoveryRecoveryPolicy.SECOND, DiscoveryRecoveryPolicy.THIRD,
        DiscoveryRecoveryPolicy.FOURTH, DiscoveryRecoveryPolicy.CAP}) List<Duration> backoffSteps,
    @DefaultValue(DiscoveryRecoveryPolicy.CAP) Duration backoffCap,
    @DefaultValue(DiscoveryRecoveryPolicy.JITTER) double jitter,
    @DefaultValue(DiscoveryRecoveryPolicy.LEASE) Duration workerLease,
    @DefaultValue("PT1S") Duration slotRetry) {
  private static final String BUDGET = "PT24H";
  private static final String ATTEMPTS = "128";
  private static final String INITIAL = "PT5S";
  private static final String SECOND = "PT15S";
  private static final String THIRD = "PT1M";
  private static final String FOURTH = "PT5M";
  private static final String CAP = "PT15M";
  private static final String JITTER = "0.2";
  private static final String LEASE = "PT2M";

  public DiscoveryRecoveryPolicy {
    backoffSteps = List.copyOf(backoffSteps);
    if (!wholeSeconds(budget, Duration.ofHours(24)) || maxAttempts < 1 || maxAttempts > 128
        || !wholeSeconds(slotRetry, Duration.ofMinutes(2))
        || !wholeSeconds(workerLease, Duration.ofMinutes(2)) || !wholeSeconds(backoffCap, Duration.ofHours(24))
        || !Double.isFinite(jitter) || jitter < 0 || jitter > 0.2 || backoffSteps.isEmpty())
      throw new IllegalArgumentException("SEM_DISCOVERY_RECOVERY_POLICY_INVALID");
    Duration previous = Duration.ZERO;
    for (Duration step : backoffSteps) {
      if (!wholeSeconds(step, Duration.ofHours(24)) || step.compareTo(previous) < 0)
        throw new IllegalArgumentException("SEM_DISCOVERY_BACKOFF_INVALID");
      previous = step;
    }
  }

  private static boolean wholeSeconds(Duration value, Duration max) {
    return value.getSeconds() > 0 && value.getNano() == 0 && value.compareTo(max) <= 0;
  }

  static DiscoveryRecoveryPolicy defaults() {
    return new DiscoveryRecoveryPolicy(Duration.parse(BUDGET), Integer.parseInt(ATTEMPTS),
        List.of(INITIAL, SECOND, THIRD, FOURTH, CAP).stream().map(Duration::parse).toList(),
        Duration.parse(CAP), Double.parseDouble(JITTER), Duration.parse(LEASE), Duration.ofSeconds(1));
  }

  // Keep the installed configuration identity stable even for older, higher caps.
  @Override public Duration backoffCap() {
    return backoffCap.compareTo(Duration.parse(CAP)) > 0 ? Duration.parse(CAP) : backoffCap;
  }

  Long[] backoffSeconds() {
    return backoffSteps.stream().map(Duration::getSeconds).toArray(Long[]::new);
  }
}

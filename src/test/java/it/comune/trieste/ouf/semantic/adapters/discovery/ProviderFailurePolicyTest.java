package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ProviderFailurePolicyTest {
  @Test void verificationAndIssuerWaitForHandshake() {
    var failure = new java.util.concurrent.ExecutionException(new javax.net.ssl.SSLHandshakeException("fixture"));
    assertThat(ProviderFailurePolicy.nonDiscoveryException(failure))
        .isEqualTo(ProviderFailurePolicy.code("PROVIDER_TLS_UNPROVEN"));
  }
  @Test void discoveryWaitsForTlsAndTransport(){
    for(var cause:java.util.List.of(new javax.net.ssl.SSLHandshakeException("fixture"),
        new java.security.cert.CertificateExpiredException(),new java.security.cert.CertPathBuilderException(),
        new java.net.SocketException(),new java.io.EOFException(),new java.net.UnknownHostException())){
      var decision=ProviderFailurePolicy.exception(new java.util.concurrent.ExecutionException(cause));
      assertThat(decision.kind()).isEqualTo(ProviderFailurePolicy.Kind.TRANSIENT);
      assertThat(ProviderFailurePolicy.code(decision.code())).isEqualTo(decision);
    }
    assertThat(ProviderFailurePolicy.code("PROVIDER_TLS_UNPROVEN").kind()).isEqualTo(ProviderFailurePolicy.Kind.TRANSIENT);
  }
  @Test void refusalAndInterruptionAreNotTransportRetries(){
    for(int status:new int[]{400,401,403,404}){
      var refusal=ProviderFailurePolicy.http(status,null,Clock.systemUTC());
      assertThat(refusal.kind()).isEqualTo(ProviderFailurePolicy.Kind.BLOCKED);
      assertThat(ProviderFailurePolicy.exception(new BoundedGatewayClient.ProviderFailure(
          refusal,new javax.net.ssl.SSLException("fixture")))).isEqualTo(refusal);
    }
    assertThat(ProviderFailurePolicy.exception(new javax.net.ssl.SSLException(new InterruptedException())).kind())
        .isEqualTo(ProviderFailurePolicy.Kind.INTERRUPTED);
    var revoked=new java.security.cert.CertPathValidatorException("fixture",null,null,-1,
        java.security.cert.CertPathValidatorException.BasicReason.REVOKED);
    assertThat(ProviderFailurePolicy.exception(new javax.net.ssl.SSLException(revoked)).kind())
        .isEqualTo(ProviderFailurePolicy.Kind.BLOCKED);
  }

  @Test void temporaryEvenWithBrokenHint() {
    var clock = Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC);
    for (int status=400; status<600; status++) {
      if (status<500 && status!=408 && status!=425 && status!=429) continue;
      var decision = ProviderFailurePolicy.http(status,"bad",clock);
      assertThat(decision.kind()).as("HTTP %s",status).isEqualTo(ProviderFailurePolicy.Kind.TRANSIENT);
      assertThat(decision.retryAfter()).isZero();
      assertThat(ProviderFailurePolicy.code(decision.code())).isEqualTo(decision);
    }
  }
  @Test void nationalProviderStillHonorsHttpDates() {
    var clock = Clock.fixed(java.time.Instant.parse("2099-12-31T23:59:00Z"),java.time.ZoneOffset.UTC);
    assertThat(ProviderFailurePolicy.http(503,"Fri, 01 Jan 2100 00:00:00 GMT",clock).retryAfter())
        .isEqualTo(Duration.ofMinutes(1));
  }

  @ParameterizedTest
  @CsvSource({"2147483647,2147483647", "2147483648,2147483648",
      "9223372036854775807,9223372036854775807", "9223372036854775808,9223372036854775807"})
  void preservesLargeRetryAfterAndSaturatesOverflowWithoutChangingClassification(String header,long seconds) {
    var decision=ProviderFailurePolicy.http(429,header,Clock.systemUTC());
    assertThat(decision.kind()).isEqualTo(ProviderFailurePolicy.Kind.TRANSIENT);
    assertThat(decision.code()).isEqualTo("PROVIDER_HTTP_429");
    assertThat(decision.retryAfter()).isEqualTo(Duration.ofSeconds(seconds));
    assertThat(decision.retrySeconds()).isEqualTo(seconds);
  }

  @Test void interruptionCarriesNoJobCancellationAuthority(){
    var interrupted=ProviderFailurePolicy.code("PROVIDER_INTERRUPTED");
    assertThat(interrupted.kind()).isEqualTo(ProviderFailurePolicy.Kind.INTERRUPTED);
    assertThat(ProviderFailurePolicy.exception(new IllegalStateException(new InterruptedException())))
        .isEqualTo(interrupted);
  }

  @Test
  void roundsFractionalSecondsUpWithoutOverflow() {
    var limit=Duration.ofSeconds(Long.MAX_VALUE);
    assertThat(ProviderFailurePolicy.retrySeconds(limit.plusNanos(1))).isEqualTo(Long.MAX_VALUE);
    var ordinary=Duration.ofSeconds(3600).plusNanos(1);
    assertThat(ProviderFailurePolicy.retrySeconds(ordinary)).isEqualTo(3601);
  }
}

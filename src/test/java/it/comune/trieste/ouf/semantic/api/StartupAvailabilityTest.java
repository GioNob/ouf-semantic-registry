package it.comune.trieste.ouf.semantic.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.application.*;
import java.time.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.SmartInitializingSingleton;

class StartupAvailabilityTest {
  @Test void onlyOneBoundedProofPerWindowAndNoPartialHeaders() throws Exception {
    var startup = new StartupAvailability(mock(ObjectProvider.class), mock(ObjectProvider.class), Clock.systemUTC());
    var gateway = mock(it.comune.trieste.ouf.semantic.ports.RowModelGateway.class);
    startup.gateway = mock(ObjectProvider.class);
    when(startup.gateway.getObject()).thenReturn(gateway);
    var filter = startup.startupBarrier().getFilter();
    var request = new MockHttpServletRequest("GET", "/actuator/health/readiness");
    request.setSecure(true);
    var cert = TlsIdentityTest.verified("primo");
    request.setAttribute("jakarta.servlet.request.X509Certificate", new java.security.cert.X509Certificate[]{cert});
    String header = "OUF-TLS-Challenge", nonce = "1a".repeat(16);
    var plain = new MockHttpServletResponse();
    filter.doFilter(request, plain, new MockFilterChain());
    assertThat(plain.getHeaderNames()).isEmpty();
    request.addHeader(header, nonce);
    startup.renewer = "0".repeat(64);
    var denied = new MockHttpServletResponse();
    filter.doFilter(request, denied, new MockFilterChain());
    assertThat(denied.getStatus()).isEqualTo(403);
    startup.renewer = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
    request.addHeader(header, nonce);
    var duplicate = new MockHttpServletResponse();
    filter.doFilter(request, duplicate, new MockFilterChain());
    assertThat(duplicate.getStatus()).isEqualTo(400);
    request.removeHeader(header);
    request.addHeader(header, nonce);
    verifyNoInteractions(gateway);
    var proof = new it.comune.trieste.ouf.semantic.ports.RowModelGateway.TlsProof("a".repeat(64),"b".repeat(64),"c".repeat(64));
    when(gateway.tlsProbe()).thenReturn(proof);
    var ok = new MockHttpServletResponse();
    var chain = new MockFilterChain();
    filter.doFilter(request, ok, chain);
    assertThat(chain.getRequest()).isSameAs(request);
    assertThat(ok.getHeaders(header)).containsExactly(nonce);
    assertThat(ok.getHeaders("OUF-TLS-iam")).containsExactly(proof.iam());
    assertThat(ok.getHeaders("OUF-TLS-gateway")).containsExactly(proof.gateway());
    assertThat(ok.getHeaders("OUF-TLS-ca")).containsExactly(proof.authority());
    assertThat(ok.getHeader("Cache-Control")).isEqualTo("no-store");
    var busy = new MockHttpServletResponse();
    filter.doFilter(request, busy, new MockFilterChain());
    assertThat(busy.getStatus()).isEqualTo(429);
    verify(gateway).tlsProbe();
    var restarted = new StartupAvailability(mock(ObjectProvider.class), mock(ObjectProvider.class), Clock.systemUTC());
    restarted.renewer = startup.renewer;
    restarted.gateway = startup.gateway;
    when(gateway.tlsProbe()).thenThrow(new IllegalStateException("sensitive"));
    var failed = new MockHttpServletResponse();
    restarted.startupBarrier().getFilter().doFilter(request, failed, new MockFilterChain());
    assertThat(failed.getStatus()).isEqualTo(503);
    assertThat(failed.getHeaderNames()).containsOnly("Cache-Control");
    assertThat(failed.getContentAsString()).isEmpty();
    var delayed = new StartupAvailability(mock(ObjectProvider.class),mock(ObjectProvider.class),Clock.systemUTC());
    delayed.renewer = startup.renewer;
    delayed.gateway = startup.gateway;
    doThrow(new it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable(Duration.ofHours(6)))
        .when(gateway).tlsProbe();
    for (int status : new int[]{503,429}) {
      var held = new MockHttpServletResponse();
      delayed.startupBarrier().getFilter().doFilter(request,held,new MockFilterChain());
      assertThat(held.getStatus()).isEqualTo(status);
      assertThat(held.getHeader("Retry-After")).isEqualTo("21600");
    }
  }

  @Test void challengeRequiresAuthenticatedRenewer() throws Exception {
    var startup = new StartupAvailability(mock(ObjectProvider.class), mock(ObjectProvider.class), Clock.systemUTC());
    var request = new MockHttpServletRequest("GET", "/actuator/health/readiness");
    request.addHeader("OUF-TLS-Challenge", "a".repeat(32));
    var response = new MockHttpServletResponse();
    startup.startupBarrier().getFilter().doFilter(request, response, new MockFilterChain());
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(response.getHeader("OUF-TLS-Challenge")).isNull();
  }

  @Test void oneMissKeepsReadinessAndTrafficAndRepeatedFailuresRecover() throws Exception {
    var clock = mock(Clock.class);
    var storage = mock(StartupDatabase.class);
    var provider = mock(ObjectProvider.class);
    when(provider.getObject()).thenReturn(storage);
    var startup = new StartupAvailability(provider,mock(ObjectProvider.class),clock);
    when(storage.probe()).thenReturn(false,true,false,false,true);
    var origin = Instant.EPOCH;
    when(clock.instant()).thenReturn(origin);
    startup.run(null);
    assertThat(startup.health().getStatus().getCode()).isEqualTo("OUT_OF_SERVICE");
    for (long second : new long[]{6,16,22,7200}) {
      when(clock.instant()).thenReturn(origin.plusSeconds(second));
      startup.database.poll();
      assertThat(startup.health().getStatus().getCode()).isEqualTo(second==22 ? "OUT_OF_SERVICE" : "UP");
      var chain = new MockFilterChain();
      var request = new MockHttpServletRequest("GET","/api/semantic/v1/catalog");
      startup.startupBarrier().getFilter().doFilter(request,new MockHttpServletResponse(),chain);
      assertThat(chain.getRequest()).isSameAs(request);
    }
    verify(storage,times(5)).probe();
  }

  @Test void automaticSamplingContinuesAfterHoursWithBoundedJitter() {
    var clock = mock(Clock.class);
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var check = new StartupCheck(clock,10,() -> {
      if (calls.incrementAndGet() <= 150) throw new StartupCheck.Invalid();
    });
    var now = Instant.EPOCH;
    for (int attempt=1; attempt<=150; attempt++) {
      when(clock.instant()).thenReturn(now);
      check.poll();
      int seconds = attempt==1 ? 5 : attempt==2 ? 15 : 60;
      when(clock.instant()).thenReturn(now.plusSeconds(seconds).minusMillis(1));
      check.poll();
      assertThat(calls).hasValue(attempt);
      now = now.plusMillis(1200L*seconds);
    }
    when(clock.instant()).thenReturn(now);
    check.poll();
    assertThat(check.state()).isEqualTo(StartupCheck.State.READY);
  }

  @Test void databaseInitializationDoesNotRunDuringBeanConstruction() {
    assertThat(SmartInitializingSingleton.class.isAssignableFrom(DiscoveryService.class)).isFalse();
  }

  @Test void invalidLocalIssuerFailsClearlyBeforeDiscovery() {
    assertThatThrownBy(() -> new SemanticIamSecurityConfiguration().jwtDecoder("file:///bad","aud",
        java.time.Clock.fixed(java.time.Instant.EPOCH,java.time.ZoneOffset.UTC),java.time.Duration.ofMinutes(15)))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("IAM issuer");
  }
}

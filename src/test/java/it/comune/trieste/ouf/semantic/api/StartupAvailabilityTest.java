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

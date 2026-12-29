package it.comune.trieste.ouf.semantic.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.*;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.security.oauth2.jwt.JwtException;

class IamKeysTest {
  static final String ISSUER = "https://issuer.invalid";
  static final ObjectMapper JSON = new ObjectMapper();
  static RSAKey key;
  static String token;
  final Clock clock = mock(Clock.class);
  Instant now = Instant.EPOCH;
  int reads;
  JsonNode metadata = JSON.createObjectNode().put("issuer",ISSUER).put("jwks_uri",ISSUER+"/keys");
  JsonNode keys;
  IamKeys iam;

  @BeforeAll static void sign() throws Exception {
    key = new RSAKeyGenerator(2048).keyID("one").generate();
    token = signed("one","aud");
  }

  static String signed(String kid,String audience) throws Exception {
    var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(kid).build(),
        new JWTClaimsSet.Builder().issuer(ISSUER).audience(audience).subject("fixture").build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  @BeforeEach void setup() {
    when(clock.instant()).thenAnswer(call -> now);
    iam = new IamKeys(ISSUER,"aud",clock,iamFetch());
  }

  private IamKeys.Fetch iamFetch() {
    return url -> {
      reads++;
      if (keys == null) throw new StartupCheck.Waiting();
      return url.endsWith("/keys") ? keys : metadata;
    };
  }

  void online() { keys = JSON.valueToTree(new JWKSet(key.toPublicJWK()).toJSONObject()); }
  void advance(long seconds) { now = now.plusSeconds(seconds); iam.check.poll(); }
  void denied() { assertThatThrownBy(() -> iam.decode(token)).isInstanceOf(JwtException.class); }

  @Test void barrierTracksColdStartGraceExpiryAndRecoveryWithoutRestart() throws Exception {
    var storage = mock(it.comune.trieste.ouf.semantic.application.StartupDatabase.class);
    when(storage.probe()).thenReturn(true);
    var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
    beans.registerSingleton("database",storage);
    iam = new IamKeys(ISSUER,"aud",clock,iamFetch(),Duration.ofSeconds(120));
    beans.registerSingleton("decoder",iam);
    var startup = new StartupAvailability(beans.getBeanProvider(it.comune.trieste.ouf.semantic.application.StartupDatabase.class),
        beans.getBeanProvider(IamKeys.class),clock);
    startup.run(null);
    assertTraffic(startup,false);
    online();
    advance(6);
    assertTraffic(startup,true);
    keys = null;
    advance(119);
    assertTraffic(startup,true);
    assertThat(iam.decode(token).getSubject()).isEqualTo("fixture");
    advance(1);
    assertTraffic(startup,false);
    denied();
    online();
    advance(6);
    assertTraffic(startup,true);
  }

  private void assertTraffic(StartupAvailability startup,boolean allowed) throws Exception {
    var request = new org.springframework.mock.web.MockHttpServletRequest("GET","/api/semantic/v1/catalog");
    var response = new org.springframework.mock.web.MockHttpServletResponse();
    var chain = new org.springframework.mock.web.MockFilterChain();
    startup.startupBarrier().getFilter().doFilter(request,response,chain);
    assertThat(chain.getRequest()!=null).isEqualTo(allowed);
    assertThat(response.getStatus()).isEqualTo(allowed ? 200 : 503);
    assertThat(startup.health().getStatus().getCode()).isEqualTo(allowed ? "UP" : "OUT_OF_SERVICE");
  }

  @Test void noKeysUntilVerifiedAndNoExtensionOnBadDocuments() throws Exception {
    denied();
    assertThat(reads).isZero();
    advance(0);
    advance(4);
    assertThat(reads).isOne();
    denied();
    online();
    advance(2);
    assertThat(iam.decode(token).getSubject()).isEqualTo("fixture");
    assertThatThrownBy(() -> iam.decode(signed("one","wrong"))).isInstanceOf(JwtException.class);
    keys = JSON.readTree("{\"keys\":[{\"kty\":\"oct\",\"k\":\"AQ\"}]}");
    advance(60);
    assertThat(iam.ready()).isTrue();
    keys = JSON.getNodeFactory().textNode("<html>");
    advance(839);
    assertThat(iam.decode(token).getSubject()).isEqualTo("fixture");
    advance(1);
    denied();
    online();
    advance(7200);
    assertThat(iam.ready()).isTrue();
  }

  @Test void onlyEmptyKeysFromMatchingIssuerRevokeImmediately() throws Exception {
    online();
    advance(0);
    var valid = metadata;
    metadata = metadata.deepCopy();
    ((com.fasterxml.jackson.databind.node.ObjectNode)metadata).put("issuer","wrong");
    keys = JSON.readTree("{\"keys\":[]}");
    advance(60);
    assertThat(iam.ready()).isTrue();
    metadata = valid;
    advance(6);
    denied();
    online();
    advance(18);
    assertThat(iam.ready()).isTrue();
  }

  @Test void missesOnlySignalOneEarlyUpdatePerThirtySeconds() throws Exception {
    online();
    advance(0);
    for (int i=0; i<3; i++) {
      String unknown = signed("other"+i,"aud");
      assertThatThrownBy(() -> iam.decode(unknown)).isInstanceOf(JwtException.class);
      assertThat(reads).isEqualTo(i==0 ? 2 : 4);
      advance(0);
    }
    advance(29);
    assertThat(reads).isEqualTo(4);
    advance(1);
    assertThat(reads).isEqualTo(6);
  }

  @Test void retryAfterAlsoBindsEarlyRequestsUntilIssuerDeadline() throws Exception {
    var response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(503);
    when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",List.of("3600")),(k,v)->true));
    var transport = new IamKeys.Transport(clock,mock(HttpClient.class),JSON);
    try (var http = mockStatic(it.comune.trieste.ouf.semantic.adapters.discovery.BoundedResponseBody.class)) {
      http.when(() -> it.comune.trieste.ouf.semantic.adapters.discovery.BoundedResponseBody.send(any(),any(),anyInt()))
          .thenReturn(response);
      iam = new IamKeys(ISSUER,"aud",clock,transport);
      advance(0);
      assertThat(iam.check.state()).isEqualTo(StartupCheck.State.WAITING);
      iam.check.requestRefresh();
      when(response.statusCode()).thenReturn(404);
      when(response.headers()).thenReturn(HttpHeaders.of(Map.of(),(k,v)->true));
      advance(301);
      assertThat(iam.check.state()).isEqualTo(StartupCheck.State.WAITING);
      advance(3298);
      assertThat(iam.check.state()).isEqualTo(StartupCheck.State.WAITING);
      advance(1);
      assertThat(iam.check.state()).isEqualTo(StartupCheck.State.INVALID);
    }
  }
}

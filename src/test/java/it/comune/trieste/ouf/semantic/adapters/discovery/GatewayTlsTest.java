package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.ssl.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class GatewayTlsTest {
  @Test void expiredBundlePausesOnlyTheCatalogUntilReplacement() throws Exception {
    var expired=mock(SslBundle.class);
    when(expired.createSslContext()).thenThrow(new IllegalStateException(new java.security.cert.CertificateExpiredException()));
    bundles.registerBundle("ingresso",expired);
    var gateway=new BoundedGatewayClient(Duration.ofSeconds(2));
    gateway.configureTls(bundles);
    try(var transport=mockStatic(BoundedResponseBody.class)){
      var reply=response();
      transport.when(()->BoundedResponseBody.send(any(),any(),any(),any(),any())).thenReturn(reply);
      var failure=assertThrows(BoundedGatewayClient.ProviderFailure.class,()->
          gateway.postForm(BASE,BASE,"query=test",Duration.ofSeconds(2),100,Set.of("application/json")));
      assertEquals("PROVIDER_TLS_UNPROVEN",failure.decision().code());
      assertEquals(ProviderFailurePolicy.Kind.TRANSIENT,failure.decision().kind());
      transport.verifyNoInteractions();
      bundles.updateBundle("ingresso",bundle());
      assertSame(reply.body(),gateway.postForm(BASE,BASE,"query=test",Duration.ofSeconds(2),
          100,Set.of("application/json")).body());
      bundles.updateBundle("ingresso",expired);
      assertThrows(BoundedGatewayClient.ProviderFailure.class,()->
          gateway.postForm(BASE,BASE,"query=test",Duration.ofSeconds(2),100,Set.of("application/json")));
    }
  }

  @Test void timeSpentWaitingForCapacityCannotBeSpentAgain() throws Exception {
    var gateway=new BoundedGatewayClient(Duration.ofSeconds(2));
    var slot=mock(it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic.Reservation.class);
    var traffic=new it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic(){
      @Override public Reservation acquire(){
        try{Thread.sleep(60);}catch(InterruptedException interrupted){throw new AssertionError(interrupted);}
        return slot;
      }
    };
    try(var transport=mockStatic(BoundedResponseBody.class)){
      var reply=response();
      transport.when(()->BoundedResponseBody.send(any(),any(),any(),any(),any())).thenReturn(reply);
      var failure=assertThrows(BoundedGatewayClient.ProviderFailure.class,()->
          gateway.postForm(BASE,BASE,"query=test",Duration.ofMillis(30),100,Set.of("application/json"),traffic));
      assertEquals("PROVIDER_TIMEOUT",failure.decision().code());
      transport.verify(()->BoundedResponseBody.send(any(),any(),any(),any(),any()),never());
      verify(slot).releaseUnused();
    }
  }

  private static final URI BASE = URI.create("https://gateway.invalid/");
  private final DefaultSslBundleRegistry bundles = new DefaultSslBundleRegistry();

  private static SslBundle bundle() throws Exception {
    var context = SSLContext.getInstance("TLS");
    context.init(null, null, null);
    var bundle = mock(SslBundle.class);
    when(bundle.createSslContext()).thenReturn(context);
    return bundle;
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void rowModelRotatesDuringSend(boolean configured) throws Exception {
    var first = bundle();
    var next = bundle();
    String name = configured ? "ingresso" : "other";
    bundles.registerBundle(name, first);
    try (var spring = new AnnotationConfigApplicationContext();
         var tokens = mockConstruction(ClientCredentialsTokenSource.class,
             (token, ignored) -> when(token.get(anyLong(), anyBoolean(), anyString(), anyBoolean())).thenReturn("fixture"));
         var transport = mockStatic(BoundedResponseBody.class)) {
      spring.registerBean(SslBundles.class, () -> bundles);
      var path = Path.of(".").toAbsolutePath();
      var config = new RowModelRemoteProperties("tenant", "owner", path, path, BASE.resolve("attest"),
          BASE.resolve("invalidate"), URI.create("https://iam.invalid/token"), "service", path);
      spring.registerBean(RowModelGatewayClient.class, () -> new RowModelGatewayClient(config, new ObjectMapper(), true));
      spring.refresh();
      var gateway = spring.getBean(RowModelGatewayClient.class);
      var clients = new java.util.ArrayList<HttpClient>();
      var response = response();
      transport.when(() -> BoundedResponseBody.send(any(), any(), anyInt())).thenAnswer(call -> {
        HttpClient client = call.getArgument(0);
        clients.add(client);
        if (clients.size() == 1) {
          bundles.updateBundle(name, next);
          assertFalse(client.isTerminated());
        }
        return response;
      });
      for (int i = 0; i < 2; i++)
        assertSame(response.body(), gateway.pin(UUID.randomUUID(), 1));
      assertEquals(2, clients.size());
      assertSame(configured ? first.createSslContext() : SSLContext.getDefault(), clients.getFirst().sslContext());
      assertSame(configured ? next.createSslContext() : SSLContext.getDefault(), clients.getLast().sslContext());
      if (!configured) assertSame(clients.getFirst(), clients.getLast());
    }
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void liveCatalogKeepsOneClientPerSend(boolean configured) throws Exception {
    var first = bundle();
    var next = bundle();
    if (configured) bundles.registerBundle("ingresso", first);
    var gateway = new BoundedGatewayClient(Duration.ofSeconds(2));
    gateway.configureTls(bundles);
    var response = response();
    var clients = new java.util.ArrayList<HttpClient>();
    try (var transport = mockStatic(BoundedResponseBody.class)) {
      transport.when(() -> BoundedResponseBody.send(any(), any(), any(), any(), any())).thenAnswer(call -> {
        HttpClient client = call.getArgument(0);
        clients.add(client);
        assertEquals(HttpClient.Version.HTTP_1_1, client.version());
        assertEquals(HttpClient.Redirect.NEVER, client.followRedirects());
        if (configured && clients.size() == 1) {
          bundles.updateBundle("ingresso", next);
          assertFalse(client.isTerminated());
        }
        return response;
      });
      for (int i = 0; i < 2; i++)
        assertSame(response.body(), gateway.postForm(BASE, BASE, "query=test", Duration.ofSeconds(2),
            100, Set.of("application/json")).body());
    }
    assertNotSame(clients.getFirst(), clients.getLast());
    assertSame(configured ? first.createSslContext() : SSLContext.getDefault(), clients.getFirst().sslContext());
    assertSame(configured ? next.createSslContext() : SSLContext.getDefault(), clients.getLast().sslContext());
  }

  private static HttpResponse<byte[]> response() {
    var session = mock(javax.net.ssl.SSLSession.class);
    when(session.getLocalCertificates()).thenReturn(new java.security.cert.Certificate[]{
        mock(java.security.cert.X509Certificate.class)});
    HttpResponse<byte[]> response = mock(HttpResponse.class);
    when(response.sslSession()).thenReturn(java.util.Optional.of(session));
    when(response.statusCode()).thenReturn(200);
    when(response.headers()).thenReturn(HttpHeaders.of(
        java.util.Map.of("Content-Type", java.util.List.of("application/json")), (k,v) -> true));
    when(response.body()).thenReturn(new byte[]{1});
    return response;
  }
}

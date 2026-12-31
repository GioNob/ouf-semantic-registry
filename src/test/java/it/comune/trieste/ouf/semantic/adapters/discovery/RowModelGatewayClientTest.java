package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import it.comune.trieste.ouf.semantic.application.OwnerDeadline;
import java.time.Duration;
import java.net.http.HttpResponse;
import java.security.cert.CertificateExpiredException;
import java.security.cert.X509Certificate;
import java.util.Optional;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;

public class RowModelGatewayClientTest {
  @Test void callbacksSpendTheSameBudgetIncludingAdmissionAndStopBeforeAnotherDispatch() {
    var timeouts = new java.util.ArrayList<Duration>();
    var gateway = recordingGateway(timeouts);
    var now = new java.util.concurrent.atomic.AtomicLong();
    var body = "{\"practiceRef\":\"sample\"}".getBytes();
    try (var request = new OwnerDeadline(OwnerDeadline.ROWS, now::get)) {
      now.set(Duration.ofSeconds(36).toNanos());
      assertThatThrownBy(() -> gateway.csvEvidence(body, () -> now.addAndGet(Duration.ofSeconds(2).toNanos())))
          .isInstanceOf(RowModelGateway.Unavailable.class);
      now.set(Duration.ofSeconds(44).toNanos());
      assertThatThrownBy(() -> gateway.attest(body)).isInstanceOf(RowModelGateway.Unavailable.class);
      assertThatThrownBy(() -> gateway.pin(java.util.UUID.randomUUID(), 1,
          () -> now.set(Duration.ofSeconds(45).toNanos()), false))
          .isInstanceOf(RowModelGateway.Unavailable.class).hasMessage("PROVIDER_TIMEOUT");
      assertThatThrownBy(() -> gateway.csvEvidence(body)).isInstanceOf(RowModelGateway.Unavailable.class);
    }
    assertThat(timeouts).hasSize(2);
    assertThat(timeouts.getFirst()).isBetween(Duration.ofSeconds(6), Duration.ofSeconds(7));
    assertThat(timeouts.getLast()).isBetween(Duration.ofMillis(500), Duration.ofSeconds(1));
    assertThat(OwnerDeadline.limit(Duration.ofSeconds(40))).isEqualTo(Duration.ofSeconds(40));
  }

  @Test void callbacksAllowFortySecondsIncludingVerificationAndReadiness() {
    var timeouts = new java.util.ArrayList<java.time.Duration>();
    var gateway = recordingGateway(timeouts);
    var id = java.util.UUID.randomUUID();
    var body = "{\"practiceRef\":\"sample\"}".getBytes();
    for (Runnable send : java.util.List.<Runnable>of(
        () -> gateway.pin(id, 1),
        () -> gateway.verificationPin(id, 1, () -> {}, null),
        () -> gateway.verificationPinV2(id, 1, () -> {}, null),
        () -> gateway.csvEvidence(body), () -> gateway.attest(body), () -> gateway.catalogChanged(body)))
      assertThatThrownBy(send::run).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(gateway.readerProbe("scope", "PIN")).isFalse();
    assertThat(timeouts).hasSize(7).allSatisfy(timeout ->
        assertThat(timeout).isBetween(java.time.Duration.ofSeconds(39), java.time.Duration.ofSeconds(40)));
  }

  private static RowModelGatewayClient recordingGateway(java.util.List<java.time.Duration> timeouts) {
    var base = java.net.URI.create("https://gateway.invalid/row-model/");
    var unused = java.nio.file.Path.of("unused").toAbsolutePath();
    var settings = new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
        "tenant","owner",unused,unused,base.resolve("attest"),base.resolve("catalog-changed"),
        base.resolve("token"),"fixture",unused);
    RowModelGatewayClient gateway;
    try (var tokens = mockConstruction(ClientCredentialsTokenSource.class)) {
      gateway = new RowModelGatewayClient(settings,new com.fasterxml.jackson.databind.ObjectMapper(),true);
    }
    var client = mock(java.net.http.HttpClient.class);
    when(client.sendAsync(any(),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any())).thenAnswer(call -> {
      timeouts.add(call.getArgument(0, java.net.http.HttpRequest.class).timeout().orElseThrow());
      return java.util.concurrent.CompletableFuture.failedFuture(new java.net.http.HttpTimeoutException("timeout"));
    });
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"http",client);
    return gateway;
  }

  @Test void freshIssuerAndGatewayEvidenceMustShareOneVerifiedSigner(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
    var file = java.nio.file.Files.writeString(temp.resolve("fixture"), "synthetic");
    if (java.nio.file.Files.getFileStore(file).supportsFileAttributeView("posix"))
      java.nio.file.Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    var origin = java.net.URI.create("https://gateway.invalid/row-model/");
    var settings = new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
        "tenant", "owner", temp.resolve("release"), temp.resolve("catalog"), origin.resolve("attest"),
        origin.resolve("catalog-changed"), java.net.URI.create("https://iam.invalid/token"), "fixture", file);
    var iam = it.comune.trieste.ouf.semantic.application.TlsIdentityTest.verified("primo");
    var peer = it.comune.trieste.ouf.semantic.application.TlsIdentityTest.verified("rinnovato");
    X509Certificate ca;
    try (var in = getClass().getResourceAsStream("/vettori/ca.pem")) {
      ca = (X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in);
    }
    assertThatThrownBy(() -> TlsPeers.proof(iam,peer,new X509Certificate[0]))
        .isInstanceOf(java.security.GeneralSecurityException.class);
    var issuer = mock(SSLSession.class);
    var gateway = mock(SSLSession.class);
    when(issuer.getPeerCertificates()).thenReturn(new X509Certificate[]{iam});
    when(gateway.getPeerCertificates()).thenReturn(new X509Certificate[]{peer});
    when(gateway.getLocalCertificates()).thenReturn(new X509Certificate[]{iam});
    HttpResponse<byte[]> token = mock(HttpResponse.class), head = mock(HttpResponse.class);
    when(token.sslSession()).thenReturn(Optional.of(issuer));
    when(head.sslSession()).thenReturn(Optional.of(gateway));
    when(head.statusCode()).thenReturn(204);
    when(token.statusCode()).thenReturn(200);
    when(token.headers()).thenReturn(java.net.http.HttpHeaders.of(
        java.util.Map.of("Content-Type",java.util.List.of("application/json")), (k,v) -> true));
    when(token.body()).thenReturn("""
        {"access_token":"synthetic","token_type":"Bearer","expires_in":300,"scope":"ouf.onboarding.row-model.evidence.read"}
        """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var calls = new java.util.ArrayList<String>();
    var clients = new java.util.HashMap<String,java.net.http.HttpClient>();
    try (var tls = mockStatic(TlsPeers.class, CALLS_REAL_METHODS);
         var http = mockStatic(BoundedResponseBody.class)) {
      tls.when(TlsPeers::anchors).thenReturn(new X509Certificate[]{ca});
      http.when(() -> BoundedResponseBody.send(any(),any(),anyInt())).thenAnswer(call -> {
        var request = call.getArgument(1, java.net.http.HttpRequest.class);
        calls.add(request.method());
        var client = call.getArgument(0, java.net.http.HttpClient.class);
        assertThat(clients.computeIfAbsent(request.method(), k -> client)).isSameAs(client);
        if (request.method().equals("POST")) {
          assertThat(request.uri()).isEqualTo(settings.tokenEndpoint());
          return token;
        }
        assertThat(request.uri()).isEqualTo(origin.resolve("/"));
        assertThat(request.headers().map().keySet()).containsOnly("Cache-Control");
        return head;
      });
      var client = new RowModelGatewayClient(settings,new com.fasterxml.jackson.databind.ObjectMapper(),true);
      var expected = new RowModelGateway.TlsProof(TlsPeers.fingerprint(iam),TlsPeers.fingerprint(peer),TlsPeers.fingerprint(ca));
      assertThat(client.tlsProbe()).isEqualTo(expected);
      assertThat(client.tlsProbe()).isEqualTo(expected);
      when(head.statusCode()).thenReturn(503);
      assertThatThrownBy(client::tlsProbe).isInstanceOf(RowModelGateway.Rejected.class);
      when(head.statusCode()).thenReturn(204);
      when(head.sslSession()).thenReturn(Optional.empty());
      assertThatThrownBy(client::tlsProbe).isInstanceOf(RowModelGateway.Rejected.class);
      when(token.sslSession()).thenReturn(Optional.empty());
      assertThatThrownBy(client::tlsProbe).isInstanceOf(RowModelGateway.Rejected.class);
      assertThat(calls).containsExactly("POST","HEAD","POST","HEAD","POST","HEAD","POST","HEAD","POST");
    }
  }

  @Test void componentScanStartsWithRemoteModuleOff() {
    try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
      context.register(it.comune.trieste.ouf.semantic.application.RowModelRemoteConfiguration.class);
      var scanner = new org.springframework.context.annotation.ClassPathBeanDefinitionScanner(context, false);
      scanner.addIncludeFilter(new org.springframework.core.type.filter.AnnotationTypeFilter(
          org.springframework.web.bind.annotation.RestController.class));
      scanner.scan(getClass().getPackageName());
      context.refresh();
      assertThat(context.getBeansOfType(RowModelGateway.class)).isEmpty();
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"GATEWAY_CREDENTIAL_FILE_INVALID", "GATEWAY_TOKEN_INVALID",
      "GATEWAY_TOKEN_REJECTED", "GATEWAY_TOKEN_UNAVAILABLE", "OVERSIZED_ISSUER_BODY"})
  void invalidCredentialsGiveOnlyTheSafeCode(String scenario, @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp)
      throws Exception {
    boolean oversized = scenario.equals("OVERSIZED_ISSUER_BODY");
    String code = oversized ? "GATEWAY_TOKEN_INVALID" : scenario;
    var file = temp.resolve("fixture");
    if (oversized) {
      java.nio.file.Files.writeString(file, "synthetic");
      if (java.nio.file.Files.getFileStore(file).supportsFileAttributeView("posix"))
        java.nio.file.Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    }
    var endpoint = java.net.URI.create("https://gateway.invalid/row-model/");
    var settings = new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
        "tenant", "owner", temp.resolve("release"), temp.resolve("catalog"), endpoint.resolve("attest"),
        endpoint.resolve("catalog-changed"), endpoint.resolve("token"), "fixture", file);
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
        it.comune.trieste.ouf.semantic.api.ProblemHandler.class);
    var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    logs.start();
    logger.addAppender(logs);
    var failure = oversized ? oversizedResponse() : null;
    try (var tokens = oversized || code.equals("GATEWAY_CREDENTIAL_FILE_INVALID") ? null :
        mockConstruction(ClientCredentialsTokenSource.class, (source, context) ->
            when(source.get(anyLong(), anyBoolean(), anyString(), anyBoolean()))
                .thenThrow(new BoundedGatewayClient.ProviderFailure(code, new Exception("sensitive"))));
         var issuer = oversized ? mockStatic(BoundedResponseBody.class) : null) {
      if (oversized) issuer.when(() -> BoundedResponseBody.send(any(), any(), eq(32768))).thenThrow(failure);
      var gateway = new RowModelGatewayClient(settings, new com.fasterxml.jackson.databind.ObjectMapper(), true);
      @org.springframework.web.bind.annotation.RestController
      class PinController {
        @org.springframework.web.bind.annotation.GetMapping("/pin")
        byte[] read() { return gateway.pin(java.util.UUID.randomUUID(), 1); }
      }
      var http = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new PinController())
          .setControllerAdvice(new it.comune.trieste.ouf.semantic.api.ProblemHandler())
          .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter()).build();
      var response = http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/pin"))
          .andReturn().getResponse();
      assertThat(response.getStatus()).isEqualTo(503);
      if (oversized)
        assertThatThrownBy(() -> gateway.csvEvidence("{\"practiceRef\":\"fixture\"}".getBytes(),
            () -> fail("no dispatch without bearer")))
            .isInstanceOf(RowModelGatewayClient.CredentialFailure.class).hasMessage(code);
      assertThat(response.getHeader("Retry-After")).isNull();
      assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getContentAsByteArray())
          .path("code").asText()).isEqualTo(code);
      assertThat(logs.list).singleElement().satisfies(event -> {
        assertThat(event.getFormattedMessage()).isEqualTo(code);
        assertThat(event.getThrowableProxy()).isNull();
      });
    } finally {
      logger.detachAppender(logs);
    }
  }

  @Test void issuerOutagePreservesRouteAndDelayAndCannotPassTheProbe(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
    var file = java.nio.file.Files.writeString(temp.resolve("fixture"), "synthetic");
    if (java.nio.file.Files.getFileStore(file).supportsFileAttributeView("posix"))
      java.nio.file.Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    var endpoint = java.net.URI.create("https://gateway.invalid/row-model/");
    var settings = new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
        "tenant", "owner", temp.resolve("release"), temp.resolve("catalog"), endpoint.resolve("attest"),
        endpoint.resolve("catalog-changed"), endpoint.resolve("token"), "fixture", file);
    HttpResponse<byte[]> down = mock(HttpResponse.class);
    when(down.statusCode()).thenReturn(503);
    when(down.headers()).thenReturn(java.net.http.HttpHeaders.of(
        java.util.Map.of("Retry-After", java.util.List.of("120")), (k,v) -> true));
    try (var http = mockStatic(BoundedResponseBody.class)) {
      http.when(() -> BoundedResponseBody.send(any(), any(), eq(32768))).thenReturn(down);
      var gateway = new RowModelGatewayClient(settings, new com.fasterxml.jackson.databind.ObjectMapper(), true);
      assertThatThrownBy(() -> gateway.attest("{\"practiceRef\":\"fixture\"}".getBytes(),
          () -> fail("dispatch while issuer unavailable")))
          .isInstanceOfSatisfying(RowModelGateway.Unavailable.class, failure -> {
            assertThat(failure.getMessage()).isEqualTo("PROVIDER_HTTP_503");
            assertThat(failure.route).isEqualTo("ATTEST");
            assertThat(failure.retryAfter).isEqualTo(java.time.Duration.ofSeconds(120));
          });
      assertThatThrownBy(() -> gateway.readerProbe("scope", "ATTEST"))
          .isInstanceOfSatisfying(RowModelGateway.Unavailable.class, failure -> {
            assertThat(failure.route).isEqualTo("ATTEST");
            assertThat(failure.retryAfter).isEqualTo(java.time.Duration.ofSeconds(120));
          });
      http.verify(() -> BoundedResponseBody.send(any(), any(), eq(32768)), times(2));
      http.verifyNoMoreInteractions();
      when(down.headers()).thenReturn(java.net.http.HttpHeaders.of(
          java.util.Map.of("Retry-After",java.util.List.of("600"),"Content-Length",java.util.List.of("90000")),(k,v)->true));
      var ordinary=new RowModelGatewayClient(settings,new com.fasterxml.jackson.databind.ObjectMapper(),false);
      @org.springframework.web.bind.annotation.RestController
      class Controller {
        @org.springframework.web.bind.annotation.GetMapping("/ordinary")
        byte[] read(){return ordinary.attest("{}".getBytes());}
      }
      var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new Controller())
          .setControllerAdvice(new it.comune.trieste.ouf.semantic.api.ProblemHandler()).build();
      var result=mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/ordinary"))
          .andReturn().getResponse();
      assertThat(result.getStatus()).isEqualTo(503);
      assertThat(result.getHeader("Retry-After")).isEqualTo("600");
      var oauth=new ClientCredentialsTokenSource(new GatewayOAuthProperties(true,endpoint.resolve("token"),
          "fixture",file,"assess",java.time.Duration.ofSeconds(2),java.time.Duration.ZERO,32768),
          new com.fasterxml.jackson.databind.ObjectMapper());
      long deadline=System.nanoTime()+5_000_000_000L;
      for(java.util.function.Supplier<String> acquisition:java.util.List.<java.util.function.Supplier<String>>of(
          oauth::get,()->oauth.discoveryToken(deadline),()->oauth.get(deadline,true,"selector",true,true),
          ()->oauth.get(deadline,true,"selector",true,true,true))){
        assertThatThrownBy(acquisition::get).hasMessage("PROVIDER_HTTP_503")
            .satisfies(e->assertThat(ProviderFailurePolicy.exception(e).retrySeconds()).isEqualTo(600));
      }
      verify(down,never()).body();
    }
  }

  private static Throwable oversizedResponse() {
    var info = mock(HttpResponse.ResponseInfo.class);
    when(info.statusCode()).thenReturn(200);
    var body = BoundedResponseBody.handler(32768).apply(info);
    var subscription = mock(java.util.concurrent.Flow.Subscription.class);
    body.onSubscribe(subscription);
    var json = "{\"token_type\":\"Bearer\",\"access_token\":\"" + "a".repeat(33000) + "\"}";
    body.onNext(java.util.List.of(java.nio.ByteBuffer.wrap(json.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
    verify(subscription).cancel();
    var failure = catchThrowable(() -> body.getBody().toCompletableFuture().join()).getCause();
    assertThat(failure).hasMessage("PROVIDER_RESPONSE_TOO_LARGE");
    return failure;
  }

  @Test void oversizedApplicationResponseStillMeansEvidenceTooLarge(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) {
    var endpoint = java.net.URI.create("https://gateway.invalid/row-model/");
    var settings = new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
        "tenant", "owner", temp.resolve("release"), temp.resolve("catalog"), endpoint.resolve("attest"),
        endpoint.resolve("catalog-changed"), endpoint.resolve("token"), "fixture", temp.resolve("unused"));
    var failure = oversizedResponse();
    try (var tokens = mockConstruction(ClientCredentialsTokenSource.class, (source, context) ->
            when(source.get(anyLong(), anyBoolean(), anyString(), anyBoolean())).thenReturn("synthetic"));
         var http = mockStatic(BoundedResponseBody.class)) {
      http.when(() -> BoundedResponseBody.send(any(), any(), anyInt())).thenThrow(failure);
      var gateway = new RowModelGatewayClient(settings, new com.fasterxml.jackson.databind.ObjectMapper(), true);
      assertThatThrownBy(() -> gateway.csvEvidence("{\"practiceRef\":\"fixture\"}".getBytes()))
          .isInstanceOf(it.comune.trieste.ouf.semantic.application.RowModelRemote.TooLarge.class);
    }
  }

  @Test void renewalAfterExpiryClassifiesOnlyProvenBudgetedTransportLoss(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
    var file = java.nio.file.Files.writeString(temp.resolve("fixture"), "synthetic");
    if (java.nio.file.Files.getFileStore(file).supportsFileAttributeView("posix"))
      java.nio.file.Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    var config = new GatewayOAuthProperties(true, java.net.URI.create("https://issuer.invalid/token"),
        "fixture", file, "assess", java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(10), 32768);
    var clock = mock(java.time.Clock.class);
    when(clock.instant()).thenReturn(java.time.Instant.EPOCH);
    var tokens = new ClientCredentialsTokenSource(config, new com.fasterxml.jackson.databind.ObjectMapper(), clock, false);
    HttpResponse<byte[]> ok = mock(HttpResponse.class);
    when(ok.statusCode()).thenReturn(200);
    when(ok.headers()).thenReturn(java.net.http.HttpHeaders.of(
        java.util.Map.of("Content-Type", java.util.List.of("application/json")), (k,v) -> true));
    when(ok.body()).thenReturn("""
        {"token_type":"Bearer","access_token":"synthetic","expires_in":60,"scope":"assess"}
        """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    try (var http = mockStatic(BoundedResponseBody.class)) {
      var reset = new java.util.concurrent.ExecutionException(new java.net.SocketException("reset"));
      var eof = new java.util.concurrent.ExecutionException(new java.io.EOFException());
      var tls = new java.util.concurrent.ExecutionException(new javax.net.ssl.SSLException(new java.io.EOFException()));
      http.when(() -> BoundedResponseBody.send(any(), any(), anyInt())).thenReturn(ok)
          .thenThrow(reset, eof, reset, tls).thenReturn(ok, ok);
      assertThat(tokens.get()).isEqualTo("synthetic");
      when(clock.instant()).thenReturn(java.time.Instant.EPOCH.plusSeconds(51));
      java.util.function.Supplier<String> renew = () -> tokens.get(System.nanoTime() + 5_000_000_000L, true);
      for (int i = 0; i < 2; i++)
        assertThatThrownBy(renew::get).hasMessage("PROVIDER_UNAVAILABLE")
            .satisfies(e -> assertThat(ProviderFailurePolicy.exception(e).kind()).isEqualTo(ProviderFailurePolicy.Kind.TRANSIENT));
      assertThatThrownBy(tokens::get).hasMessage("GATEWAY_TOKEN_UNAVAILABLE");
      assertThatThrownBy(renew::get).hasMessage("PROVIDER_TLS_UNPROVEN");
      when(ok.statusCode()).thenReturn(403, 200);
      when(ok.body()).thenReturn(new byte[]{'{'});
      assertThatThrownBy(renew::get).hasMessage("GATEWAY_TOKEN_REJECTED");
      assertThatThrownBy(renew::get).hasMessage("GATEWAY_TOKEN_UNAVAILABLE");

      var endpoint = java.net.URI.create("https://gateway.invalid/row-model/");
      var settings = new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
          "tenant", "owner", temp.resolve("release"), temp.resolve("catalog"), endpoint.resolve("attest"),
          endpoint.resolve("catalog-changed"), config.tokenEndpoint(), "fixture", file);
      var gateway = new RowModelGatewayClient(settings, new com.fasterxml.jackson.databind.ObjectMapper(), true);
      http.when(() -> BoundedResponseBody.send(any(), any(), anyInt())).thenThrow(reset, reset, eof, tls)
          .thenReturn(ok, ok).thenThrow(reset);
      when(ok.statusCode()).thenReturn(403, 200);
      var profile = java.util.UUID.randomUUID();
      var request = "{\"practiceRef\":\"fixture\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      Runnable noDispatch = () -> fail("no dispatch without bearer");
      assertThatThrownBy(() -> gateway.pin(profile, 1, noDispatch, false))
          .isInstanceOf(RowModelGatewayClient.CredentialFailure.class).hasMessage("GATEWAY_TOKEN_UNAVAILABLE");
      assertThatThrownBy(() -> gateway.pin(profile, 1, noDispatch, true)).isInstanceOf(RowModelGateway.Unavailable.class);
      assertThatThrownBy(() -> gateway.pin(profile, 1, noDispatch, true)).isInstanceOf(RowModelGateway.Unavailable.class);
      assertThatThrownBy(() -> gateway.verificationPin(profile, 1, noDispatch, null))
          .isInstanceOf(RowModelGateway.Unavailable.class).hasMessage("PROVIDER_TLS_UNPROVEN");
      for (String code : java.util.List.of("GATEWAY_TOKEN_REJECTED", "GATEWAY_TOKEN_UNAVAILABLE"))
        assertThatThrownBy(() -> gateway.pin(profile, 1, noDispatch, true))
            .isInstanceOf(RowModelGatewayClient.CredentialFailure.class).hasMessage(code);
      assertThatThrownBy(() -> gateway.csvEvidence(request, noDispatch)).isInstanceOf(RowModelGateway.Unavailable.class);
      assertThatThrownBy(() -> gateway.attest(request, noDispatch)).isInstanceOf(RowModelGateway.Unavailable.class);
      assertThatThrownBy(() -> gateway.attest(request)).isInstanceOf(RowModelGatewayClient.CredentialFailure.class)
          .hasMessage("GATEWAY_TOKEN_UNAVAILABLE");
    }
  }

  @Test void databaseFailureDuringTheFinalFenceReachesTheCheckpointBeforeDispatch(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) {
    var endpoint = java.net.URI.create("https://gateway.invalid/row-model/");
    var settings = new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
        "tenant", "owner", temp.resolve("release"), temp.resolve("catalog"), endpoint.resolve("attest"),
        endpoint.resolve("catalog-changed"), endpoint.resolve("token"), "fixture", temp.resolve("unused"));
    try (var tokens = mockConstruction(ClientCredentialsTokenSource.class, (source, context) ->
             when(source.get(anyLong(), anyBoolean(), anyString(), anyBoolean())).thenReturn("synthetic"));
         var http = mockStatic(BoundedResponseBody.class)) {
      var gateway = new RowModelGatewayClient(settings, new com.fasterxml.jackson.databind.ObjectMapper(), true);
      var body = "{\"practiceRef\":\"fixture\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
      for (var failure : java.util.List.of(
          new org.springframework.jdbc.CannotGetJdbcConnectionException("acquire", new java.sql.SQLTransientConnectionException()),
          new org.springframework.transaction.CannotCreateTransactionException("tx", new java.sql.SQLTransientConnectionException()),
          new org.springframework.dao.DataIntegrityViolationException("integrity"))) {
        assertThatThrownBy(() -> gateway.attest(body, () -> { throw failure; })).isSameAs(failure);
      }
      http.verifyNoInteractions();
    }
  }

  @Test void onlyProvenTransportLossMayReplayTheV2Callback() {
    var lost = new java.util.concurrent.ExecutionException(new java.io.IOException(new java.io.EOFException()));
    assertThat(ProviderFailurePolicy.transportLost(lost)).isTrue();
    assertThat(ProviderFailurePolicy.transportLost(new java.net.SocketTimeoutException())).isTrue();
    assertThat(ProviderFailurePolicy.transportLost(new java.io.IOException())).isFalse();
    assertThat(ProviderFailurePolicy.transportLost(new javax.net.ssl.SSLException(new java.io.EOFException()))).isFalse();
  }

  @Test void catalogAcknowledgementIsFinalOnlyFor200Or204() {
    HttpResponse<byte[]> response = mock(HttpResponse.class);
    when(response.headers()).thenReturn(java.net.http.HttpHeaders.of(java.util.Map.of(), (k,v) -> true));
    for (int status : new int[]{200, 204}) {
      when(response.statusCode()).thenReturn(status);
      RowModelGatewayClient.accept(response, false, false);
      assertThatThrownBy(() -> RowModelGatewayClient.accept(response, true, false))
          .isInstanceOf(RowModelGateway.Rejected.class);
    }
    when(response.statusCode()).thenReturn(202);
    assertThatThrownBy(() -> RowModelGatewayClient.accept(response, false, false))
        .isInstanceOf(RowModelGateway.Rejected.class);
    when(response.statusCode()).thenReturn(429);
    assertThatThrownBy(() -> RowModelGatewayClient.accept(response, false, false))
        .isInstanceOf(RowModelGateway.Unavailable.class);
  }

  @Test void requireTheActualLocalCertificateOfTheCallbackSession() throws Exception {
    HttpResponse<?> response = mock(HttpResponse.class);
    when(response.sslSession()).thenReturn(Optional.empty());
    assertThatThrownBy(() -> RowModelGatewayClient.requireCertificate(response))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    var session = mock(SSLSession.class);
    when(response.sslSession()).thenReturn(Optional.of(session));
    assertThatThrownBy(() -> RowModelGatewayClient.requireCertificate(response))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    var certificate = mock(X509Certificate.class);
    when(session.getLocalCertificates()).thenReturn(new X509Certificate[]{certificate});
    RowModelGatewayClient.requireCertificate(response);
    verify(certificate).checkValidity();
    doThrow(new CertificateExpiredException()).when(certificate).checkValidity();
    assertThatThrownBy(() -> RowModelGatewayClient.requireCertificate(response))
        .isInstanceOf(RowModelGateway.Unavailable.class);
  }

  @Test void onlyAnAnswerAboutTheContentIsARefusal() {
    HttpResponse<byte[]> response = mock(HttpResponse.class);
    when(response.headers()).thenReturn(java.net.http.HttpHeaders.of(java.util.Map.of(), (k,v) -> true));
    for (int status : new int[]{401, 403, 404, 408, 409, 425, 429, 500, 501, 502, 503, 504, 507}) {
      when(response.statusCode()).thenReturn(status);
      assertThatThrownBy(() -> RowModelGatewayClient.accept(response, false, false)).as("%s", status)
          .isInstanceOf(RowModelGateway.Unavailable.class);
    }
    for (int status : new int[]{302, 400, 410, 413, 415, 422}) {
      when(response.statusCode()).thenReturn(status);
      assertThatThrownBy(() -> RowModelGatewayClient.accept(response, false, false)).as("%s", status)
          .isInstanceOf(RowModelGateway.Rejected.class);
    }
    // On a receipt the conflict is the owner's answer about this very version.
    when(response.statusCode()).thenReturn(409);
    assertThatThrownBy(() -> RowModelGatewayClient.accept(response, true, false))
        .isInstanceOf(RowModelGateway.Rejected.class);
  }

  /** CSV activation requirement 24: scopes granted by mistake are never used, and need no restart once removed. */
  @Test void announcementWaitsForTheRightTokenAndForTheTransport(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp)
      throws Exception {
    var file = java.nio.file.Files.writeString(temp.resolve("fixture"), "synthetic");
    if (java.nio.file.Files.getFileStore(file).supportsFileAttributeView("posix"))
      java.nio.file.Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    var endpoint = java.net.URI.create("https://gateway.invalid/row-model/");
    var settings = new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
        "tenant", "owner", temp.resolve("release"), temp.resolve("catalog"), endpoint.resolve("attest"),
        endpoint.resolve("catalog-changed"), endpoint.resolve("token"), "fixture", file);
    var session = mock(SSLSession.class);
    var original = it.comune.trieste.ouf.semantic.application.TlsIdentityTest.verified("primo");
    when(session.getLocalCertificates()).thenReturn(new X509Certificate[]{original});
    java.util.function.Function<String,HttpResponse<byte[]>> token = suffix -> {
      HttpResponse<byte[]> issued = mock(HttpResponse.class);
      when(issued.statusCode()).thenReturn(200);
      when(issued.headers()).thenReturn(java.net.http.HttpHeaders.of(
          java.util.Map.of("Content-Type", java.util.List.of("application/json")), (k,v) -> true));
      when(issued.body()).thenReturn(("{\"token_type\":\"Bearer\",\"access_token\":\"synthetic\",\"expires_in\":60,\"scope\":\""
          + "ouf.onboarding.row-model.invalidate" + suffix + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return issued;
    };
    java.util.function.IntFunction<HttpResponse<byte[]>> answer = status -> {
      HttpResponse<byte[]> reply = mock(HttpResponse.class);
      when(reply.statusCode()).thenReturn(status);
      when(reply.sslSession()).thenReturn(Optional.of(session));
      when(reply.headers()).thenReturn(java.net.http.HttpHeaders.of(java.util.Map.of(), (k,v) -> true));
      return reply;
    };
    var body = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var script = new java.util.ArrayDeque<java.util.concurrent.Callable<HttpResponse<byte[]>>>();
    var called = new java.util.ArrayList<String>();
    try (var http = mockStatic(BoundedResponseBody.class)) {
      org.mockito.stubbing.Answer<Object> answerScript = call -> {
        var request = call.getArgument(1, java.net.http.HttpRequest.class);
        called.add(request.uri().getPath().replaceAll(".*/", ""));
        return script.remove().call();
      };
      http.when(() -> BoundedResponseBody.send(any(), any(), anyInt())).thenAnswer(answerScript);
      http.when(() -> BoundedResponseBody.send(any(), any(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
          .thenAnswer(answerScript);
      var gateway = new RowModelGatewayClient(settings, new com.fasterxml.jackson.databind.ObjectMapper(), true);
      script.add(() -> token.apply(" ouf.other.read"));
      assertThatThrownBy(() -> gateway.catalogChanged(body))
          .isInstanceOf(RowModelGatewayClient.CredentialFailure.class).hasMessage("GATEWAY_TOKEN_INVALID");
      assertThat(called).containsExactly("token");
      called.clear();
      // The grant is corrected: same process, next attempt. A token refused by the recipient is not replayed.
      script.add(() -> token.apply(""));
      script.add(() -> answer.apply(401));
      assertThatThrownBy(() -> gateway.catalogChanged(body)).isInstanceOf(RowModelGatewayClient.CredentialFailure.class);
      script.add(() -> token.apply(""));
      script.add(() -> { throw new java.util.concurrent.ExecutionException(new javax.net.ssl.SSLHandshakeException("fixture")); });
      assertThatThrownBy(() -> gateway.catalogChanged(body)).isInstanceOf(RowModelGateway.Unavailable.class);
      script.add(() -> { throw new InterruptedException(); });
      assertThatThrownBy(() -> gateway.catalogChanged(body)).isInstanceOf(RowModelGateway.Unavailable.class);
      assertThat(Thread.interrupted()).isTrue();
      script.add(() -> answer.apply(204));
      gateway.catalogChanged(body);
      assertThat(called).containsExactly("token", "catalog-changed", "token", "catalog-changed", "catalog-changed", "catalog-changed");
      // A JVM restart replaces both the default JSSE context and the in-memory token cache.
      called.clear();
      var renewed = it.comune.trieste.ouf.semantic.application.TlsIdentityTest.verified("rinnovato");
      when(session.getLocalCertificates()).thenReturn(new X509Certificate[]{renewed});
      script.add(() -> token.apply(""));
      script.add(() -> answer.apply(204));
      new RowModelGatewayClient(settings, new com.fasterxml.jackson.databind.ObjectMapper(), true).catalogChanged(body);
      assertThat(called).containsExactly("token", "catalog-changed");
      assertThat(script).isEmpty();
    }
  }

  @Test void issuerHoldSurvivesEveryProbe() {
    var base=java.net.URI.create("https://gateway.invalid/row-model/");
    var unused=java.nio.file.Path.of("unused").toAbsolutePath();
    var settings=new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
        "tenant","owner",unused,unused,base.resolve("attest"),base.resolve("catalog-changed"),
        base.resolve("token"),"fixture",unused);
    var hold=ProviderFailurePolicy.http(429,"21600",java.time.Clock.systemUTC());
    try(var tokens=mockConstruction(ClientCredentialsTokenSource.class,(source,context)->
        when(source.probePeer(anyLong())).thenThrow(new BoundedGatewayClient.ProviderFailure(hold)))){
      var gateway=new RowModelGatewayClient(settings,new com.fasterxml.jackson.databind.ObjectMapper(),true);
      for(String route:java.util.List.of("EVIDENCE","ATTEST","PIN","TLS"))
        assertThatThrownBy(()->{
          if(route.equals("TLS")) gateway.tlsProbe();
          else gateway.readerProbe("scope",route);
        }).isInstanceOfSatisfying(RowModelGateway.Unavailable.class, failure -> {
          assertThat(failure.retryAfter).isEqualTo(java.time.Duration.ofHours(6));
          assertThat(failure.route).isEqualTo(route.equals("TLS") ? "IAM" : route);
        });
    }
  }

  @Test void errorHeadersWinEvenIfBodyIsOversizedOrNeverArrives() {
    var info = mock(HttpResponse.ResponseInfo.class);
    when(info.statusCode()).thenReturn(503);
    var body = BoundedResponseBody.handler(4).apply(info);
    var subscription = mock(java.util.concurrent.Flow.Subscription.class);
    body.onSubscribe(subscription);
    assertThat(body.getBody().toCompletableFuture()).isCompleted();
    verify(subscription).cancel();
    verify(subscription, never()).request(anyLong());
    HttpResponse<byte[]> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(503);
    when(response.headers()).thenReturn(java.net.http.HttpHeaders.of(
        java.util.Map.of("Retry-After", java.util.List.of("600")), (k,v) -> true));
    assertThatThrownBy(() -> RowModelGatewayClient.accept(response,true,true))
        .isInstanceOfSatisfying(RowModelGateway.Unavailable.class, failure ->
            assertThat(failure.retryAfter).isEqualTo(java.time.Duration.ofSeconds(600)));
    when(info.statusCode()).thenReturn(200);
    var valid = BoundedResponseBody.handler(4).apply(info);
    valid.onSubscribe(mock(java.util.concurrent.Flow.Subscription.class));
    valid.onNext(java.util.List.of(java.nio.ByteBuffer.wrap(new byte[4])));
    valid.onComplete();
    assertThat(valid.getBody().toCompletableFuture().join()).hasSize(4);
  }

  @Test void issuerIgnoresOversized503AndThenAcceptsValid200(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
      throws Exception {
    var file = java.nio.file.Files.writeString(dir.resolve("fixture"), "synthetic");
    if (java.nio.file.Files.getFileStore(file).supportsFileAttributeView("posix"))
      java.nio.file.Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    var cfg = new GatewayOAuthProperties(true, java.net.URI.create("https://issuer.invalid/token"),
        "fixture",file,"assess",java.time.Duration.ofSeconds(5),java.time.Duration.ofSeconds(10),32768);
    var clock = mock(java.time.Clock.class);
    when(clock.instant()).thenReturn(java.time.Instant.EPOCH);
    var source = new ClientCredentialsTokenSource(cfg,new com.fasterxml.jackson.databind.ObjectMapper(),clock,false);
    var client = mock(java.net.http.HttpClient.class);
    org.springframework.test.util.ReflectionTestUtils.setField(source,"http",client);
    var round = new java.util.concurrent.atomic.AtomicInteger();
    doAnswer(call -> {
      int n=round.incrementAndGet();
      var info = mock(HttpResponse.ResponseInfo.class);
      int status=n==1?503:200;
      var headers=java.net.http.HttpHeaders.of(n==1
          ? java.util.Map.of("Retry-After",java.util.List.of("600"),"Content-Length",java.util.List.of("32769"))
          : java.util.Map.of("Content-Type",java.util.List.of("application/json")), (k,v)->true);
      when(info.statusCode()).thenReturn(status);
      when(info.headers()).thenReturn(headers);
      HttpResponse.BodyHandler<byte[]> handler=call.getArgument(1);
      var sub=handler.apply(info);
      var subscription=mock(java.util.concurrent.Flow.Subscription.class);
      sub.onSubscribe(subscription);
      if(n==1)verify(subscription).cancel();
      else {
        byte[] bytes=n==2 ? """
            {"token_type":"Bearer","access_token":"synthetic","expires_in":60,"scope":"assess"}
            """.getBytes(java.nio.charset.StandardCharsets.UTF_8) : new byte[32769];
        sub.onNext(java.util.List.of(java.nio.ByteBuffer.wrap(bytes)));
        sub.onComplete();
      }
      return sub.getBody().thenApply(bytes->{
        HttpResponse<byte[]> response=mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.headers()).thenReturn(headers);
        when(response.body()).thenReturn(bytes);
        return response;
      }).toCompletableFuture();
    }).when(client).sendAsync(any(),any());
    java.util.function.Supplier<String> request=()->source.discoveryToken(System.nanoTime()+5_000_000_000L);
    assertThatThrownBy(request::get).hasMessage("PROVIDER_HTTP_503")
        .satisfies(e->assertThat(ProviderFailurePolicy.exception(e).retrySeconds()).isEqualTo(600));
    when(clock.instant()).thenReturn(java.time.Instant.EPOCH.plusSeconds(600));
    assertThat(request.get()).isEqualTo("synthetic");
    source.discard();
    assertThatThrownBy(request::get).hasMessage("GATEWAY_TOKEN_INVALID");
  }


  @Test void invalidationReadsTheEntireDecisionWithinItsOwnLimit() throws Exception {
    var info=mock(HttpResponse.ResponseInfo.class);
    when(info.statusCode()).thenReturn(403);
    var subscriber=BoundedResponseBody.handler(65536,status->true).apply(info);
    subscriber.onSubscribe(mock(java.util.concurrent.Flow.Subscription.class));
    var decision=("{\"padding\":\""+"x".repeat(5000)+"\",\"code\":\"REVOKED\"}").getBytes();
    subscriber.onNext(java.util.List.of(java.nio.ByteBuffer.wrap(decision)));
    subscriber.onComplete();
    assertThat(subscriber.getBody().toCompletableFuture().get()).isEqualTo(decision);
  }


  public static RowModelGateway revokedRecipient(java.util.concurrent.atomic.AtomicInteger calls) {
    var base=java.net.URI.create("https://gateway.invalid/row-model/");
    var unused=java.nio.file.Path.of("unused").toAbsolutePath();
    var settings=new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
        "tenant","owner",unused,unused,base.resolve("attest"),base.resolve("catalog-changed"),
        base.resolve("token"),"fixture",unused);
    RowModelGatewayClient gateway;
    try(var tokens=mockConstruction(ClientCredentialsTokenSource.class,(source,context)->
        when(source.get(anyLong(),anyBoolean(),anyString(),anyBoolean())).thenReturn("synthetic"))){
      gateway=new RowModelGatewayClient(settings,new com.fasterxml.jackson.databind.ObjectMapper(),false);
    }
    var client=mock(java.net.http.HttpClient.class);
    when(client.sendAsync(any(),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any())).thenAnswer(call->{
      calls.incrementAndGet();
      var info=mock(HttpResponse.ResponseInfo.class);
      when(info.statusCode()).thenReturn(403);
      var subscriber=call.<HttpResponse.BodyHandler<byte[]>>getArgument(1).apply(info);
      subscriber.onSubscribe(mock(java.util.concurrent.Flow.Subscription.class));
      var decision=("{\"padding\":\""+"x".repeat(5000)+"\",\"code\":\"REVOKED\"}").getBytes();
      subscriber.onNext(java.util.List.of(java.nio.ByteBuffer.wrap(decision)));
      subscriber.onComplete();
      return subscriber.getBody().thenApply(bytes->{
        var response=mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(403);
        when(response.body()).thenReturn(bytes);
        return response;
      }).toCompletableFuture();
    });
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"http",client);
    return gateway;
  }

  @Test void catalogChangeDecodesLargeOwnerDecision(){
    var calls=new java.util.concurrent.atomic.AtomicInteger();
    var recipient=revokedRecipient(calls);
    assertThatThrownBy(()->recipient.catalogChanged("{}".getBytes()))
        .isInstanceOfSatisfying(RowModelGateway.Rejected.class,
            error->assertThat(error.denial).isEqualTo(RowModelGateway.Denial.REVOKED));
    assertThat(calls).hasValue(1);
  }


  @Test void errorDocumentsKeepTheirOwnUpperBounds(){
    var info=mock(HttpResponse.ResponseInfo.class);
    when(info.statusCode()).thenReturn(422);
    for(int bound:java.util.List.of(4096,65536)){
      var sub=BoundedResponseBody.handler(65536,status->status==422,bound).apply(info);
      var subscription=mock(java.util.concurrent.Flow.Subscription.class);
      sub.onSubscribe(subscription);
      sub.onNext(java.util.List.of(java.nio.ByteBuffer.allocate(bound)));
      verify(subscription,never()).cancel();
      sub.onNext(java.util.List.of(java.nio.ByteBuffer.allocate(1)));
      verify(subscription).cancel();
      assertThatThrownBy(()->sub.getBody().toCompletableFuture().join())
          .hasRootCauseMessage("PROVIDER_RESPONSE_TOO_LARGE");
    }
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"108000,108000,true","2,2,true","0,0,true","invalid,0,false"})
  void notificationKeeps503WhenCancellingTheBodyFailsTheExchange(String hint,long seconds,boolean supplied) {
    var gateway=recordingGateway(new java.util.ArrayList<>());
    var client=mock(java.net.http.HttpClient.class);
    var info=mock(HttpResponse.ResponseInfo.class);
    when(info.statusCode()).thenReturn(503);
    when(info.headers()).thenReturn(java.net.http.HttpHeaders.of(
        java.util.Map.of("Retry-After",java.util.List.of(hint)),(k,v)->true));
    when(client.sendAsync(any(),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any())).thenAnswer(call->{
      HttpResponse.BodyHandler<byte[]> handler=call.getArgument(1);
      var future=new java.util.concurrent.CompletableFuture<HttpResponse<byte[]>>();
      handler.apply(info).onSubscribe(new java.util.concurrent.Flow.Subscription(){
        public void request(long n){}
        public void cancel(){future.cancel(false);}
      });
      return future;
    });
    org.springframework.test.util.ReflectionTestUtils.setField(gateway,"http",client);
    assertThatThrownBy(()->gateway.catalogChanged(new byte[0])).isInstanceOfSatisfying(RowModelGateway.Unavailable.class,
        e->{
          assertThat(e.getMessage()).isEqualTo("HTTP_503");
          assertThat(e.retryAfter).isEqualTo(Duration.ofSeconds(seconds));
          assertThat(e.retryAfterSupplied).isEqualTo(supplied);
        });
  }
}

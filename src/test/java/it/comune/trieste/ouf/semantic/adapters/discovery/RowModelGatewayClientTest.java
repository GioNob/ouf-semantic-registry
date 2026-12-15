package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.net.http.HttpResponse;
import java.security.cert.CertificateExpiredException;
import java.security.cert.X509Certificate;
import java.util.Optional;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;

class RowModelGatewayClientTest {
  @org.springframework.web.bind.annotation.RestController
  static class PinController {
    final RowModelGateway gateway;
    PinController(RowModelGateway gateway) { this.gateway = gateway; }
    @org.springframework.web.bind.annotation.GetMapping("/pin")
    byte[] read() { return gateway.pin(java.util.UUID.randomUUID(), 1); }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"GATEWAY_CREDENTIAL_FILE_INVALID", "GATEWAY_TOKEN_INVALID",
      "GATEWAY_TOKEN_REJECTED", "GATEWAY_TOKEN_UNAVAILABLE"})
  void invalidCredentialsGiveOnlyTheSafeCode(String code, @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp)
      throws Exception {
    var endpoint = java.net.URI.create("https://gateway.invalid/row-model/");
    var settings = new it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties(
        "tenant", "owner", temp.resolve("release"), temp.resolve("catalog"), endpoint.resolve("attest"),
        endpoint.resolve("catalog-changed"), endpoint.resolve("token"), "fixture", temp.resolve("absent"));
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
        it.comune.trieste.ouf.semantic.api.ProblemHandler.class);
    var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    logs.start();
    logger.addAppender(logs);
    try (var tokens = code.equals("GATEWAY_CREDENTIAL_FILE_INVALID") ? null :
        mockConstruction(ClientCredentialsTokenSource.class, (source, context) ->
            when(source.get(anyLong(), anyBoolean(), anyString(), anyBoolean()))
                .thenThrow(new BoundedGatewayClient.ProviderFailure(code, new Exception("sensitive"))))) {
      var gateway = new RowModelGatewayClient(settings, new com.fasterxml.jackson.databind.ObjectMapper(), true);
      var http = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new PinController(gateway))
          .setControllerAdvice(new it.comune.trieste.ouf.semantic.api.ProblemHandler())
          .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter()).build();
      var response = http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/pin"))
          .andReturn().getResponse();
      assertThat(response.getStatus()).isEqualTo(503);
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
      assertThatThrownBy(renew::get).hasMessage("GATEWAY_TOKEN_UNAVAILABLE");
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
      for (String code : java.util.List.of("GATEWAY_TOKEN_UNAVAILABLE", "GATEWAY_TOKEN_REJECTED", "GATEWAY_TOKEN_UNAVAILABLE"))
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
        .isInstanceOf(RowModelGateway.Rejected.class);
    var session = mock(SSLSession.class);
    when(response.sslSession()).thenReturn(Optional.of(session));
    assertThatThrownBy(() -> RowModelGatewayClient.requireCertificate(response))
        .isInstanceOf(RowModelGateway.Rejected.class);
    var certificate = mock(X509Certificate.class);
    when(session.getLocalCertificates()).thenReturn(new X509Certificate[]{certificate});
    RowModelGatewayClient.requireCertificate(response);
    verify(certificate).checkValidity();
    doThrow(new CertificateExpiredException()).when(certificate).checkValidity();
    assertThatThrownBy(() -> RowModelGatewayClient.requireCertificate(response))
        .isInstanceOf(RowModelGateway.Rejected.class);
  }
}

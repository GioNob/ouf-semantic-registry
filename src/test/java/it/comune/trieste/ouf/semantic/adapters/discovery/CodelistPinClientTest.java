package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.application.CodelistExchangeTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CodelistPinClientTest {
  @Test void issuerFailureBeforePin(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
    var endpoint = URI.create("https://gateway.invalid/api/internal/v2/onboarding/row-model/");
    var secret = java.nio.file.Files.writeString(dir.resolve("credential"),"fixture");
    if (secret.getFileSystem().supportedFileAttributeViews().contains("posix"))
      java.nio.file.Files.setPosixFilePermissions(secret,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    var settings = new RowModelRemoteProperties("tenant","owner",dir,dir,endpoint.resolve("attest"),
        endpoint.resolve("catalog-changed"),endpoint.resolve("token"),"service",secret);
    assertEquals(endpoint.resolve("pin"),settings.pinEndpoint());
    var gateway = new RowModelGatewayClient(settings,new ObjectMapper(),true);
    HttpResponse<byte[]> response = mock(HttpResponse.class);
    when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",List.of("7200")),(k,v)->true));
    try (var http = mockStatic(BoundedResponseBody.class)) {
      http.when(() -> BoundedResponseBody.send(any(),any(),eq(32768))).thenReturn(response);
      org.junit.jupiter.api.function.Executable pin = () -> gateway.verificationPin(UUID.randomUUID(),1,()->{},null);
      for (int status : List.of(507,599,429,408)) {
        when(response.statusCode()).thenReturn(status);
        assertEquals(7200,assertThrows(RowModelGateway.Unavailable.class,pin).retryAfter.getSeconds());
      }
      for (int status : List.of(401,410)) {
        when(response.statusCode()).thenReturn(status);
        assertEquals("GATEWAY_TOKEN_REJECTED",assertThrows(RowModelGatewayClient.CredentialFailure.class,pin).getMessage());
      }
      when(response.statusCode()).thenReturn(503);
      for (var bad : invalidDelays()) {
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",bad),(k,v)->true));
        assertEquals(java.time.Duration.ZERO,assertThrows(RowModelGateway.Unavailable.class,pin).retryAfter);
      }
      http.when(() -> BoundedResponseBody.send(any(),any(),eq(32768))).thenThrow(new java.net.SocketException());
      assertThrows(RowModelGateway.Unavailable.class,pin);
      http.when(() -> BoundedResponseBody.send(any(),any(),eq(32768)))
          .thenThrow(new java.util.concurrent.ExecutionException(new java.io.IOException()));
      assertThrows(RowModelGateway.Unavailable.class,pin);
    }
  }

  @Test void exactQueryAndReply() throws Exception {
    var json = new ObjectMapper();
    var endpoint = URI.create("https://gateway.invalid/api/internal/v2/onboarding/row-model/");
    var dir = java.nio.file.Path.of(".").toAbsolutePath();
    var properties = new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(Map.of(
        "remote.tenant","tenant","remote.onboarding-client","owner","remote.release-file",dir,
        "remote.catalog-file",dir,"remote.attest-uri",endpoint.resolve("attest"),
        "remote.invalidate-uri",endpoint.resolve("catalog-changed"),"remote.token-endpoint",endpoint.resolve("token"),
        "remote.client-id","service","remote.client-secret-file",dir,
        "remote.pin-uri","https://codes.invalid/api/internal/v2/onboarding/row-model/pin"));
    var settings = new org.springframework.boot.context.properties.bind.Binder(properties)
        .bind("remote",RowModelRemoteProperties.class).get();
    Map<ClientCredentialsTokenSource,String> scopes = new IdentityHashMap<>();
    try (var tokens = mockConstruction(ClientCredentialsTokenSource.class, (source, context) -> {
        scopes.put(source,((GatewayOAuthProperties)context.arguments().getFirst()).scope());
        when(source.get(anyLong(),anyBoolean(),anyString(),anyBoolean(),eq(true))).thenReturn("fixture");
      });
         var http = mockStatic(BoundedResponseBody.class)) {
      var gateway = new RowModelGatewayClient(settings,json,true);
      for (String id : List.of("PIN_CSV","PIN_API","PIN_CSV_MIXED")) {
        var vector = V.get(id);
        var verify = V.at("/" + switch (id) {
          case "PIN_CSV" -> "VERIFY_FINAL";
          case "PIN_API" -> "VERIFY";
          default -> "VERIFY_MIXED";
        } + "/request/body");
        var group = verify.has("practiceRef") ? new RowModelGateway.Selectors(
            UUID.fromString(verify.path("practiceRef").asText()),verify.path("batchId").asText(),
            UUID.fromString(verify.path("analysisId").asText()),verify.path("expectedRevision").intValue()) : null;
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        var tls = mock(javax.net.ssl.SSLSession.class);
        var cert = mock(java.security.cert.X509Certificate.class);
        when(tls.getLocalCertificates()).thenReturn(new java.security.cert.Certificate[]{cert});
        when(response.sslSession()).thenReturn(Optional.of(tls));
        when(response.statusCode()).thenReturn(200);
        when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Cache-Control",List.of("no-store"),
            "Content-Type",List.of("application/json")), (k,v) -> true));
        when(response.body()).thenReturn(json.writeValueAsBytes(vector.at("/response/body")));
        var captured = new java.util.concurrent.atomic.AtomicReference<HttpRequest>();
        var profile = UUID.fromString(verify.get("profileId").asText());
        var version = verify.get("profileVersion").intValue();
        http.when(() -> BoundedResponseBody.send(any(),any(),eq(2097152)))
            .thenThrow(new java.util.concurrent.ExecutionException(new javax.net.ssl.SSLHandshakeException("rotation")))
            .thenAnswer(call -> { captured.set(call.getArgument(1)); return response; });
        var paused = assertThrows(RowModelGateway.Unavailable.class,
            () -> gateway.verificationPin(profile, version, () -> {}, group));
        assertEquals("PIN", paused.route);
        assertEquals("PROVIDER_TLS_UNPROVEN", paused.getMessage());
        var bytes = gateway.verificationPin(profile, version, () -> {}, group);
        assertEquals(vector.at("/response/body"),json.readTree(bytes));
        var request = captured.get();
        assertEquals("GET",request.method());
        assertEquals("codes.invalid",request.uri().getHost());
        gateway.pin(UUID.randomUUID(),1);
        assertEquals("codes.invalid",captured.get().uri().getHost());
        http.when(() -> BoundedResponseBody.send(any(),any(),eq(1024))).thenAnswer(call -> {
          captured.set(call.getArgument(1)); return response;
        });
        gateway.readerProbe("scope","PIN");
        assertEquals("HEAD",captured.get().method());
        assertEquals(settings.pinUri(),captured.get().uri());
        assertEquals(vector.at("/request/path").asText(),request.uri().getPath());
        assertTrue(request.headers().allValues("Idempotency-Key").isEmpty());
        assertTrue(request.bodyPublisher().isEmpty());
        var issued = scopes.keySet().stream().filter(token -> !mockingDetails(token).getInvocations().isEmpty()).toList();
        assertEquals(1,issued.size());
        var normalized = json.createObjectNode().put("scope",scopes.get(issued.getFirst()))
            .put("method",request.method()).put("path",request.uri().getPath()).putNull("body");
        normalized.putObject("headers");
        var query = normalized.putObject("query");
        for (String pair : request.uri().getRawQuery().split("&")) {
          var fields = pair.split("=");
          assertFalse(query.has(fields[0]));
          if (Set.of("expectedRevision","profileVersion").contains(fields[0])) query.put(fields[0],Integer.parseInt(fields[1]));
          else query.put(fields[0],fields[1]);
        }
        assertEquals(vector.get("request"),normalized);
        assertEquals(vector.at("/request/query").toString(),query.toString());
        for (var change : vector.get("reject")) {
          String path = change.get("path").asText();
          if (path.startsWith("/request")) assertNotEquals(mutate(vector,change).get("request"),normalized);
          if (path.equals("/response/status")) {
            when(response.statusCode()).thenReturn(change.get("set").intValue());
            assertThrows(RowModelGateway.Rejected.class, () -> RowModelGatewayClient.acceptPin(response));
          }
        }
      }
    }
  }

  @Test void boundedTransientSetAndPressure() throws Exception {
    HttpResponse<byte[]> response = mock(HttpResponse.class);
    when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After", List.of("7200")), (k,v)->true));
    var routes = new ObjectMapper().readTree(java.nio.file.Path.of("contracts/ouf.codelist-exchange.v1/routes.json").toFile());
    for (var code : routes.get("transient")) {
      int status = code.intValue();
      when(response.statusCode()).thenReturn(status);
      var paused = assertThrows(RowModelGateway.Unavailable.class, () -> RowModelGatewayClient.acceptPin(response));
      assertEquals(7200,paused.retryAfter.getSeconds());
      assertEquals("HTTP_" + status,paused.getMessage());
    }
    for (int status = 500; status < 600; status++) {
      when(response.statusCode()).thenReturn(status);
      var paused = assertThrows(RowModelGateway.Unavailable.class, () -> RowModelGatewayClient.acceptPin(response));
      assertEquals(7200,paused.retryAfter.getSeconds());
    }
    for (int status : List.of(202,401,403,404,409,410,600)) {
      when(response.statusCode()).thenReturn(status);
      assertThrows(RowModelGateway.Rejected.class, () -> RowModelGatewayClient.acceptPin(response));
    }
    when(response.statusCode()).thenReturn(503);
    for (int seconds : List.of(1,86400)) {
      when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",List.of(Integer.toString(seconds))),(k,v)->true));
      assertEquals(seconds,assertThrows(RowModelGateway.Unavailable.class,
          () -> RowModelGatewayClient.acceptPin(response)).retryAfter.getSeconds());
    }
    for (var bad : invalidDelays()) {
      when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",bad),(k,v)->true));
      var paused = assertThrows(RowModelGateway.Unavailable.class, () -> RowModelGatewayClient.acceptPin(response));
      assertEquals(java.time.Duration.ZERO,paused.retryAfter);
    }
  }

  @Test void jointPinAndCallbackKeepRetryAfter() {
    HttpResponse<byte[]> response = mock(HttpResponse.class);
    when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",List.of("7200")),(k,v)->true));
    for (String route : List.of("PIN","ATTEST","EVIDENCE")) {
      for (int status : List.of(401,403,404,408,425,429,500,507,599)) {
        when(response.statusCode()).thenReturn(status);
        assertEquals(7200,assertThrows(RowModelGateway.Unavailable.class,
            () -> RowModelGatewayClient.acceptJoint(response,route)).retryAfter.getSeconds());
      }
      for (int status : List.of(301,302,400,405,409,410,421,422,431)) {
        when(response.statusCode()).thenReturn(status);
        assertThrows(RowModelGateway.Rejected.class,() -> RowModelGatewayClient.acceptJoint(response,route));
      }
      when(response.statusCode()).thenReturn(200);
      assertThrows(RowModelGateway.Unavailable.class,() -> RowModelGatewayClient.acceptJoint(response,route));
    }
  }

  private static List<List<String>> invalidDelays() {
    return List.of(List.of(),List.of("0"),List.of("60","120"),List.of("date"),List.of("9".repeat(30)),
        List.of("Fri, 01 Jan 2100 00:00:00 GMT"),List.of("86401"));
  }
}

package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GatewayAvailabilityTest {
  @Test void onlyLocalCredentialsRequiredAtBootAndTokenOutageCanResume(@TempDir Path dir) throws Exception {
    var base = URI.create("https://gateway.invalid");
    var file = dir.resolve("credential");
    var config = new GatewayOAuthProperties(true,base.resolve("/token"),"service",file,"read",
        Duration.ofSeconds(2),Duration.ofSeconds(1),8192);
    var tokens = new ClientCredentialsTokenSource(config,new ObjectMapper(),Clock.fixed(Instant.EPOCH,ZoneOffset.UTC),false);
    var client = new BoundedGatewayClient(Duration.ofSeconds(1),tokens);
    var response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(599,599,200);
    when(response.headers()).thenReturn(HttpHeaders.of(Map.of("Retry-After",List.of("broken"),
        "Content-Type",List.of("application/json")),(k,v)->true));
    when(response.body()).thenReturn("""
        {"access_token":"fixture","expires_in":300,"scope":"read","token_type":"Bearer"}
        """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    try (var http = mockStatic(BoundedResponseBody.class)) {
      assertThatThrownBy(client::validateLocalCredentials).hasMessage("GATEWAY_CREDENTIAL_FILE_INVALID");
      Files.writeString(file,"fixture");
      if (file.getFileSystem().supportedFileAttributeViews().contains("posix"))
        Files.setPosixFilePermissions(file,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
      client.validateLocalCredentials();
      http.verifyNoInteractions();
      http.when(() -> BoundedResponseBody.send(any(),any(),eq(8192))).thenReturn(response)
          .thenThrow(new java.io.IOException())
          .thenThrow(new java.util.concurrent.ExecutionException(new javax.net.ssl.SSLHandshakeException("fixture")))
          .thenReturn(response);
      for (String code : List.of("PROVIDER_HTTP_599","PROVIDER_UNAVAILABLE","PROVIDER_TLS_UNPROVEN"))
        assertThatThrownBy(() -> client.postForm(base,base.resolve("/search"),"fixture",Duration.ofSeconds(5),
            1024,Set.of("application/json"))).hasMessage(code)
            .satisfies(e -> assertThat(ProviderFailurePolicy.exception(e).kind()).isEqualTo(ProviderFailurePolicy.Kind.TRANSIENT));
      assertThat(tokens.get()).isEqualTo("fixture");
    }
  }
}

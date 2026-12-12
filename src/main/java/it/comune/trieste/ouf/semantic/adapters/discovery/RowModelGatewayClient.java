package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.net.URI;
import java.net.http.*;
import java.time.*;

public final class RowModelGatewayClient implements RowModelGateway {
  private final RowModelRemoteProperties config;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
      .followRedirects(HttpClient.Redirect.NEVER).build();
  private final ClientCredentialsTokenSource attest, invalidate, evidence;

  public RowModelGatewayClient(RowModelRemoteProperties config, ObjectMapper json) {
    this.config = config;
    attest = tokens("ouf.onboarding.row-model.attest", json);
    evidence = tokens("ouf.onboarding.row-model.evidence.read", json);
    invalidate = tokens("ouf.onboarding.row-model.invalidate", json);
  }

  private ClientCredentialsTokenSource tokens(String scope, ObjectMapper json) {
    return new ClientCredentialsTokenSource(new GatewayOAuthProperties(true, config.tokenEndpoint(),
        config.clientId(), config.clientSecretFile(), scope, Duration.ofSeconds(5), Duration.ofSeconds(10), 32768), json);
  }

  @Override public byte[] csvEvidence(byte[] body) {
    return post(config.attestUri().resolve("csv-evidence"), evidence, body, true);
  }

  @Override public byte[] attest(byte[] body) {
    return post(config.attestUri(), attest, body, true);
  }

  @Override public void catalogChanged(byte[] body) {
    post(config.invalidateUri(), invalidate, body, false);
  }

  private byte[] post(URI destination, ClientCredentialsTokenSource tokens, byte[] body, boolean receipt) {
    try {
      String token = tokens.get(System.nanoTime() + Duration.ofSeconds(5).toNanos(), !receipt);
      var request = HttpRequest.newBuilder(destination).timeout(Duration.ofSeconds(5))
          .header("Content-Type", "application/json").header("Accept", "application/json")
          .header("Authorization", "Bearer " + token).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
      var response = BoundedResponseBody.send(http, request, tokens == evidence ? 2 * 1024 * 1024 : 65536);
      int status = response.statusCode();
      var decision = ProviderFailurePolicy.http(status, response.headers().firstValue("Retry-After").orElse(null),
          Clock.systemUTC());
      if (decision.kind() == ProviderFailurePolicy.Kind.TRANSIENT) throw new Unavailable(decision.retryAfter());
      if ((!receipt || tokens == evidence) && status == 204) return response.body();
      if (status != 200 || receipt && !response.headers().firstValue("Content-Type").orElse("")
          .split(";", 2)[0].strip().equalsIgnoreCase("application/json")) throw new Rejected();
      return response.body();
    } catch (Unavailable e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Rejected();
    } catch (Exception e) {
      var decision = ProviderFailurePolicy.exception(e);
      if (decision.kind() == ProviderFailurePolicy.Kind.TRANSIENT) throw new Unavailable(decision.retryAfter());
      throw new Rejected();
    }
  }
}

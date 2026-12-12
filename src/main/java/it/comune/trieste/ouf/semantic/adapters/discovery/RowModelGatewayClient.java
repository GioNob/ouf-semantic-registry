package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.net.URI;
import java.net.http.*;
import java.time.*;

public final class RowModelGatewayClient implements RowModelGateway {
  private final RowModelRemoteProperties config;
  private final boolean v2;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
      .followRedirects(HttpClient.Redirect.NEVER).build();
  private final ClientCredentialsTokenSource attest, invalidate, evidence;

  public RowModelGatewayClient(RowModelRemoteProperties config, ObjectMapper json, boolean v2) {
    this.v2 = v2;
    this.config = config;
    attest = tokens("ouf.onboarding.row-model.attest", json);
    evidence = tokens("ouf.onboarding.row-model.evidence.read", json);
    invalidate = tokens("ouf.onboarding.row-model.invalidate", json);
  }

  private ClientCredentialsTokenSource tokens(String scope, ObjectMapper json) {
    return new ClientCredentialsTokenSource(new GatewayOAuthProperties(true, config.tokenEndpoint(),
        config.clientId(), config.clientSecretFile(), scope, Duration.ofSeconds(5), Duration.ofSeconds(10), 32768), json, v2);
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

  static void requireCertificate(HttpResponse<?> response) {
    var session = response.sslSession().orElseThrow(Rejected::new);
    var local = session.getLocalCertificates();
    if (local == null || local.length == 0 || !(local[0] instanceof java.security.cert.X509Certificate certificate))
      throw new Rejected();
    try {
      certificate.checkValidity();
    } catch (java.security.cert.CertificateException invalid) {
      throw new Rejected();
    }
  }

  private byte[] post(URI destination, ClientCredentialsTokenSource tokens, byte[] body, boolean receipt) {
    if (v2 && body.length > (tokens == attest ? 2 * 1024 * 1024 : 65536)) throw new Rejected();
    try {
      String token = tokens.get(System.nanoTime() + Duration.ofSeconds(5).toNanos(), !receipt || tokens == evidence);
      var request = HttpRequest.newBuilder(destination).timeout(Duration.ofSeconds(5))
          .header("Content-Type", "application/json").header("Accept", "application/json")
          .header("Authorization", "Bearer " + token).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
      var response = BoundedResponseBody.send(http, request, tokens == evidence ? 2 * 1024 * 1024 : 65536);
      if (v2) requireCertificate(response);
      return accept(response, receipt, tokens == evidence);
    } catch (Unavailable e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Rejected();
    } catch (Exception e) {
      var decision = ProviderFailurePolicy.exception(e);
      if (v2 && tokens == evidence && "PROVIDER_RESPONSE_TOO_LARGE".equals(decision.code()))
        throw new it.comune.trieste.ouf.semantic.application.RowModelRemote.TooLarge();
      if (decision.kind() == ProviderFailurePolicy.Kind.TRANSIENT) throw new Unavailable(decision.retryAfter());
      throw new Rejected();
    }
  }

  static byte[] accept(HttpResponse<byte[]> response, boolean receipt, boolean evidence) {
    int status = response.statusCode();
    var decision = ProviderFailurePolicy.http(status, response.headers().firstValue("Retry-After").orElse(null),
        Clock.systemUTC());
    if (decision.kind() == ProviderFailurePolicy.Kind.TRANSIENT) throw new Unavailable(decision.retryAfter());
    if ((!receipt || evidence) && status == 204) return response.body();
    if (status != 200 || receipt && !response.headers().firstValue("Content-Type").orElse("")
        .split(";", 2)[0].strip().equalsIgnoreCase("application/json")) throw new Rejected();
    return response.body();
  }
}

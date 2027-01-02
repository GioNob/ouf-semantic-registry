package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.OwnerDeadline;
import it.comune.trieste.ouf.semantic.application.RowModelCatalog;
import it.comune.trieste.ouf.semantic.application.RowModelRemote;
import it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.net.URI;
import java.net.http.*;
import java.time.*;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;

public final class RowModelGatewayClient implements RowModelGateway {
  /** Code-only failure of our own identity, retried by the caller. Never carry issuer content or credentials. */
  public static final class CredentialFailure extends RuntimeException {
    public final String route;
    private CredentialFailure(String code, String route) {
      super(code);
      this.route = route;
    }
  }

  private final RowModelRemoteProperties config;
  private final boolean v2;
  private final ObjectMapper json;
  private volatile HttpClient http = client(null);
  private final ClientCredentialsTokenSource attest, invalidate, evidence, pin;
  private final java.security.cert.X509Certificate[] anchors = TlsPeers.anchors();

  public RowModelGatewayClient(RowModelRemoteProperties config, ObjectMapper json, boolean v2) {
    this.v2 = v2;
    this.json = json;
    this.config = config;
    pin = v2 ? tokens("ouf.onboarding.row-model.pin.read", json) : null;
    attest = tokens("ouf.onboarding.row-model.attest", json);
    evidence = tokens("ouf.onboarding.row-model.evidence.read", json);
    invalidate = tokens("ouf.onboarding.row-model.invalidate", json);
  }

  private static HttpClient client(javax.net.ssl.SSLContext context) {
    var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER);
    if (context != null) builder.sslContext(context);
    return builder.build();
  }

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void configureTls(org.springframework.boot.ssl.SslBundles bundles) {
    // Let in-flight sends finish on their original client.
    BoundedGatewayClient.gatewayTls(bundles, context -> http = client(context));
  }

  @jakarta.annotation.PostConstruct
  void validateLocalCredentials() { attest.validateLocal(); }

  private ClientCredentialsTokenSource tokens(String scope, ObjectMapper json) {
    return new ClientCredentialsTokenSource(new GatewayOAuthProperties(true, config.tokenEndpoint(),
        config.clientId(), config.clientSecretFile(), scope, Duration.ofSeconds(5), Duration.ofSeconds(10), 32768), json, v2);
  }

  @Override public byte[] pin(java.util.UUID profileId, int profileVersion) {
    return pin(profileId, profileVersion, () -> {}, false);
  }

  @Override public byte[] pin(java.util.UUID profileId, int profileVersion, Runnable check, boolean durable) {
    if (!v2 || profileId == null || profileVersion < 1) throw new Rejected();
    return exchange(pinRequest(profileId, profileVersion, null),
        pin, null, durable, check);
  }

  private URI pinRequest(java.util.UUID profile, int version, Selectors group) {
    return URI.create(config.pinEndpoint().toASCIIString() + "?" + pinQuery(profile, version, group));
  }

  static String pinQuery(java.util.UUID profile, int version, Selectors group) {
    if (profile == null || version < 1) throw new Rejected();
    String query = "profileId=" + profile + "&profileVersion=" + version;
    if (group != null) query += "&practiceRef=" + group.practiceRef() + "&batchId=" + group.batchId()
        + "&analysisId=" + group.analysisId() + "&expectedRevision=" + group.expectedRevision();
    if (query.length() > (group == null ? 256 : 270)) throw new Rejected();
    return query;
  }

  @Override public byte[] verificationPin(java.util.UUID profile, int version, Runnable check, Selectors group) {
    if (!v2) throw new Rejected();
    return dispatch(pinRequest(profile, version, group), pin, null, true, check, true);
  }

  @Override public byte[] verificationPinV2(java.util.UUID profile, int version, Runnable check, Selectors group) {
    if (!v2) throw new Rejected();
    return dispatch(pinRequest(profile,version,group),pin,null,true,check,true,true);
  }

  static byte[] acceptPin(HttpResponse<byte[]> response) {
    int status = response.statusCode();
    var headers = response.headers();
    var decision = ProviderFailurePolicy.verification(status,headers);
    if (decision.kind() == ProviderFailurePolicy.Kind.TRANSIENT)
      throw new Unavailable(decision.retryAfter(), "HTTP_" + status, "PIN");
    if (status != 200 || !headers.allValues("Cache-Control").equals(java.util.List.of("no-store"))
        || headers.allValues("Content-Type").size() != 1 || headers.firstValue("Content-Encoding").isPresent())
      throw new Rejected();
    return accept(response, true, false);
  }

  @Override public byte[] csvEvidence(byte[] body) {
    return csvEvidence(body, () -> {});
  }

  private URI meaningUri(){
    return config.attestUri().resolve("/api/internal/v2/onboarding/row-model/meaning-metadata/current");
  }

  java.util.List<String> meaningIdentity(){
    return java.util.List.of(meaningUri().toASCIIString(),config.tenant(),config.tokenEndpoint().toASCIIString(),
        config.clientId(),config.clientSecretFile().toString(),Boolean.toString(v2));
  }

  HttpResponse<byte[]> meaningAuthority(String tenant,byte[] body) throws Exception {
    if(!config.tenant().equals(tenant))throw new Rejected();
    var uri=meaningUri();
    BoundedGatewayClient.requireSameOrigin(config.attestUri(),uri);
    long deadline=tokenDeadline();
    var token=evidence.meaningToken(deadline,tenant);
    var request=HttpRequest.newBuilder(uri).timeout(BoundedGatewayClient.remaining(deadline))
        .header("Accept","application/json").header("Content-Type","application/json")
        .header("Authorization","Bearer "+token.value()).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
    var response=BoundedResponseBody.send(http,request,1024);
    int status=response.statusCode();
    if(status==200)requireCertificate(response);
    if((status==401 || status==403) && evidence.expired(token))
      throw new Unavailable(ProviderFailurePolicy.joint(status,response.headers()).retryAfter());
    return response;
  }

  @Override public byte[] csvEvidence(byte[] body, Runnable check) {
    return exchange(config.attestUri().resolve("csv-evidence"), evidence, body, true, check);
  }

  @Override public byte[] attest(byte[] body) {
    return exchange(config.attestUri(), attest, body, false, () -> {});
  }

  @Override public byte[] attest(byte[] body, Runnable check) {
    return exchange(config.attestUri(), attest, body, true, check);
  }

  @Override public void catalogChanged(byte[] body) {
    exchange(config.invalidateUri(), invalidate, body, true, () -> {});
  }

  static void requireCertificate(HttpResponse<?> response) {
    var local = response.sslSession().map(javax.net.ssl.SSLSession::getLocalCertificates).orElse(null);
    if (local == null || local.length == 0 || !(local[0] instanceof java.security.cert.X509Certificate certificate))
      throw new Unavailable(Duration.ZERO, "CLIENT_CERTIFICATE_MISSING");
    try {
      certificate.checkValidity();
    } catch (java.security.cert.CertificateException invalid) {
      throw new Unavailable(Duration.ZERO, "CLIENT_CERTIFICATE_INVALID");
    }
  }

  @Override public TlsProof tlsProbe() {
    try {
      // Same origin as csv-evidence. A scoped CSV HEAD requires a live practice and mandate.
      var response = readerProbe(config.attestUri().resolve("/"), evidence, null, null);
      if (response.gateway().statusCode() != 200 && response.gateway().statusCode() != 204) throw new Rejected();
      return TlsPeers.proof(response.iam(), TlsPeers.peer(response.gateway()), anchors);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new Rejected();
    } catch (Unavailable delayed) {
      if (delayed.retryAfter.isZero()) throw new Rejected();
      throw delayed;
    } catch (Exception unavailable) { throw new Rejected(); }
  }

  private record Probe(java.security.cert.X509Certificate iam, HttpResponse<byte[]> gateway) {}

  private Probe readerProbe(URI uri, ClientCredentialsTokenSource tokens, String scope, String cause) throws Exception {
    var request = HttpRequest.newBuilder(uri)
        .header("Cache-Control", "no-cache").method("HEAD", HttpRequest.BodyPublishers.noBody());
    if (cause != null) request.header("OUF-Ready-Scope", scope).header("OUF-Ready-Cause", cause);
    String route = cause == null ? "IAM" : cause;
    try {
      var iam = tokens.probePeer(tokenDeadline());
      if (cause == null) route = "EVIDENCE";
      // The unscoped TLS challenge is a local health check, not an Onboarding route.
      request.timeout(OwnerDeadline.limit(cause == null ? Duration.ofSeconds(5) : OwnerDeadline.CALLBACK));
      var response = BoundedResponseBody.send(http, request.build(), 1024);
      var decision = ProviderFailurePolicy.verification(response.statusCode(), response.headers());
      if (!decision.retryAfter().isZero()) throw new Unavailable(decision.retryAfter(), decision.code(), route);
      requireCertificate(response);
      return new Probe(iam, response);
    } catch (BoundedGatewayClient.ProviderFailure failure) {
      var decision = failure.decision();
      if (decision.kind() == ProviderFailurePolicy.Kind.TRANSIENT)
        throw new Unavailable(decision.retryAfter(), decision.code(), route);
      throw failure;
    }
  }

  @Override public boolean readerProbe(String scope, String cause) {
    record Route(URI uri, ClientCredentialsTokenSource tokens) {}
    var route = switch (cause) {
      case "EVIDENCE" -> new Route(config.attestUri().resolve("csv-evidence"), evidence);
      case "ATTEST" -> new Route(config.attestUri(), attest);
      case "PIN" -> new Route(config.pinEndpoint(), pin);
      default -> throw new Rejected();
    };
    try {
      var response = readerProbe(route.uri(), route.tokens(), scope, cause).gateway();
      var headers = response.headers();
      return response.statusCode() == 204
          && headers.allValues("OUF-Ready-Scope").equals(java.util.List.of(scope))
          && headers.allValues("OUF-Ready-Cause").equals(java.util.List.of(cause))
          && headers.allValues("OUF-Ready-Profile").equals(java.util.List.of("ouf.csv-reader-proofs.v1"))
          && headers.allValues("OUF-Ready-Epoch").size() == 1
          && headers.firstValueAsLong("OUF-Ready-Epoch").orElse(0) > 0;
    } catch (Unavailable delayed) {
      throw delayed;
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      return false;
    } catch (Exception unavailable) { return false; }
  }

  private static long tokenDeadline() {
    return System.nanoTime() + OwnerDeadline.limit(Duration.ofSeconds(5)).toNanos();
  }

  private byte[] exchange(URI destination, ClientCredentialsTokenSource tokens, byte[] body, boolean durable, Runnable check) {
    try {
      return dispatch(destination, tokens, body, durable, check, false);
    } catch (Unavailable failure) {
      if (tokens == evidence || tokens == invalidate) throw failure;
      throw new Unavailable(failure.retryAfter, failure.getMessage(), route(tokens));
    }
  }

  private byte[] dispatch(URI destination, ClientCredentialsTokenSource tokens, byte[] body, boolean durable, Runnable check, boolean verification) {
    return dispatch(destination,tokens,body,durable,check,verification,false);
  }

  private byte[] dispatch(URI destination, ClientCredentialsTokenSource tokens, byte[] body, boolean durable,
                          Runnable check, boolean verification, boolean joint) {
    boolean receipt = tokens != invalidate;
    if (v2 && body != null && body.length > (tokens == attest ? 2 * 1024 * 1024 : 65536)) throw new Rejected();
    try {
      // Partition the bounded token cache even before Onboarding resolves the opaque selector.
      String selector = "";
      if (v2 && receipt) {
        if (tokens==pin) selector = destination.getRawQuery();
        else {
          var request = json.readTree(body);
          selector = request.required("practiceRef").textValue();
          joint = java.util.Set.of("ouf.codelist.v2","ouf.codelist.v3").contains(request.at("/extensions/0").asText());
        }
        if (selector == null || selector.isBlank()) throw new Rejected();
      }
      long deadline = tokenDeadline();
      String token = joint ? tokens.get(deadline,true,selector,durable,verification,true)
          : verification ? tokens.get(deadline,true,selector,durable,true)
          : tokens.get(deadline,v2 || !receipt || tokens == evidence, selector, durable);
      var builder = HttpRequest.newBuilder(destination)
          .header("Accept", "application/json").header("Authorization", "Bearer " + token);
      if (body == null) builder.GET();
      else builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
      check.run();
      builder.timeout(OwnerDeadline.limit(OwnerDeadline.CALLBACK));
      var response = tokens == invalidate
          ? notification(builder.build())
          : BoundedResponseBody.send(http, builder.build(), joint || tokens == evidence || tokens == pin
              ? RowModelRemote.LIMIT : 65536);
      if (v2) requireCertificate(response);
      if (response.statusCode() == 401) tokens.discard();
      if (joint) {
        return acceptJoint(response,route(tokens));
      }
      if (verification) return acceptPin(response);
      // Only an explicit owner decision on this notice can hold it. A bare 403 is service admission.
      if (tokens == invalidate && response.statusCode() >= 400 && response.statusCode() < 500
          && !ProviderFailurePolicy.transientStatus(response.statusCode())) {
        try {
          var error = json.readTree(response.body());
          if (error != null && error.path("code").isTextual())
            throw new Rejected(Denial.valueOf(error.path("code").textValue()));
        } catch (java.io.IOException | IllegalArgumentException unknown) {
          // Unrecognized responses retain their HTTP classification.
        }
      }
      if (response.statusCode() == 401) {
        throw new CredentialFailure("GATEWAY_TOKEN_REJECTED", route(tokens));
      }
      if (v2 && tokens == invalidate && response.statusCode() == 200) throw new Rejected();
      return accept(response, receipt, tokens == evidence);
    } catch (DataAccessException | TransactionException local) {
      // The final fence ran before dispatch. The checkpoint owner classifies its database failure.
      throw local;
    } catch (Unavailable failure) {
      if (!joint && verification && "CLIENT_CERTIFICATE_MISSING".equals(failure.getMessage())) throw new Rejected();
      if ("CLIENT_CERTIFICATE_INVALID".equals(failure.getMessage()) || "PROVIDER_TIMEOUT".equals(failure.getMessage()))
        throw new Unavailable(failure.retryAfter, failure.getMessage(), route(tokens));
      throw failure;
    } catch (CredentialFailure | Rejected | SecurityException | RowModelRemote.Stale
        | RowModelCatalog.Unavailable e) {
      throw e;
    } catch (InterruptedException e) {
      // A shutdown during the call says nothing about the request.
      Thread.currentThread().interrupt();
      throw new Unavailable(Duration.ZERO, "INTERRUPTED");
    } catch (IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new Rejected();
    } catch (Exception e) {
      var decision = ProviderFailurePolicy.nonDiscoveryException(e);
      if ("PROVIDER_CERTIFICATE_REVOKED".equals(decision.code())) throw new Rejected();
      if ("PROVIDER_TLS_UNPROVEN".equals(decision.code()))
        throw new Unavailable(decision.retryAfter(), decision.code(), route(tokens));
      if (e instanceof BoundedGatewayClient.ProviderFailure) {
        switch (decision.code()) {
          case "GATEWAY_CREDENTIAL_FILE_INVALID", "GATEWAY_TOKEN_INVALID", "GATEWAY_TOKEN_REJECTED",
              "GATEWAY_TOKEN_UNAVAILABLE", "GATEWAY_AUTH_CONFIGURATION_INVALID", "GATEWAY_AUTH_REQUIRED" ->
              throw new CredentialFailure(decision.code(), route(tokens));
        }
      }
      if (v2 && tokens == evidence && "PROVIDER_RESPONSE_TOO_LARGE".equals(decision.code()))
        throw new RowModelRemote.TooLarge();
      if ("PROVIDER_RESPONSE_TOO_LARGE".equals(decision.code())) throw new Rejected();
      if (verification && !joint && decision.kind() != ProviderFailurePolicy.Kind.TRANSIENT) {
        if (ProviderFailurePolicy.transportLost(e)) throw new Unavailable(Duration.ZERO, "OUTCOME_UNKNOWN", "PIN");
        throw new Rejected();
      }
      // TLS and unrecognized transport failures included: nothing was refused.
      throw new Unavailable(decision.retryAfter(), decision.code(), route(tokens));
    }
  }

  private HttpResponse<byte[]> notification(HttpRequest request) throws Exception {
    var handler=BoundedResponseBody.handler(65536,status->true);
    var transientResponse=new java.util.concurrent.atomic.AtomicReference<HttpResponse.ResponseInfo>();
    try {
      var response=BoundedResponseBody.send(http,request,info->{
        // Cancelling an unwanted entity can also cancel the JDK exchange future.
        if(ProviderFailurePolicy.transientStatus(info.statusCode()))transientResponse.set(info);
        return handler.apply(info);
      });
      if(ProviderFailurePolicy.transientStatus(response.statusCode()))
        throw notificationFailure(response.statusCode(),response.headers());
      return response;
    } catch (java.util.concurrent.CancellationException | java.util.concurrent.ExecutionException
        | java.util.concurrent.TimeoutException failure) {
      var info=transientResponse.get();
      if(info==null)throw failure;
      throw notificationFailure(info.statusCode(),info.headers());
    }
  }

  private static Unavailable notificationFailure(int status,HttpHeaders headers){
    var hint=ProviderFailurePolicy.retryHint(headers.firstValue("Retry-After").orElse(null),Clock.systemUTC());
    return new Unavailable(hint.orElse(Duration.ZERO),"HTTP_"+status,"EVIDENCE",hint.isPresent());
  }

  static byte[] acceptJoint(HttpResponse<byte[]> response, String route) {
    int status = response.statusCode();
    var decision = ProviderFailurePolicy.joint(status,response.headers());
    if (decision.kind()==ProviderFailurePolicy.Kind.TRANSIENT)
      throw new Unavailable(decision.retryAfter(),"HTTP_"+status,route);
    if (status!=200) throw new Rejected();
    try { return "PIN".equals(route) ? acceptPin(response) : accept(response,true,"EVIDENCE".equals(route)); }
    catch (Rejected malformed) { throw new Unavailable(Duration.ZERO,"MALFORMED_RESPONSE",route); }
  }

  private String route(ClientCredentialsTokenSource tokens) {
    return tokens == attest ? "ATTEST" : tokens == pin ? "PIN" : "EVIDENCE";
  }

  // The recipient refused this content. Any other answer describes its present condition: authorization and
  // routes not ready, a catalog not aligned yet, an overloaded or failing service.
  private static boolean refused(int status, boolean receipt) {
    return switch (status) {
      case 401, 403, 404, 407, 408, 425, 429 -> false;
      case 409 -> receipt;
      default -> status < 500;
    };
  }

  static byte[] accept(HttpResponse<byte[]> response, boolean receipt, boolean evidence) {
    int status = response.statusCode();
    var decision = ProviderFailurePolicy.http(status, response.headers().firstValue("Retry-After").orElse(null),
        Clock.systemUTC());
    if (!refused(status, receipt)) throw new Unavailable(decision.retryAfter(), "HTTP_" + status);
    if ((!receipt || evidence) && status == 204) return response.body();
    if (status != 200 || receipt && !response.headers().firstValue("Content-Type").orElse("")
        .split(";", 2)[0].strip().equalsIgnoreCase("application/json")) throw new Rejected();
    return response.body();
  }
}

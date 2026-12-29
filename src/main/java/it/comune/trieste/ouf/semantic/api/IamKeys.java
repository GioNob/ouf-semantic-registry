package it.comune.trieste.ouf.semantic.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import it.comune.trieste.ouf.semantic.adapters.discovery.BoundedResponseBody;
import it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.net.http.*;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;

/** Only the observer fetches OIDC metadata and public keys, including on key rotation. */
final class IamKeys implements JwtDecoder {
  interface Fetch { JsonNode get(String url); }
  private final String issuer;
  private final String audience;
  private final Fetch fetch;
  final StartupCheck check;
  private record Verified(JwtDecoder decoder, JWKSet keys, Instant expires) {}
  private volatile Verified active;
  private final Clock clock;
  private final Duration maxAge;
  private volatile String function = "IAM";

  IamKeys(String issuer, String audience, Clock clock, Duration maxAge) {
    this(issuer, audience, clock, new Transport(clock), maxAge);
  }

  IamKeys(String issuer, String audience, Clock clock, Fetch fetch) {
    this(issuer, audience, clock, fetch, Duration.ofMinutes(15));
  }

  IamKeys(String issuer, String audience, Clock clock, Fetch fetch, Duration maxAge) {
    if (!maxAge.isPositive()) throw new IllegalStateException("IAM key max age must be positive");
    this.clock = clock;
    this.maxAge = maxAge;
    this.issuer = endpoint(issuer);
    if (issuer.contains("?")) throw new IllegalStateException("Invalid IAM issuer");
    this.audience = audience;
    this.fetch = fetch;
    int refresh = Math.clamp(maxAge.toSeconds() / 2, 1, 60);
    check = new StartupCheck(clock, refresh, this::refresh);
  }

  String function() { return function; }

  private static String endpoint(String value) {
    try {
      var uri = URI.create(value);
      if (uri.getHost() != null && uri.getPort() <= 65535 && uri.getPort() != 0 && uri.getUserInfo() == null && uri.getFragment() == null
          && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) return value;
    } catch (IllegalArgumentException ignored) { }
    throw new IllegalStateException("Invalid IAM issuer or endpoint");
  }

  private String providerEndpoint(String value) {
    if (issuer.startsWith("https:") && !value.startsWith("https:"))
      throw new IllegalStateException("IAM endpoint requires HTTPS");
    return endpoint(value);
  }

  private void refresh() {
    try {
      loadKeys();
    } catch (StartupCheck.Waiting unavailable) {
      throw unavailable;
    } catch (RuntimeException invalid) {
      // An unusable response cannot renew or shorten the previous verification.
      if (invalid instanceof StartupCheck.Invalid response) throw response;
      throw new StartupCheck.Invalid();
    }
  }

  private void loadKeys() {
    function = "IAM";
    var document = fetch.get(issuer.replaceFirst("/$", "") + "/.well-known/openid-configuration");
    if (!issuer.equals(document.path("issuer").asText())) throw new IllegalStateException("IAM issuer mismatch");
    function = "IAM_PUBLIC_KEYS";
    var keys = fetch.get(providerEndpoint(document.path("jwks_uri").asText()));

    try {
      var entries = keys.path("keys");
      if (!entries.isArray()) throw new StartupCheck.Invalid();
      if (entries.isEmpty()) {
        active = null;
        throw new StartupCheck.Invalid();
      }
      var set = JWKSet.parse(keys.toString());
      var signing = new JWKSet(set.getKeys().stream().filter(k -> k instanceof RSAKey && !k.isPrivate()
          && (k.getKeyUse() == null || KeyUse.SIGNATURE.equals(k.getKeyUse()))
          && (k.getAlgorithm() == null || "RS256".equals(k.getAlgorithm().getName()))).toList());
      if (signing.isEmpty()) {
        throw new IllegalStateException("IAM signing key missing");
      }
      // Parsing the JWK fields alone does not establish that the RSA keys are usable.
      for (var key : signing.getKeys()) key.toRSAKey().toRSAPublicKey();
      var decoder = NimbusJwtDecoder.withJwkSource(new ImmutableJWKSet<>(signing)).build();
      decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer),
          SemanticIamSecurityConfiguration.requiredAudienceValidator(audience)));
      var verified = new Verified(decoder, signing, clock.instant().plus(maxAge));
      function = "IAM";
      active = verified;
    } catch (java.text.ParseException | com.nimbusds.jose.JOSEException invalid) {
      throw new IllegalStateException("Invalid IAM public keys");
    }
  }

  private Verified usable() {
    var snapshot = active;
    return snapshot != null && clock.instant().isBefore(snapshot.expires()) ? snapshot : null;
  }

  boolean ready() { return usable() != null; }

  @Override public Jwt decode(String token) {
    var snapshot = usable();
    if (snapshot == null) throw new JwtException("IAM unavailable");
    try {
      return snapshot.decoder().decode(token);
    } catch (JwtException rejected) {
      try {
        var header = com.nimbusds.jwt.SignedJWT.parse(token).getHeader();
        var kid = header.getKeyID();
        if (kid != null && !kid.isBlank() && snapshot.keys().getKeyByKeyId(kid) == null)
          check.requestRefresh();
      } catch (java.text.ParseException ignored) { }
      throw rejected;
    }
  }

  record Transport(Clock clock, HttpClient client, ObjectMapper json) implements Fetch {
    Transport(Clock clock) {
      this(clock, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
          .followRedirects(HttpClient.Redirect.NEVER).build(),
          new ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
              .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION));
    }

    @Override public JsonNode get(String url) {
      var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).build();
      try {
        var response = BoundedResponseBody.send(client, request, 1048576);
        if (response.statusCode() != 200) {
          var hints = response.headers().allValues("Retry-After");
          var hint = hints.size() == 1 ? hints.getFirst() : null;
          var seconds = ProviderFailurePolicy.http(429, hint, clock).retrySeconds();
          var now = clock.instant();
          var until = seconds >= Instant.MAX.getEpochSecond() - now.getEpochSecond()
              ? Instant.MAX : now.plusSeconds(seconds);
          if (ProviderFailurePolicy.http(response.statusCode(), null, clock).kind()
              == ProviderFailurePolicy.Kind.TRANSIENT) throw new StartupCheck.Waiting(until);
          throw new StartupCheck.Invalid(until);
        }
        return json.readTree(response.body());
      } catch (StartupCheck.Waiting | StartupCheck.Invalid failure) {
        throw failure;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new StartupCheck.Waiting();
      } catch (IOException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException lost) {
        throw new StartupCheck.Waiting();
      } catch (Exception invalid) {
        throw new StartupCheck.Invalid();
      }
    }
  }
}

package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;

/** Classification only: never sleeps, retries, grants authority or resets an incident budget. */
public final class ProviderFailurePolicy {
  private ProviderFailurePolicy() {}
  public enum Kind { TRANSIENT, BLOCKED, INTERRUPTED }
  public record Decision(Kind kind, String code, Duration retryAfter) {
    public long retrySeconds() {
      return ProviderFailurePolicy.retrySeconds(retryAfter);
    }
  }

  public static long retrySeconds(Duration delay) {
    long seconds=delay.getSeconds();
    return delay.getNano()==0 || seconds==Long.MAX_VALUE ? seconds : seconds+1;
  }
  private static final Set<String> BLOCKED_CODES=Set.of(
      "PROVIDER_REDIRECT_FORBIDDEN", "PROVIDER_MEDIA_TYPE_REJECTED",
      "PROVIDER_RESPONSE_TOO_LARGE", "GATEWAY_ORIGIN_VIOLATION",
      "GATEWAY_HTTPS_REQUIRED", "GATEWAY_AUTH_REQUIRED", "GATEWAY_TOKEN_REJECTED",
      "GATEWAY_TOKEN_INVALID", "GATEWAY_TOKEN_UNAVAILABLE", "GATEWAY_AUTH_CONFIGURATION_INVALID",
      "GATEWAY_CREDENTIAL_FILE_INVALID", "SCHEMA_GOV_CIRCUIT_OPEN",
      "SCHEMA_GOV_SPARQL_RESULT_INVALID", "PROVIDER_CERTIFICATE_REVOKED",
      "PROVIDER_RETRY_AFTER_INVALID", "PROVIDER_HTTP_429_RETRY_AFTER_INVALID", "ONTOPIA_SNAPSHOT_REJECTED",
      OntopiaSnapshot.REBUILD_REQUIRED, "PROVIDER_REQUEST_REJECTED", "PROVIDER_UNKNOWN");

  // D-174 applies to both legs of a verification PIN, including token renewal.
  static Decision verification(int status, java.net.http.HttpHeaders headers) {
    if (status != 408 && status != 425 && status != 429 && (status < 500 || status >= 600))
      return blocked("PROVIDER_HTTP_" + status);
    var hints = headers.allValues("Retry-After");
    Duration delay = Duration.ZERO;
    if (hints.size() == 1 && hints.getFirst().matches("[1-9][0-9]{0,4}")) {
      int seconds = Integer.parseInt(hints.getFirst());
      if (seconds <= 86400) delay = Duration.ofSeconds(seconds);
    }
    return new Decision(Kind.TRANSIENT,"PROVIDER_HTTP_" + status,delay);
  }

  static Decision joint(int status, java.net.http.HttpHeaders headers) {
    if (status!=401 && status!=403 && status!=404 && status!=408 && status!=425 && status!=429
        && (status<500 || status>=600)) return blocked("PROVIDER_HTTP_"+status);
    var hints = headers.allValues("Retry-After");
    // Parse both HTTP dates and delta seconds with the shared HTTP parser.
    Duration wait = hints.size()==1 ? http(429,hints.getFirst(),Clock.systemUTC()).retryAfter() : Duration.ZERO;
    if (wait.compareTo(Duration.ofDays(36500))>0) wait = Duration.ZERO;
    return new Decision(Kind.TRANSIENT,"PROVIDER_HTTP_"+status,wait);
  }

  public static Decision http(int status, String retryAfter, Clock clock) {
    if(status<100 || status>599)return blocked("PROVIDER_UNKNOWN");
    boolean transientStatus=status==408 || status==425 || status==429 || status>=500;
    Duration delay=Duration.ZERO;
    if(transientStatus && retryAfter!=null) {
      try {
        String value=retryAfter.trim();
        if(value.isEmpty() || value.length()>128)throw new IllegalArgumentException();
        if(value.matches("[0-9]+")) {
          try { delay=Duration.ofSeconds(Long.parseLong(value)); }
          catch(NumberFormatException beyondRange) { delay=Duration.ofSeconds(Long.MAX_VALUE); }
        }
        else delay=Duration.between(clock.instant(),
            ZonedDateTime.parse(value,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
        if(delay.isNegative())delay=Duration.ZERO;
      }catch(RuntimeException invalid){
        delay=Duration.ZERO; // A malformed hint cannot turn an outage into a refusal.
      }
    }
    // The persistent scheduler decides exhaustion against its original budget.
    return new Decision(transientStatus?Kind.TRANSIENT:Kind.BLOCKED,"PROVIDER_HTTP_"+status,delay);
  }

  // Called only around the issuer HTTP send. Credential files and JSON parsing are outside this boundary.
  static boolean issuerNetworkFailure(Throwable failure) {
    var cause = failure instanceof ExecutionException ? failure.getCause() : failure;
    return cause instanceof java.io.IOException && "PROVIDER_UNKNOWN".equals(nonDiscoveryException(failure).code());
  }

  // Only for the HTTP exchange with a durable budget, never file or JSON decoding.
  static boolean transportLost(Throwable error) {
    boolean lost = false;
    for (int depth = 0; error != null && depth < 8; depth++, error = error.getCause()) {
      if (error instanceof SSLException || error instanceof InterruptedException
          || error instanceof BoundedGatewayClient.ProviderFailure) return false;
      if (error instanceof java.io.EOFException || error instanceof java.net.SocketTimeoutException
          || error instanceof java.net.SocketException || error instanceof java.nio.channels.ClosedChannelException)
        lost = true;
    }
    return lost && error == null;
  }

  public static Decision exception(Throwable error) {
    return classify(error,true);
  }

  static Decision nonDiscoveryException(Throwable error) {
    return classify(error,false);
  }

  private static Decision classify(Throwable error,boolean discovery) {
    boolean tls=false, unavailable=false;
    Throwable nested=error;
    for(int depth=0;depth<8 && nested!=null;depth++,nested=nested.getCause()) {
      if(nested instanceof BoundedGatewayClient.ProviderFailure failure)return failure.decision();
      if(nested instanceof java.security.cert.CertificateRevokedException ||
          nested instanceof java.security.cert.CertPathValidatorException invalid &&
          invalid.getReason()==java.security.cert.CertPathValidatorException.BasicReason.REVOKED)
        return blocked("PROVIDER_CERTIFICATE_REVOKED");
      tls |= nested instanceof SSLException || nested instanceof java.security.cert.CertificateException
          || nested instanceof java.security.cert.CertPathBuilderException
          || nested instanceof java.security.cert.CertPathValidatorException;
      unavailable |= nested instanceof UnknownHostException || nested instanceof ConnectException;
      if(nested instanceof InterruptedException)return new Decision(Kind.INTERRUPTED,"PROVIDER_INTERRUPTED",Duration.ZERO);
    }
    if(tls)return discovery?code("PROVIDER_TLS_UNPROVEN"):blocked("PROVIDER_TLS_UNPROVEN");
    if(discovery && (unavailable || transportLost(error)))return code("PROVIDER_UNAVAILABLE");
    Throwable cause=error;
    for(int depth=0;depth<8 && cause.getCause()!=null && (cause instanceof ExecutionException
        || cause instanceof java.util.concurrent.CompletionException
        || cause instanceof java.io.IOException && cause.getCause() instanceof BoundedGatewayClient.ProviderFailure);depth++)
      cause=cause.getCause();
    if(cause instanceof BoundedGatewayClient.ProviderFailure failure)return failure.decision();
    if(cause instanceof InterruptedException)return new Decision(Kind.INTERRUPTED,"PROVIDER_INTERRUPTED",Duration.ZERO);
    if(cause instanceof SSLException)return discovery?code("PROVIDER_TLS_UNPROVEN"):blocked("PROVIDER_TLS_UNPROVEN");
    if(cause instanceof HttpTimeoutException || cause instanceof TimeoutException)
      return new Decision(Kind.TRANSIENT,"PROVIDER_TIMEOUT",Duration.ZERO);
    if(cause instanceof ConnectException || cause instanceof UnknownHostException)
      return new Decision(Kind.TRANSIENT,"PROVIDER_UNAVAILABLE",Duration.ZERO);
    return blocked("PROVIDER_UNKNOWN");
  }

  public static Decision code(String code) {
    if("PROVIDER_TLS_UNPROVEN".equals(code) || "PROVIDER_UNAVAILABLE".equals(code) || "PROVIDER_TIMEOUT".equals(code))
      return new Decision(Kind.TRANSIENT,code,Duration.ZERO);
    if("PROVIDER_INTERRUPTED".equals(code))return new Decision(Kind.INTERRUPTED,code,Duration.ZERO);
    if(code!=null && code.matches("PROVIDER_HTTP_[1-5][0-9]{2}"))
      return http(Integer.parseInt(code.substring(14)),null,Clock.systemUTC());
    return blocked(BLOCKED_CODES.contains(code==null?"":code)?code:"PROVIDER_UNKNOWN");
  }
  private static Decision blocked(String code){return new Decision(Kind.BLOCKED,code,Duration.ZERO);}
}

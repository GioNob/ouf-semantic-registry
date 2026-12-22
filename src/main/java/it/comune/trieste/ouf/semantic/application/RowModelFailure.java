package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelGatewayClient;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.TransactionException;

/**
 * The only classification of row-model failures (D-155). Definitive means invalid data, a different
 * fingerprint or a refused person. Everything else can pass without a human and is tried again.
 */
public final class RowModelFailure {
  static final int[] DELAYS = {5, 15, 60, 300, 900};
  static final String UNKNOWN = "UNKNOWN_INTERNAL";
  private static final int MAX_CAUSES = 64;
  private static final Set<String> DEFINITIVE = Set.of(
      "CLIENT_CERTIFICATE_MISSING", "CLIENT_CERTIFICATE_INVALID", "PROVIDER_TLS_UNPROVEN",
      "PROVIDER_REDIRECT_FORBIDDEN", "PROVIDER_RESPONSE_TOO_LARGE", "PROVIDER_MEDIA_TYPE_REJECTED",
      "PROVIDER_REQUEST_REJECTED", "GATEWAY_ORIGIN_VIOLATION", "GATEWAY_HTTPS_REQUIRED",
      "GATEWAY_AUTH_CONFIGURATION_INVALID", "GATEWAY_AUTH_REQUIRED");

  private RowModelFailure() {}

  /** The waits grow up to 15 minutes, plus a jitter of at most one fifth. */
  static Duration backoff(int attempt) {
    long base = DELAYS[Math.clamp(attempt, 1, DELAYS.length) - 1] * 1000L;
    return Duration.ofMillis(base + java.util.concurrent.ThreadLocalRandom.current().nextLong(base / 5 + 1));
  }

  /** A failure of the database, whatever its diagnosis. */
  static boolean database(Throwable error) {
    return causes(error).stream().anyMatch(cause -> cause instanceof DataAccessException
        || cause instanceof TransactionException || cause instanceof SQLException);
  }

  /** Every database failure can pass, credentials and schema under maintenance included, unless the data is invalid. */
  public static boolean temporaryDatabase(Throwable error) {
    for (Throwable cause : causes(error)) {
      if (cause instanceof DataIntegrityViolationException) return false;
      if (cause instanceof SQLException sql) {
        String state = Objects.toString(sql.getSQLState(), "");
        if (state.startsWith("22") || state.startsWith("23") || state.startsWith("44")) return false;
      }
    }
    return database(error);
  }

  // Hikari links the same driver exception twice and a batch hides it in next. Bounded even on a cycle.
  private static Set<Throwable> causes(Throwable error) {
    var seen = Collections.<Throwable>newSetFromMap(new IdentityHashMap<>());
    var open = new ArrayDeque<Throwable>();
    if (error != null) open.add(error);
    while (!open.isEmpty() && seen.size() < MAX_CAUSES) {
      var next = open.remove();
      if (!seen.add(next)) continue;
      if (next.getCause() != null) open.add(next.getCause());
      if (next instanceof SQLException sql && sql.getNextException() != null) open.add(sql.getNextException());
    }
    return seen;
  }

  /** Null is definitive. Zero requests the normal backoff of the existing reservation. */
  static Duration retryAfter(RuntimeException failure) {
    var retry = classify(failure, false);
    return retry == null ? null : retry.after();
  }

  record Retry(String dependency, Duration after) {}

  static Retry readerRetry(RuntimeException failure) {
    return classify(failure, true);
  }

  // Only definite refusals, invalid content, custody or identity failures stop a
  // reader. An unfamiliar provider code uses its own route and the finite budget.
  private static Retry classify(RuntimeException failure, boolean reader) {
    if (reader && (failure instanceof RowModelGateway.Unavailable || failure instanceof RowModelGatewayClient.CredentialFailure)
        && DEFINITIVE.contains(Objects.toString(failure.getMessage(), ""))) return null;
    return switch (failure) {
      case RowModelGateway.Unavailable gateway -> {
        var route = "WINDOW_ENDED".equals(gateway.getMessage()) ? "DATABASE" : gateway.route;
        yield new Retry(route, gateway.retryAfter);
      }
      case RowModelCatalog.Temporary catalog -> new Retry("CATALOG", Duration.ofSeconds(catalog.retrySeconds()));
      case RowModelCatalog.Unavailable catalog -> new Retry("CATALOG", Duration.ZERO);
      case RowModelGatewayClient.CredentialFailure token -> new Retry(token.route, Duration.ZERO);
      case RowModelRemote.NotPermitted missing -> new Retry("PIN", Duration.ZERO);
      case SecurityException denied -> null;
      case RowModelGateway.Rejected rejected -> null;
      case RowModelRemote.Stale stale -> null;
      case RowModelRemote.TooLarge limit -> null;
      case java.util.concurrent.CancellationException cancelled -> null;
      case IllegalArgumentException invalid -> null;
      case it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.Violation violation -> null;
      default -> {
        if (database(failure)) yield temporaryDatabase(failure) ? new Retry("DATABASE", Duration.ZERO) : null;
        yield reader ? new Retry(UNKNOWN, Duration.ZERO) : null;
      }
    };
  }

  /** Codes only. Never a message, which could carry provider content. */
  static String code(Throwable failure) {
    if (failure instanceof RowModelGatewayClient.CredentialFailure token) return token.getMessage();
    if (failure instanceof RowModelGateway.Rejected) return "REJECTED_BY_RECIPIENT";
    if (failure instanceof RowModelGateway.Unavailable) return Objects.requireNonNullElse(failure.getMessage(), "RECIPIENT_UNAVAILABLE");
    for (Throwable cause : causes(failure))
      if (cause instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().matches("[0-9A-Z]{5}"))
        return "DATABASE_" + sql.getSQLState();
    return temporaryDatabase(failure) ? "DATABASE" : failure.getClass().getSimpleName();
  }
}

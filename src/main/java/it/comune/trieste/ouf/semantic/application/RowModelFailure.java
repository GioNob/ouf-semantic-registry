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
      "CLIENT_CERTIFICATE_MISSING", "PROVIDER_CERTIFICATE_REVOKED",
      "PROVIDER_REDIRECT_FORBIDDEN", "PROVIDER_RESPONSE_TOO_LARGE", "PROVIDER_MEDIA_TYPE_REJECTED",
      "PROVIDER_REQUEST_REJECTED", "GATEWAY_ORIGIN_VIOLATION", "GATEWAY_HTTPS_REQUIRED",
      "GATEWAY_AUTH_CONFIGURATION_INVALID", "GATEWAY_AUTH_REQUIRED");

  private RowModelFailure() {}

  static final Duration SLOW = Duration.ofMinutes(15);

  /** Jitter applies inside the ceiling. Only an explicit provider hint can extend it. */
  static Duration backoff(int attempt) {
    long base = DELAYS[Math.clamp(attempt, 1, DELAYS.length) - 1] * 1000L;
    if (base >= SLOW.toMillis()) return SLOW;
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

  public static boolean transientDatabase(Throwable failure) {
    if (!RowModelFailure.temporaryDatabase(failure)) return false;
    boolean transientCause = false;
    var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
    for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
      if (cause instanceof org.springframework.dao.TransientDataAccessException
          || cause instanceof java.sql.SQLTransientException
          || cause instanceof org.springframework.transaction.TransactionTimedOutException)
        transientCause = true;
      if (cause instanceof java.sql.SQLException sql && sql.getSQLState() != null) {
        switch (sql.getSQLState()) {
          case "08000", "08001", "08003", "08006", "40001", "40P01", "55P03",
               "57P01", "57P02", "57P03", "53300" -> transientCause = true;
          default -> { return false; }
        }
      }
    }
    return transientCause;
  }

  public static boolean policyMissing(SecurityException failure) {
    return "NO_POLICY_BUNDLE".equals(failure.getMessage()) || "STALE_POLICY_BUNDLE".equals(failure.getMessage());
  }

  /** Only a positive classification permits another attempt with the same sealed input. */
  static Retry exchangeRetry(RuntimeException failure) {
    return switch (failure) {
      case RowModelGateway.Unavailable e -> new Retry(switch (Objects.toString(e.getMessage(),"")) {
        case "STORE_FULL" -> "STORE_FULL";
        case "VERIFY_PROGRESS" -> "VERIFY_PROGRESS";
        case "HTTP_429", "PROVIDER_HTTP_429" -> "SOURCE_RATE_LIMITED";
        case "OUTCOME_UNKNOWN", "INTERRUPTED" -> "SOURCE_OUTCOME_UNKNOWN";
        default -> "PIN";
      }, e.retryAfter);
      case CodelistWait e -> new Retry(e.code(),Duration.ofSeconds(e.retrySeconds()));
      case RowModelCatalog.Temporary e -> new Retry("CATALOG",Duration.ofSeconds(e.retrySeconds()));
      case RowModelRemote.PolicyUnavailable e -> new Retry("AUTHORITY",Duration.ZERO);
      case RowModelRemote.NotPermitted e -> e.retryAfter == null ? null : new Retry("AUTHORITY",e.retryAfter);
      case RowModelGatewayClient.CredentialFailure e ->
          "GATEWAY_TOKEN_REJECTED".equals(e.getMessage()) ? new Retry("CREDENTIAL",SLOW) : null;
      case SecurityException denied -> null;
      case RowModelGateway.Rejected rejected -> null;
      case RowModelRemote.Stale stale -> null;
      case RowModelRemote.TooLarge limit -> null;
      case IllegalArgumentException invalid -> null;
      default -> transientDatabase(failure) ? new Retry("DATABASE",Duration.ZERO) : null;
    };
  }

  static Retry readerRetry(RuntimeException failure) {
    return classify(failure, true);
  }

  // Only definite refusals, invalid content, custody or identity failures stop a
  // reader. An unfamiliar provider code uses its own route and the same incident.
  private static Retry classify(RuntimeException failure, boolean reader) {
    if (reader && (failure instanceof RowModelGateway.Unavailable || failure instanceof RowModelGatewayClient.CredentialFailure)
        && DEFINITIVE.contains(Objects.toString(failure.getMessage(), ""))) return null;
    return switch (failure) {
      case RowModelGateway.Unavailable gateway -> {
        var route = "WINDOW_ENDED".equals(gateway.getMessage()) ? "DATABASE" : gateway.route;
        yield new Retry(route, gateway.retryAfter);
      }
      case CodelistWait wait -> new Retry(wait.code(), Duration.ofSeconds(wait.retrySeconds()));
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

  // Exact public codes only. Even a single uppercase token can contain private data.
  private static final Set<String> CATALOG_CODES = Set.of(
      "SEM_BATCH_CATALOG_INVALID", "SEM_BATCH_CONFIG_INVALID", "SEM_DISCOVERY_MIRROR_UNAVAILABLE", "SEM_READ_RDF_SNAPSHOT_MISMATCH",
      "SEM_READ_JSON_INVALID", "SEM_READ_RDF_SIZE_LIMIT", "SEM_CATALOG_HASH_MISMATCH",
      "ONTOPIA_POLICY_REQUIRED", "ONTOPIA_NAMESPACE_REQUIRED", "ONTOPIA_SCOPE_CHANGED", "ONTOPIA_SUPERSEDED", "ONTOPIA_EMPTY_SCOPE", "ONTOPIA_NOT_VERIFIED",
      "ONTOPIA_PIN_CHANGED", "ONTOPIA_REMOVAL_UNPROVEN", "ONTOPIA_ABNORMAL_LOSS", "ONTOPIA_AMBIGUOUS_IDENTITY", "ONTOPIA_PROOF_INVALID", "ONTOPIA_SQL_MISSING",
      "ONTOPIA_SNAPSHOT_REJECTED", "ONTOPIA_SNAPSHOT_UNAVAILABLE", "ONTOPIA_SNAPSHOT_TOP_CONCEPT_REBUILD_REQUIRED");

  /** Codes only. Never a message, which could carry provider content. */
  static String code(Throwable failure) {
    Throwable nested = failure;
    for (int i = 0; nested != null && i < MAX_CAUSES; i++, nested = nested.getCause()) {
      if ((nested instanceof IllegalStateException || nested instanceof IllegalArgumentException
          || nested instanceof GovernanceService.Conflict) && CATALOG_CODES.contains(Objects.toString(nested.getMessage(),"")))
        return nested.getMessage();
    }
    if (failure instanceof RowModelGatewayClient.CredentialFailure token) return token.getMessage();
    if (failure instanceof RowModelGateway.Rejected) return "REJECTED_BY_RECIPIENT";
    if (failure instanceof RowModelGateway.Unavailable) return Objects.requireNonNullElse(failure.getMessage(), "RECIPIENT_UNAVAILABLE");
    for (Throwable cause : causes(failure))
      if (cause instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().matches("[0-9A-Z]{5}"))
        return "DATABASE_" + sql.getSQLState();
    return temporaryDatabase(failure) ? "DATABASE" : failure.getClass().getSimpleName();
  }
}

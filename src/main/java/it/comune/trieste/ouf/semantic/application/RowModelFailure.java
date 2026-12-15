package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.Duration;

/** Adapt shared database evidence and Semantic backoff hints to the current reservation. */
final class RowModelFailure {
  private RowModelFailure() {}

  static boolean transientDatabase(Throwable error) {
    return DatabaseFailure.transientDatabase(error);
  }

  /** Null blocks the operation. Zero requests the normal backoff of the existing reservation. */
  static Duration retryAfter(RuntimeException failure) {
    if (failure instanceof RowModelGateway.Unavailable gateway) return gateway.retryAfter;
    if (failure instanceof RowModelCatalog.Temporary catalog) return Duration.ofSeconds(catalog.retrySeconds());
    return transientDatabase(failure) ? Duration.ZERO : null;
  }
}

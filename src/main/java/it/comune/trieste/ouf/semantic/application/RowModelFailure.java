package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.Duration;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.NonTransientDataAccessException;
import org.springframework.transaction.TransactionException;

/** Adapt shared database evidence and Semantic backoff hints to the current reservation. */
public final class RowModelFailure {
  private RowModelFailure() {}

  public static boolean transientDatabase(Throwable error) {
    return DatabaseFailure.transientDatabase(error);
  }

  static boolean database(Throwable error) {
    for (int i = 0; error != null && i < 16; i++, error = error.getCause())
      if (error instanceof DataAccessException || error instanceof TransactionException
          || error instanceof java.sql.SQLException) return true;
    return false;
  }

  static final class DatabaseBlocked extends NonTransientDataAccessException {
    DatabaseBlocked() { super("DATABASE_PERMANENT"); }
  }

  /** Null blocks the operation. Zero requests the normal backoff of the existing reservation. */
  static Duration retryAfter(RuntimeException failure) {
    if (failure instanceof RowModelGateway.Unavailable gateway) return gateway.retryAfter;
    if (failure instanceof RowModelCatalog.Temporary catalog) return Duration.ofSeconds(catalog.retrySeconds());
    return transientDatabase(failure) ? Duration.ZERO : null;
  }
}

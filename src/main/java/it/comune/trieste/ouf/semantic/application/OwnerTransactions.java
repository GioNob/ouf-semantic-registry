package it.comune.trieste.ouf.semantic.application;

import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Boot registers this listener with the JDBC transaction manager. Short commands
 * can start several transactions after authorization and pin retrieval. CSV
 * checkpoints have their own fences and must still record a pause after expiry.
 */
@Component
final class OwnerTransactions implements TransactionExecutionListener {
  @Override public void beforeBegin(TransactionExecution transaction) {
    if (OwnerDeadline.interactive() != null) OwnerDeadline.limit(OwnerDeadline.INTERACTIVE);
  }

  @Override public void afterBegin(TransactionExecution transaction, Throwable failure) {
    var request = OwnerDeadline.interactive();
    if (failure != null || request == null) return;
    long millis = Math.max(0, TimeUnit.NANOSECONDS.toMillis(request.remainingNanos()));
    for (var resource : TransactionSynchronizationManager.getResourceMap().values()) {
      if (resource instanceof ConnectionHolder holder && (!holder.hasTimeout()
          || holder.getDeadline().getTime() - System.currentTimeMillis() > millis))
        holder.setTimeoutInMillis(millis);
    }
  }

  @Override public void beforeCommit(TransactionExecution transaction) {
    if (OwnerDeadline.interactive() != null) OwnerDeadline.limit(OwnerDeadline.INTERACTIVE);
  }
}

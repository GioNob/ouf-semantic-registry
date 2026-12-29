package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.sql.Connection;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class OwnerTransactionsTest {
  @Test void newTransactionsShareTimeAlreadySpentAndALateMutationRollsBack() throws Exception {
    var db = mock(DataSource.class);
    var connection = mock(Connection.class);
    when(db.getConnection()).thenReturn(connection);
    var manager = new JdbcTransactionManager(db);
    manager.addListener(new OwnerTransactions());
    var tx = new TransactionTemplate(manager);
    var clock = new AtomicLong();
    try (var request = new OwnerDeadline(OwnerDeadline.INTERACTIVE, clock::get)) {
      clock.set(Duration.ofSeconds(4).toNanos());
      tx.executeWithoutResult(status -> assertThat(ttl(db)).isBetween(1L, 6000L));
      clock.set(Duration.ofSeconds(8).toNanos());
      assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
        assertThat(ttl(db)).isBetween(1L, 2000L);
        clock.set(Duration.ofSeconds(10).toNanos());
      })).isInstanceOf(RowModelGateway.Unavailable.class);
      assertThatThrownBy(() -> tx.executeWithoutResult(status -> fail("expired command")))
          .isInstanceOf(RowModelGateway.Unavailable.class);
    }
    verify(connection).commit();
    verify(connection).rollback();
    verify(db, times(2)).getConnection();
    tx.executeWithoutResult(status -> assertThat(holder(db).hasTimeout()).isFalse());
  }

  private static ConnectionHolder holder(DataSource source) {
    return (ConnectionHolder) TransactionSynchronizationManager.getResource(source);
  }

  private static long ttl(DataSource source) { return holder(source).getTimeToLiveInMillis(); }
}

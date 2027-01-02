package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.*;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.*;
import java.sql.*;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.postgresql.util.*;
import org.springframework.dao.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

class RowModelFailureTest {
  @Test void everySlowRetryStaysWithinFifteenMinutesAcrossRestarts() {
    var start = java.time.Instant.parse("2026-12-01T00:00:00Z");
    var clock = java.time.Clock.fixed(start, java.time.ZoneOffset.UTC);
    for (int attempt = 128; attempt < 320; attempt++) {
      var due = RowModelCatalogAttempts.retryAt(clock.instant(), attempt);
      assertThat(Duration.between(clock.instant(), due)).isEqualTo(Duration.ofMinutes(15));
      clock = java.time.Clock.fixed(due, clock.getZone());
    }
    assertThat(clock.instant()).isEqualTo(start.plus(Duration.ofHours(48)));
    var policy = DiscoveryRecoveryPolicy.defaults();
    var legacy = new DiscoveryRecoveryPolicy(policy.budget(),policy.maxAttempts(),policy.backoffSteps(),
        Duration.ofHours(24),policy.jitter(),policy.workerLease(),policy.slotRetry());
    assertThat(legacy.backoffCap()).isEqualTo(Duration.ofMinutes(15));
  }

  private static RuntimeException translated(SQLException failure) {
    return new SQLExceptionSubclassTranslator().translate("fixture", "select 1", failure);
  }

  private static RuntimeException cancelled(String reason) {
    var error = new PSQLException(new ServerErrorMessage(
        "SERROR\0C57014\0M" + reason + "\0Dstatement timeout\0\0"));
    var spring = translated(error);
    assertThat(spring).isInstanceOf(QueryTimeoutException.class).hasCause(error);
    return spring;
  }

  // Only the source of physical connections is fake. Hikari copies the SQLSTATE
  // and links the same driver exception through both cause and nextException.
  private static RuntimeException pool(PSQLException driver) throws SQLException {
    var source = mock(DataSource.class);
    when(source.getLoginTimeout()).thenReturn(2);
    when(source.getConnection()).thenThrow(driver);
    var config = new HikariConfig();
    config.setDataSource(source);
    config.setMaximumPoolSize(1);
    config.setMinimumIdle(0);
    config.setInitializationFailTimeout(-1);
    config.setConnectionTimeout(1000);
    try (var ds = new HikariDataSource(config)) {
      var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
      var failure = catchThrowableOfType(CannotCreateTransactionException.class,
          () -> tx.executeWithoutResult(status -> fail("unexpected connection")));
      assertThat(failure).hasCauseInstanceOf(SQLTransientConnectionException.class);
      var timeout = (SQLException) failure.getCause();
      assertThat(timeout.getSQLState()).isEqualTo(driver.getSQLState());
      assertThat(timeout.getCause()).isSameAs(driver);
      assertThat((Throwable) timeout.getNextException()).isSameAs(driver);
      return failure;
    }
  }

  static Stream<Arguments> outages() throws SQLException {
    var read = translated(new PSQLException("read", PSQLState.CONNECTION_FAILURE, new SocketTimeoutException()));
    assertThat(read).isInstanceOf(DataAccessResourceFailureException.class);
    return Stream.of(
        arguments("57014", cancelled("canceling statement due to statement timeout")),
        arguments("08001", pool(new PSQLException("connect", PSQLState.CONNECTION_UNABLE_TO_CONNECT,
            new SocketTimeoutException()))),
        arguments("08006", read),
        arguments("08006 EOF", translated(new PSQLException("read", PSQLState.CONNECTION_FAILURE,
            new java.io.EOFException()))),
        arguments("connect timeout", pool(new PSQLException(GT.tr("Connection attempt timed out."),
            PSQLState.CONNECTION_UNABLE_TO_CONNECT))),
        arguments("closed", translated(new PSQLException(GT.tr("This connection has been closed."),
            PSQLState.CONNECTION_DOES_NOT_EXIST))),
        arguments("closed stream", translated(new PSQLException(GT.tr("PGStream is closed"),
            PSQLState.CONNECTION_DOES_NOT_EXIST))),
        arguments("transaction", new TransactionTimedOutException("deadline")),
        arguments("nested transaction", new RuntimeException(new TransactionTimedOutException("deadline"))),
        arguments("transaction with SQL cause", new TransactionTimedOutException("deadline", new SQLException())),
        arguments("pool", new CannotCreateTransactionException("tx",
            new org.springframework.jdbc.CannotGetJdbcConnectionException("acquire",
                new SQLTransientConnectionException()))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("outages")
  void translatedOutagesResume(String state, RuntimeException failure) {
    assertThat(RowModelFailure.temporaryDatabase(failure)).isTrue();
    assertThat(RowModelFailure.retryAfter(failure)).isEqualTo(Duration.ZERO);
  }

  @ParameterizedTest
  @ValueSource(strings = {"53000","53100","53200","53300",
      "53400","57P01","57P02","57P03","40001","40P01","55P03","HYT00","HYT01"})
  void arbitraryWrappersAndNextDoNotHideAnOutage(String state) {
    var batch = new BatchUpdateException();
    batch.setNextException(new SQLException("fixture", state));
    assertThat(RowModelFailure.temporaryDatabase(new RuntimeException(new Exception(batch)))).isTrue();
  }

  static Stream<Arguments> administrativeFaults() {
    // pgJDBC 42.7.12: MakeSSL, SslMode and ConnectionFactoryImpl.
    return Stream.of(
        arguments("TLS", new PSQLException(GT.tr("The hostname {0} could not be verified by hostnameverifier {1}.",
            "db.invalid", "PgjdbcHostnameVerifier"), PSQLState.CONNECTION_FAILURE)),
        arguments("empty SCRAM", new PSQLException(GT.tr(
            "The server requested SCRAM-based authentication, but the password is an empty string."),
            PSQLState.CONNECTION_REJECTED)),
        arguments("password", new PSQLException(new ServerErrorMessage("SFATAL\0C28P01\0Mdenied\0\0"))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("administrativeFaults")
  void faultsCorrectedOutsideTheProcessAreTriedAgain(String label, PSQLException driver) throws Exception {
    var failure = pool(driver);
    assertThat(RowModelFailure.retryAfter(failure)).isEqualTo(Duration.ZERO);
    assertThat(RowModelFailure.code(failure)).isEqualTo("DATABASE_" + driver.getSQLState());
  }

  @ParameterizedTest
  @ValueSource(strings = {"28P01","3D000","3F000","42P01","42501","0A000","XX001","F0000","08P01","ZZ999"})
  void missingGrantsAndSchemaAreTriedAgain(String state) {
    assertThat(RowModelFailure.retryAfter(new org.springframework.jdbc.UncategorizedSQLException(
        "fixture", "select 1", new SQLException("fixture", state)))).isEqualTo(Duration.ZERO);
  }

  @ParameterizedTest
  @ValueSource(strings = {"22001","23505","23514"})
  void invalidDataIsDefinitiveOnEitherBranch(String state) {
    var invalid = new SQLException("fixture", state);
    assertThat(RowModelFailure.temporaryDatabase(translated(invalid))).isFalse();
    assertThat(RowModelFailure.temporaryDatabase(new TransactionTimedOutException("deadline", invalid))).isFalse();
    var outage = new SQLException("fixture", "08006", new SocketTimeoutException());
    outage.setNextException(invalid);
    assertThat(RowModelFailure.temporaryDatabase(outage)).isFalse();
    assertThat(RowModelFailure.retryAfter(new DataIntegrityViolationException("fixture", outage))).isNull();
  }

  @Test void onlyDatabaseFailuresAreClassifiedAndCyclesEnd() {
    for (var other : java.util.List.of(new IllegalArgumentException(), new SecurityException(),
        new CancellationException(), new RowModelRemote.Stale()))
      assertThat(RowModelFailure.retryAfter(other)).isNull();
    var cycle = new SQLException("fixture", "08006");
    cycle.setNextException(new SQLException(cycle));
    assertThat(RowModelFailure.temporaryDatabase(cycle)).isTrue();
  }
}

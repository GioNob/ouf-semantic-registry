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
    assertThat(RowModelFailure.transientDatabase(failure)).isTrue();
    assertThat(RowModelFailure.retryAfter(failure)).isEqualTo(Duration.ZERO);
  }

  @ParameterizedTest
  @ValueSource(strings = {"53000","53100","53200","53300",
      "53400","57P01","57P02","57P03","40001","40P01","55P03","HYT00","HYT01"})
  void arbitraryWrappersAndNextDoNotHideAnOutage(String state) {
    var batch = new BatchUpdateException();
    batch.setNextException(new SQLException("fixture", state));
    assertThat(RowModelFailure.transientDatabase(new RuntimeException(new Exception(batch)))).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"08000","08001","08003","08004","08006","08007","08S01"})
  void connectionStateAloneIsNotEvidence(String state) {
    var batch = new BatchUpdateException();
    batch.setNextException(new SQLTransientConnectionException("fixture", state));
    assertThat(RowModelFailure.transientDatabase(batch)).isFalse();
    assertThat(RowModelFailure.transientDatabase(new SQLException("fixture", state))).isFalse();
  }

  static Stream<Arguments> permanentConnections() {
    // pgJDBC 42.7.12: MakeSSL, SslMode and ConnectionFactoryImpl.
    return Stream.of(
        arguments("TLS", new PSQLException(GT.tr("The hostname {0} could not be verified by hostnameverifier {1}.",
            "db.invalid", "PgjdbcHostnameVerifier"), PSQLState.CONNECTION_FAILURE)),
        arguments("sslmode", new PSQLException(GT.tr("Invalid sslmode value: {0}", "invalid"),
            PSQLState.CONNECTION_UNABLE_TO_CONNECT)),
        arguments("empty SCRAM", new PSQLException(GT.tr(
            "The server requested SCRAM-based authentication, but the password is an empty string."),
            PSQLState.CONNECTION_REJECTED)),
        arguments("missing SCRAM", new PSQLException(GT.tr(
            "The server requested SCRAM-based authentication, but no password was provided."),
            PSQLState.CONNECTION_REJECTED)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("permanentConnections")
  void permanentDriverDiagnosisSurvivesPoolAndTransactionTimeout(String label, PSQLException driver) throws Exception {
    var failure = pool(driver);
    assertThat(RowModelFailure.transientDatabase(failure)).isFalse();
    assertThat(RowModelFailure.retryAfter(failure)).isNull();
    assertThat(RowModelFailure.transientDatabase(new TransactionTimedOutException("deadline", failure))).isFalse();
  }

  @Test void eofRequiresDriverTransportEvidenceAndDoesNotOverridePermanentDiagnosis() {
    var eof = new java.io.EOFException();
    assertThat(RowModelFailure.transientDatabase(eof)).isFalse();
    assertThat(RowModelFailure.transientDatabase(new SQLException("read", "08006", eof))).isFalse();
    assertThat(RowModelFailure.transientDatabase(new PSQLException("read", PSQLState.DATA_ERROR, eof))).isFalse();
    var read = new PSQLException("read", PSQLState.CONNECTION_FAILURE, eof);
    read.setNextException(new SQLException("denied", "42501"));
    assertThat(RowModelFailure.transientDatabase(translated(read))).isFalse();
  }

  @Test void onlyTheDriverCanDiagnoseACauselessTransportFailure() {
    var timeout = GT.tr("Connection attempt timed out.");
    assertThat(RowModelFailure.transientDatabase(new SQLException(timeout, "08001"))).isFalse();
    assertThat(RowModelFailure.transientDatabase(new PSQLException(timeout, PSQLState.CONNECTION_FAILURE))).isFalse();
    assertThat(RowModelFailure.transientDatabase(new PSQLException(
        new ServerErrorMessage("SFATAL\0C08001\0M" + timeout + "\0\0")))).isFalse();
  }

  @Test void driverConnectionDiagnosticsMatchOriginalAndLocalizedMessages() {
    java.util.Map.of(
        "This connection has been closed.", PSQLState.CONNECTION_DOES_NOT_EXIST,
        "Connection has been closed.", PSQLState.CONNECTION_DOES_NOT_EXIST,
        "PGStream is closed", PSQLState.CONNECTION_DOES_NOT_EXIST,
        "Connection attempt timed out.", PSQLState.CONNECTION_UNABLE_TO_CONNECT
    ).forEach((message, state) -> {
      for (String diagnostic : java.util.List.of(message, GT.tr(message))) {
        assertThat(RowModelFailure.transientDatabase(new PSQLException(diagnostic, state))).as(message).isTrue();
        assertThat(RowModelFailure.transientDatabase(new PSQLException(diagnostic + " extra", state))).isFalse();
      }
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"22001","23505","28P01","3D000","3F000","42P01","42501","0A000","XX001","F0000","08P01"})
  void permanentFactsWinOnEitherBranch(String state) {
    var denied = new SQLException("fixture", state);
    assertThat(RowModelFailure.transientDatabase(new TransactionTimedOutException("deadline", denied))).isFalse();
    var outage = new SQLException("fixture", "08006", new SocketTimeoutException());
    outage.setNextException(denied);
    assertThat(RowModelFailure.transientDatabase(outage)).isFalse();
    var batch = new SQLException("fixture", "53300", denied);
    batch.setNextException(new SQLTimeoutException());
    assertThat(RowModelFailure.transientDatabase(batch)).isFalse();
  }

  @Test void noRetryOnCancellationUnknownReasonOrPoolAuthenticationFailure() throws Exception {
    assertThat(RowModelFailure.transientDatabase(cancelled("canceling statement due to user request"))).isFalse();
    assertThat(RowModelFailure.transientDatabase(cancelled("unproven"))).isFalse();
    assertThat(RowModelFailure.transientDatabase(pool(new PSQLException(
        new ServerErrorMessage("SFATAL\0C28P01\0Mdenied\0\0"))))).isFalse();
  }

  @Test void copiedCancellationStateDoesNotHideTheServerDiagnostic() throws Exception {
    var timeout = new PSQLException(new ServerErrorMessage(
        "SERROR\0C57014\0Mcanceling statement due to statement timeout\0\0"));
    assertThat(RowModelFailure.transientDatabase(pool(timeout))).isTrue();
    assertThat(RowModelFailure.transientDatabase(translated(
        new PSQLException("statement timeout", PSQLState.QUERY_CANCELED)))).isTrue();
  }

  @Test void onlyProvenOutagesResume() {
    for (var fact : java.util.List.of(new SocketTimeoutException(), new ConnectException(),
        new SocketException("Connection reset"), new SQLTimeoutException()))
      assertThat(RowModelFailure.transientDatabase(new RuntimeException(fact))).as(fact.getClass().getName()).isTrue();
    for (var fact : java.util.List.of(new CancellationException(), new InterruptedException(),
        new javax.net.ssl.SSLHandshakeException("invalid TLS"), new java.security.cert.CertificateException(),
        new java.security.DigestException(), new IllegalArgumentException(), new SQLInvalidAuthorizationSpecException()))
      assertThat(RowModelFailure.transientDatabase(new SQLException("fixture", "08001", fact)))
          .as(fact.getClass().getName()).isFalse();
    assertThat(RowModelFailure.transientDatabase(new SQLException("fixture", "ZZ999"))).isFalse();
    assertThat(RowModelFailure.transientDatabase(new SQLTransientException())).isFalse();
    assertThat(RowModelFailure.transientDatabase(new SocketException("unknown"))).isFalse();
  }

  @Test void malformedGraphsDoNotAuthorizeRetries() {
    var cycle = new SQLException("fixture", "08006");
    cycle.setNextException(new SQLException(cycle));
    assertThat(RowModelFailure.transientDatabase(cycle)).isFalse();
    var deep = new SQLException("fixture", "08006");
    for (int i = 0; i < 64; i++) deep.setNextException(new SQLException());
    assertThat(RowModelFailure.transientDatabase(deep)).isFalse();
  }
}

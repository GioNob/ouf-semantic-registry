package it.comune.trieste.ouf.semantic;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Publications and the discovery job queue are database-wide, including across tenants. */
public final class IsolatedSemanticDatabase implements AutoCloseable {
  private final String name = "semantic_test_" + UUID.randomUUID().toString().replace("-", "");
  private final String url = Objects.requireNonNull(System.getenv("OUF_SEM_DB_URL"));

  void register(DynamicPropertyRegistry properties) throws SQLException {
    String isolated = create();
    properties.add("spring.datasource.url", () -> isolated);
  }

  /** One database can outlive several successive Spring contexts. */
  public String create() throws SQLException {
    try (var connection = admin(); var ddl = connection.createStatement()) {
      ddl.execute("create database " + name);
    }
    String[] parts = url.split("\\?", 2);
    String isolated = parts[0].substring(0, parts[0].lastIndexOf('/') + 1) + name;
    return parts.length == 1 ? isolated : isolated + "?" + parts[1];
  }

  void verify(DataSource source) throws SQLException {
    try (var connection = source.getConnection(); var check = connection.createStatement();
         var current = check.executeQuery("select current_database()")) {
      if (!current.next() || !name.equals(current.getString(1))) throw new AssertionError("Test database mismatch");
    }
  }

  void release(DataSource source) throws SQLException {
    verify(source);
    source.unwrap(HikariDataSource.class).close();
    close();
  }

  @Override public void close() throws SQLException {
    try (var connection = admin(); var ddl = connection.createStatement()) {
      ddl.execute("drop database " + name + " with (force)");
    }
  }

  private Connection admin() throws SQLException {
    return DriverManager.getConnection(url, System.getenv("OUF_SEM_DB_USER"), System.getenv("OUF_SEM_DB_PASSWORD"));
  }
}

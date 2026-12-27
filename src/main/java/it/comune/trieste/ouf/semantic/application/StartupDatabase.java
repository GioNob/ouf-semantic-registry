package it.comune.trieste.ouf.semantic.application;

import java.util.concurrent.*;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Only the database observer initializes storage. No connection is held between probes. */
@Component
public final class StartupDatabase {
  private final DataSource source;
  private final ObjectProvider<Flyway> migrations;
  private final DiscoveryService discovery;
  private final ObjectProvider<MirrorDomainProjection> projection;
  private volatile boolean started;

  StartupDatabase(DataSource source, ObjectProvider<Flyway> migrations, DiscoveryService discovery,
      ObjectProvider<MirrorDomainProjection> projection) {
    if (source instanceof com.zaxxer.hikari.HikariDataSource pool
        && (pool.getPassword() == null || pool.getPassword().isBlank() || pool.getPassword().equals("${OUF_SEM_DB_PASSWORD}")))
      throw new IllegalStateException("OUF_SEM_DB_PASSWORD is required");
    this.source = source;
    this.migrations = migrations;
    this.discovery = discovery;
    this.projection = projection;
  }

  public boolean started() { return started; }

  public boolean probe() throws SQLException {
    // Interrupt only this checkout, without changing Hikari's shared timeout or cancelling a migration.
    var validation = new FutureTask<>(() -> {
      try (var connection = source.getConnection()) {
        return connection != null && connection.isValid(2);
      }
    });
    Thread.startVirtualThread(validation);
    try {
      if (!validation.get(5, TimeUnit.SECONDS)) return false;
    } catch (TimeoutException timeout) {
      return false;
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      return false;
    } catch (ExecutionException failed) {
      if (failed.getCause() instanceof SQLException sql) throw sql;
      throw new IllegalStateException("Database validation failed", failed.getCause());
    } finally {
      validation.cancel(true);
    }
    if (!started) {
      migrations.ifAvailable(Flyway::migrate);
      discovery.initializeFrame();
      projection.ifAvailable(MirrorDomainProjection::rebuild);
      started = true;
    }
    return true;
  }
}

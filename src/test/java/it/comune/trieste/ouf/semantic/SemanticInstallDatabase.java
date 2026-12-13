package it.comune.trieste.ouf.semantic;

import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.PGConnection;

/** Disposable PostgreSQL 17 fixture. Only the test harness can create roles and databases. */
final class SemanticInstallDatabase implements AutoCloseable {
  private final String suffix = UUID.randomUUID().toString().replace("-", "");
  final String database = "fixture_" + suffix;
  final String application = "app_" + suffix;
  final String password = UUID.randomUUID().toString();
  private final String owner = "owner_" + suffix;
  private final String migration = "migration_" + suffix;
  private final String migrationPassword = UUID.randomUUID().toString();
  private final String ownerPassword = UUID.randomUUID().toString();
  private final DataSource control;
  final String url;

  SemanticInstallDatabase(DataSource control, Set<String> markers) throws SQLException {
    this.control = control;
    // Migration can fail before the application projection is created.
    markers.addAll(List.of(password, migrationPassword, ownerPassword));
    try (var connection = control.getConnection()) {
      var metadata = connection.getMetaData();
      if (metadata.getDatabaseMajorVersion() != 17) throw new AssertionError("PostgreSQL 17 required");
      var endpoint = URI.create(metadata.getURL().substring("jdbc:".length()));
      if (endpoint.getHost() == null || endpoint.getPort() < 1 || endpoint.getRawUserInfo() != null
          || endpoint.getRawQuery() != null) throw new AssertionError("Isolated fixture URL required");
      url = "jdbc:postgresql://" + endpoint.getRawAuthority() + "/" + database;
    }
  }

  void prepare(String omittedExtension) throws SQLException {
    try (var admin = control.getConnection(); var ddl = admin.createStatement()) {
      createLogin(admin, owner, ownerPassword);
      createLogin(admin, migration, migrationPassword);
      createLogin(admin, application, password);
      ddl.execute("create database " + database + " owner " + owner + " template template0");
    }
    try (var connection = DriverManager.getConnection(url, owner, ownerPassword);
         var ddl = connection.createStatement()) {
      for (String extension : new String[]{"pg_trgm", "pgcrypto"}) {
        if (!extension.equals(omittedExtension)) ddl.execute("create extension " + extension + " with schema public");
      }
      // The migrator may create objects in ouf_sem. Only the owner provisions extensions.
      ddl.execute("create schema ouf_sem");
      ddl.execute("grant usage, create on schema ouf_sem to " + migration);
      ddl.execute("grant usage on schema ouf_sem to " + application);
      if (omittedExtension == null) ddl.execute("grant create on database " + database + " to " + migration);
    }
  }

  private static void createLogin(Connection admin, String role, String value) throws SQLException {
    try (var ddl = admin.createStatement()) {
      ddl.execute("create role " + role + " login nosuperuser nocreatedb nocreaterole");
    }
    admin.unwrap(PGConnection.class).alterUserPassword(role, value.toCharArray(), "scram-sha-256");
  }

  Flyway flyway() {
    return Flyway.configure().dataSource(url, migration, migrationPassword)
        .schemas("ouf_sem").defaultSchema("ouf_sem").createSchemas(false).load();
  }

  void grantApplicationAccess() throws SQLException {
    try (var connection = DriverManager.getConnection(url, migration, migrationPassword);
         var ddl = connection.createStatement()) {
      ddl.execute("grant select on all tables in schema ouf_sem to " + application);
      ddl.execute("grant insert on ouf_sem.semantic_artifact, ouf_sem.artifact_revision, ouf_sem.audit_event to "
          + application);
      // V23 runs as the application role. FOR SHARE needs UPDATE on at least one column per table.
      ddl.execute("grant update (artifact_id) on ouf_sem.semantic_artifact to " + application);
      ddl.execute("grant update (revision_id) on ouf_sem.artifact_revision to " + application);
      ddl.execute("grant insert, delete on ouf_sem.revision_batch_term to " + application);
    }
  }

  @Override public void close() throws SQLException {
    try (var admin = control.getConnection(); var ddl = admin.createStatement()) {
      ddl.execute("drop database if exists " + database + " with (force)");
      for (var role : new String[]{application, migration, owner}) ddl.execute("drop role if exists " + role);
    }
  }
}

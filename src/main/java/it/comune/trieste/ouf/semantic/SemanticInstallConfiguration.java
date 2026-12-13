package it.comune.trieste.ouf.semantic;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.ConfigurationPropertyState;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@Configuration(proxyBeanMethods = false)
@Profile("install")
class SemanticInstallConfiguration {
  private static final String LOCATION = "spring.config.additional-location";
  private static final String PASSWORD = "spring.datasource.password";

  // Run after ConfigData (including profile groups), before creating clients or a connection pool.
  @Bean
  static BeanFactoryPostProcessor installPreflight(ConfigurableEnvironment env) {
    return factory -> {
      require(env.matchesProfiles("file-first") && !env.matchesProfiles("dev"), "spring.profiles.active");
      disabled(env, "providers.schema-gov", "OUF_SCHEMA_GOV_ENABLED");
      disabled(env, "providers.schema-gov.gateway-auth", "OUF_SCHEMA_GOV_GATEWAY_AUTH_ENABLED");
      disabled(env, "providers.ontopia-mirror", "OUF_ONTOPIA_MIRROR_ENABLED");
      disabled(env, "discovery-worker", "OUF_DISCOVERY_WORKER_ENABLED");
      disabled(env, "review-batch", "OUF_SEM_REVIEW_BATCH_ENABLED");
      disabled(env, "published-batch", "OUF_SEM_PUBLISHED_BATCH_ENABLED");
      require("false".equalsIgnoreCase(env.getProperty("ouf.iam.enabled", "false")), "ouf.iam.enabled");
      require("false".equalsIgnoreCase(env.getProperty("spring.flyway.enabled")), "spring.flyway.enabled");
      require("false".equalsIgnoreCase(env.getProperty("spring.main.lazy-initialization", "false")),
          "spring.main.lazy-initialization");

      String port = env.getProperty("server.port", "");
      require(port.matches("[1-9][0-9]{0,4}") && Integer.parseInt(port) <= 65535, "server.port");
      String url = env.getProperty("OUF_SEM_DB_URL", "");
      require(validUrl(url) && url.equals(env.getProperty("spring.datasource.url")), "OUF_SEM_DB_URL");
      String user = env.getProperty("OUF_SEM_DB_USER", "");
      require(!user.isBlank() && user.equals(env.getProperty("spring.datasource.username")), "OUF_SEM_DB_USER");
      require(!env.containsProperty("spring.datasource.jndi-name") && !env.containsProperty("spring.datasource.type"),
          "spring.datasource");
      require(!env.containsProperty("OUF_SEM_DB_PASSWORD"), PASSWORD);
      checkBinding(env);
    };
  }

  private static void disabled(ConfigurableEnvironment env, String option, String variable) {
    String key = "ouf.semantic." + option + ".enabled";
    // A profile literal must not silently mask an incompatible C3 request.
    require("false".equalsIgnoreCase(env.getProperty(variable, "false"))
        && "false".equalsIgnoreCase(env.getProperty(key)), key);
  }

  private static boolean validUrl(String url) {
    if (!url.startsWith("jdbc:postgresql://")) return false;
    try {
      URI db = URI.create(url.substring("jdbc:".length()));
      return db.getHost() != null && db.getPort() > 0 && db.getPort() <= 65535
          && db.getRawUserInfo() == null && db.getRawFragment() == null
          && db.getRawPath().matches("/[^/]+")
          && (db.getRawQuery() == null || db.getRawQuery().matches("sslmode=verify-full(&sslrootcert=[^&]+)?"));
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  private static String projectedLocation(ConfigurableEnvironment env) {
    var system = env.getPropertySources().get(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    if (!(system instanceof SystemEnvironmentPropertySource variables)
        || !(variables.getSource().get("SPRING_CONFIG_ADDITIONAL_LOCATION") instanceof String location)
        || !location.startsWith("file:/")) throw invalidConfig(LOCATION);

    // ConfigData may already contain the same path. Only the C3 projection may win.
    var key = ConfigurationPropertyName.of(LOCATION);
    for (var source : ConfigurationPropertySources.get(env)) {
      var property = source.getConfigurationProperty(key);
      if (property == null) continue;
      require(source.getUnderlyingSource() == system && location.equals(property.getValue()), LOCATION);
      return location;
    }
    throw invalidConfig(LOCATION);
  }

  private static void checkBinding(ConfigurableEnvironment env) {
    String location = projectedLocation(env);
    Path file;
    try {
      file = Path.of(URI.create(location));
      require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(file)
          && !Files.isWritable(file), LOCATION);
    } catch (IllegalArgumentException | SecurityException invalid) {
      throw invalidConfig(LOCATION);
    }

    var password = ConfigurationPropertyName.of(PASSWORD);
    var pool = ConfigurationPropertyName.of("spring.datasource.hikari");
    boolean found = false;
    for (var source : ConfigurationPropertySources.get(env)) {
      // Pool-specific properties can override even a correctly bound datasource.
      require(source.containsDescendantOf(pool) != ConfigurationPropertyState.PRESENT, pool.toString());
      var property = source.getConfigurationProperty(password);
      if (found || property == null) continue;
      try {
        require(property.getOrigin() instanceof TextResourceOrigin origin
            && origin.getResource().isFile() && Files.isSameFile(file, origin.getResource().getFile().toPath())
            && property.getValue() instanceof String value && !value.isBlank() && !value.contains("${"),
            PASSWORD);
        found = true;
      } catch (IOException invalid) {
        throw invalidConfig(PASSWORD);
      }
    }
    require(found, PASSWORD);
  }

  private static void require(boolean valid, String field) {
    if (!valid) throw invalidConfig(field);
  }

  private static IllegalStateException invalidConfig(String field) {
    return new IllegalStateException("code=SEM_INSTALL_INVALID field=" + field);
  }

  @Bean
  InitializingBean validateInstalledSchema(DataSource source, ConfigurableEnvironment env) {
    return () -> {
      var db = JdbcClient.create(source);
      boolean ready = db.sql("""
          select current_user::text = :role
             and has_schema_privilege(current_user, 'ouf_sem', 'USAGE')
             and not has_schema_privilege(current_user, 'ouf_sem', 'CREATE')
             and not exists (
               select 1 from (values
                 ('ouf_sem.flyway_schema_history', 'SELECT'),
                 ('ouf_sem.semantic_artifact', 'SELECT'),
                 ('ouf_sem.semantic_artifact', 'INSERT'),
                 ('ouf_sem.artifact_revision', 'SELECT'),
                 ('ouf_sem.artifact_revision', 'INSERT'),
                 ('ouf_sem.audit_event', 'INSERT'),
                 ('ouf_sem.artifact_active_revision', 'SELECT'),
                 ('ouf_sem.semantic_publication_member', 'SELECT'),
                 ('ouf_sem.semantic_publication_set', 'SELECT')
               ) as required(relation_name, access_mode)
               where has_table_privilege(current_user, to_regclass(relation_name), access_mode) is not true
             )
             and (select count(*) from pg_extension
                  where extnamespace = 'public'::regnamespace and extname in ('pg_trgm', 'pgcrypto')) = 2
          """).param("role", env.getRequiredProperty("OUF_SEM_DB_USER")).query(Boolean.class).single();
      require(ready, "storage.databases.schema");
      try {
        Flyway.configure().dataSource(source).schemas("ouf_sem").defaultSchema("ouf_sem")
            .createSchemas(false).ignoreMigrationPatterns(new String[0]).load().validate();
      } catch (FlywayException invalid) {
        throw invalidConfig("storage.databases.migrations");
      }
    };
  }

  @Bean
  SmartInitializingSingleton excludeOptionalRoutes(
      @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings) {
    // Some controllers also handle ordinary, non-batch requests. Keep their other mappings.
    var excluded = Set.of("/api/semantic/v1/references:resolve-batch", "/api/semantic/v1/proposal-commands/adopt");
    return () -> mappings.getHandlerMethods().keySet().stream()
        .filter(mapping -> mapping.getPatternValues().stream().anyMatch(path ->
            path.startsWith("/api/semantic/v1/discovery-requests")
                || path.startsWith("/api/semantic/v1/operations/discovery")
                || path.startsWith("/api/internal/v1/semantic/discovery")
                || excluded.contains(path)))
        .toList().forEach(mappings::unregisterMapping);
  }
}

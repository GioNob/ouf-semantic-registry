package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.semantic.application.StartupDatabase;
import jakarta.servlet.Filter;
import jakarta.servlet.http.*;
import java.sql.SQLException;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.*;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.health.contributor.*;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.*;
import org.springframework.core.Ordered;
import org.springframework.scheduling.annotation.Scheduled;

// The usual name: health groups chosen by an installation refer to "db".
@Configuration(value="dbHealthIndicator", proxyBeanMethods=false)
class StartupAvailability implements HealthIndicator, ApplicationRunner {
  final StartupCheck database;
  private final IamKeys iam;
  private volatile boolean observing;

  StartupAvailability(ObjectProvider<StartupDatabase> storage, ObjectProvider<IamKeys> decoder, Clock startupClock) {
    iam = decoder.getIfAvailable();
    database = new StartupCheck(startupClock, 10, () -> {
      try {
        if (storage.getObject().probe()) return;
      } catch (SQLException | RuntimeException unavailable) {
        // Never expose driver messages, connection strings or migration contents.
        if (!(unavailable instanceof java.sql.SQLTransientException)) throw new StartupCheck.Invalid();
      }
      throw new StartupCheck.Waiting();
    });
  }

  @Bean static Clock startupClock() { return Clock.systemUTC(); }
  @Bean static FlywayMigrationStrategy deferredMigration() { return flyway -> {}; }

  @Override public void run(ApplicationArguments arguments) {
    if (iam != null) iam.check.poll();
    database.poll();
    observing = true;
  }

  // Reuse the module scheduler. Neither network I/O nor migration occupies its worker.
  @Scheduled(fixedDelay = 1000)
  void observe() {
    if (!observing) return;
    if (iam != null) iam.check.dispatch();
    database.dispatch();
  }

  private boolean iamReady() { return iam == null || iam.ready(); }

  @Override public Health health() {
    var db = database.result();
    boolean ready = db.started() && db.failures() < 2 && iamReady();
    var health = ready ? Health.up() : Health.outOfService();
    if (db.state() != StartupCheck.State.READY) health.withDetail("DATABASE", db.state().name());
    if (iam != null && (!iam.ready() || iam.check.state() != StartupCheck.State.READY))
      health.withDetail(iam.function(), iam.check.state() == StartupCheck.State.INVALID ? "INVALID" : "WAITING");
    return health.build();
  }

  @Bean FilterRegistrationBean<Filter> startupBarrier() {
    Filter filter = (request, response, chain) -> {
      var r = (HttpServletRequest) request;
      var path = r.getRequestURI().substring(r.getContextPath().length());
      if (path.equals("/actuator/health") || path.startsWith("/actuator/health/")
          || database.result().started() && iamReady()) {
        chain.doFilter(request, response);
      } else {
        var s = (HttpServletResponse) response;
        s.setHeader("X-OUF-Startup", "waiting");
        s.setHeader("Retry-After", "5");
        s.setStatus(503);
      }
    };
    var registration = new FilterRegistrationBean<>(filter);
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
    return registration;
  }
}

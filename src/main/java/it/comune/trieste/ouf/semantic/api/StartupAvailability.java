package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.semantic.application.StartupDatabase;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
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
  private static final String CHALLENGE = "OUF-TLS-Challenge";
  @org.springframework.beans.factory.annotation.Value("${ouf.semantic.tls.renewer-sha256:}")
  String renewer;
  @org.springframework.beans.factory.annotation.Autowired
  ObjectProvider<RowModelGateway> gateway;
  private long nextProbe = System.nanoTime();

  private synchronized long remaining() {
    return Math.max(0, (nextProbe - System.nanoTime() + 999_999_999L) / 1_000_000_000L);
  }

  private synchronized void defer(java.time.Duration delay) {
    if (delay.compareTo(java.time.Duration.ofSeconds(15)) > 0) {
      long nanos = delay.getSeconds() >= Long.MAX_VALUE / 1_000_000_000L ? Long.MAX_VALUE - 1_000_000_000L : delay.toNanos();
      nextProbe = System.nanoTime() + nanos;
    }
  }

  private synchronized boolean admit() {
    long now = System.nanoTime();
    if (now - nextProbe < 0) return false;
    nextProbe = now + java.time.Duration.ofSeconds(15).toNanos();
    return true;
  }

  private boolean authorized(HttpServletRequest request) {
    if (!request.isSecure() || renewer == null || !renewer.matches("[a-f0-9]{64}")
        || !(request.getAttribute("jakarta.servlet.request.X509Certificate")
            instanceof java.security.cert.X509Certificate[] chain) || chain.length == 0) return false;
    try {
      chain[0].checkValidity();
      return renewer.equals(java.util.HexFormat.of().formatHex(
          java.security.MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded())));
    } catch (java.security.GeneralSecurityException invalid) { return false; }
  }

  private boolean challenge(HttpServletRequest request, HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    if (!authorized(request)) {
      response.setStatus(403);
      return false;
    }
    String nonce = request.getHeader(CHALLENGE);
    if (!"GET".equals(request.getMethod()) || request.getQueryString() != null
        || request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null
        || !nonce.matches("[0-9a-f]{32}") || !java.util.Collections.list(request.getHeaders(CHALLENGE)).equals(java.util.List.of(nonce))) {
      response.setStatus(400);
      return false;
    }
    if (!admit()) {
      response.setHeader("Retry-After", Long.toString(remaining()));
      response.setStatus(429);
      return false;
    }
    try {
      var proof = gateway.getObject().tlsProbe();
      response.setHeader("OUF-TLS-iam", proof.iam());
      response.setHeader("OUF-TLS-gateway", proof.gateway());
      response.setHeader("OUF-TLS-ca", proof.authority());
      response.setHeader(CHALLENGE, nonce);
      return true;
    } catch (RowModelGateway.Unavailable delayed) {
      defer(delayed.retryAfter);
      response.setHeader("Retry-After", Long.toString(remaining()));
      response.setStatus(503);
      return false;
    } catch (RuntimeException unavailable) {
      response.setStatus(503);
      return false;
    }
  }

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
      if (path.equals("/actuator/health/readiness") && r.getHeader(CHALLENGE) != null
          && !challenge(r, (HttpServletResponse) response)) return;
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

package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.semantic.application.OwnerDeadline;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.web.util.ContentCachingResponseWrapper;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/** Hold the synchronous response until serialization finishes. Only one side can publish. */
final class OwnerResponse {
  private static final String INTERNAL = "/api/internal/v1/semantic/";
  private static final String PUBLIC = "/api/semantic/v1/";
  private static final PathPattern[] SHORT = java.util.stream.Stream.of(
      INTERNAL + "discovery/**", INTERNAL + "consultation/**",
      PUBLIC + "discovery-requests/**", PUBLIC + "proposal-commands/**", PUBLIC + "search",
      PUBLIC + "artifacts", PUBLIC + "artifacts/{id}", PUBLIC + "approval-challenges",
      PUBLIC + "revisions/{id}:validate")
      .map(PathPatternParser.defaultInstance::parse).toArray(PathPattern[]::new);
  private static final PathPattern ASSESS = PathPatternParser.defaultInstance.parse(INTERNAL + "row-model/assess");
  private static final PathPattern CODELIST = PathPatternParser.defaultInstance.parse(INTERNAL + "row-model/codelist");
  // Leave time for the container to flush the waiting response.
  private static final long FLUSH_NANOS = Duration.ofMillis(100).toNanos();

  static Duration budget(HttpServletRequest request) {
    if (!"POST".equals(request.getMethod()) && !"GET".equals(request.getMethod())) return null;
    var path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    if (ASSESS.matches(path) || CODELIST.matches(path)) return OwnerDeadline.ROWS;
    for (var pattern : SHORT) if (pattern.matches(path)) return OwnerDeadline.INTERACTIVE;
    return null;
  }

  static void handle(HttpServletRequest request, HttpServletResponse response, FilterChain chain, long started)
      throws IOException, ServletException {
    var budget = budget(request);
    if (budget == null) {
      chain.doFilter(request, response);
      return;
    }
    try (var deadline = new OwnerDeadline(budget, System::nanoTime, started)) {
      new OwnerResponse(response, deadline).run(request, chain);
    }
  }

  private final HttpServletResponse target;
  private final OwnerDeadline deadline;
  private final CountDownLatch finished = new CountDownLatch(1);
  private boolean closed;

  private OwnerResponse(HttpServletResponse target, OwnerDeadline deadline) {
    this.target = target;
    this.deadline = deadline;
  }

  // ContentCachingResponseWrapper buffers bytes but delegates status and headers immediately.
  // Serialize those accesses with expiry, including reset and error paths from security filters.
  private HttpServletResponse guarded() {
    return (HttpServletResponse) Proxy.newProxyInstance(HttpServletResponse.class.getClassLoader(),
        new Class<?>[]{HttpServletResponse.class}, (proxy, method, args) -> {
          synchronized (this) {
            if (closed && method.getReturnType() == void.class) return null;
            try { return method.invoke(target, args); }
            catch (InvocationTargetException error) { throw error.getCause(); }
          }
        });
  }

  private void run(HttpServletRequest request, FilterChain chain)
      throws ServletException, IOException {
    if (deadline.remainingNanos() <= FLUSH_NANOS) {
      expire();
      return;
    }
    var buffered = new ContentCachingResponseWrapper(guarded()) {
      // sendError and sendRedirect can also attempt to copy a cached body.
      @Override protected void copyBodyToResponse(boolean complete) throws IOException {
        synchronized (OwnerResponse.this) {
          if (!closed) super.copyBodyToResponse(complete);
        }
      }
    };
    Thread.startVirtualThread(() -> {
      try {
        if (!finished.await(deadline.remainingNanos() - FLUSH_NANOS, TimeUnit.NANOSECONDS)) expire();
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
      } catch (IOException disconnected) {
        // The client is gone. Never publish a second response.
      }
    });
    try {
      try {
        chain.doFilter(request, buffered);
      } catch (ServletException | RuntimeException failure) {
        if (!timedOut(failure)) throw failure;
        expire();
        return;
      }
      synchronized (this) {
        if (deadline.remainingNanos() <= FLUSH_NANOS) expire();
        if (!closed) buffered.copyBodyToResponse();
        closed = true;
      }
    } finally {
      synchronized (this) {
        closed = true;
        finished.countDown();
      }
    }
  }

  private static boolean timedOut(Throwable failure) {
    for (int i = 0; i < 16 && failure != null; i++, failure = failure.getCause()) {
      if (failure instanceof org.springframework.transaction.TransactionTimedOutException
          || failure instanceof org.springframework.dao.QueryTimeoutException
          || failure instanceof java.sql.SQLTimeoutException) return true;
    }
    return false;
  }

  private synchronized void expire() throws IOException {
    if (closed || target.isCommitted()) return;
    closed = true;
    deadline.expire();
    String retry = target.getHeader("Retry-After");
    String correlation = target.getHeader(RequestObservabilityFilter.CORRELATION_HEADER);
    target.reset();
    target.setStatus(503);
    target.setHeader("Retry-After", retry == null ? "5" : retry);
    target.setHeader("Cache-Control", "no-store");
    if (correlation != null) target.setHeader(RequestObservabilityFilter.CORRELATION_HEADER, correlation);
    target.setContentLength(0);
    target.flushBuffer();
  }
}

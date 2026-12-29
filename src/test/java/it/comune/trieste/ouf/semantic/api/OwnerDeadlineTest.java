package it.comune.trieste.ouf.semantic.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import it.comune.trieste.ouf.semantic.application.OwnerDeadline;
import java.time.Duration;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class OwnerDeadlineTest {
  @Test void routeBudgetsCoverBothChannelsAndExcludeReadinessAndOperations() {
    String internal = "/api/internal/v1/semantic/";
    for (String route : new String[]{"row-model/assess", "row-model/codelist"})
      assertThat(OwnerResponse.budget(new MockHttpServletRequest("POST", internal + route)))
          .isEqualTo(Duration.ofSeconds(45));
    for (String route : new String[]{"discovery/assess", "discovery/row-classes", "discovery/request",
        "discovery/status", "discovery/candidates", "consultation/search", "consultation/search-batch",
        "consultation/get"})
      assertThat(OwnerResponse.budget(new MockHttpServletRequest("POST", internal + route)))
          .isEqualTo(Duration.ofSeconds(10));
    for (String route : new String[]{"search", "discovery-requests", "discovery-requests/id",
        "discovery-requests/id/candidates", "discovery-requests/id/candidates/id:adopt",
        "proposal-commands/adopt", "proposal-commands/create", "proposal-commands/read",
        "proposal-commands/validate", "proposal-commands/review", "approval-challenges", "artifacts",
        "revisions/id:validate"})
      assertThat(OwnerResponse.budget(new MockHttpServletRequest("POST", "/api/semantic/v1/" + route)))
          .isEqualTo(Duration.ofSeconds(10));
    assertThat(OwnerResponse.budget(new MockHttpServletRequest("HEAD", internal + "row-model/assess"))).isNull();
    assertThat(OwnerResponse.budget(new MockHttpServletRequest("GET", "/api/semantic/v1/operations/discovery/drain"))).isNull();
  }

  @Test void expiredRowWorkCannotPublishALateResultOrDispatchAgain() throws Exception {
    var request = new MockHttpServletRequest("POST", "/api/internal/v1/semantic/row-model/assess");
    var response = new MockHttpServletResponse();
    OwnerResponse.handle(request, response, (in, out) -> {
      assertThat(OwnerDeadline.limit(Duration.ofSeconds(40))).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(2));
      out.getWriter().write("ready");
    }, System.nanoTime() - Duration.ofSeconds(43).toNanos());
    assertThat(response.getContentAsString()).isEqualTo("ready");
    var expired = new MockHttpServletResponse();
    expired.setHeader("Retry-After", "2678400");
    OwnerResponse.handle(request, expired, (in, out) -> {
      throw new AssertionError("expired request dispatched");
    }, System.nanoTime() - Duration.ofSeconds(45).toNanos());
    assertThat(expired.getStatus()).isEqualTo(503);
    assertThat(expired.getHeader("Retry-After")).isEqualTo("2678400");
    assertThat(expired.getContentAsString()).isEmpty();
  }

  @Test void preservesCompletedResultsDenialsAndLongWaitsAndCleansUpTheThread() throws Exception {
    var filter = new RequestObservabilityFilter(new SimpleMeterRegistry());
    for (int status : new int[]{200, 403, 429, 503}) {
      var request = new MockHttpServletRequest("GET", "/app/api/semantic/v1/search");
      request.setContextPath("/app");
      var response = new MockHttpServletResponse();
      filter.doFilter(request, response, (in, out) -> {
        assertThat(OwnerDeadline.limit(Duration.ofSeconds(40))).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(10));
        var http = (jakarta.servlet.http.HttpServletResponse) out;
        http.setStatus(status);
        if (status >= 429) http.setHeader("Retry-After", "2678400");
        out.getOutputStream().write("{}".getBytes());
        out.flushBuffer();
      });
      assertThat(response.getStatus()).isEqualTo(status);
      assertThat(response.getContentAsString()).isEqualTo("{}");
      if (status >= 429) assertThat(response.getHeader("Retry-After")).isEqualTo("2678400");
      assertThat(OwnerDeadline.limit(Duration.ofSeconds(40))).isEqualTo(Duration.ofSeconds(40));
    }
  }

  @Test void transactionTimeoutBeforeTheDeadlineAlsoReturnsWait() throws Exception {
    var filter = new RequestObservabilityFilter(new SimpleMeterRegistry());
    var request = new MockHttpServletRequest("POST", "/api/semantic/v1/proposal-commands/create");
    var response = new MockHttpServletResponse();
    filter.doFilter(request, response, (in, out) -> {
      throw new jakarta.servlet.ServletException(new org.springframework.transaction.TransactionTimedOutException("late"));
    });
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader("Retry-After")).isEqualTo("5");
  }

  @Test void columnAssessmentReturnsWaitEvenWhileSecondPhaseIsBlocked() throws Exception {
    var filter = new RequestObservabilityFilter(new SimpleMeterRegistry());
    var request = new MockHttpServletRequest("POST", "/api/internal/v1/semantic/discovery/assess");
    var sent = new CountDownLatch(1);
    var response = new MockHttpServletResponse() {
      @Override public void flushBuffer() {
        super.flushBuffer();
        sent.countDown();
      }
    };
    var finish = new CountDownLatch(1);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var work = executor.submit(() -> {
        filter.doFilter(request, response, (in, out) -> {
          out.getWriter().write("partial");
          try { finish.await(); }
          catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
          out.getWriter().write("late");
          ((jakarta.servlet.http.HttpServletResponse) out).sendError(400);
        });
        return null;
      });
      try {
        assertThat(sent.await(10500, TimeUnit.MILLISECONDS)).isTrue();
      } finally {
        finish.countDown();
      }
      work.get();
      assertThat(response.getStatus()).isEqualTo(503);
      assertThat(response.getHeader("Retry-After")).isEqualTo("5");
      assertThat(response.getContentAsString()).doesNotContain("partial", "late");
    }
  }
}

package it.comune.trieste.ouf.semantic.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class TableDiscoveryApiBodyLimitTest {
  private static final int LIMIT = 64 * 1024;

  @ParameterizedTest
  @ValueSource(strings = {"row-classes", "assess"})
  void rejectsOversizeBeforeReadingTheWholeBody(String route) throws Exception {
    var delegation = mock(SemanticDiscoveryDelegation.class);
    var assessments = mock(DiscoveryAssessmentService.class);
    when(delegation.verify(isNull(), anyString(), anyString(), any(byte[].class))).thenThrow(new SecurityException());
    var api = new TableDiscoveryApi(delegation, assessments, new ObjectMapper());
    String path = "/api/internal/v1/semantic/discovery/" + route;
    for (long declared : new long[]{LIMIT + 1L, -1L}) {
      var consumed = new AtomicInteger();
      var http = MockMvcBuilders.standaloneSetup(api)
          .addFilters(body(declared, LIMIT * 2, consumed), new TableDiscoveryRequestFilter()).build();
      http.perform(post(path).contentType(MediaType.APPLICATION_JSON)).andExpect(status().is(413))
          .andExpect(jsonPath("$.code").value("SEM_DISCOVERY_BODY_TOO_LARGE"));
      assertThat(consumed.get()).isEqualTo(declared < 0 ? LIMIT + 1 : 0);
    }
    verifyNoInteractions(delegation, assessments);

    var consumed = new AtomicInteger();
    var http = MockMvcBuilders.standaloneSetup(api)
        .addFilters(body(-1, LIMIT, consumed), new TableDiscoveryRequestFilter()).build();
    http.perform(post(path).contentType("application/json; charset=UTF-8")).andExpect(status().isForbidden());
    assertThat(consumed.get()).isEqualTo(LIMIT);
    verify(delegation).verify(isNull(), eq(path), eq("ouf.semantic.discovery." + route), argThat(bytes -> bytes.length == LIMIT));
    verifyNoInteractions(assessments);
  }

  @ParameterizedTest
  @ValueSource(strings = {"row-classes", "assess"})
  void rejectsNonJsonBeforeOpeningTheBodyOrInvokingMvc(String route) throws Exception {
    var delegation = mock(SemanticDiscoveryDelegation.class);
    var assessments = mock(DiscoveryAssessmentService.class);
    var api = new TableDiscoveryApi(delegation, assessments, new ObjectMapper());
    Filter untouchedBody = (request, response, chain) -> chain.doFilter(
        new HttpServletRequestWrapper((HttpServletRequest) request) {
          @Override public long getContentLengthLong() { return LIMIT + 1L; }
          @Override public ServletInputStream getInputStream() { throw new AssertionError("Body opened"); }
        }, response);
    Filter downstream = (request, response, chain) -> { throw new AssertionError("Request passed to MVC"); };
    var http = MockMvcBuilders.standaloneSetup(api)
        .addFilters(untouchedBody, new TableDiscoveryRequestFilter(), downstream).build();
    String path = "/api/internal/v1/semantic/discovery/" + route;
    for (String contentType : new String[]{"multipart/form-data; boundary=fixture", "application/x-www-form-urlencoded"}) {
      http.perform(post(path).contentType(contentType))
          .andExpect(status().isUnsupportedMediaType())
          .andExpect(jsonPath("$.code").value("SEM_DISCOVERY_UNSUPPORTED_MEDIA_TYPE"));
    }
    http.perform(post(path)).andExpect(status().isUnsupportedMediaType());
    verifyNoInteractions(delegation, assessments);
  }

  private static Filter body(long declared, int size, AtomicInteger consumed) {
    return (request, response, chain) -> chain.doFilter(new HttpServletRequestWrapper((HttpServletRequest) request) {
      @Override public long getContentLengthLong() { return declared; }
      @Override public ServletInputStream getInputStream() {
        return new DelegatingServletInputStream(new InputStream() {
          @Override public int read() {
            if (consumed.get() == size) return -1;
            consumed.incrementAndGet();
            return 'x';
          }
        });
      }
    }, response);
  }
}

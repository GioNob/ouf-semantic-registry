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
      var http = MockMvcBuilders.standaloneSetup(api).addFilters(body(declared, LIMIT * 2, consumed)).build();
      http.perform(post(path)).andExpect(status().is(413))
          .andExpect(jsonPath("$.code").value("SEM_DISCOVERY_BODY_TOO_LARGE"));
      assertThat(consumed.get()).isEqualTo(declared < 0 ? LIMIT + 1 : 0);
    }
    verifyNoInteractions(delegation, assessments);

    var consumed = new AtomicInteger();
    var http = MockMvcBuilders.standaloneSetup(api).addFilters(body(-1, LIMIT, consumed)).build();
    http.perform(post(path)).andExpect(status().isForbidden());
    assertThat(consumed.get()).isEqualTo(LIMIT);
    verify(delegation).verify(isNull(), eq(path), eq("ouf.semantic.discovery." + route), argThat(bytes -> bytes.length == LIMIT));
    verifyNoInteractions(assessments);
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

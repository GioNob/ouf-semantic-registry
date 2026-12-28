package it.comune.trieste.ouf.semantic.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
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

  @org.junit.jupiter.api.Test void canonicalArgumentsRejectAliasesAndExtraMembers() throws Exception {
    var mapper = TableDiscoveryDelegation.strict(new ObjectMapper());
    var request = mapper.createObjectNode().put("analysisId", "a".repeat(64)).put("catalogHash", "b".repeat(64));
    request.putObject("profile").put("profileId", java.util.UUID.randomUUID().toString()).put("profileVersion", 1)
        .put("unitRef", "table:0").put("schemaHash", "c".repeat(64)).put("profileDigest", "d".repeat(64));
    var column = request.putObject("profileSummary").put("rowCount", 2).putArray("columns").addObject()
        .put("ordinal", 0).put("name", java.util.UUID.randomUUID().toString()).put("dataType", "STRING")
        .put("nonNullCount", 2);
    request.putArray("hints");
    var type = it.comune.trieste.ouf.semantic.application.TableDiscovery.RowClassesRequest.class;
    assertThat(TableDiscoveryDelegation.read(mapper, request, type).profileSummary().columns()).hasSize(1);
    org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() ->
        TableDiscoveryDelegation.read(mapper, request.deepCopy().put("profileRef", "alias"), type));
    column.remove("nonNullCount");
    org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() ->
        TableDiscoveryDelegation.read(mapper, request, type));
  }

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
  @org.junit.jupiter.api.Test void ownerLimitsAndExactTypes() throws Exception {
    var mapper = TableDiscoveryDelegation.strict(new ObjectMapper());
    var profile = new Profile(java.util.UUID.randomUUID().toString(), 1, "table:0", "a".repeat(64), "b".repeat(64));
    var summary = new ProfileSummary(1L, List.of(new Column(0, "Identità", DataType.STRING, 1L)));
    var eight = java.util.Collections.nCopies(8, "urn:test:p");
    var nine = java.util.Collections.nCopies(9, "urn:test:p");
    new RowClassesRequest("c".repeat(64), profile, "d".repeat(64), summary, eight);
    assertThatIllegalArgumentException().isThrownBy(() ->
        new RowClassesRequest("c".repeat(64), profile, "d".repeat(64), summary, nine));
    var transform = new Transform("IDENTITY", 1, mapper.createObjectNode());
    new Target(0, "urn:test:c", eight, transform);
    assertThatIllegalArgumentException().isThrownBy(() -> new Target(0, "urn:test:c", nine, transform));
    new it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context("x".repeat(512), List.of());
    assertThatIllegalArgumentException().isThrownBy(() ->
        new it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context("x".repeat(513), List.of()));
    var target = new TargetProfile(0, "urn:test:c", DataType.STRING, 1L, 1L, null);
    assertThatIllegalArgumentException().isThrownBy(() -> new TargetProfile(0, "urn:test:c", DataType.STRING, 1L, 2L, null));
    for (String invalid : List.of("TEXT", " STRING ")) {
      var node = mapper.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(target).put("dataType", invalid);
      assertThatIllegalArgumentException().isThrownBy(() -> TableDiscoveryDelegation.read(mapper, node, TargetProfile.class));
    }
  }
}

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
import it.comune.trieste.ouf.semantic.application.ReviewBatchGovernance;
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
    var summary=(com.fasterxml.jackson.databind.node.ObjectNode)request.get("profileSummary");
    summary.remove("rowCount");
    var reduced=TableDiscoveryDelegation.read(mapper,request,type);
    assertThat(mapper.valueToTree(reduced).get("profileSummary")).isEqualTo(summary);
    column.putNull("nonNullCount");
    assertThatIllegalArgumentException().isThrownBy(()->TableDiscoveryDelegation.read(mapper,request,type));
    column.remove("nonNullCount");
    summary.putNull("rowCount");
    assertThatIllegalArgumentException().isThrownBy(()->TableDiscoveryDelegation.read(mapper,request,type));
  }

  @org.junit.jupiter.api.Test void signedDispatchIsRequiredForReducedRanking() throws Exception {
    var mapper=new ObjectMapper();
    var receipts=mock(SemanticReadDelegation.class);
    var signed=mock(SemanticReadDelegation.SignedRead.class);
    var principal=mock(it.comune.trieste.ouf.authorization.PrincipalContext.class);
    when(principal.tenantId()).thenReturn("fixture");
    when(signed.principal()).thenReturn(principal);
    var owner=mock(it.comune.trieste.ouf.authorization.OwnerAuthorization.class);
    when(owner.principal()).thenReturn(principal);
    when(receipts.signed(any(),anyString())).thenReturn(signed);
    when(receipts.authorize(any(),eq(signed),anyString(),anyString())).thenReturn(owner);
    var api=new PublishedBatchApi(receipts,null,mapper,8,5,65536,262144);
    var search=mock(it.comune.trieste.ouf.semantic.application.ColumnSearch.class);
    org.springframework.test.util.ReflectionTestUtils.setField(api,"columnSearch",search);
    org.springframework.test.util.ReflectionTestUtils.setField(api,"columns",true);
    org.springframework.test.util.ReflectionTestUtils.setField(api,"liveCatalog",true);
    String cap=SemanticReadDelegation.BATCH;
    var envelope=mapper.createObjectNode().put("CapabilityID",cap).put("GatewayBindingRef","capability://"+cap)
        .put("OperationClass","READ").put("Owner","semantic");
    var args=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(getClass().getResourceAsStream("/column-request.json"));
    envelope.set("Arguments",args);
    args.remove("rowCount");
    for (var item:args.get("intents"))
      ((com.fasterxml.jackson.databind.node.ObjectNode)item).putObject("summary").put("dataType","STRING");
    var request=new org.springframework.mock.web.MockHttpServletRequest();
    request.setContent(mapper.writeValueAsBytes(envelope));
    assertThatIllegalArgumentException().isThrownBy(()->api.search(request)).withMessage("CSV_PROFILE_PROJECTION_MISMATCH");
    verifyNoInteractions(search);
    envelope.put("verification","PROFILE_VERIFIED");
    var verified=new org.springframework.mock.web.MockHttpServletRequest();
    verified.setContent(mapper.writeValueAsBytes(envelope));
    assertThat(api.search(verified).getStatusCode().value()).isEqualTo(200);
    verify(search).search(any(),any());
    args.put("rowCount",0);
    var mixed=new org.springframework.mock.web.MockHttpServletRequest();
    mixed.setContent(mapper.writeValueAsBytes(envelope));
    assertThatIllegalArgumentException().isThrownBy(()->api.search(mixed));
  }

  @org.junit.jupiter.api.Test void rejectionPermissionIsIndependentAndExplained() throws Exception {
    var spec=new ObjectMapper().valueToTree(new org.yaml.snakeyaml.Yaml().<Object>load(
        java.nio.file.Files.readString(java.nio.file.Path.of("openapi/semantic-ths-v1.yaml"))));
    var fields=spec.at("/components/schemas/PublishedTerm/properties");
    for (String field:List.of("datatype","unit","vocabularyRef")) assertThat(fields.has(field)).isTrue();
    var permissions=spec.findValue("x-ouf-human-capabilities");
    assertThat(permissions.at("/REJECTED/0").asText()).isEqualTo("ouf.semantic.reject");
    assertThat(permissions.at("/CHANGES_REQUESTED/0").asText()).isEqualTo("ouf.semantic.reject");
    var resolver=new TrustedActorResolver();
    var actor=new TrustedActorResolver.Actor("fixture","HUMAN",java.util.Set.of("ouf.semantic.approve"));
    var failure=org.junit.jupiter.api.Assertions.assertThrows(
        it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden.class,
        ()->resolver.require(actor,"ouf.semantic.reject"));
    var batches=mock(ReviewBatchGovernance.class);
    when(batches.isBatch(any(),any())).thenReturn(true);
    var decisions=List.of(
        new ReviewBatchGovernance.Choice(1,java.util.UUID.randomUUID(),"APPROVED",null),
        new ReviewBatchGovernance.Choice(2,java.util.UUID.randomUUID(),"REJECTED",null));
    when(batches.parse(any())).thenReturn(new ReviewBatchGovernance.Decision(
        "a".repeat(64),decisions));
    var req=new org.springframework.mock.web.MockHttpServletRequest();
    req.setContent("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var actors=spy(resolver);
    doReturn(actor).when(actors).actor(req);
    var ths=new SemanticTrustedHumanApi(null,null,actors,batches,new ObjectMapper(),null);
    var mixed=org.junit.jupiter.api.Assertions.assertThrows(
        it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden.class,
        ()->ths.decide(java.util.UUID.randomUUID(),req,new org.springframework.http.HttpHeaders()));
    assertThat(mixed.getMessage()).isEqualTo(failure.getMessage());
    verify(batches,never()).decide(any(),any(),any(),any(),any(),any());
    var response=new ProblemHandler().forbidden(failure,req);
    assertThat(response.getStatusCode().value()).isEqualTo(403);
    assertThat(response.getBody().getDetail()).contains("rifiutare","ouf.semantic.reject");
    assertThat(ProblemHandler.explanation("SEM_REVIEW_BATCH_ENUM_INCOMPLETE")).contains("almeno una voce");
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

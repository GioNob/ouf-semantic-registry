package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.application.CodelistExchangeTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.semantic.application.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class CodelistExchangeApiTest {
  private final ObjectMapper json = new ObjectMapper();
  private final RowModelRemote remote = mock(RowModelRemote.class);
  private final RowModelRemoteProperties settings = mock(RowModelRemoteProperties.class);
  private final RowModelApi api = new RowModelApi(remote,settings,
      new RowModelNegotiation(true,List.of(),false,true,List.of(),true),null);
  private final MockMvc mvc = MockMvcBuilders.standaloneSetup(api,new CodelistExchangeApi(api))
      .addFilters(new CodelistExchangeFilter())
      .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter()).build();

  private boolean missingPolicy, expiredPolicy;
  private ObjectNode send(String actor, JsonNode q) throws Exception {
    var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .request(org.springframework.http.HttpMethod.valueOf(q.path("method").asText()),q.path("path").asText());
    q.get("headers").properties().forEach(e -> request.header(e.getKey(),e.getValue().asText()));
    if (!q.get("body").isNull()) request.content(json.writeValueAsBytes(q.get("body")));
    var response = mvc.perform(request.with(req -> {
      TestAuthorization.bind(req,actor,"SERVICE",Set.of(q.get("scope").asText()));
      if (missingPolicy) req.getServletContext().removeAttribute(ServletAuthorization.RUNTIME);
      if (expiredPolicy) {
        var runtime = mock(LocalAuthorization.class);
        when(runtime.currentSnapshot()).thenThrow(new SecurityException("STALE_POLICY_BUNDLE"));
        req.getServletContext().setAttribute(ServletAuthorization.RUNTIME,runtime);
      }
      req.setSecure(true);
      req.setAttribute("jakarta.servlet.request.X509Certificate",
          new java.security.cert.X509Certificate[]{mock(java.security.cert.X509Certificate.class)});
      return req;
    })).andReturn().getResponse();
    var message = json.createObjectNode().put("status",response.getStatus());
    var headers = message.putObject("headers");
    for (String name : response.getHeaderNames()) headers.put(name,response.getHeader(name));
    var bytes = response.getContentAsByteArray();
    if (bytes.length == 0) message.putNull("body");
    else message.set("body",json.readTree(bytes));
    return message;
  }

  @Test void onlyExpiredPagesAskForRestart() throws Exception {
    when(settings.onboardingClient()).thenReturn("O");
    when(settings.tenant()).thenReturn("tenant-a");
    when(remote.prepareCodelist(any(),anyString(),any()))
        .thenThrow(new RowModelRemote.PagesExpired()).thenThrow(new RowModelRemote.Stale());
    var expired = send("O",V.at("/VERIFY/request"));
    assertEquals(409,expired.path("status").asInt());
    assertEquals(json.createObjectNode().put("code","CODELIST_PAGES_EXPIRED"),expired.get("body"));
    var conflict = send("O",V.at("/VERIFY/request"));
    assertEquals(409,conflict.path("status").asInt());
    assertTrue(conflict.get("body").isNull());
  }

  @Test void missingPolicyIsNotDenial() throws Exception {
    when(settings.onboardingClient()).thenReturn("O");
    when(settings.tenant()).thenReturn("tenant-a");
    assertEquals(403,send("other",V.at("/READY_VERIFY/request")).path("status").asInt());
    missingPolicy = true;
    for (String id : List.of("VERIFY","READY_VERIFY","PAGE_I","ARTIFACT_I_evidence"))
      assertEquals(503,send(id.endsWith("I") || id.startsWith("ARTIFACT") ? "I" : "O",
          V.get(id).get("request")).path("status").asInt(),id);
    missingPolicy = false;
    expiredPolicy = true;
    assertEquals(503,send("O",V.at("/READY_VERIFY/request")).path("status").asInt());
    assertEquals(503,send("O",V.at("/VERIFY/request")).path("status").asInt());
    var assess = (ObjectNode)V.at("/VERIFY/request").deepCopy();
    assess.put("path",assess.path("path").asText().replace("/codelist","/assess"));
    assertEquals(403,send("O",assess).path("status").asInt());
    verifyNoInteractions(remote);
  }

  @Test void ownerAndReaderRoutes() throws Exception {
    when(settings.onboardingClient()).thenReturn("O");
    when(settings.tenant()).thenReturn("tenant-a");
    org.springframework.test.util.ReflectionTestUtils.setField(api,"indexReaders","I,U");
    var routes = json.readTree(java.nio.file.Path.of("contracts/ouf.codelist-exchange.v1/routes.json").toFile()).get("routes");
    for (var entry : routes.properties()) {
      if (!"S".equals(entry.getValue().get("to").asText())) continue;
      String id = entry.getKey(), actor = entry.getValue().get("from").asText();
      var vector = V.get(id);
      var q = vector.get("request");
      var expected = vector.get("response");
      var body = expected.get("body").isNull() ? null : (ObjectNode)expected.get("body");
      reset(remote);
      when(remote.catalogResponse(any())).thenReturn(body);
      when(remote.verificationEpoch(anyString(),eq(q.at("/headers/OUF-Ready-Scope").asText()),anyString())).thenReturn(1L);
      org.mockito.stubbing.Answer<ObjectNode> fixture = call -> receive(id,call.getArgument(0,byte[].class));
      when(remote.artifact(any(),anyString(),any())).thenAnswer(fixture);
      when(remote.indexPage(any(),anyString(),any())).thenAnswer(fixture);
      when(remote.prepareCodelist(any(),anyString(),any())).thenAnswer(call -> {
        var result = fixture.answer(call);
        return (java.util.function.Supplier<ObjectNode>) () -> result;
      });
      var actual = send(actor,q);
      assertEquals(expected,actual,id);
      for (var change : vector.get("reject")) {
        var bad = mutate(vector,change);
        if (change.get("path").asText().startsWith("/request")) {
          var rejected = send(actor,bad.get("request"));
          assertTrue(rejected.get("status").asInt() >= 400,id + change);
          assertTrue(rejected.get("body").isNull());
        } else assertNotEquals(bad.get("response"),actual,id + change);
      }
      var withKey = (ObjectNode)q.deepCopy();
      ((ObjectNode)withKey.get("headers")).put("Idempotency-Key","forbidden");
      assertEquals(400,send(actor,withKey).get("status").intValue());
    }
  }

  @Test void pressureAndUnknownOutcomeRequireCurrentCapacity() throws Exception {
    when(settings.onboardingClient()).thenReturn("O");
    when(settings.tenant()).thenReturn("tenant-a");
    var q = (ObjectNode)V.at("/READY_VERIFY/request").deepCopy();
    String scope = q.at("/headers/OUF-Ready-Scope").asText();
    for (String cause : List.of("SOURCE_RATE_LIMITED","SOURCE_OUTCOME_UNKNOWN","SOURCE_UNAVAILABLE")) {
      ((ObjectNode)q.get("headers")).put("OUF-Ready-Cause",cause);
      when(remote.verificationEpoch("tenant-a",scope,cause)).thenReturn(0L,7L);
      var paused = send("O",q);
      assertEquals(cause.endsWith("LIMITED") ? 429 : 503,paused.get("status").asInt());
      assertEquals("5",paused.at("/headers/Retry-After").asText());
      var ready = send("O",q);
      assertEquals(204,ready.get("status").asInt());
      assertEquals("7",ready.at("/headers/OUF-Ready-Epoch").asText());
      assertEquals(cause,ready.at("/headers/OUF-Ready-Cause").asText());
    }
    ((ObjectNode)q.get("headers")).put("OUF-Ready-Cause","OTHER");
    assertEquals(400,send("O",q).get("status").asInt());
  }
}

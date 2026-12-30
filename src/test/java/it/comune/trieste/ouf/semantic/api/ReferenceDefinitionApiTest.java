package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.api.ReferenceDefinitionApi.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.semantic.application.*;
import java.security.cert.X509Certificate;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ReferenceDefinitionApiTest {
  private static final String REQUEST="{\"definitionId\":\"00000000-0000-4000-8000-000000000006\",\"version\":1}";
  private final ReferenceRevisions revisions=mock(ReferenceRevisions.class);
  private final ReferenceDefinitionApi api=new ReferenceDefinitionApi(revisions,"tenant-a","O","U");
  private final ObjectMapper json=new ObjectMapper();

  private MockHttpServletRequest request(String client) {
    var req=new MockHttpServletRequest("POST",PATH);
    req.setContentType("application/json");
    req.setContent(REQUEST.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    req.setSecure(true);
    req.setAttribute("jakarta.servlet.request.X509Certificate",new X509Certificate[]{mock(X509Certificate.class)});
    TestAuthorization.bind(req,client,"SERVICE",Set.of(READ));
    return req;
  }

  @Test void scopePeerClientTenantAndGrantRequired() {
    var req=request("O");
    req.setSecure(false);
    assertEquals(403,api.read(req).getStatusCode().value());
    req=request("O");
    req.removeAttribute("jakarta.servlet.request.X509Certificate");
    assertEquals(403,api.read(req).getStatusCode().value());
    assertEquals(403,api.read(request("M")).getStatusCode().value());
    req=request("U");
    req.setUserPrincipal(TestAuthorization.principal("U","SERVICE",Set.of()));
    assertEquals(403,api.read(req).getStatusCode().value());
    req=request("U");
    req.setUserPrincipal(TestAuthorization.principal("U","HUMAN",Set.of(READ)));
    assertEquals(403,api.read(req).getStatusCode().value());
    req=request("U");
    req.getServletContext().setAttribute(ServletAuthorization.RUNTIME,TestAuthorization.runtime("O","SERVICE",Set.of(READ)));
    assertEquals(403,api.read(req).getStatusCode().value());
    assertEquals(403,new ReferenceDefinitionApi(revisions,"tenant-b","O","U").read(request("O")).getStatusCode().value());
    assertEquals(401,api.read(new MockHttpServletRequest()).getStatusCode().value());
    verifyNoInteractions(revisions);
  }

  @Test void waitThenRecoverAndRecheckCurrentPolicy() throws Exception {
    var database=new ReferenceDatabaseErrors().databaseFailure(
        new org.springframework.jdbc.CannotGetJdbcConnectionException("private"));
    assertEquals(503,database.getStatusCode().value());
    assertEquals("5",database.getHeaders().getFirst("Retry-After"));
    var req=request("O");
    req.getServletContext().removeAttribute(ServletAuthorization.RUNTIME);
    assertEquals(Map.of("status","WAITING","code","REFERENCE_POLICY_WAIT","retryAfterSeconds",5),api.read(req).getBody());
    var result=new ReferenceDefinitionV1("sha256:"+"0".repeat(64),json.readTree("{}"));
    when(revisions.active(any())).thenThrow(new org.springframework.jdbc.CannotGetJdbcConnectionException("private"))
        .thenReturn(result);
    var paused=api.read(request("U"));
    assertEquals(503,paused.getStatusCode().value());
    assertEquals("5",paused.getHeaders().getFirst("Retry-After"));
    assertEquals(Map.of("status","WAITING","code","REFERENCE_INSTALL_WAIT","retryAfterSeconds",5),paused.getBody());
    assertEquals(result,api.read(request("U")).getBody());
    var revoked=request("O");
    when(revisions.active(any())).thenAnswer(call -> {
      revoked.getServletContext().setAttribute(ServletAuthorization.RUNTIME,TestAuthorization.runtime("U","SERVICE",Set.of(READ)));
      return result;
    });
    assertEquals(403,api.read(revoked).getStatusCode().value());
  }

  @Test void exactMachineEnvelopeAndReplay() throws Exception {
    var definition=json.readTree(getClass().getResourceAsStream("/e-definition.json"));
    String hash="sha256:dba00e16362ea4125dbf66fd1f518ac1783fa83ae72c0d6abe337db4ec933443";
    when(revisions.active(new ReferenceDefinitionV1.Selector(UUID.fromString(definition.get("definitionId").asText()),1)))
        .thenReturn(new ReferenceDefinitionV1(hash,definition));
    var mvc=MockMvcBuilders.standaloneSetup(api)
        .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter()).build();
    for (String client : List.of("O","O","U")) {
      var response=mvc.perform(post(PATH).secure(true).contentType("application/json").content(REQUEST)
          .with(req -> {
            TestAuthorization.bind(req,client,"SERVICE",Set.of(READ));
            req.setAttribute("jakarta.servlet.request.X509Certificate",new X509Certificate[]{mock(X509Certificate.class)});
            return req;
          })).andReturn().getResponse();
      assertEquals(200,response.getStatus());
      assertEquals(json.valueToTree(Map.of("definitionHash",hash,"definition",definition)),json.readTree(response.getContentAsByteArray()));
    }
  }

  @Test void disabledReadsKeepTheLegacyBytes() throws Exception {
    var db=mock(org.springframework.jdbc.core.simple.JdbcClient.class,RETURNS_DEEP_STUBS);
    var service=new ArtifactService(db,json,null,null);
    var id=UUID.randomUUID();
    var row=new LinkedHashMap<String,Object>();
    row.put("artifact_type","RELATIONSHIP");
    row.put("status","ACTIVE");
    row.put("row_version",0);
    when(db.sql(anyString()).param("id",id).query().singleRow()).thenReturn(row);
    var request=new MockHttpServletRequest();
    request.addParameter("version","1");
    var response=new ArtifactApi(service,null,null).get(id,request);
    assertArrayEquals("{\"artifact_type\":\"RELATIONSHIP\",\"status\":\"ACTIVE\",\"row_version\":0}"
        .getBytes(java.nio.charset.StandardCharsets.UTF_8),json.writeValueAsBytes(response));
  }

  @Test void disabledHasNoNewRouteOrBodyProcessing() {
    var runner=new org.springframework.boot.test.context.runner.ApplicationContextRunner()
        .withPropertyValues("ouf.iam.enabled=true")
        .withUserConfiguration(ReferenceDefinitionApi.class,ReferenceBodyAdvice.class,ReferenceRevisions.class);
    for (var context : List.of(runner,runner.withPropertyValues("ouf.semantic.reference-definitions.enabled=false")))
      context.run(beans -> {
        assertNull(beans.getStartupFailure());
        assertTrue(beans.getBeansOfType(ReferenceDefinitionApi.class).isEmpty());
        assertTrue(beans.getBeansOfType(ReferenceBodyAdvice.class).isEmpty());
        assertTrue(beans.getBeansOfType(ReferenceRevisions.class).isEmpty());
      });
  }

  @Test void duplicateBeforeMapBinding() throws Exception {
    for (String malformed : List.of("{\"definition\":{\"origin\":\"ouf\",\"origin\":\"ontopia\"}}","{}{}","\ufeff{}")) {
      var input=new org.springframework.mock.http.MockHttpInputMessage(malformed.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      input.getHeaders().setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
      assertThrows(ReferenceDefinitionV1.Invalid.class,() -> new ReferenceBodyAdvice()
          .beforeBodyRead(input,null,ArtifactApi.CreateArtifact.class,null));
    }
  }
}

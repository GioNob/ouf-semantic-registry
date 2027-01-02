package it.comune.trieste.ouf.semantic;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.semantic.api.*;
import it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService;
import it.comune.trieste.ouf.semantic.application.DiscoveryJobService;
import it.comune.trieste.ouf.semantic.application.DiscoveryService.CandidatePage;
import it.comune.trieste.ouf.semantic.application.DiscoveryService.CandidatePosition;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.authorization.LocalAuthorization;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.authorization.TestAuthorization;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

public class SemanticDiscoveryMcpTest {
  public static JsonNode signedPage(Path directory, DiscoveryJobService jobs, Map<String,Object> args) throws Exception {
    var fixture=new SemanticDiscoveryMcpTest();
    fixture.tmp=directory;
    return fixture.candidatesPage(jobs,fixture.json,args);
  }

  final ObjectMapper json=new ObjectMapper();
  final String key="ab".repeat(32),prefix="/api/internal/v1/semantic/discovery/";
  @TempDir Path tmp;
  JsonNode candidatesPage(DiscoveryJobService jobs, ObjectMapper mapper, Map<String,Object> args) throws Exception {
    String cap = "ouf.semantic.discovery.candidates";
    var raw = body(cap, "READ", args);
    var signed = request(raw, cap, "candidates", Set.of(cap));
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
        .standaloneSetup(new SemanticDiscoveryMcpApi(verifier(), jobs, mapper))
        .setMessageConverters(new org.springframework.http.converter.ByteArrayHttpMessageConverter(),
            new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper)).build();
    mvc.getDispatcherServlet().getServletContext().setAttribute(ServletAuthorization.RUNTIME,
        signed.getServletContext().getAttribute(ServletAuthorization.RUNTIME));
    var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post(prefix + "candidates").contentType("application/json").content(raw)
        .header("X-OUF-Semantic-Discovery-Receipt", signed.getHeader("X-OUF-Semantic-Discovery-Receipt")))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
    return mapper.readTree(result.getResponse().getContentAsByteArray());
  }

  @Test void onlySignedResidualOriginAndExactWordsAreAccepted() throws Exception {
    var fixture=json.readTree(Path.of("src/test/resources/discovery/external-v2.json").toFile());
    var jobs=mock(DiscoveryJobService.class);
    var off=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    var api=new SemanticDiscoveryMcpApi(new SemanticDiscoveryDelegation(json,tmp.resolve("discovery-key").toString(),
        "fixture-issuer","fixture-audience","workload",
        Optional.of(mock(it.comune.trieste.ouf.semantic.application.MeaningAuthority.class))),jobs,json);
    String cap="ouf.semantic.discovery";
    for(String change:List.of("valid","intent","description","sampleValues","rowClass","forceExternal",
        "classificationGeneration","operationId","termsOrigin","searchPolicy","evidenceHash")){
      Map<String,Object> args=json.convertValue(fixture.get("request"),new com.fasterxml.jackson.core.type.TypeReference<>(){});
      var fields=fixture.get("receipt").deepCopy();
      if(!change.equals("valid") && !fields.has(change))args.put(change,"unexpected");
      byte[] raw=body(cap,"COMMAND",args);
      var signed=request(raw,cap,"request",Set.of(cap));
      var proof=receipt(raw,cap,prefix+"request");
      fields.fields().forEachRemaining(e->proof.put(e.getKey(),json.convertValue(e.getValue(),Object.class)));
      if(fields.has(change))proof.put(change,change.equals("termsOrigin")?"MCP_ONBOARDING_METADATA_V1":"3");
      signed.removeHeader("X-OUF-Semantic-Discovery-Receipt");
      signed.addHeader("X-OUF-Semantic-Discovery-Receipt",sign(proof,"ouf-semantic-discovery-owner-v1."));
      if(change.equals("valid")){
        assertThatThrownBy(()->off.create(raw,signed)).isInstanceOf(SecurityException.class);
        verifyNoInteractions(jobs);
        api.create(raw,signed);
      }
      else assertThatThrownBy(()->api.create(raw,signed)).isInstanceOfAny(SecurityException.class,IllegalArgumentException.class);
    }
    var context=org.mockito.ArgumentCaptor.forClass(Context.class);
    verify(jobs).request(eq("PROPERTY"),eq("colore"),eq(List.of("it")),anyString(),anyString(),context.capture());
    var saved=json.readTree(json.writeValueAsBytes(context.getValue()));
    assertThat(saved.path("verifiedTerms").asBoolean()).isTrue();
    var origin=(com.fasterxml.jackson.databind.node.ObjectNode)fixture.get("receipt");
    assertThat(saved.path("origin")).isEqualTo(origin.put("tenantId","tenant-a"));
  }

  @Test void driverValuesBecomeListsBeforeSerialization() throws Exception {
    var db = mock(org.springframework.jdbc.core.simple.JdbcClient.class, RETURNS_DEEP_STUBS);
    var id = UUID.randomUUID();
    var reasons = new org.postgresql.util.PGobject();
    reasons.setType("jsonb");
    reasons.setValue("[\"A\",\"B\"]");
    var gaps = new org.postgresql.util.PGobject();
    gaps.setType("jsonb");
    gaps.setValue("[]");
    when(db.sql(anyString()).param("r", id).query().listOfRows())
        .thenReturn(List.of(new LinkedHashMap<>(Map.of("match_reasons", reasons, "gaps", gaps))));
    var service = new it.comune.trieste.ouf.semantic.application.DiscoveryService(db, List.of(), null, json, null);
    assertThat(service.candidates(id).getFirst()).containsEntry("match_reasons", List.of("A", "B"))
        .containsEntry("gaps", List.of());
  }

  @Test void proposalAndArtifactExportPreserveNestedJsonOverHttp() throws Exception {
    var db = mock(org.springframework.jdbc.core.simple.JdbcClient.class, RETURNS_DEEP_STUBS);
    var id = UUID.randomUUID();
    var refs = new org.postgresql.util.PGobject();
    refs.setType("jsonb");
    refs.setValue("""
        [{"semanticId":"sample","target":{"versions":[1,2],"active":true}}]
        """);
    var payload = new org.postgresql.util.PGobject();
    payload.setType("jsonb");
    payload.setValue("{\"items\":" + refs.getValue() + "}");
    when(db.sql(contains("semantic_migration_proposal")).param("i", id).query().singleRow())
        .thenReturn(new LinkedHashMap<>(Map.of("replacement_refs", refs)));
    when(db.sql(contains("semantic_publication_member")).param("p", id).param("a", id).query().singleRow())
        .thenReturn(new LinkedHashMap<>(Map.of("artifact_type", "CONCEPT", "label_json", payload,
            "description_json", payload, "definition_json", payload)));
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
        new ChangeGovernanceApi(new it.comune.trieste.ouf.semantic.application.ChangeGovernanceService(db, json), null),
        new InterchangeApi(new it.comune.trieste.ouf.semantic.application.InterchangeService(db, null, null, json), null))
        .setMessageConverters(new org.springframework.http.converter.ByteArrayHttpMessageConverter(),
            new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(json)).build();
    var proposal = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .get("/api/semantic/v1/migration-proposals/{id}", id))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
    var export = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .get("/api/semantic/v1/publication-sets/{id}/artifacts/{artifact}", id, id).accept("application/json"))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk()).andReturn();
    var row = json.readTree(export.getResponse().getContentAsByteArray());
    var soft = new org.assertj.core.api.SoftAssertions();
    soft.assertThat(json.readTree(proposal.getResponse().getContentAsByteArray()).get("replacement_refs"))
        .isEqualTo(json.readTree(refs.getValue()));
    for (String key : List.of("label_json", "description_json", "definition_json"))
      soft.assertThat(row.get(key)).as(key).isEqualTo(json.readTree(payload.getValue()));
    soft.assertAll();
  }

  @Test void validationAndImpactKeepNestedJsonTypes() throws Exception {
    var db = mock(org.springframework.jdbc.core.simple.JdbcClient.class, RETURNS_DEEP_STUBS);
    var id = UUID.randomUUID();
    var details = new org.postgresql.util.PGobject();
    details.setType("jsonb");
    details.setValue("{\"nested\":[true,3]}");
    var issues = new org.postgresql.util.PGobject();
    issues.setType("jsonb");
    issues.setValue("[\"BLOCKED\"]");
    when(db.sql(contains("from ouf_sem.validation_run")).param("i", id).query().singleRow()).thenReturn(Map.of());
    when(db.sql(contains("validation_issue")).param("i", id)
        .param(eq("mirror"), anyString()).param(eq("label"), anyString()).param(eq("withdrawn"), anyString())
        .param(eq("adoptionLabel"), anyString()).param(eq("superseded"), anyString())
        .query().listOfRows())
        .thenReturn(List.of(new LinkedHashMap<>(Map.of("details_json", details))));
    when(db.sql(contains("impact_report")).param("i", id).query().singleRow())
        .thenReturn(new LinkedHashMap<>(Map.of("impacts", details, "blocking_issues", issues)));
    var service = new it.comune.trieste.ouf.semantic.application.ValidationService(db, null, json);
    assertThat(json.valueToTree(service.validation(id)).at("/issues/0/details_json")).isEqualTo(json.readTree(details.getValue()));
    assertThat(service.impact(id)).containsEntry("impacts", Map.of("nested",List.of(true,3)))
        .containsEntry("blocking_issues",List.of("BLOCKED"));
  }

  @Test void mcpControllerSerializesTheSharedPage() throws Exception {
    var page = json.readTree(Files.readString(Path.of("contracts/discovery-candidates-page-v1.json")));
    var jobs = mock(DiscoveryJobService.class);
    var id = UUID.fromString(page.path("requestId").textValue());
    Map<String,Object> row = json.convertValue(page.at("/candidates/0"), new com.fasterxml.jackson.core.type.TypeReference<>() {});
    row.put("candidate_id", UUID.fromString((String)row.get("candidate_id")));
    row.put("expires_at", java.sql.Timestamp.from(Instant.parse((String)row.get("expires_at"))));
    for (String field : List.of("match_reasons", "gaps")) {
      var pg = new org.postgresql.util.PGobject();
      pg.setType("jsonb");
      pg.setValue(json.writeValueAsString(row.get(field)));
      row.put(field, pg);
    }
    var db = mock(org.springframework.jdbc.core.simple.JdbcClient.class, RETURNS_DEEP_STUBS);
    when(db.sql(anyString()).param("r", id).query().listOfRows()).thenReturn(List.of(row));
    var discovery = new it.comune.trieste.ouf.semantic.application.DiscoveryService(db, List.of(), null, json, null);
    var candidates = discovery.candidates(id);
    when(jobs.candidatePage(eq(id), anyString(), eq(4), eq(false), isNull())).thenReturn(
        new CandidatePage(1, 1, Instant.now().plusSeconds(60), DiscoveryJobService.State.SUCCEEDED,
            DiscoveryJobService.RecoveryState.ACTIVE, 5, candidates));
    var mapper = json.copy().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    assertThat(candidatesPage(jobs, mapper, Map.of("requestId", id, "limit", 4))).isEqualTo(page);
  }
  SemanticDiscoveryDelegation verifier() throws Exception {
    Path file=tmp.resolve("discovery-key");Files.writeString(file,key);
    return new SemanticDiscoveryDelegation(json,file.toString(),"fixture-issuer","fixture-audience","workload");
  }
  byte[] body(String cap,String operation,Map<String,Object> args) throws Exception {
    return json.writeValueAsBytes(Map.of("CapabilityID",cap,"GatewayBindingRef","capability://"+cap,"Owner","semantic","OperationClass",operation,"Arguments",args));
  }
  Map<String,Object> receipt(byte[] body,String cap,String path) throws Exception {
    long now=Instant.now().getEpochSecond();var r=new LinkedHashMap<String,Object>();
    r.put("v",1);r.put("purpose","semantic-discovery-owner");r.put("method","POST");r.put("path",path);
    r.put("bodyHash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)));r.put("capability",cap);
    r.put("iat",now);r.put("exp",now+30);r.put("issuer","fixture-issuer");r.put("audience","fixture-audience");
    r.put("workload","workload");r.put("subject","reader");r.put("tenant","tenant-a");r.put("acr","fixture-authentication");r.put("roles","");r.put("scope","ouf.semantic.discovery");
    return r;
  }
  String sign(Map<String,Object> r,String domain) throws Exception {
    var b64=Base64.getUrlEncoder().withoutPadding();String payload=b64.encodeToString(json.writeValueAsBytes(r));
    var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.US_ASCII),"HmacSHA256"));
    return payload+"."+b64.encodeToString(mac.doFinal((domain+payload).getBytes(StandardCharsets.US_ASCII)));
  }
  MockHttpServletRequest request(byte[] raw,String cap,String op,Set<String> grants) throws Exception {
    var req=new MockHttpServletRequest("POST",prefix+op);
    req.setContent(raw);
    req.addHeader("X-OUF-Semantic-Discovery-Receipt",sign(receipt(raw,cap,prefix+op),"ouf-semantic-discovery-owner-v1."));
    TestAuthorization.bind(req,"reader","HUMAN",grants);
    if(!grants.isEmpty()) {
      var now=Instant.now();
      var descriptor=new it.comune.trieste.ouf.authorization.AuthorizationPolicy.CapabilityDescriptor(
        cap,Set.of("request","assess").contains(op)?"COMMAND":"READ","ouf.semantic.discovery",
        Set.of(it.comune.trieste.ouf.authorization.PrincipalContext.ActorType.HUMAN));
      var grant=new it.comune.trieste.ouf.authorization.AuthorizationPolicy.Grant(
        "discovery-fixture",cap,"tenant-a","reader",null,null,now.minusSeconds(60),now.plusSeconds(3600));
      var runtime=new it.comune.trieste.ouf.authorization.LocalAuthorization(java.time.Clock.systemUTC(),java.time.Duration.ofHours(1));
      TestAuthorization.install(runtime,new it.comune.trieste.ouf.authorization.AuthorizationPolicy.PolicyBundle(
        "discovery-fixture",1,now,List.of(descriptor),List.of(grant)));
      req.getServletContext().setAttribute(it.comune.trieste.ouf.authorization.ServletAuthorization.RUNTIME,runtime);
    }
    return req;
  }
  @Test void tableBridgeBindsTheTypedContextAndTheActiveBundle() throws Exception {
    var service=mock(DiscoveryAssessmentService.class);
    var api=new TableDiscoveryApi(verifier(),service,json);
    String cap="ouf.semantic.discovery.assess",row="urn:fixture:prisma:Modulo";
    var target=Map.of("ordinal",0,"subjectRef",row,"path",List.of("urn:fixture:prisma:sigla"),
        "transform",Map.of("id","IDENTITY","version",1,"args",Map.of()));
    var args=Map.<String,Object>of("analysisId","a".repeat(64),"expectedRevision",1,
        "candidate",Map.of("termRef",UUID.randomUUID().toString()),"target",target);
    var envelope=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(body(cap,"COMMAND",args));
    var context=envelope.putObject("TableContext").put("catalogHash","b".repeat(64)).put("rowClassRef",row)
        .put("targetContextDigest","ebca2a9212d10f971761256b6d3cdce3d5993db352e900e71bb2125b53badc32");
    context.putObject("profile").put("profileId",UUID.randomUUID().toString()).put("profileVersion",1).put("unitRef","table:0")
        .put("schemaHash","d".repeat(64)).put("profileDigest","e".repeat(64));
    context.putObject("targetProfile").put("ordinal",0).put("subjectRef",row).put("dataType","STRING")
        .put("nonNullCount",2).put("invalidCount",0);
    var canonical=json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    envelope.put("RequestHash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
        .digest(canonical.writeValueAsBytes(args))));
    envelope.put("AuthorizationDecisionRef","fixture").put("MaxResultBytes",65536);
    for (String key:List.of("CorrelationID","IdempotencyKey","AttemptID")) envelope.put(key,UUID.randomUUID().toString());
    envelope.putObject("Identity").put("PrincipalID","reader").put("TenantID","tenant-a").put("ActorType","HUMAN")
        .put("AuthenticationContextRef","fixture-authentication").put("ServicePrincipalID","workload");
    byte[] raw=canonical.writeValueAsBytes(json.treeToValue(envelope,Object.class));
    var signed=request(raw,cap,"assess",Set.of(cap));
    api.assess(raw,signed);
    verify(service).assess(argThat(p->p.subjectId().equals("reader")&&p.tenantId().equals("tenant-a")),
        argThat(g->g.bundleId().equals("discovery-fixture")&&g.version()==1),any(),
        argThat(a->a.target().ordinal()==0),argThat(c->c.rowClassRef().equals(row)&&c.targetProfile().nonNullCount()==2));
    var ambiguous=envelope.deepCopy();
    ambiguous.set("tableContext",context);
    byte[] mixed=json.writeValueAsBytes(ambiguous);
    assertThatIllegalArgumentException().isThrownBy(()->api.assess(mixed,request(mixed,cap,"assess",Set.of(cap))));
    var nested=envelope.deepCopy();
    ((com.fasterxml.jackson.databind.node.ObjectNode)nested.get("Arguments")).set("TableContext",nested.remove("TableContext"));
    byte[] flattened=json.writeValueAsBytes(nested);
    assertThatIllegalArgumentException().isThrownBy(()->api.assess(flattened,request(flattened,cap,"assess",Set.of(cap))));
    context.put("catalogHash","f".repeat(64));
    var tampered=request(raw,cap,"assess",Set.of(cap));
    byte[] changed=canonical.writeValueAsBytes(json.treeToValue(envelope,Object.class));
    assertThatThrownBy(()->api.assess(changed,tampered)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->api.assess(raw,request(raw,cap,"assess",Set.of()))).isInstanceOf(SecurityException.class);
  }
  @Test void actualGatewayLuaDiscoveryReceiptsAreAcceptedAtJavaOwner() throws Exception {
    String gateway=System.getenv("OUF_DISCOVERY_GATEWAY_PAIRWISE_ROOT");
    org.junit.jupiter.api.Assumptions.assumeTrue(gateway!=null&&!gateway.isBlank());
    Path fixture=tmp.resolve("gateway-discovery.json");
    var builder=new ProcessBuilder("python3",Path.of(gateway,"scripts/export_semantic_discovery_pairwise.py").toString(),"--output",fixture.toString());
    builder.environment().put("PYTHONPATH",gateway);
    var process=builder.redirectErrorStream(true).start();
    assertThat(process.waitFor(10,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    assertThat(process.exitValue()).isZero();
    Path file=tmp.resolve("gateway-key");Files.writeString(file,key);
    var v=new SemanticDiscoveryDelegation(json,file.toString(),"https://auth.test/realms/ouf","gateway","workload");
    var jobs=mock(DiscoveryJobService.class);var api=new SemanticDiscoveryMcpApi(v,jobs,json);
    for(var f:json.readTree(Files.readString(fixture))) {
      String op=f.required("operation").asText();
      String cap="ouf.semantic.discovery"+(op.equals("request")?"":"."+op);
      byte[] raw=f.required("body").asText().getBytes(StandardCharsets.UTF_8);
      var req=request(raw,cap,op,Set.of(cap));
      req.removeHeader("X-OUF-Semantic-Discovery-Receipt");
      req.addHeader("X-OUF-Semantic-Discovery-Receipt",f.required("receipt").asText());
      switch(op) {
        case "request" -> api.create(raw,req);
        case "status" -> api.status(raw,req);
        case "candidates" -> api.candidates(raw,req);
        default -> throw new IllegalArgumentException("unexpected operation");
      }
    }
    var actor=org.mockito.ArgumentCaptor.forClass(String.class);
    verify(jobs).request(eq("CLASS"),eq("teatro"),eq(List.of("it","en")),actor.capture(),eq("discovery-test-0001"));
    UUID id=UUID.fromString("11111111-1111-4111-8111-111111111111");
    verify(jobs).status(id,actor.getValue());
    verify(jobs).candidates(id,actor.getValue());
  }
  @Test void requestStatusAndCandidatesReuseOneTrustedCallerNamespace() throws Exception {
    var jobs=mock(DiscoveryJobService.class);var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery";UUID id=UUID.randomUUID();
    byte[] raw=body(cap,"COMMAND",Map.of("requestedArtifactType","CLASS","intent","teatro","preferredLanguages",List.of("it","en"),"idempotencyKey","discovery-test-0001"));
    api.create(raw,request(raw,cap,"request",Set.of(cap)));
    var actor=org.mockito.ArgumentCaptor.forClass(String.class);
    verify(jobs).request(eq("CLASS"),eq("teatro"),eq(List.of("it","en")),actor.capture(),eq("discovery-test-0001"));
    assertThat(actor.getValue()).matches("mcp-discovery-v1:[0-9a-f]{64}");
    String statusCap=cap+".status";byte[] status=body(statusCap,"READ",Map.of("requestId",id.toString()));
    api.status(status,request(status,statusCap,"status",Set.of(statusCap)));
    verify(jobs).status(id,actor.getValue());
    String candidatesCap=cap+".candidates";byte[] candidates=body(candidatesCap,"READ",Map.of("requestId",id.toString()));
    api.candidates(candidates,request(candidates,candidatesCap,"candidates",Set.of(candidatesCap)));
    verify(jobs).candidates(id,actor.getValue());
  }
  @Test void ownerPolicyDenialAndUnknownArgumentsNeverCallJobs() throws Exception {
    var jobs=mock(DiscoveryJobService.class);var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery.status";byte[] raw=body(cap,"READ",Map.of("requestId",UUID.randomUUID().toString()));
    var denied=request(raw,cap,"status",Set.of());
    assertThatThrownBy(()->api.status(raw,denied)).isInstanceOf(SecurityException.class);
    byte[] unknown=body(cap,"READ",Map.of("requestId",UUID.randomUUID().toString(),"url","https://example.test"));
    var invalid=request(unknown,cap,"status",Set.of(cap));
    assertThatThrownBy(()->api.status(unknown,invalid)).isInstanceOf(IllegalArgumentException.class);
    byte[] shortId=body(cap,"READ",Map.of("requestId","1-1-1-1-1"));
    var badId=request(shortId,cap,"status",Set.of(cap));
    assertThatThrownBy(()->api.status(shortId,badId)).isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(jobs);
  }
  @Test void signedOriginCannotOutliveDelegation() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery";
    var raw=body(cap,"COMMAND",Map.of("requestedArtifactType","CLASS","intent","locale",
        "preferredLanguages",List.of(),"idempotencyKey","discovery-test-0001","meaningTerms",List.of("teatro")));
    var proof=receipt(raw,cap,prefix+"request");
    proof.put("termsOrigin","MCP_ONBOARDING_METADATA_V1");
    long now=java.time.Instant.now().getEpochSecond();
    for(long issued:List.of(now-31,Long.MIN_VALUE)){
      proof.put("iat",issued);
      proof.put("exp",issued==Long.MIN_VALUE?now+20:now-1);
      var signed=request(raw,cap,"request",Set.of(cap));
      signed.removeHeader("X-OUF-Semantic-Discovery-Receipt");
      signed.addHeader("X-OUF-Semantic-Discovery-Receipt",sign(proof,"ouf-semantic-discovery-owner-v1."));
      assertThatThrownBy(()->api.create(raw,signed)).hasMessage("SEM_DISCOVERY_RECEIPT_INVALID");
    }
    verifyNoInteractions(jobs);
  }

  @Test void originMustBeBoundToTheVerifiedReceipt() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery";
    var raw=body(cap,"COMMAND",Map.of("requestedArtifactType","CLASS","intent","locale",
        "preferredLanguages",List.of(),"idempotencyKey","discovery-test-0001","meaningTerms",List.of("teatro")));
    api.create(raw,request(raw,cap,"request",Set.of(cap)));
    var signed=request(raw,cap,"request",Set.of(cap));
    var proof=receipt(raw,cap,prefix+"request");
    proof.put("termsOrigin","MCP_ONBOARDING_METADATA_V1");
    signed.removeHeader("X-OUF-Semantic-Discovery-Receipt");
    signed.addHeader("X-OUF-Semantic-Discovery-Receipt",sign(proof,"ouf-semantic-discovery-owner-v1."));
    api.create(raw,signed);
    var contexts=org.mockito.ArgumentCaptor.forClass(Context.class);
    verify(jobs,times(2)).request(anyString(),anyString(),anyList(),anyString(),anyString(),contexts.capture());
    assertThat(contexts.getAllValues()).extracting(Context::verifiedTerms).containsExactly(false,true);
    assertThat(json.writeValueAsString(contexts.getValue())).isEqualTo(
        "{\"rowClass\":null,\"sampleValues\":[],\"meaningTerms\":[\"teatro\"],\"verifiedTerms\":true}");
  }

  @Test void signedRequestMaySupplyEitherContextFieldAndEnforcesItsShape() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery",key="discovery-test-0001";
    var args=new LinkedHashMap<String,Object>(Map.of("requestedArtifactType","PROPERTY","intent","gestione",
        "preferredLanguages",List.of("it"),"idempotencyKey",key));
    args.put("rowClass","https://w3id.org/italia/onto/School/IstituzioneScolastica");
    args.put("sampleValues",List.of("statale","paritaria"));
    byte[] both=body(cap,"COMMAND",args);
    api.create(both,request(both,cap,"request",Set.of(cap)));
    verify(jobs).request(eq("PROPERTY"),eq("gestione"),eq(List.of("it")),anyString(),eq(key),
        eq(new Context((String)args.get("rowClass"),List.of("statale","paritaria"))));
    args.remove("rowClass");
    byte[] samplesOnly=body(cap,"COMMAND",args);
    api.create(samplesOnly,request(samplesOnly,cap,"request",Set.of(cap)));
    verify(jobs).request(eq("PROPERTY"),eq("gestione"),eq(List.of("it")),anyString(),eq(key),
        eq(new Context(null,List.of("statale","paritaria"))));
    args.put("sampleValues",List.of(42));
    byte[] invalid=body(cap,"COMMAND",args);
    assertThatThrownBy(()->api.create(invalid,request(invalid,cap,"request",Set.of(cap))))
        .hasMessage("SEM_DISCOVERY_ARGUMENTS_INVALID");
    verifyNoMoreInteractions(jobs);
  }
  @Test void signedCandidatesCanOptIntoJobStateWithoutChangingLegacyArray() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery.candidates";
    UUID id=UUID.randomUUID();
    var stateful=Map.<String,Object>of("state","PENDING","allowedActions",List.of("POLL_DISCOVERY"),
        "pollAfterSeconds",5,"candidates",List.of(),"adoptableCandidateIds",List.of());
    when(jobs.candidatesWithState(eq(id),anyString())).thenReturn(stateful);
    when(jobs.candidates(eq(id),anyString())).thenReturn(List.of());
    byte[] legacy=body(cap,"READ",Map.of("requestId",id.toString()));
    assertThat(api.candidates(legacy,request(legacy,cap,"candidates",Set.of(cap)))).isEqualTo(List.of());
    byte[] opted=body(cap,"READ",Map.of("requestId",id.toString(),"includeState",true));
    assertThat(api.candidates(opted,request(opted,cap,"candidates",Set.of(cap)))).isEqualTo(stateful);
    byte[] invalid=body(cap,"READ",Map.of("requestId",id.toString(),"includeState","true"));
    assertThatThrownBy(()->api.candidates(invalid,request(invalid,cap,"candidates",Set.of(cap))))
        .hasMessage("SEM_DISCOVERY_ARGUMENTS_INVALID");
    verify(jobs).candidates(eq(id),anyString());
    verify(jobs).candidatesWithState(eq(id),anyString());
  }
  @Test void optionalDescriptionPreservesTheIntentAndLegacyContextSerialization() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery",key="discovery-test-0001";
    var args=new LinkedHashMap<String,Object>(Map.of("requestedArtifactType","PROPERTY","intent","pec",
        "preferredLanguages",List.of("it"),"idempotencyKey",key));
    args.put("description","è".repeat(500));
    byte[] valid=body(cap,"COMMAND",args);
    api.create(valid,request(valid,cap,"request",Set.of(cap)));
    verify(jobs).request(eq("PROPERTY"),eq("pec"),eq(List.of("it")),anyString(),eq(key),
        eq(new Context(null,List.of(),"è".repeat(500))));
    assertThat(json.readTree(json.writeValueAsString(new Context("Scuola",List.of("primaria")))))
        .isEqualTo(json.readTree("{\"rowClass\":\"Scuola\",\"sampleValues\":[\"primaria\"]}"));
    for(Object description:List.of("a".repeat(501),42)){
      args.put("description",description);
      byte[] bad=body(cap,"COMMAND",args);
      assertThatThrownBy(()->api.create(bad,request(bad,cap,"request",Set.of(cap))))
          .isInstanceOf(IllegalArgumentException.class);
    }
    verifyNoMoreInteractions(jobs);
  }
  @Test void partialReasonIsVisibleThroughTheLastSignedPageAfterRestart() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var id=UUID.randomUUID();
    var expiry=Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.MILLIS);
    String reason="SPARQL_QUERY_BUDGET_EXHAUSTED";
    var a=UUID.randomUUID();
    var b=UUID.randomUUID();
    var rows=List.of(Map.<String,Object>of("candidateId",a,"state","AVAILABLE"),
        Map.<String,Object>of("candidateId",b,"state","AVAILABLE"));
    when(jobs.candidatePage(eq(id),anyString(),eq(1),eq(true),isNull()))
        .thenReturn(new CandidatePage(7,2,expiry,DiscoveryJobService.State.SUCCEEDED,
            DiscoveryJobService.RecoveryState.ACTIVE,5,rows,List.of(),reason,List.of(),null));
    var first=signedPage(tmp,jobs,Map.of("requestId",id,"limit",1,"projection","COMPACT","includeState",true));
    var restarted=mock(DiscoveryJobService.class);
    when(restarted.candidatePage(eq(id),anyString(),eq(1),eq(true),eq(new CandidatePosition(7,a,expiry))))
        .thenReturn(new CandidatePage(7,2,expiry,DiscoveryJobService.State.SUCCEEDED,
            DiscoveryJobService.RecoveryState.ACTIVE,5,List.of(rows.getLast()),List.of(),reason,List.of(),null));
    var last=signedPage(tmp,restarted,Map.of("requestId",id,"limit",1,"cursor",first.required("nextCursor").asText()));
    for(var response:List.of(first,last)){
      assertThat(response.path("reasonCode").asText()).isEqualTo(reason);
      assertThat(response.has("recoveryState")).isTrue();
    }
    assertThat(last.at("/candidates/0/candidateId").asText()).isEqualTo(b.toString());
    assertThat(last.has("nextCursor")).isFalse();
  }

  @Test void compactPageFitsTheWireBudgetAndContinuesAfterTheLastEmittedCandidate() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery.candidates";
    UUID id=UUID.randomUUID();
    var rows=new ArrayList<Map<String,Object>>();
    for(int i=0;i<17;i++) {
      rows.add(Map.of("candidateId",UUID.randomUUID(),"canonicalUri","https://fixture.test/T"+i,"term","T"+i,
          "label","\u0001".repeat(157)+"𐀀\"\\","score",new BigDecimal("0.85"),"state","AVAILABLE"));
    }
    var snapshot=page(17,rows);
    when(jobs.candidatePage(eq(id),anyString(),eq(16),eq(true),isNull())).thenReturn(snapshot);
    byte[] start=body(cap,"READ",Map.of("requestId",id.toString(),"projection","COMPACT","includeState",true));
    JsonNode first=json.valueToTree(api.candidates(start,request(start,cap,"candidates",Set.of(cap))));
    assertThat(first.path("candidateCount").asInt()).isEqualTo(17);
    int emitted=first.path("candidates").size();
    assertThat(emitted).isBetween(1,15);
    assertThat(first.path("adoptableCandidateIds").size()).isEqualTo(emitted);
    assertThat(json.writeValueAsBytes(first).length).isLessThanOrEqualTo(4096);
    var decorated=first.<com.fasterxml.jackson.databind.node.ObjectNode>deepCopy();
    decorated.putObject("next").put("message","x".repeat(3800));
    var wrapped=Map.of("structuredContent",decorated,"content",List.of(Map.of("type","text","text","Candidate page")));
    assertThat(json.writeValueAsBytes(wrapped).length).isLessThanOrEqualTo(8192);

    UUID last=UUID.fromString(first.path("candidates").get(emitted-1).path("candidateId").asText());
    var position=new CandidatePosition(7,last,snapshot.evidenceExpiresAt());
    when(jobs.candidatePage(eq(id),anyString(),eq(1),eq(true),eq(position)))
        .thenReturn(page(17,rows.subList(emitted,emitted+2)));
    byte[] later=body(cap,"READ",Map.of("requestId",id.toString(),"cursor",first.required("nextCursor").asText(),"limit",1));
    JsonNode second=json.valueToTree(api.candidates(later,request(later,cap,"candidates",Set.of(cap))));
    assertThat(second.path("candidates").get(0).path("candidateId").asText())
        .isEqualTo(rows.get(emitted).get("candidateId").toString());
    verify(jobs).candidatePage(eq(id),anyString(),eq(1),eq(true),eq(position));
  }

  @Test void oversizedCandidateGetsItsOwnPageAndAdvancesTheCursor() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery.candidates";
    UUID id=UUID.randomUUID(), before=UUID.randomUUID(), oversized=UUID.randomUUID(), after=UUID.randomUUID();
    String uri="https://fixture.test/"+"x".repeat(2027);
    var sources=java.util.stream.IntStream.range(0,16).mapToObj(i->Map.of(
        "providerId","catalog-"+"x".repeat(22)+"%02d".formatted(i),"providerTrust","MEDIUM")).toList();
    var rows=List.of(
        Map.<String,Object>of("candidateId",before,"state","AVAILABLE"),
        Map.<String,Object>of("candidateId",oversized,"canonicalUri",uri,"state","AVAILABLE",
            "label",new String(Character.toChars(0x20000)).repeat(90),"provenance",sources),
        Map.<String,Object>of("candidateId",after,"state","AVAILABLE"));
    var snapshot=page(3,rows);
    var beforePosition=new CandidatePosition(7,before,snapshot.evidenceExpiresAt());
    var oversizedPosition=new CandidatePosition(7,oversized,snapshot.evidenceExpiresAt());
    when(jobs.candidatePage(eq(id),anyString(),eq(16),eq(true),isNull())).thenReturn(snapshot);
    when(jobs.candidatePage(eq(id),anyString(),eq(16),eq(true),eq(beforePosition)))
        .thenReturn(page(3,rows.subList(1,3)));
    when(jobs.candidatePage(eq(id),anyString(),eq(16),eq(true),eq(oversizedPosition)))
        .thenReturn(page(3,rows.subList(2,3)));

    byte[] start=body(cap,"READ",Map.of("requestId",id.toString(),"projection","COMPACT","includeState",true));
    JsonNode first=json.valueToTree(api.candidates(start,request(start,cap,"candidates",Set.of(cap))));
    assertThat(first.required("candidates")).containsExactly(json.valueToTree(rows.getFirst()));
    assertThat(first.required("adoptableCandidateIds")).containsExactly(json.valueToTree(before));

    byte[] next=body(cap,"READ",Map.of("requestId",id.toString(),"cursor",first.required("nextCursor").asText()));
    JsonNode second=json.valueToTree(api.candidates(next,request(next,cap,"candidates",Set.of(cap))));
    assertThat(second.required("candidates")).containsExactly(json.valueToTree(rows.get(1)));
    assertThat(second.required("adoptableCandidateIds")).containsExactly(json.valueToTree(oversized));
    assertThat(json.writeValueAsBytes(second).length).isBetween(4097,16384);

    byte[] end=body(cap,"READ",Map.of("requestId",id.toString(),"cursor",second.required("nextCursor").asText()));
    JsonNode third=json.valueToTree(api.candidates(end,request(end,cap,"candidates",Set.of(cap))));
    assertThat(third.required("candidates")).containsExactly(json.valueToTree(rows.getLast()));
    assertThat(third.has("nextCursor")).isFalse();
  }

  @Test void continuationRechecksRevocationAndBindsTheCurrentScopeAndRequest() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery.candidates";
    UUID id=UUID.randomUUID();
    var row=Map.<String,Object>of("candidate_id",UUID.randomUUID(),"canonical_uri","https://fixture.test/term");
    when(jobs.candidatePage(eq(id),anyString(),eq(1),eq(false),isNull())).thenReturn(page(2,List.of(row,row)));
    byte[] start=body(cap,"READ",Map.of("requestId",id.toString(),"limit",1));
    var firstRequest=request(start,cap,"candidates",Set.of(cap));
    JsonNode first=json.valueToTree(api.candidates(start,firstRequest));
    String cursor=first.required("nextCursor").asText();
    byte[] next=body(cap,"READ",Map.of("requestId",id.toString(),"cursor",cursor));

    var changedScope=request(next,cap,"candidates",Set.of(cap));
    var receipt=receipt(next,cap,prefix+"candidates");
    receipt.put("scope","ouf.semantic.discovery another.scope");
    changedScope.removeHeader("X-OUF-Semantic-Discovery-Receipt");
    changedScope.addHeader("X-OUF-Semantic-Discovery-Receipt",sign(receipt,"ouf-semantic-discovery-owner-v1."));
    assertThatThrownBy(()->api.candidates(next,changedScope)).hasMessage("SEM_DISCOVERY_CURSOR_INVALID");

    byte[] other=body(cap,"READ",Map.of("requestId",UUID.randomUUID().toString(),"cursor",cursor));
    assertThatThrownBy(()->api.candidates(other,request(other,cap,"candidates",Set.of(cap))))
        .hasMessage("SEM_DISCOVERY_CURSOR_INVALID");

    String altered=cursor.substring(0,cursor.length()-1)+(cursor.endsWith("A")?"B":"A");
    byte[] tampered=body(cap,"READ",Map.of("requestId",id.toString(),"cursor",altered));
    assertThatThrownBy(()->api.candidates(tampered,request(tampered,cap,"candidates",Set.of(cap))))
        .hasMessage("SEM_DISCOVERY_CURSOR_INVALID");

    var runtime=(LocalAuthorization)firstRequest.getServletContext().getAttribute(ServletAuthorization.RUNTIME);
    var descriptor=new CapabilityDescriptor(cap,"READ","ouf.semantic.discovery",Set.of(PrincipalContext.ActorType.HUMAN));
    TestAuthorization.install(runtime,new PolicyBundle("discovery-fixture",2,Instant.now(),List.of(descriptor),List.of()));
    var revoked=request(next,cap,"candidates",Set.of());
    revoked.getServletContext().setAttribute(ServletAuthorization.RUNTIME,runtime);
    assertThatThrownBy(()->api.candidates(next,revoked)).isInstanceOf(SecurityException.class)
        .hasMessageEndingWith(":NO_APPLICABLE_GRANT");
    verify(jobs).candidatePage(eq(id),anyString(),eq(1),eq(false),isNull());
    verifyNoMoreInteractions(jobs);
  }

  private static CandidatePage page(int total,List<Map<String,Object>> rows) {
    return new CandidatePage(7,total,Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.MILLIS),DiscoveryJobService.State.SUCCEEDED,
        DiscoveryJobService.RecoveryState.ACTIVE,5,rows);
  }
  @Test void readReceiptCannotAuthorizeDiscoveryAndReceiptCannotAuthorizePublication() throws Exception {
    var v=verifier();String cap="ouf.semantic.discovery";byte[] raw=body(cap,"COMMAND",Map.of());
    var r=receipt(raw,cap,prefix+"request");
    String good=sign(r,"ouf-semantic-discovery-owner-v1.");
    assertThat(v.verify(good,prefix+"request",cap,raw).tenantId()).isEqualTo("tenant-a");
    r.put("purpose","semantic-read-owner");String read=sign(r,"ouf-semantic-read-owner-v1.");
    assertThatThrownBy(()->v.verify(read,prefix+"request",cap,raw)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->v.verify(good,prefix+"request","ouf.semantic.publish",raw)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->v.verify(good,prefix+"status",cap,raw)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->v.verify(good,prefix+"request",cap,new byte[]{1})).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->new SemanticDiscoveryDelegation(json,"","","","").verify(good,prefix+"request",cap,raw)).isInstanceOf(SecurityException.class);
  }


  @Test void successfulPageKeepsAdoptionAndLinksTheOutstandingSearch() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var id=UUID.randomUUID();
    var next=UUID.randomUUID();
    var candidate=UUID.randomUUID();
    when(jobs.candidatePage(eq(id),anyString(),eq(4),eq(false),isNull())).thenReturn(
        new CandidatePage(1,1,Instant.now().plusSeconds(60),DiscoveryJobService.State.SUCCEEDED,
            DiscoveryJobService.RecoveryState.ACTIVE,5,List.of(Map.of("candidate_id",candidate)),
            List.of("first"),null,List.of("second"),next));
    var page=candidatesPage(jobs,json,Map.of("requestId",id,"limit",4,"includeState",true));
    assertThat(page.path("continuationRequestId").asText()).isEqualTo(next.toString());
    assertThat(page.path("missingProviderIds")).containsExactly(json.valueToTree("second"));
    assertThat(page.path("allowedActions")).containsExactly(json.valueToTree("ADOPT_CANDIDATE"));
    assertThat(page.path("adoptableCandidateIds")).containsExactly(json.valueToTree(candidate));
  }
  @Test void compactSinglePageHasAHardCeiling() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var api=new SemanticDiscoveryMcpApi(verifier(),jobs,json);
    String cap="ouf.semantic.discovery.candidates";
    UUID id=UUID.randomUUID();
    var row=Map.<String,Object>of("candidateId",UUID.randomUUID(),"state","AVAILABLE","canonicalUri","x".repeat(16384));
    when(jobs.candidatePage(eq(id),anyString(),eq(16),eq(true),isNull())).thenReturn(page(1,List.of(row)));
    byte[] start=body(cap,"READ",Map.of("requestId",id.toString(),"projection","COMPACT","includeState",true));
    var req=request(start,cap,"candidates",Set.of(cap));
    assertThatIllegalStateException().isThrownBy(()->api.candidates(start,req)).withMessage("SEM_DISCOVERY_PAGE_TOO_LARGE");
  }
}

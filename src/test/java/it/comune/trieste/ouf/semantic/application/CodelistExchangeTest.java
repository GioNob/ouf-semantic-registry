package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.Test;

public class CodelistExchangeTest {
  static final Path ROOT = Path.of("contracts/ouf.codelist-exchange.v1");
  public static final ObjectNode V;
  static {
    try { V = read(Files.readAllBytes(ROOT.resolve("vectors.json"))); }
    catch (java.io.IOException e) { throw new ExceptionInInitializerError(e); }
  }
  static ObjectNode body(String id) { return V.at("/" + id + "/request/body").deepCopy(); }

  @Test void missingPolicyOnResumeKeepsPending() {
    var settings = mock(RowModelRemoteProperties.class);
    when(settings.tenant()).thenReturn("tenant-a");
    when(settings.onboardingClient()).thenReturn("O");
    var actor = it.comune.trieste.ouf.authorization.TestAuthorization.principal("O","SERVICE",
        Set.of("ouf.semantic.row-model.assess")).context();
    var runtime = new it.comune.trieste.ouf.authorization.LocalAuthorization(Clock.systemUTC(),Duration.ofHours(1));
    var worker = it.comune.trieste.ouf.semantic.api.RowModelApi.deliveryAuthority(runtime,settings,actor);
    var db = mock(JdbcTemplate.class);
    when(db.getDataSource()).thenReturn(mock(javax.sql.DataSource.class));
    var clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"),ZoneOffset.UTC);
    var sessions = new CodelistSessions(db,clock);
    var claim = new CodelistSessions.Claim("tenant-a","verify",1,2,2,2,Instant.MAX,"RUNNING",Instant.MAX);
    var failure = assertThrows(SecurityException.class, () -> worker.requireDraft("csv"));
    var wait = assertInstanceOf(RowModelGateway.Unavailable.class,sessions.failed(claim,failure));
    assertTrue(wait.retryAfter.toSeconds() >= 15);
    verify(db).update(contains("update ouf_sem.codelist_session"),eq("PAUSED"),any(),eq("PAUSED"),
        eq("AUTHORITY"),eq("AUTHORITY"),eq("tenant-a"),eq("verify"),eq(1L),eq(2L));
    verify(db,never()).update(contains("delete"),any(Object[].class));
    var rejected = mock(it.comune.trieste.ouf.semantic.adapters.discovery.RowModelGatewayClient.CredentialFailure.class);
    when(rejected.getMessage()).thenReturn("GATEWAY_TOKEN_REJECTED");
    for (String state : List.of("RUNNING","OPEN")) {
      var attempt = new CodelistSessions.Claim("tenant-a","verify",1,2,2,2,
          clock.instant().minusSeconds(48 * 3600),state,Instant.MAX);
      assertSame(rejected,sessions.failed(attempt,rejected));
    }
    verify(db,times(2)).update(contains("update ouf_sem.codelist_session"),eq("OPEN"),
        eq(java.sql.Timestamp.from(clock.instant().plusSeconds(900))),eq("OPEN"),
        eq("CREDENTIAL"),eq("CREDENTIAL"),eq("tenant-a"),eq("verify"),eq(1L),eq(2L));
    verify(db,never()).update(contains("delete"),any(Object[].class));
    var denial = new SecurityException();
    assertSame(denial,sessions.failed(claim,denial));
  }

  public static RowModelRemote pressureFixture(RowModelNegotiation config, Set<String> scopes) {
    var proofs = mock(RowModelProofs.class);
    var sessions = mock(CodelistSessions.class);
    when(proofs.sessions()).thenReturn(sessions);
    doAnswer(call -> scopes.add(CodelistExchangeStore.scope(call.getArgument(0),call.getArgument(1))))
        .when(sessions).remember(anyString(),anyString());
    when(sessions.epoch(eq("tenant-a"),anyString(),eq("SOURCE_RATE_LIMITED"),eq(config))).thenAnswer(call -> {
      if (!scopes.contains(call.getArgument(1))) throw new SecurityException();
      return 7L;
    });
    return new RowModelRemote(mock(RowModelCatalog.class),null,config,proofs,null,mock(RowModelPins.class));
  }

  public static String probeScope(JsonNode request) {
    return CodelistExchangeStore.scope("tenant-a",hash(request.get("sourceId")));
  }

  @Test void assembledEvidenceCheckedBeforeReservation() throws Exception {
    var full = body("VERIFY_FINAL");
    var evidence = (ObjectNode)full.remove("context");
    full.remove(List.of("evidenceHash","observationCount"));
    full.set("evidence",evidence);
    var items = evidence.putArray("observations");
    body("VERIFY_PAGE").get("observations").forEach(items::add);
    for (int i=0; i<8190; i++)
      items.addObject().put("original"," ".repeat(128+i%128)+"X-A"+" ".repeat(i/128))
          .put("frequency",1).put("referenceDate","2026-03-01");
    String digest = hash(evidence);
    var artifact = CodelistExchangeStore.result("evidence",digest,evidence);
    int bytes = JSON.writeValueAsBytes(artifact).length;
    assertEquals(2335024,bytes);
    assertTrue(bytes <= read(Files.readAllBytes(ROOT.resolve("routes.json")))
        .at("/routes/ARTIFACT_I_evidence/responseBytes").intValue());
    try (var store = mockStatic(CodelistExchangeStore.class,CALLS_REAL_METHODS)) {
      CodelistEvidenceReader.validateRequest(full,evidence.get("tenant").asText());
      store.verify(() -> CodelistExchangeStore.result(eq("evidence"),eq(digest),any()));
    }
  }

  @Test void firstCsvProbeAfterRegistrationOutage() {
    var db = mock(JdbcTemplate.class);
    when(db.getDataSource()).thenReturn(mock(javax.sql.DataSource.class));
    var sessions = new CodelistSessions(db,Clock.systemUTC());
    var config = new RowModelNegotiation(true,List.of(),false,true,List.of(),true);
    var source = hash(body("VERIFY_FINAL").get("sourceId"));
    when(db.update(contains("insert into ouf_sem.codelist_scope"),any(Object[].class)))
        .thenThrow(new org.springframework.jdbc.CannotGetJdbcConnectionException("offline"));
    assertThrows(org.springframework.jdbc.CannotGetJdbcConnectionException.class,
        () -> sessions.remember("tenant-a",source));
    when(db.queryForObject(contains("pg_is_in_recovery"),eq(Boolean.class),any(Object[].class))).thenReturn(false,true);
    when(db.queryForObject(contains("nextval"),eq(Long.class))).thenReturn(7L);
    var scope = CodelistExchangeStore.scope("tenant-a",source);
    assertEquals(0,sessions.epoch("tenant-a",scope,"SOURCE_UNAVAILABLE",config));
    assertEquals(7,sessions.epoch("tenant-a",scope,"SOURCE_UNAVAILABLE",config));
  }

  @Test void mixed() {
    var request = body("VERIFY_MIXED");
    String tenant = request.at("/evidence/tenant").asText();
    CodelistEvidenceReader.validateRequest(request, tenant);
    for (String key : List.of("practiceRef","batchId","analysisId","expectedRevision")) {
      var partial = request.deepCopy();
      partial.remove(key);
      assertThrows(IllegalArgumentException.class, () -> CodelistEvidenceReader.validateRequest(partial, tenant));
    }
  }

  static String sha(Path path) throws Exception {
    return "sha256:" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
        .digest(Files.readAllBytes(path)));
  }

  @Test void ownerManifestAndPackagedSchema() throws Exception {
    var manifest = ROOT.resolve("manifest.json");
    assertEquals("sha256:1f8b1d0ca0c9384190e4e715f1d2481539ac3b1e533a80b1351d2665722cd5db",sha(manifest));
    for (var entry : read(Files.readAllBytes(manifest)).get("files").properties())
      assertEquals(entry.getValue().asText(),sha(ROOT.resolve(entry.getKey())));
    assertEquals(read(Files.readAllBytes(ROOT.resolve("routes.json"))).get("profileManifest").asText(),
        sha(ROOT.resolveSibling(CODELIST).resolve("manifest.json")));
    try (var schema = getClass().getResourceAsStream("/exchange.schema.json")) {
      assertArrayEquals(Files.readAllBytes(ROOT.resolve("exchange.schema.json")),schema.readAllBytes());
    }
  }

  public static ObjectNode mutate(JsonNode message, JsonNode change) {
    ObjectNode copy = message.deepCopy();
    String path = change.get("path").asText();
    int slash = path.lastIndexOf('/');
    ((ObjectNode)copy.at(path.substring(0, slash))).set(path.substring(slash+1),change.get("set"));
    return copy;
  }

  @Test void pinAndEveryVerifyVariant() throws Exception {
    for (String id : List.of("VERIFY","VERIFY_ABSTAIN","VERIFY_MIXED","VERIFY_PAGE","VERIFY_PAGE_MIXED",
        "VERIFY_FINAL","VERIFY_FINAL_MIXED")) {
      var request = body(id);
      var vector = V.get(id);
      var pin = V.get(id.endsWith("MIXED") ? "PIN_CSV_MIXED" : request.has("context") ? "PIN_CSV" : "PIN_API");
      var owner = (ObjectNode)pin.at("/response/body");
      String tenant = owner.path("tenant").asText();
      CodelistEvidenceReader.validateRequest(request,tenant);
      var result = vector.at("/response/body");
      if (id.startsWith("VERIFY_PAGE")) {
        assertEquals(result,CodelistExchangeStore.ack(request));
        assertEquals(body(id.replace("PAGE","FINAL")),CodelistExchangeStore.binding(request));
      } else {
        exchange(result,"verified");
        if (result.has("receipt")) {
          assertEquals(hash(result.at("/candidate/rule")),result.at("/receipt/ruleHash").asText());
          assertEquals(hash(result.get("receipt")),result.at("/candidate/verification/receiptHash").asText());
          assertEquals(canonical(CodelistReceipt.summary(result.get("receipt"))),canonical(result.get("summary")));
        } else assertEquals(canonical(result),canonical(CodelistVerification.abstain(request.get("evidence"),"INCOMPATIBLE")));
      }
      var db = mock(JdbcTemplate.class);
      when(db.update(anyString(),any(Object[].class))).thenReturn(1);
      var gateway = mock(RowModelGateway.class);
      var pins = new RowModelPins(tenant,null,gateway,db,Clock.fixed(Instant.parse("2026-03-02T00:00:00Z"),
          ZoneOffset.UTC),RowModelLimits.CONTRACT,true,true);
      var catalog = JSON.treeToValue(owner.get("catalog"),RowModelCatalog.Catalog.class);
      var view = new RowModelCatalog.View(catalog,owner.get("generation").asText().replaceFirst("^sha256:",""));
      var release = new RowModelCatalog.Release(null,view,null,null);
      var selectors = RowModelPins.selectors(request);
      var profile = UUID.fromString(request.get("profileId").asText());
      var reply = new java.util.concurrent.atomic.AtomicReference<JsonNode>(owner);
      when(gateway.verificationPin(eq(profile),eq(1),any(),eq(selectors))).thenAnswer(inv ->
          canonical(reply.get()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      java.util.function.Function<ObjectNode,RowModelPins.Pin> fetch = q -> {
        CodelistEvidenceReader.validateRequest(q,tenant);
        return pins.verification(tenant,profile,1,q.get("sourceId").asText(),owner.get("profileHash").asText(),
            release,ref -> {},id.equals("VERIFY") || id.equals("VERIFY_ABSTAIN"),q);
      };
      var first = fetch.apply(request);
      var added = owner.deepCopy();
      added.withArray("evidenceHashes").add("sha256:" + "f".repeat(64));
      reply.set(added);
      assertEquals(first.digest(),fetch.apply(request).digest());
      clearInvocations(db);
      var removed = owner.deepCopy();
      removed.putArray("evidenceHashes");
      reply.set(removed);
      assertThrows(SecurityException.class, () -> fetch.apply(request));
      for (var mutation : pin.get("reject")) if (mutation.get("path").asText().startsWith("/response/body")) {
        reply.set(mutate(pin,mutation).at("/response/body"));
        assertThrows(RuntimeException.class, () -> fetch.apply(request), mutation.toString());
      }
      reply.set(owner);
      for (var mutation : vector.get("reject")) if (mutation.get("path").asText().startsWith("/request/body")) {
        ObjectNode bad = mutate(vector,mutation).at("/request/body").deepCopy();
        assertThrows(RuntimeException.class, () -> fetch.apply(bad), mutation.toString());
      }
      verifyNoInteractions(db);
    }
  }

  @Test void catalogArtifactsAndIndex() throws Exception {
    for (var id : List.of("CATALOG","CATALOG_CSV")) {
      var expected = V.at("/" + id + "/response/body");
      var view = new RowModelCatalog.View(JSON.treeToValue(expected.get("catalog"),RowModelCatalog.Catalog.class),
          expected.get("generation").asText().replaceFirst("^sha256:",""));
      assertEquals(expected,JSON.valueToTree(RowModelCatalog.exchangeView(view)));
    }
    for (String consumer : List.of("I","U")) {
      for (String kind : List.of("receipt","evidence","localMap")) {
        String id = "ARTIFACT_" + consumer + "_" + kind;
        var request = body(id);
        var expected = V.at("/" + id + "/response/body");
        exchange(request,"artifact");
        assertEquals(expected,CodelistExchangeStore.result(kind,request.path("digest").asText(),expected.get("content")));
        assertThrows(IllegalArgumentException.class, () -> CodelistExchangeStore.result(kind,hash(request),expected.get("content")));
      }
      var manifest = (ObjectNode)V.at("/MANIFEST_" + consumer + "/response/body");
      var page = V.at("/PAGE_" + consumer + "/response/body");
      exchange(manifest,"manifest");
      exchange(page,"page");
      assertEquals(hash(page.get("concepts")),manifest.at("/pages/0/hash").asText());
      var index = manifest.deepCopy();
      index.remove(List.of("order","pages","indexHash"));
      index.set("concepts",page.get("concepts"));
      assertEquals(hash(index),body("PAGE_" + consumer).get("indexHash").asText());
    }
    var ready = V.at("/READY_VERIFY/request/headers/OUF-Ready-Scope");
    assertEquals(ready.asText(),CodelistExchangeStore.scope("t1",hash(body("VERIFY").get("sourceId"))));
  }

  @Test void mixedEvaluationRereadsExactGroupAndFencesPublication() throws Exception {
    var request = body("VERIFY_MIXED");
    var owner = (ObjectNode)V.at("/PIN_CSV_MIXED/response/body");
    String tenant = owner.path("tenant").asText();
    var catalog = mock(RowModelCatalog.class);
    var view = new RowModelCatalog.View(JSON.treeToValue(owner.get("catalog"),RowModelCatalog.Catalog.class),
        owner.get("generation").asText().substring(7));
    var evaluator = mock(RowModelAssessmentService.class);
    var release = new RowModelCatalog.Release(null,view,null,evaluator);
    when(catalog.snapshot()).thenReturn(release);
    var index = mock(it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.class);
    when(evaluator.second()).thenReturn(index);
    var vocabulary = V.at("/VERIFY_MIXED/response/body/candidate/rule/vocabulary");
    var proposal = request.get("proposal");
    var entry = new RowModelNegotiation.Vocabulary(view.catalog().hash(),view.generation(),
        proposal.get("propertyIri").asText(),proposal.get("rangeIri").asText(),proposal.get("schemeIri").asText(),
        vocabulary.get("edition").asText(),UUID.fromString(vocabulary.get("revisionId").asText()),
        null,null,null,null,null,null);
    var config = new RowModelNegotiation(true,List.of(),false,true,List.of(entry),true);
    var gateway = mock(RowModelGateway.class);
    var db = mock(JdbcTemplate.class);
    when(db.update(anyString(),any(Object[].class))).thenReturn(1);
    when(db.queryForList(contains("pin_hash from"),eq(String.class),eq(tenant),anyString())).thenReturn(List.of("pin"));
    var pins = new RowModelPins(tenant,catalog,gateway,db,Clock.fixed(Instant.parse("2026-03-02T00:00:00Z"),
        ZoneOffset.UTC),RowModelLimits.CONTRACT,true,true);
    var proofs = mock(RowModelProofs.class);
    var sessions = mock(CodelistSessions.class);
    var store = mock(CodelistExchangeStore.class);
    var indexes = mock(CodelistIndexStore.class);
    when(proofs.indexes()).thenReturn(indexes);
    when(proofs.sessions()).thenReturn(sessions);
    when(proofs.exchangeStore(any())).thenReturn(store);
    var artifact = (ObjectNode)V.at("/MANIFEST_I/response/body").deepCopy();
    artifact.remove(List.of("order","pages","indexHash"));
    artifact.set("concepts",V.at("/PAGE_I/response/body/concepts"));
    when(indexes.build(eq(tenant),eq(view),eq(entry),any(),any())).thenReturn(artifact);
    var claim = new CodelistSessions.Claim(tenant,hash(request),1,1,1,1,Instant.MAX,"RUNNING",Instant.MAX);
    when(sessions.reserve(eq(tenant),eq(hash(request)),anyString(),any())).thenReturn(claim);
    when(sessions.healthy(claim)).thenReturn(claim);
    when(sessions.failed(eq(claim),any())).thenAnswer(call -> call.getArgument(1));
    when(sessions.evaluate(eq(claim),anyString(),any())).thenAnswer(call ->
        call.getArgument(2,java.util.function.Supplier.class).get());
    doAnswer(call -> { call.getArgument(1,Runnable.class).run(); return null; })
        .when(sessions).complete(eq(claim),any());
    var vault = new RowModelCsvStore(db,null,javax.crypto.KeyGenerator.getInstance("AES").generateKey(),Clock.systemUTC());
    var service = new RowModelRemote(catalog,gateway,config,proofs,vault,pins);
    byte[] wire = JSON.writeValueAsBytes(request);
    var id = UUID.fromString(request.path("profileId").asText());
    var group = RowModelPins.selectors(request);
    var added = owner.deepCopy();
    added.withArray("evidenceHashes").add("sha256:" + "f".repeat(64));
    var revoked = owner.deepCopy();
    revoked.putArray("evidenceHashes");
    when(gateway.verificationPin(eq(id),eq(1),any(),eq(group))).thenReturn(JSON.writeValueAsBytes(owner),
        JSON.writeValueAsBytes(added),JSON.writeValueAsBytes(owner),JSON.writeValueAsBytes(revoked));
    var result = service.codelist(wire,tenant,ref -> {});
    assertEquals(canonical(V.at("/VERIFY_MIXED/response/body/summary")),canonical(result.get("summary")));
    assertEquals(hash(request.get("evidence")),result.at("/receipt/evidenceHash").asText());
    assertEquals(hash(result.get("receipt")),result.at("/candidate/verification/receiptHash").asText());
    verify(store).publish(claim,result,request,release,config);
    assertThrows(SecurityException.class, () -> service.codelist(wire,tenant,ref -> {}));
    verify(gateway,times(4)).verificationPin(eq(id),eq(1),any(),eq(group));
    verify(sessions,times(1)).complete(eq(claim),any());
  }


  /** Use the real request handlers with a synthetic owner, release and durable checkpoints. */
  public static ObjectNode receive(String id, byte[] input) throws Exception {
    var gateway = mock(RowModelGateway.class);
    var catalog = mock(RowModelCatalog.class);
    var proofs = mock(RowModelProofs.class);
    var store = mock(CodelistExchangeStore.class);
    when(proofs.exchangeStore(any())).thenReturn(store);
    var vault = mock(RowModelCsvStore.class);
    var db = mock(JdbcTemplate.class);
    var expected = (ObjectNode)V.at("/" + id + "/response/body");
    var config = new RowModelNegotiation(true,List.of(),false,true,List.of(),true);
    if (id.startsWith("ARTIFACT")) {
      var service = new RowModelRemote(catalog,gateway,config,proofs,vault);
      when(store.artifact(anyString(),any())).thenAnswer(call -> {
        var request = call.getArgument(1,ObjectNode.class);
        var content = expected.get("content");
        if (!request.get("generation").equals(content.has("generation") ? content.get("generation")
            : V.at("/CATALOG/response/body/generation"))) throw new RowModelRemote.Stale();
        return CodelistExchangeStore.result(request.get("kind").asText(),request.get("digest").asText(),content);
      });
      return service.artifact(input,body(id).get("tenant").asText(),ref -> {});
    }
    if (!id.startsWith("VERIFY")) {
      var indexes = mock(CodelistIndexStore.class);
      when(proofs.indexes()).thenReturn(indexes);
      when(indexes.verifiedPage(eq("tenant-a"),eq(body(id).path("indexRef").asText()),
          eq(body(id).path("indexHash").asText()),eq(body(id).path("ordinal").asInt()))).thenReturn(expected);
      return new RowModelRemote(catalog,gateway,config,proofs,vault).indexPage(input,"tenant-a",ref -> {});
    }
    String pinId = id.endsWith("MIXED") ? "PIN_CSV_MIXED" : body(id).has("context") ? "PIN_CSV" : "PIN_API";
    var owner = V.at("/" + pinId + "/response/body");
    var profile = UUID.fromString(owner.at("/unitProfileRef/profileId").asText());
    var source = new RowModelNegotiation.Source(owner.get("sourceId").asText(),profile,1,
        owner.at("/unitProfileRef/unitRef").asText(),owner.at("/unitProfileRef/schemaHash").asText(),
        owner.get("profileHash").asText(),strings(owner.get("contracts")),List.of(),List.of(),List.of());
    if (pinId.equals("PIN_API")) config = new RowModelNegotiation(true,List.of(source),false,true,List.of());
    String tenant = owner.path("tenant").asText();
    var pins = new RowModelPins(tenant,catalog,gateway,db,Clock.fixed(Instant.parse("2026-03-02T00:00:00Z"),
        ZoneOffset.UTC),RowModelLimits.CONTRACT,true,true);
    var view = new RowModelCatalog.View(JSON.treeToValue(owner.get("catalog"),RowModelCatalog.Catalog.class),
        owner.get("generation").asText());
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(null,view,null,null));
    when(db.update(anyString(),any(Object[].class))).thenReturn(1);
    when(db.queryForList(contains("pin_hash from"),eq(String.class),eq(tenant),anyString())).thenReturn(List.of("pin"));
    when(gateway.verificationPin(any(),anyInt(),any(),any())).thenAnswer(call -> {
      var selector = RowModelPins.selectors((ObjectNode)V.at("/" + pinId + "/request/query"));
      if (!Objects.equals(selector,call.getArgument(3))) throw new SecurityException();
      return JSON.writeValueAsBytes(owner);
    });
    if (id.startsWith("VERIFY_FINAL")) {
      var page = body(id.replace("FINAL","PAGE"));
      when(store.assemble(eq(tenant),any())).thenAnswer(call -> {
        if (!CodelistExchangeStore.binding(page).equals(call.getArgument(1))) throw new RowModelRemote.Stale();
        var full = CodelistExchangeStore.binding(page);
        var evidence = (ObjectNode)full.remove("context");
        evidence.set("observations",page.get("observations"));
        full.remove(List.of("evidenceHash","observationCount"));
        full.set("evidence",evidence);
        return full;
      });
    }
    var sessions = mock(CodelistSessions.class);
    when(proofs.sessions()).thenReturn(sessions);
    when(sessions.reserve(eq(tenant),anyString(),anyString(),any())).thenAnswer(call ->
        new CodelistSessions.Claim(tenant,call.getArgument(1),1,1,1,1,Instant.MAX,"RUNNING",Instant.MAX));
    when(sessions.healthy(any())).thenAnswer(call -> call.getArgument(0));
    when(sessions.evaluate(any(),anyString(),any())).thenReturn(expected.deepCopy());
    when(sessions.failed(any(),any())).thenAnswer(call -> call.getArgument(1));
    try {
      return new RowModelRemote(catalog,gateway,config,proofs,vault,pins).codelist(input,tenant,ref -> {});
    } catch (RuntimeException rejected) {
      verify(sessions,never()).complete(any(),any());
      verifyNoInteractions(db);
      throw rejected;
    }
  }

  @Test void offDoesNotNegotiateOrReserve() throws Exception {
    var catalog = mock(RowModelCatalog.class);
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("old",UUID.randomUUID(),"hash"),"a".repeat(64));
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(null,view,null,null));
    var proofs = mock(RowModelProofs.class);
    var gateway = mock(RowModelGateway.class);
    var remote = new RowModelRemote(catalog,gateway,new RowModelNegotiation(true,List.of()),proofs,null);
    assertSame(view,remote.catalogResponse(ref -> {}));
    assertThrows(SecurityException.class, () -> remote.codelist(JSON.writeValueAsBytes(body("VERIFY")),"t1",ref -> {}));
    assertThrows(SecurityException.class, () -> remote.artifact(new byte[0],"t1",ref -> {}));
    remote.resumeVerification("t1",actor -> fail("paused"));
    verifyNoInteractions(proofs,gateway);
  }
}

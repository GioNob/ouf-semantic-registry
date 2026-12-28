package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import static it.comune.trieste.ouf.semantic.application.CodelistVerificationTest.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.CodelistIndexBuilder;
import it.comune.trieste.ouf.semantic.adapters.discovery.CodelistValues;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.*;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.schema-gov.enabled=false"})
class CodelistPersistenceRuntimeTest {
  @Autowired JdbcTemplate db;
  final String tenant = UUID.randomUUID().toString();
  final Instant start = Instant.parse("2026-01-01T00:00:00Z");

  CodelistSessions restart(long seconds) {
    return new CodelistSessions(db, Clock.fixed(start.plusSeconds(seconds), ZoneOffset.UTC));
  }

  @AfterEach void cleanup() {
    db.update("delete from ouf_sem.codelist_value_page where tenant_id=?",tenant);
    db.update("delete from ouf_sem.codelist_value_index where tenant_id=?",tenant);
    db.update("delete from ouf_sem.row_model_pin_locator where tenant_id=?", tenant);
    for (String table : List.of("artifact","chunk","upload","scope","receipt","evaluation","session","pending","page","index"))
      db.update("delete from ouf_sem.codelist_" + table + " where tenant_id=?", tenant);
  }

  @Test void directPagesSharedByPropertiesAndRecheckedOnRestart() throws Exception {
    var request = vector(1);
    ((ObjectNode)request.get("evidence")).put("tenant",tenant);
    var rdf = CodelistDiscoveryTest.RDF + """
        :q a o:ObjectProperty ; r:domain :row ; r:range :range .
        :item s:broader :missing .
        """;
    var release = CodelistDiscoveryTest.release(request,rdf);
    for (String property : List.of("p","q")) {
      ((ObjectNode)request.get("proposal")).put("propertyIri",CodelistDiscoveryTest.NS+property);
      var result = CodelistVerification.evaluate(request,release,CodelistDiscoveryTest.ENABLED,
          new CodelistIndexStore(db),()->{});
      assertEquals("VERIFIED",result.at("/receipt/status").asText());
    }
    assertEquals(1,db.queryForObject("""
        select count(*) from ouf_sem.codelist_value_index where tenant_id=? and ready
        """,Integer.class,tenant));
    assertEquals(1,db.update("""
        update ouf_sem.codelist_value_page set content='[]'::jsonb where tenant_id=? and ordinal=0
        """,tenant));
    assertThrows(IllegalArgumentException.class, () -> CodelistVerification.evaluate(request,
        CodelistDiscoveryTest.release(request,rdf),CodelistDiscoveryTest.ENABLED,new CodelistIndexStore(db),()->{}));
  }

  @Test void directSealRequiresEveryPageAndFreshFence() {
    var store = new CodelistIndexStore(db);
    var members = new ArrayList<CodelistValues.Member>();
    for (int i=0;i<257;i++) members.add(new CodelistValues.Member(
        "urn:fixture:%03d".formatted(i),List.of(),List.of(),List.of(),List.of(),List.of(),List.of()));
    var source = CodelistIndexStore.direct("urn:fixture:scheme",members);
    var count = new java.util.concurrent.atomic.AtomicInteger();
    assertThrows(RowModelRemote.Stale.class, () -> store.materialize(tenant,"g",source,()->{
      if (count.incrementAndGet()==3) throw new RowModelRemote.Stale();
    }));
    assertEquals(1,db.queryForObject("select count(*) from ouf_sem.codelist_value_page where tenant_id=?",
        Integer.class,tenant));
    assertEquals(0,db.queryForObject("select count(*) from ouf_sem.codelist_value_index where tenant_id=? and ready",
        Integer.class,tenant));
    new CodelistIndexStore(db).materialize(tenant,"g",source,()->{});
    store.materialize(tenant,"g",source,()->{});
    assertEquals(2,db.queryForObject("select count(*) from ouf_sem.codelist_value_page where tenant_id=?",
        Integer.class,tenant));
    assertEquals(1,db.queryForObject("select count(*) from ouf_sem.codelist_value_index where tenant_id=? and ready",
        Integer.class,tenant));
    var other = CodelistIndexStore.direct("urn:fixture:scheme",List.of());
    assertThrows(IllegalArgumentException.class, () -> store.materialize(tenant,"g",other,()->{}));
    store.materialize(tenant,"next",other,()->{});
  }

  @Test void derivedIndexReopensAndChangesWithCatalog() throws Exception {
    var vector = vector(1);
    var evidence = ((ObjectNode) vector.get("evidence")).put("tenant",tenant);
    String prior = null;
    for (String digest : List.of("a","b")) {
      evidence.put("catalogHash","sha256:"+digest.repeat(64));
      var rule = CodelistVerification.evaluate(vector,CodelistDiscoveryTest.release(vector),
          CodelistDiscoveryTest.ENABLED,new CodelistIndexStore(db),()->{}).at("/candidate/rule");
      assertTrue(rule.isObject());
      var reopened = CodelistVerification.evaluate(vector,CodelistDiscoveryTest.release(vector),
          CodelistDiscoveryTest.ENABLED,new CodelistIndexStore(db),()->{}).at("/candidate/rule");
      assertEquals(rule,reopened);
      String ref = rule.at("/vocabulary/indexRef").asText();
      assertNotEquals(prior,ref);
      prior = ref;
    }
    assertEquals(2,db.queryForObject("select count(*) from ouf_sem.codelist_index where tenant_id=? and state='READY'",
        Integer.class,tenant));
  }

  @Test void V01V02V16SealedRequestSurvivesRestartAndReconcilesTheSameReceipt() throws Exception {
    var v = vector(10);
    var e = ((ObjectNode) v.get("evidence")).put("tenant", tenant);
    var proposal = v.get("proposal");
    var id = UUID.randomUUID();
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("1", UUID.randomUUID(),
        e.get("catalogHash").asText()), e.get("generation").asText());
    var owner = JSON.createObjectNode().put("tenant", tenant).put("version", 1).put("state", "ACTIVE")
        .put("practiceState", "DRAFT").put("fileHash", e.get("inputHash").asText())
        .put("assetId", UUID.randomUUID().toString()).put("eligibleFrom", Instant.EPOCH.toString());
    for (String key : List.of("sourceId","profileHash","practiceRef","generation")) owner.set(key, e.get(key));
    owner.set("catalog", JSON.valueToTree(view.catalog()));
    owner.putObject("unitProfileRef").put("profileId", id.toString()).put("profileVersion", 1)
        .put("unitRef", "table:0").put("schemaHash", e.get("schemaHash").asText());
    owner.putArray("extensions").add(CODELIST);
    owner.putArray("evidenceHashes").add(CodelistEvidenceReader.attestation(proposal, e));
    owner.putArray("contracts").add(V2).add("ouf.mapping-bundle.v1").add("ouf.lot-outcome.v1");
    owner.putArray("classifications");
    owner.putArray("sharedLists");
    owner.putArray("points");
    var request = JSON.createObjectNode().put("contract", CODELIST).put("profileId", id.toString())
        .put("profileVersion", 1).put("sourceId", e.get("sourceId").asText());
    request.putArray("extensions").add(CODELIST);
    request.set("proposal", proposal);
    request.set("evidence", e);
    var entry = new RowModelNegotiation.Vocabulary(view.catalog().hash(), view.generation(),
        proposal.get("propertyIri").asText(), proposal.get("rangeIri").asText(), proposal.get("schemeIri").asText(),
        "1", UUID.randomUUID(), null,null,null,null,null,null);
    var config = new RowModelNegotiation(true, List.of(), false, true, List.of(entry));
    var catalog = mock(RowModelCatalog.class);
    var evaluator = mock(RowModelAssessmentService.class);
    var index = mock(it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex.class);
    var builder = mock(CodelistIndexBuilder.class);
    when(evaluator.second()).thenReturn(index);
    when(index.builder(anyString(),anyString(),anyString(),anyString())).thenReturn(builder);
    when(builder.size()).thenReturn(3);
    when(builder.source()).thenReturn(fixture(entry.schemeIri(),v.at("/index/concepts")));
    when(builder.page(0,3,null,null,null)).thenReturn((com.fasterxml.jackson.databind.node.ArrayNode) v.at("/index/concepts"));
    var release = new RowModelCatalog.Release(null, view, null, evaluator);
    when(catalog.snapshot()).thenReturn(release);
    var gateway = mock(RowModelGateway.class);
    var rejected = mock(it.comune.trieste.ouf.semantic.adapters.discovery.RowModelGatewayClient.CredentialFailure.class);
    when(rejected.getMessage()).thenReturn("GATEWAY_TOKEN_REJECTED");
    when(gateway.verificationPin(eq(id),eq(1),any(Runnable.class),isNull()))
        .thenThrow(new RowModelGateway.Unavailable(Duration.ofHours(2),"HTTP_429","PIN"))
        .thenThrow(rejected)
        .thenThrow(new RowModelGateway.Unavailable(Duration.ofHours(2),"HTTP_507","PIN"))
        .thenReturn(canonical(owner).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var key = javax.crypto.KeyGenerator.getInstance("AES").generateKey();
    java.util.function.Supplier<RowModelRemote> reopen = () -> new RowModelRemote(catalog, gateway, config,
        new RowModelProofs(db), new RowModelCsvStore(db, null, key, Clock.systemUTC()),
        new RowModelPins(tenant,catalog,gateway,db,Clock.systemUTC()));
    byte[] body = canonical(request).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertThrows(SecurityException.class, () -> reopen.get().codelist(body,tenant, ref -> { throw new SecurityException(); }));
    assertThrows(RowModelGateway.Unavailable.class, () -> reopen.get().codelist(body,tenant,ref -> {}));
    db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute'-interval '1 minute' where tenant_id=?",tenant);
    assertThrows(RowModelGateway.Unavailable.class, () -> reopen.get().resumeVerification(tenant,
        actor -> ref -> { throw new RowModelRemote.PolicyUnavailable(); }));
    assertEquals("PAUSED",db.queryForObject(
        "select state from ouf_sem.codelist_session where tenant_id=? and reason='AUTHORITY'",String.class,tenant));
    db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute'-interval '1 minute' where tenant_id=?",tenant);
    assertSame(rejected,assertThrows(RuntimeException.class, () -> reopen.get().resumeVerification(tenant, actor -> ref -> {})));
    assertEquals("OPEN",db.queryForObject(
        "select state from ouf_sem.codelist_session where tenant_id=? and reason='CREDENTIAL'",String.class,tenant));
    assertNull(new RowModelProofs(db).sessions().due(tenant));
    db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute'-interval '1 minute' where tenant_id=?",tenant);
    var retry = assertThrows(RowModelGateway.Unavailable.class,
        () -> reopen.get().resumeVerification(tenant, actor -> ref -> {}));
    assertEquals(Duration.ofHours(2),retry.retryAfter);
    assertNull(new RowModelProofs(db).sessions().due(tenant));
    db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute'-interval '1 minute' where tenant_id=?",tenant);
    assertNotNull(new RowModelProofs(db).sessions().due(tenant));
    reopen.get().resumeVerification(tenant, actor -> ref -> {});
    var replay = reopen.get().codelist(body,tenant,ref -> {});
    assertEquals("VERIFIED_PARTIAL", replay.at("/receipt/status").asText());
    assertEquals(replay, reopen.get().codelist(body,tenant,ref -> {}));
    assertEquals(1, db.queryForObject("select count(*) from ouf_sem.codelist_receipt where tenant_id=?",
        Integer.class,tenant).intValue());
    assertNull(new RowModelProofs(db).sessions().due(tenant));
    verify(builder,times(1)).page(0,3,null,null,null);
    for (String kind : List.of("receipt","evidence")) {
      var content = kind.equals("receipt") ? replay.get("receipt") : e;
      var query = JSON.createObjectNode().put("tenant",tenant).put("kind",kind).put("digest",hash(content));
      query.set("generation",e.get("generation"));
      query.set("sourceId",e.get("sourceId"));
      query.putArray("extensions").add(CODELIST);
      var artifact = reopen.get().artifact(JSON.writeValueAsBytes(query),tenant, ref -> assertEquals(hash(content),ref));
      assertEquals(canonical(content),canonical(artifact.get("content")));
      query.put("generation","urn:wrong");
      assertThrows(RowModelRemote.Stale.class, () -> reopen.get().artifact(JSON.writeValueAsBytes(query),tenant,ref -> {}));
    }
    var vocab = replay.at("/candidate/rule/vocabulary");
    var pages = new CodelistIndexStore(db);
    String ref = vocab.path("indexRef").asText(), digest = vocab.path("indexHash").asText();
    assertEquals(3,pages.verifiedPage(tenant,ref,digest,-1).path("conceptCount").asInt());
    assertEquals(3,pages.verifiedPage(tenant,ref,digest,0).path("concepts").size());
  }

  @Test void transientDatabaseFailuresKeepInputAndCheckpoint() {
    var store = restart(0);
    for (RuntimeException error : List.of(
        new org.springframework.jdbc.CannotGetJdbcConnectionException("connection", new java.sql.SQLException("lost", "08006")),
        new org.springframework.transaction.CannotCreateTransactionException("begin", new java.sql.SQLTransientConnectionException()))) {
      String operation = error.getClass().getSimpleName();
      var claim = store.reserve(tenant, operation, "source", new byte[]{1});
      var result = JSON.createObjectNode();
      result.putObject("summary");
      store.evaluate(claim, "binding", () -> result);
      assertInstanceOf(RowModelGateway.Unavailable.class, store.failed(claim, error));
      var resumed = restart(10);
      assertArrayEquals(new byte[]{1}, resumed.due(tenant).sealed());
      var next = resumed.reserve(tenant, operation);
      assertEquals(result, resumed.evaluate(next, "binding", () -> fail("lost checkpoint")));
      resumed.complete(next, () -> {});
    }
  }

  @Test void exhaustedDatabaseIncidentRequiresSuccessfulDatabaseProbe() {
    var store = restart(0);
    var claim = store.reserve(tenant, "db");
    store.failed(claim, new org.springframework.dao.TransientDataAccessResourceException("offline"));
    var unavailable = spy(db);
    doThrow(new org.springframework.dao.TransientDataAccessResourceException("offline"))
        .when(unavailable).queryForObject(contains("codelist_evaluation"), eq(Boolean.class), eq(tenant), eq("db"));
    var expired = new CodelistSessions(unavailable, Clock.fixed(start.plusSeconds(86400), ZoneOffset.UTC));
    var open = expired.reserve(tenant, "db");
    assertThrows(org.springframework.dao.TransientDataAccessResourceException.class, () -> expired.healthy(open));
    expired.failed(open, new RowModelGateway.Unavailable(Duration.ZERO));
    assertEquals("DATABASE", db.queryForObject("select reason from ouf_sem.codelist_session where tenant_id=?", String.class, tenant));
    assertEquals("OPEN", db.queryForObject("select state from ouf_sem.codelist_session where tenant_id=?", String.class, tenant));
    var recovered = restart(90000);
    assertEquals(2, recovered.healthy(recovered.reserve(tenant, "db")).session());
  }

  @Test void V28V29V30RestartBackoffRevocationAndNewSessionOnlyAfterRecovery() {
    var first = restart(0);
    var claim = first.reserve(tenant, "a");
    first.failed(claim, new RowModelGateway.Unavailable(Duration.ofHours(4)));
    assertThrows(RowModelGateway.Unavailable.class, () -> restart(14399).reserve(tenant,"a"));
    assertEquals(1, restart(1).reserve(tenant,"independent").attempts());
    var resumed = restart(14400).reserve(tenant,"a");
    assertEquals(2, resumed.attempts());
    assertThrows(RowModelRemote.Stale.class, () -> first.check(claim));
    var expired = restart(86400);
    var open = expired.reserve(tenant,"a");
    assertEquals("OPEN", open.state());
    assertThrows(RowModelGateway.Unavailable.class, () -> expired.reserve(tenant,"a"));
    var healthy = expired.healthy(open);
    assertEquals(2, healthy.session());
    assertEquals(3, healthy.cumulative());
    assertThrows(RowModelRemote.Stale.class, () -> expired.healthy(open));
    expired.failed(healthy, new SecurityException());
    assertThrows(RowModelRemote.Stale.class, () -> restart(100000).reserve(tenant,"a"));
  }

  @Test void sourceBackpressureLeavesIndependentAdmissionsAvailable() {
    var sessions = restart(0);
    for (int i = 0; i < 8; i++) sessions.reserve(tenant, "a" + i, "source", new byte[]{1});
    assertThrows(RowModelGateway.Unavailable.class, () -> sessions.reserve(tenant,"a8","source",new byte[]{1}));
    assertEquals(1, sessions.reserve(tenant,"b","another",new byte[]{1}).attempts());
    assertThrows(RowModelGateway.Unavailable.class, () -> sessions.reserve(tenant,"a1","source",new byte[]{1}));
  }

  @Test void issuerRefusalDuringOpenProbeSurvivesRestart() {
    var store = restart(0);
    var first = store.reserve(tenant,"verify","source",new byte[]{1});
    store.failed(first,new RowModelGateway.Unavailable(Duration.ofDays(1)));
    var probe = restart(86400).reserve(tenant,"verify");
    var rejected = mock(it.comune.trieste.ouf.semantic.adapters.discovery.RowModelGatewayClient.CredentialFailure.class);
    when(rejected.getMessage()).thenReturn("GATEWAY_TOKEN_REJECTED");
    restart(86400).failed(probe,rejected);
    assertEquals("CREDENTIAL",db.queryForObject(
        "select reason from ouf_sem.codelist_session where tenant_id=?",String.class,tenant));
    assertNull(restart(172799).due(tenant));
    assertArrayEquals(new byte[]{1},restart(172800).due(tenant).sealed());
    var daily = restart(172800).reserve(tenant,"verify");
    assertEquals("OPEN",daily.state());
    // Simulate a crash before recording the probe result.
    assertNull(restart(259199).due(tenant));
    assertThrows(RowModelGateway.Unavailable.class, () -> restart(259199).reserve(tenant,"verify"));
    assertNotNull(restart(259200).due(tenant));
    // The issuer answers again but the owner is down: back to the hourly probe, even after another crash.
    restart(259200).failed(restart(259200).reserve(tenant,"verify"),new RowModelGateway.Unavailable(Duration.ZERO));
    assertNotEquals("CREDENTIAL",db.queryForObject(
        "select reason from ouf_sem.codelist_session where tenant_id=?",String.class,tenant));
    restart(262800).reserve(tenant,"verify");
    assertNotNull(restart(266400).due(tenant));
  }

  @Test void V30AttemptLimitAndSingleIncident() {
    var store = restart(0);
    var c = store.reserve(tenant, "limited");
    db.update("update ouf_sem.codelist_session set attempts=128,cumulative=128 where tenant_id=?", tenant);
    var last = new CodelistSessions.Claim(tenant,"limited",1,c.fence(),128,128,c.deadline(),c.state(),c.next());
    store.failed(last, new RowModelGateway.Unavailable(Duration.ZERO));
    assertEquals("OPEN", restart(1200).reserve(tenant,"limited").state());
    assertEquals(1, db.queryForObject("""
        select count(*) from ouf_sem.codelist_session where tenant_id=? and state='OPEN'
        """, Integer.class, tenant).intValue());
  }

  @Test void V02V16CommitAndRetryAfterLostResponse() throws Exception {
    var store = restart(0);
    var claim = store.reserve(tenant, "verify");
    var v = vector(10);
    var result = CodelistVerification.response(v.get("receipt"));
    assertEquals(result, store.evaluate(claim, "binding", () -> result));
    assertEquals(result, restart(1).evaluate(claim, "binding", () -> fail("already evaluated")));
    var proofs = new RowModelProofs(db);
    store.complete(claim, () -> proofs.save(claim, "pin", result));
    assertEquals("DONE", restart(90000).reserve(tenant, "verify").state());
    var recovered = new RowModelProofs(db).load(tenant,"pin","verify",null);
    assertEquals(result, recovered);
    assertThrows(RowModelRemote.Stale.class, () -> proofs.load(tenant,"changed","verify",null));
    assertThrows(RowModelRemote.Stale.class, () -> proofs.load("other","pin","verify",null));
    assertThrows(RowModelRemote.Stale.class, () -> store.complete(claim, () -> fail("late worker")));
  }

  private static CodelistIndexStore.Direct fixture(String scheme, JsonNode items) {
    var members = new ArrayList<CodelistValues.Member>();
    for (var item : items) members.add(new CodelistValues.Member(item.get("iri").asText(),List.of(),
        strings(item.get("notations")),List.of(),List.of(),List.of(),List.of()));
    return CodelistIndexStore.direct(scheme,members);
  }

  @Test void V20V38ResumeAfterFirstPageAndRefuseCorruption() throws Exception {
    var sample = vector(1).at("/index/concepts/0");
    var first = JSON.createArrayNode();
    for (int i = 0; i < 256; i++) {
      ObjectNode concept = sample.deepCopy();
      first.add(concept.put("iri", sample.get("iri").asText() + "-" + String.format("%03d",i)));
    }
    var builder = mock(CodelistIndexBuilder.class);
    when(builder.size()).thenReturn(257);
    when(builder.page(0,256,null,null,null)).thenReturn(first);
    var last = JSON.createArrayNode().add(((ObjectNode)sample.deepCopy()).put("iri",sample.get("iri").asText()+"-256"));
    when(builder.page(256,257,null,null,null)).thenThrow(new RowModelRemote.Stale()).thenReturn(last);
    when(builder.source()).thenReturn(fixture(sample.at("/branches/0").asText(),first.deepCopy().addAll(last)));
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("1",UUID.randomUUID(),"hash"),"g");
    var v = new RowModelNegotiation.Vocabulary("hash","g","p","r",sample.at("/branches/0").asText(),
        "1", UUID.randomUUID(),null,null,null,null,null,null);
    assertThrows(RowModelRemote.Stale.class,
        () -> new CodelistIndexStore(db).build(tenant, view, v, builder, () -> {}));
    var store = new CodelistIndexStore(db);
    var index = store.build(tenant, view, v, builder, () -> {});
    verify(builder, times(1)).page(0,256,null,null,null);
    String ref = index.path("indexRef").asText();
    assertEquals(257, store.manifest(tenant,ref,hash(index)).path("conceptCount").asInt());
    db.update("update ouf_sem.codelist_page set page_hash='broken' where tenant_id=?",tenant);
    assertThrows(IllegalArgumentException.class, () -> store.readPage(tenant,ref,hash(index),0));
  }

  @Test void sealedMixedPagesAreAtomicAndBoundAcrossRestart() throws Exception {
    var key = javax.crypto.KeyGenerator.getInstance("AES").generateKey();
    java.util.function.Supplier<CodelistExchangeStore> reopen = () ->
        new CodelistExchangeStore(db,new RowModelCsvStore(db,null,key,Clock.systemUTC()));
    var tx = new org.springframework.transaction.support.TransactionTemplate(
        new org.springframework.jdbc.datasource.DataSourceTransactionManager(db.getDataSource()));
    var page = CodelistExchangeTest.body("VERIFY_PAGE_MIXED");
    var finish = CodelistExchangeTest.body("VERIFY_FINAL_MIXED");
    ((ObjectNode)page.get("context")).put("tenant",tenant);
    ((ObjectNode)finish.get("context")).put("tenant",tenant);
    var full = CodelistExchangeTest.body("VERIFY_MIXED");
    ((ObjectNode)full.get("evidence")).put("tenant",tenant);
    for (var message : List.of(page,finish)) message.put("evidenceHash",hash(full.get("evidence")));
    var second = page.deepCopy().put("offset",1);
    second.withArray("observations").remove(0);
    page.withArray("observations").remove(1);
    for (var item : List.of(page,second)) {
      item.remove("pageHash");
      item.put("pageHash",hash(item));
      CodelistEvidenceReader.validateRequest(item,tenant);
    }
    assertThrows(RowModelRemote.Stale.class, () -> tx.executeWithoutResult(s -> reopen.get().append(tenant,second,false)));
    tx.executeWithoutResult(s -> { reopen.get().append(tenant,page,false); s.setRollbackOnly(); });
    assertThrows(RowModelRemote.Stale.class, () -> reopen.get().append(tenant,page,true));
    tx.executeWithoutResult(s -> reopen.get().append(tenant,page,false));
    reopen.get().append(tenant,page,true);
    assertThrows(RowModelRemote.Stale.class, () -> reopen.get().assemble(tenant,finish));
    assertThrows(RowModelRemote.Stale.class, () -> tx.executeWithoutResult(s ->
        reopen.get().append(tenant,second.deepCopy().put("expectedRevision",18),false)));
    assertThrows(RowModelRemote.Stale.class, () -> tx.executeWithoutResult(s ->
        reopen.get().append(tenant,second.deepCopy().put("offset",0),false)));
    tx.executeWithoutResult(s -> reopen.get().append(tenant,second,false));
    assertEquals(full,reopen.get().assemble(tenant,finish));
    assertThrows(RowModelRemote.Stale.class, () ->
        reopen.get().assemble(tenant,finish.deepCopy().put("batchId","b".repeat(64))));
    db.update("update ouf_sem.codelist_chunk set sealed=? where tenant_id=?",new byte[128],tenant);
    assertThrows(SecurityException.class, () -> reopen.get().assemble(tenant,finish));
  }

  @Test void pressureUnknownOutcomeAndCurrentScopeAfterCrash() {
    var config = new RowModelNegotiation(true,List.of(),false,true,List.of());
    String source = hash(JSON.valueToTree("src1"));
    String scope = CodelistExchangeStore.scope(tenant,source);
    var first = restart(0);
    first.remember(tenant,source);
    long before = first.epoch(tenant,scope,"SOURCE_RATE_LIMITED",config);
    assertTrue(before > 0);
    // No registration or locator survived the first outage. Only the API authorizes HEAD.
    assertTrue(first.epoch(tenant,CodelistExchangeStore.scope(tenant,hash(JSON.valueToTree("csv"))),
        "SOURCE_UNAVAILABLE",config) > before);
    var claim = first.reserve(tenant,"pressure",source,new byte[]{1});
    first.failed(claim,new RowModelGateway.Unavailable(Duration.ofHours(2),"HTTP_429","PIN"));
    assertEquals(0,restart(7199).epoch(tenant,scope,"SOURCE_RATE_LIMITED",config));
    assertThrows(RowModelGateway.Unavailable.class, () -> restart(7199).reserve(tenant,"pressure"));
    var lost = restart(7200).reserve(tenant,"pressure");
    assertEquals(2,lost.attempts());
    var resumed = restart(86401);
    var probe = resumed.reserve(tenant,"pressure");
    assertEquals("OPEN",probe.state());
    assertEquals("SOURCE_OUTCOME_UNKNOWN",db.queryForObject(
        "select reason from ouf_sem.codelist_session where tenant_id=?",String.class,tenant));
    resumed.failed(probe,new RowModelGateway.Unavailable(Duration.ofHours(2),"HTTP_429","PIN"));
    assertThrows(RowModelGateway.Unavailable.class, () -> restart(93600).reserve(tenant,"pressure"));
    var next = restart(93601);
    var renewed = next.healthy(next.reserve(tenant,"pressure"));
    assertEquals(3,renewed.cumulative());
    assertThrows(RowModelRemote.Stale.class, () -> next.complete(lost, () -> fail("late")));
    next.complete(renewed, () -> {});
    assertTrue(next.epoch(tenant,scope,"SOURCE_OUTCOME_UNKNOWN",config) > before);
  }
}

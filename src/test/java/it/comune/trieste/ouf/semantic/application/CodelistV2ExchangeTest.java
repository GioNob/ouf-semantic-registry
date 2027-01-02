package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import java.time.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import org.springframework.jdbc.core.JdbcTemplate;

class CodelistV2ExchangeTest {
  final CodelistV2SelectionTest fixture;
  final RowModelCatalog catalog = mock(RowModelCatalog.class);
  final RowModelGateway gateway = mock(RowModelGateway.class);
  final ObjectNode owner, request;
  final String tenant = UUID.randomUUID().toString();
  final RowModelNegotiation config = new RowModelNegotiation(true,List.of(),false,true,List.of());
  final javax.crypto.SecretKey key;
  final RowModelCatalog.View view;

  CodelistV2ExchangeTest() throws Exception {
    key = javax.crypto.KeyGenerator.getInstance("AES").generateKey();
    fixture = new CodelistV2SelectionTest();
    for (int i=0;i<8;i++) { fixture.concept(i); fixture.observe("K"+i,2); }
    CodelistV2SelectionTest.seal(fixture.base);
    var context = ((ObjectNode)fixture.evidence.get("context")).put("tenant",tenant);
    var id = UUID.randomUUID();
    view = new RowModelCatalog.View(new RowModelCatalog.Catalog("1",
        UUID.fromString(fixture.manifest.get("publicationSetId").asText()),context.get("catalogHash").asText()),
        context.get("generation").asText());
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(null,view,null,null));
    request = JSON.createObjectNode().put("contract",PROFILE).put("profileId",id.toString()).put("profileVersion",1);
    request.putArray("extensions").add(PROFILE);
    request.set("sourceId",context.get("sourceId"));
    request.set("proposal",fixture.proposal);
    request.set("evidence",fixture.evidence);
    owner = JSON.createObjectNode().put("tenant",tenant).put("version",1).put("state","ACTIVE")
        .put("practiceState","DRAFT").put("fileHash",hash(context))
        .put("assetId", UUID.randomUUID().toString()).put("eligibleFrom",Instant.EPOCH.toString());
    for (String name : List.of("sourceId","profileHash","practiceRef","generation")) owner.set(name,context.get(name));
    owner.set("catalog",JSON.valueToTree(view.catalog()));
    owner.putObject("unitProfileRef").put("profileId",id.toString()).put("profileVersion",1)
        .put("unitRef","table:0").put("schemaHash",hash(context));
    owner.putArray("extensions").add(PROFILE);
    owner.putArray("evidenceHashes").add(CodelistV2Exchange.attestation(request));
    owner.putArray("contracts").add(V2).add("ouf.mapping-bundle.v1").add("ouf.lot-outcome.v1");
    for (String name : List.of("classifications","sharedLists","points")) owner.putArray(name);
    when(gateway.verificationPinV2(eq(id),eq(1),any(),isNull())).thenAnswer(call -> JSON.writeValueAsBytes(owner));
  }

  void useThird() {
    fixture.proposal.put("contract",PROPOSAL3);
    fixture.manifest.put("contract",MANIFEST3);
    for (var page : fixture.pages) ((ObjectNode)page).put("contract","ouf.codelist.page.v3");
    CodelistV2SelectionTest.seal(fixture.base);
    request.put("contract",THIRD).putArray("extensions").add(THIRD);
    owner.putArray("extensions").add(THIRD);
    owner.putArray("evidenceHashes").add(CodelistV2Exchange.attestation(request));
  }

  RowModelRemote remote(JdbcTemplate db, RowModelProofs proofs) {
    var remote = new RowModelRemote(catalog,gateway,config,proofs,new RowModelCsvStore(db,null,key,Clock.systemUTC()),
        new RowModelPins(tenant,catalog,gateway,db,Clock.systemUTC()));
    remote.enable(new CodelistV2Exchange((t,v,p,r) -> List.of(fixture.base),db,CodelistV2Identities.NONE,third(request)));
    return remote;
  }

  ObjectNode page() {
    var page = request.deepCopy();
    var evidence = page.remove("evidence");
    page.set("context",evidence.get("context"));
    page.set("observations",evidence.get("observations"));
    page.put("offset",0).put("observationCount",fixture.observations.size()).put("evidenceHash",hash(evidence));
    return page.put("pageHash",hash(page));
  }

  @Test void scheduledWorkerSurvivesAnError() throws Exception {
    var catalog = mock(RowModelCatalog.class);
    var resumed = new java.util.concurrent.CountDownLatch(1);
    when(catalog.admittedForIndex()).thenThrow(new AssertionError()).thenAnswer(call -> {
      resumed.countDown();
      return null;
    });
    var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    try (var worker = new RowModelRemoteConfiguration().codelistV2Worker(catalog,mock(RowModelRemoteProperties.class),
             mock(JdbcTemplate.class),mock(org.springframework.transaction.PlatformTransactionManager.class),config,metrics)) {
      assertTrue(resumed.await(20,java.util.concurrent.TimeUnit.SECONDS));
      assertEquals(1.0,metrics.get("ouf.semantic.codelist.v2.storage.errors").counter().count());
    } finally { metrics.close(); }
  }

  @Test void refusesDisabledMixedOrOutOfPhaseBeforeAnyEffect() throws Exception {
    var remote = new RowModelRemote(catalog,gateway,config,null,null);
    var wire = JSON.writeValueAsBytes(request);
    assertThrows(RowModelRemote.UnsupportedProfile.class, () -> remote.codelist(wire,tenant, ref -> fail()));
    var msg = JSON.createObjectNode().put("stage","CHECK");
    var profiles = msg.putArray("extensions");
    for (int i=0;i<3;i++) {
      if (i>0) profiles.add(PROFILE);
      assertThrows(RowModelRemote.UnsupportedProfile.class, () -> negotiate(msg,"VERIFY",PROFILE,true));
    }
    profiles.remove(1);
    profiles.add(CODELIST);
    assertThrows(RowModelRemote.UnsupportedProfile.class, () -> negotiate(msg,"CHECK",PROFILE,true));
    verifyNoInteractions(gateway);
  }

  @Test void readersRequireLinkedProofAndLiveAuthorityOnBothSidesOfRead() throws Exception {
    var db = mock(JdbcTemplate.class);
    var service = remote(db,new RowModelProofs(db));
    var query = JSON.createObjectNode().put("ordinal",-1);
    query.putArray("extensions").add(PROFILE);
    for (String name : List.of("indexRef","indexHash")) query.set(name,fixture.manifest.get(name));
    assertThrows(RowModelRemote.Stale.class, () -> service.indexPage(JSON.writeValueAsBytes(query),tenant,ref -> {}));
    var result = fixture.verify(fixture.base);
    var row = mock(java.sql.ResultSet.class);
    when(row.getBytes(1)).thenReturn(JSON.writeValueAsBytes(result.get("published")));
    when(row.getBytes(2)).thenReturn(JSON.writeValueAsBytes(result.get("receipt")));
    when(row.getString(3)).thenReturn(hash(result.get("receipt")));
    when(db.query(contains("candidate::text"),org.mockito.ArgumentMatchers
        .<org.springframework.jdbc.core.RowMapper<JsonNode>>any(),any(Object[].class)))
        .thenAnswer(call -> List.of(call.<org.springframework.jdbc.core.RowMapper<JsonNode>>getArgument(1).mapRow(row,0)));
    var reads = new java.util.concurrent.atomic.AtomicInteger();
    for (int ordinal : List.of(-1,0)) {
      var body = JSON.writeValueAsBytes(query.put("ordinal",ordinal));
      var response = service.indexPage(body,tenant,ref -> reads.incrementAndGet());
      assertTrue((ordinal < 0 ? fixture.manifest : fixture.pages.get(0)).equals(response));
      var late = new java.util.concurrent.atomic.AtomicBoolean();
      assertThrows(SecurityException.class, () -> service.indexPage(body,tenant,ref -> {
        if (late.getAndSet(true)) throw new SecurityException();
      }));
    }
    assertEquals(4,reads.get());
    var first = catalog.snapshot();
    var local = new RowModelCatalog.Catalog("2",UUID.randomUUID(),hash(query));
    var later = new RowModelCatalog.Release(null,new RowModelCatalog.View(local,view.generation()),null,null);
    when(catalog.snapshot()).thenReturn(first,later);
    var body = JSON.writeValueAsBytes(query);
    assertEquals(fixture.pages.get(0),service.indexPage(body,tenant,ref -> {}));
    var changed = new RowModelCatalog.Release(null,new RowModelCatalog.View(local,hash(owner)),null,null);
    when(catalog.snapshot()).thenReturn(first,changed);
    assertThrows(RowModelRemote.Stale.class, () -> service.indexPage(body,tenant,ref -> {}));
    when(catalog.snapshot()).thenReturn(first);
    fixture.pages.removeAll();
    assertThrows(IllegalArgumentException.class, () -> service.indexPage(JSON.writeValueAsBytes(query),tenant,ref -> {}));
  }

  @Test void catalogDefaultsToV1AndOnlyExplicitPinGetsV2() throws Exception {
    var service = remote(mock(JdbcTemplate.class),mock(RowModelProofs.class));
    assertEquals(List.of(CODELIST),((RowModelCatalog.ExchangeView)service.catalogResponse(ref -> {})).extensions());
    var message = JSON.createObjectNode();
    message.putArray("extensions").add(PROFILE);
    var result = service.catalogResponse(ref -> {},JSON.writeValueAsBytes(message));
    assertEquals(List.of(PROFILE),((RowModelCatalog.ExchangeView)result).extensions());
    message.put("stage","INSTALL");
    assertThrows(RowModelRemote.UnsupportedProfile.class, () -> service.catalogResponse(ref -> {},JSON.writeValueAsBytes(message)));
  }

  @Test void attestationBindsOnlyProposalAndEvidence() {
    var binding = JSON.createObjectNode().put("evidenceHash",hash(fixture.evidence));
    binding.set("proposal",fixture.proposal);
    assertTrue(hash(binding).equals(CodelistV2Exchange.attestation(request)));
    fixture.proposal.remove("contract");
    assertThrows(IllegalArgumentException.class, () -> CodelistV2Exchange.validate(request,tenant));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void verifyPinAndFenceWithNoDatabase(boolean third) throws Exception {
    if (third) useThird();
    var db = mock(JdbcTemplate.class);
    when(db.update(anyString(),any(Object[].class))).thenReturn(1);
    when(db.queryForList(contains("pin_hash from"),eq(String.class),eq(tenant),anyString())).thenReturn(List.of("pin"));
    var proofs = mock(RowModelProofs.class);
    var sessions = mock(CodelistSessions.class);
    when(proofs.sessions()).thenReturn(sessions);
    when(sessions.reserve(eq(tenant),anyString(),anyString(),any(),eq(true))).thenAnswer(call ->
        new CodelistSessions.Claim(tenant,call.getArgument(1),1,1,1,1,Instant.MAX,"RUNNING",Instant.MAX));
    when(sessions.reserve(eq(tenant),anyString(),anyString(),any(),eq(true),eq(true))).thenAnswer(call ->
        new CodelistSessions.Claim(tenant,call.getArgument(1),1,1,1,1,Instant.MAX,"RUNNING",Instant.MAX));
    when(sessions.evaluate(any(),anyString(),any())).thenAnswer(call -> call.<Supplier<ObjectNode>>getArgument(2).get());
    when(sessions.failedV2(any(),any())).thenAnswer(call -> call.getArgument(1));
    var remote = remote(db,proofs);
    var result = remote.codelist(JSON.writeValueAsBytes(request),tenant,ref -> {});
    assertEquals(third ? "ouf.codelist.summary.v3" : "ouf.codelist.summary.v2",result.at("/summary/contract").asText());
    assertEquals(8,result.get("summary").size());
    assertEquals(16,result.at(third ? "/receipt/rows/positive" : "/receipt/rows/matched").asInt());
    verify(gateway,times(2)).verificationPinV2(any(),eq(1),any(),isNull());
    verify(sessions).complete(any(),any());
    var page = page();
    CodelistV2Exchange.validate(page,tenant);
    CodelistV2Exchange.validate(CodelistExchangeStore.binding(page),tenant);
    assertEquals(CodelistV2Exchange.attestation(request),CodelistV2Exchange.attestation(page));
    page.put("offset",1);
    assertThrows(IllegalArgumentException.class, () -> CodelistV2Exchange.validate(page,tenant));
    owner.putArray("evidenceHashes");
    assertThrows(SecurityException.class, () -> remote.codelist(JSON.writeValueAsBytes(request),tenant,ref -> {}));
    owner.put("version",2);
    assertThrows(RowModelRemote.StaleEvidence.class, () -> remote.codelist(JSON.writeValueAsBytes(request),tenant,ref -> {}));
    owner.put("version",1);
    owner.putArray("extensions").add(CODELIST);
    assertThrows(IllegalArgumentException.class, () -> remote.codelist(JSON.writeValueAsBytes(request),tenant,ref -> {}));
    verify(sessions,times(1)).complete(any(),any());
    doReturn(new byte[]{'{'}).when(gateway).verificationPinV2(any(),eq(1),any(),isNull());
    assertThrows(RowModelGateway.Unavailable.class, () -> remote.codelist(JSON.writeValueAsBytes(request),tenant,ref -> {}));
  }
}

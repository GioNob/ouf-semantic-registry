package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import java.time.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.schema-gov.enabled=false"})
class CodelistV2PersistenceRuntimeTest {
  @Autowired JdbcTemplate db;

  private void cleanup(String tenant) {
    db.update("delete from ouf_sem.row_model_pin_locator where tenant_id=?",tenant);
    for (String table : List.of("artifact","chunk","upload","scope","receipt","evaluation","session","pending"))
      db.update("delete from ouf_sem.codelist_"+table+" where tenant_id=?",tenant);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void pageReplayRestartReadersAndCorruption(boolean third) throws Exception {
    var f = new CodelistV2ExchangeTest();
    if (third) f.useThird();
    try {
      var service = f.remote(db,new RowModelProofs(db));
      var page = f.page();
      byte[] body = JSON.writeValueAsBytes(page);
      var ack = service.codelist(body,f.tenant,ref -> {});
      assertTrue(ack.equals(service.codelist(body,f.tenant,ref -> {})));
      var reopen = f.remote(db,new RowModelProofs(db));
      var result = reopen.codelist(JSON.writeValueAsBytes(CodelistExchangeStore.binding(page)),f.tenant,ref -> {});
      var direct = reopen.codelist(JSON.writeValueAsBytes(f.request),f.tenant,ref -> {});
      assertTrue(canonical(result).equals(canonical(direct)));
      assertEquals(1,db.queryForObject("select count(*) from ouf_sem.codelist_receipt where tenant_id=?",Integer.class,f.tenant));
      assertTrue(CodelistV2Exchange.attestation(f.request).equals(db.queryForObject(
          "select attestation from ouf_sem.codelist_receipt where tenant_id=?",String.class,f.tenant)));
      var query = JSON.createObjectNode();
      query.putArray("extensions").add(third ? THIRD : PROFILE);
      for (String k : List.of("indexRef","indexHash")) query.set(k,f.fixture.manifest.get(k));
      for (int ordinal : List.of(-1,0)) {
        var answer = reopen.indexPage(JSON.writeValueAsBytes(query.put("ordinal",ordinal)),f.tenant,ref -> {});
        assertTrue(answer.equals(ordinal<0 ? f.fixture.manifest : f.fixture.pages.get(0)));
      }
      for (String kind : List.of("receipt","evidence")) {
        var content = kind.equals("receipt") ? result.get("receipt") : f.fixture.evidence;
        var artifact = JSON.createObjectNode().put("kind",kind).put("digest",hash(content));
        artifact.putArray("extensions").add(third ? THIRD : PROFILE);
        for (String k : List.of("tenant","sourceId","generation")) artifact.set(k,result.get("receipt").get(k));
        var answer = reopen.artifact(JSON.writeValueAsBytes(artifact),f.tenant,ref -> {});
        assertEquals(3,answer.size());
        assertTrue(canonical(content).equals(canonical(answer.get("content"))));
      }
      f.fixture.pages.removeAll();
      assertThrows(IllegalArgumentException.class, () -> reopen.indexPage(JSON.writeValueAsBytes(query),f.tenant,ref -> {}));
    } finally { cleanup(f.tenant); }
  }

  @Test void disabledProfileKeepsPendingAndRecoveryCompletesOnceAfterThreshold() throws Exception {
    var f = new CodelistV2ExchangeTest();
    try {
      var service = f.remote(db,new RowModelProofs(db));
      when(f.gateway.verificationPinV2(any(),anyInt(),any(),isNull()))
          .thenThrow(new RowModelGateway.Unavailable(Duration.ofHours(4),"HTTP_503","PIN"))
          .thenReturn(JSON.writeValueAsBytes(f.owner));
      var body = JSON.writeValueAsBytes(f.request);
      assertThrows(RowModelGateway.Unavailable.class, () -> service.codelist(body,f.tenant,ref -> {}));
      var sessions = new RowModelProofs(db).sessions();
      db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute',attempts=128,cumulative=128 where tenant_id=?",f.tenant);
      assertNull(sessions.due(f.tenant,false));
      var pending = sessions.due(f.tenant,true);
      assertNotNull(pending);
      var abandoned = sessions.reserve(f.tenant,pending.operation());
      assertEquals("OPEN",abandoned.state());
      assertEquals(129,abandoned.cumulative());
      assertThrows(RowModelGateway.Unavailable.class, () -> sessions.reserve(f.tenant,pending.operation()));
      db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute' where tenant_id=?",f.tenant);
      var restart = f.remote(db,new RowModelProofs(db));
      restart.resumeVerification(f.tenant,actor -> ref -> {});
      assertThrows(RowModelRemote.Stale.class, () -> sessions.complete(abandoned,() -> fail()));
      assertNull(sessions.due(f.tenant));
      assertEquals("VERIFIED",restart.codelist(body,f.tenant,ref -> {}).at("/receipt/status").asText());
      assertTrue(db.queryForObject("select state='DONE' and cumulative=130 and session_no=1 from ouf_sem.codelist_session where tenant_id=?",
          Boolean.class,f.tenant));
      assertEquals(1,db.queryForObject("select count(*) from ouf_sem.codelist_receipt where tenant_id=?",Integer.class,f.tenant));
    } finally { cleanup(f.tenant); }
  }

  @Test void onlyFreshRequestCanReenterWithRestoredAuthority() throws Exception {
    var f = new CodelistV2ExchangeTest();
    try {
      var service = f.remote(db,new RowModelProofs(db));
      byte[] body = JSON.writeValueAsBytes(f.request);
      var hashes = f.owner.remove("evidenceHashes");
      f.owner.putArray("evidenceHashes");
      assertThrows(SecurityException.class, () -> service.codelist(body,f.tenant,ref -> {}));
      assertNull(new RowModelProofs(db).sessions().due(f.tenant,true));
      f.owner.set("evidenceHashes",hashes);
      assertTrue(service.codelist(body,f.tenant,ref -> {}).has("published"));
      assertEquals(2L,db.queryForObject("select cumulative from ouf_sem.codelist_session where tenant_id=?",Long.class,f.tenant));
    } finally { cleanup(f.tenant); }
  }

  @Test void openAfterLongOutageThenRevocationFencesRestart() throws Exception {
    var f = new CodelistV2ExchangeTest();
    try {
      var service = f.remote(db,new RowModelProofs(db));
      when(f.gateway.verificationPinV2(any(),anyInt(),any(),isNull()))
          .thenThrow(new RowModelGateway.Unavailable(Duration.ofHours(3),"HTTP_429","PIN"));
      var body = JSON.writeValueAsBytes(f.request);
      assertThrows(RowModelGateway.Unavailable.class, () -> service.codelist(body,f.tenant,ref -> {}));
      db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute',attempts=128,cumulative=128 where tenant_id=?",f.tenant);
      var restart = f.remote(db,new RowModelProofs(db));
      assertThrows(RowModelGateway.Unavailable.class, () -> restart.resumeVerification(f.tenant,actor -> ref -> {}));
      assertTrue(db.queryForObject("select state='OPEN' and next_at>now()+interval '2 hours' from ouf_sem.codelist_session where tenant_id=?",
          Boolean.class,f.tenant));
      db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute' where tenant_id=?",f.tenant);
      assertThrows(SecurityException.class, () -> restart.resumeVerification(f.tenant,actor -> ref -> {throw new SecurityException();}));
      assertEquals("BLOCKED",db.queryForObject("select state from ouf_sem.codelist_session where tenant_id=?",String.class,f.tenant));
    } finally { cleanup(f.tenant); }
  }

  @Test void thirdBlockSurvivesRestartAndFencesStaleWriter() throws Exception {
    var f = new CodelistV2ExchangeTest();
    f.useThird();
    try {
      var vault = new RowModelCsvStore(db,null,f.key,Clock.systemUTC());
      var sessions = new RowModelProofs(db).sessions();
      var operation = hash(f.request);
      var claim = sessions.reserve(f.tenant,operation,hash(f.request.get("sourceId")),new byte[]{1},true,true);
      var binding = hash(f.owner);
      var first = sessions.blocks(claim,binding,vault);
      var rule = hash(f.fixture.proposal);
      var proof = new ouf.codelist.v3.RowIndex.Proof(f.fixture.proposal.get("field").asText(),0,
          ouf.codelist.v3.RowIndex.Criterion.NOTATION);
      var result = new ouf.codelist.v3.G14.Result(ouf.codelist.v3.G14.Kind.POSITIVE,
          f.fixture.pages.at("/0/concepts/0/iri").asText(),ouf.codelist.v3.G14.Reason.EXACT,List.of());
      var block = List.of(new ouf.codelist.v3.RowIndex.Outcome(result,List.of(proof)));
      first.save(rule,0,block);
      db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute' where tenant_id=?",f.tenant);
      sessions = new RowModelProofs(db).sessions();
      assertNull(sessions.due(f.tenant,true,false));
      assertNotNull(sessions.due(f.tenant,false,true));
      var next = sessions.reserve(f.tenant,operation);
      assertThrows(RowModelRemote.Stale.class,() -> first.save(rule,512,block));
      assertEquals(block,sessions.blocks(next,binding,vault).read(rule,0));
      assertNull(sessions.blocks(next,hash(f.request),vault).read(rule,0));
      // A block sealed before compression is still valid.
      db.update("update ouf_sem.codelist_v3_block set sealed=? where tenant_id=?",vault.material("verify-v3/"+f.tenant
          +"/"+operation+"/"+binding+"/"+rule+"/0",JSON.writeValueAsBytes(block),true),f.tenant);
      assertEquals(block,sessions.blocks(next,binding,vault).read(rule,0));
      assertThrows(RowModelRemote.Stale.class,() -> first.advance(new byte[]{1}));
      assertEquals(block,sessions.blocks(next,binding,vault).read(rule,0));
      sessions.complete(next,() -> {});
      assertNull(first.read(rule,0));
    } finally { cleanup(f.tenant); }
  }

  /** Two fields with three routes each: 56 candidate rules, all resolving every tuple. */
  @Test void wideSearchFitsTheStoreAndResumesWithTheSameResult() throws Exception {
    var f = new CodelistV2ExchangeTest();
    f.useThird();
    var sample = f.fixture;
    sample.pages.removeAll();
    sample.observations.removeAll();
    ((ArrayNode)sample.proposal.get("fields")).addObject().put("field","other").putArray("placeholders");
    for (int i=0;i<8192;i++) {
      String value = "K"+(100000+i);
      var c = sample.concept(i);
      c.putArray("notations").add(value);
      c.withArray("labels").addObject().put("kind","PREF").put("language","it").put("value",value);
      c.withArray("identifiers").addObject().put("value",value).putObject("identifierType")
          .put("predicate","urn:test:type").put("value","T");
      sample.observe(value,1+i%3).addObject().put("field","other").put("original",value);
    }
    f.useThird();
    try {
      var vault = new RowModelCsvStore(db,null,f.key,Clock.systemUTC());
      var operation = hash(f.request);
      var binding = hash(f.owner);
      var selection = new CodelistV2Indexes.Selection(List.of(CodelistV2Projection.checked(sample.base)),Map.of());
      var expected = CodelistV2Verification.evaluate(sample.proposal,sample.evidence,selection,
          CodelistV2Identities.NONE,() -> {});
      long start = System.nanoTime(), peak = 0;
      ObjectNode result = null;
      int attempts = 0;
      var calls = new java.util.concurrent.atomic.AtomicInteger();
      for (int stop : List.of(5,300,250,Integer.MAX_VALUE)) {
        // Every attempt is a new process: only the database remains.
        attempts++;
        var sessions = new RowModelProofs(db).sessions();
        var claim = attempts==1 ? sessions.reserve(f.tenant,operation,hash(f.request.get("sourceId")),new byte[]{1},true,true)
            : sessions.reserve(f.tenant,operation);
        int limit = stop;
        calls.set(0);
        Runnable fence = () -> { if (calls.incrementAndGet()>=limit) throw new java.util.concurrent.CancellationException(); };
        java.util.function.Supplier<ObjectNode> run = () -> CodelistV2Verification.evaluate(sample.proposal,
            sample.evidence,selection,CodelistV2Identities.NONE,fence,sessions.blocks(claim,binding,vault));
        if (stop<Integer.MAX_VALUE) assertThrows(java.util.concurrent.CancellationException.class,run::get);
        else result = run.get();
        var stored = db.queryForMap("""
            select coalesce(sum(octet_length(sealed)),0) bytes,count(distinct rule_hash) rules
            from ouf_sem.codelist_v3_block where tenant_id=?
            """,f.tenant);
        System.out.println("WIDE attempt="+attempts+" fences="+calls.get()+" stored="+stored);
        assertTrue(((Number)stored.get("rules")).intValue()<=2);
        peak = Math.max(peak,((Number)stored.get("bytes")).longValue());
        db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute' where tenant_id=?",f.tenant);
      }
      System.out.println("WIDE ms="+(System.nanoTime()-start)/1000000+" peak="+peak);
      assertTrue(calls.get()<56*16);
      assertTrue(peak<4<<20);
      assertEquals(8192,result.at("/receipt/distinct/positive").asInt());
      for (var r : List.of(expected,result)) {
        ((ObjectNode)r.get("receipt")).remove("assessmentRef");
        ((ObjectNode)r.get("published")).remove("verification");
      }
      assertEquals(canonical(expected),canonical(result));
    } finally { cleanup(f.tenant); }
  }

  /** The densest rule: 100,000 tuples in doubt with five alternatives and an intermediate progress. */
  @Test void largestSingleRuleFitsTheStore() throws Exception {
    var f = new CodelistV2ExchangeTest();
    f.useThird();
    try {
      var sessions = new RowModelProofs(db).sessions();
      var claim = sessions.reserve(f.tenant,hash(f.request),hash(f.request.get("sourceId")),new byte[]{1},true,true);
      var blocks = sessions.blocks(claim,hash(f.owner),new RowModelCsvStore(db,null,f.key,Clock.systemUTC()));
      var random = new Random(390);
      var iris = new ArrayList<String>();
      for (int i=0;i<35700;i++) iris.add("https://example.test/vocabulary/"+"section/".repeat(8)+new UUID(random.nextLong(),random.nextLong()));
      var agreement = JSON.createArrayNode();
      for (int i=0;i<100000;i++) agreement.add(iris.get(random.nextInt(iris.size())));
      blocks.advance(JSON.writeValueAsBytes(agreement));
      long raw = 0;
      for (int first=0;first<100000;first+=512) {
        var block = new ArrayList<ouf.codelist.v3.RowIndex.Outcome>();
        for (int i=first;i<Math.min(first+512,100000);i++) {
          var ids = new ArrayList<String>();
          for (int k=0;k<5;k++) ids.add(iris.get(random.nextInt(iris.size())));
          block.add(new ouf.codelist.v3.RowIndex.Outcome(new ouf.codelist.v3.G14.Result(ouf.codelist.v3.G14.Kind.DOUBT,
              null,ouf.codelist.v3.G14.Reason.HOMONYM,ids),List.of()));
        }
        raw += JSON.writeValueAsBytes(block).length;
        blocks.save("rule",first,block);
        if (first==0) assertEquals(block,blocks.read("rule",0));
      }
      long stored = db.queryForObject("select sum(octet_length(sealed)) from ouf_sem.codelist_v3_block where tenant_id=?",
          Long.class,f.tenant);
      System.out.println("DENSE raw="+raw+" stored="+stored);
      assertTrue(raw>64<<20);
    } finally { cleanup(f.tenant); }
  }
}

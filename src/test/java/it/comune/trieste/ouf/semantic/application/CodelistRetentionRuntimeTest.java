package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.catalogs="})
class CodelistRetentionRuntimeTest {
  private static final CodelistArchive LIMITS = CodelistArchive.DEFAULT;
  @Autowired JdbcTemplate db;
  @Autowired org.springframework.transaction.support.TransactionTemplate tx;
  private final CodelistV2ExchangeTest f;

  CodelistRetentionRuntimeTest() throws Exception { f = new CodelistV2ExchangeTest(); }

  @AfterEach void cleanup() {
    db.update("delete from ouf_sem.row_model_pin_locator where tenant_id=?",f.tenant);
    for (String table : List.of("artifact","chunk","upload","scope","receipt","evaluation","session","pending","page","index",
        "value_page","value_index"))
      db.update("delete from ouf_sem.codelist_"+table+" where tenant_id=?",f.tenant);
  }

  private int count(String table) {
    return db.queryForObject("select count(*) from ouf_sem.codelist_"+table+" where tenant_id=?",Integer.class,f.tenant);
  }

  private RowModelRemote service() { return service(LIMITS); }
  private RowModelRemote service(CodelistArchive limits) {
    return f.remote(db,new RowModelProofs(db,CodelistV2Identities.NONE,limits));
  }

  private CodelistRetention retention() { return retention(db,LIMITS); }
  private CodelistRetention retention(JdbcTemplate db, CodelistArchive limits) {
    var vault = new RowModelCsvStore(db,null,f.key,Clock.systemUTC());
    return new CodelistRetention(db,tx,f.tenant,new RowModelProofs(db,CodelistV2Identities.NONE,limits).exchangeStore(vault),
        new RowModelPins(f.tenant,f.catalog,f.gateway,db,Clock.systemUTC()),limits);
  }

  private ObjectNode send(ObjectNode body) throws Exception {
    return service().codelist(JSON.writeValueAsBytes(body),f.tenant,ref -> {});
  }

  /** Nobody used anything for this long. A lease of an earlier round ends too. */
  private void age(String interval) {
    for (String table : List.of("upload","session"))
      db.update("update ouf_sem.codelist_"+table+" set used_at=used_at-?::interval,asked_at=asked_at-?::interval,"
          + "denied_at=denied_at-?::interval where tenant_id=?",interval,interval,interval,f.tenant);
  }

  private void practiceMovesOn() { f.owner.putArray("evidenceHashes"); }

  private String assessment() {
    return db.queryForObject("select assessment_ref::text from ouf_sem.codelist_receipt where tenant_id=?",String.class,f.tenant);
  }

  @ParameterizedTest @ValueSource(booleans = {false,true})
  void thePagesLeaveWhenTheSealedEvidenceReplacesThem(boolean third) throws Exception {
    if (third) f.useThird();
    var page = f.page();
    var last = CodelistExchangeStore.binding(page);
    var ack = send(page);
    var result = send(last);
    assertTrue(result.has("published"));
    assertEquals(0,count("chunk"));
    assertEquals(0,count("upload"));
    // A lost answer is asked again: the sealed evidence is enough, for the page too.
    assertEquals(canonical(result),canonical(send(last)));
    assertEquals(canonical(ack),canonical(send(page)));
    db.update("delete from ouf_sem.codelist_session s where tenant_id=? and not exists (select from ouf_sem.codelist_receipt r "
        + "where r.tenant_id=s.tenant_id and r.operation=s.operation)",f.tenant);
    assertEquals(canonical(ack),canonical(send(page)));
    assertEquals(0,count("upload"));
  }

  @Test void aFullArchiveWaitsAndGoesOnByItselfWhenSomethingExpires() throws Exception {
    // A practice collected some evidence, then changed it and forgot the first.
    var kept = f.request.deepCopy();
    ((ArrayNode)f.request.at("/evidence/observations")).remove(7);
    f.owner.withArray("evidenceHashes").removeAll().add(CodelistV2Exchange.attestation(f.request));
    send(f.page());
    f.owner.withArray("evidenceHashes").removeAll().add(CodelistV2Exchange.attestation(kept));
    db.update("update ouf_sem.codelist_upload set stored_bytes=10485760 where tenant_id=?",f.tenant);
    var small = new CodelistArchive(10485770,Duration.ofDays(7),Duration.ofHours(1),8);
    var service = service(small);
    var full = assertThrows(RowModelGateway.Unavailable.class,
        () -> service.codelist(JSON.writeValueAsBytes(kept),f.tenant,ref -> {}));
    assertFalse(full.retryAfter.isNegative());
    var retention = retention(db,small);
    // Recent evidence stays even now, and the waiting verification is reported.
    var report = retention.run();
    assertEquals(0,report.released());
    assertEquals(1,report.waiting());
    assertEquals(1,count("upload"));
    age("2 hours");
    // Two hours are enough only while something is waiting for space.
    assertTrue(retention.run().released()>0);
    assertEquals(0,count("upload"));
    db.update("update ouf_sem.codelist_session set next_at=now()-interval '1 minute' where tenant_id=?",f.tenant);
    service.resumeVerification(f.tenant,actor -> ref -> {});
    assertEquals(1,count("receipt"));
    assertEquals(0,retention.run().waiting());
  }

  @Test void theOrdinaryRetentionIsLongerThanTheOneOfAFullArchive() throws Exception {
    send(f.page());
    practiceMovesOn();
    age("2 hours");
    assertEquals(0,retention().run().released());
    age("7 days");
    assertTrue(retention().run().released()>0);
    assertEquals(0,count("upload")+count("chunk")+count("session"));
  }

  @Test void whatAPracticeStillCitesDoesNotExpire() throws Exception {
    send(f.page());
    var last = CodelistExchangeStore.binding(f.page());
    age("30 days");
    retention().run();
    assertEquals(1,count("upload"));
    var result = send(last);
    age("30 days");
    assertEquals(0,retention().run().released());
    assertEquals(canonical(result),canonical(send(last)));
    // The answer renews the use: nobody is asked again until the next retention.
    clearInvocations(f.gateway);
    retention().run();
    verifyNoInteractions(f.gateway);
    age("8 days");
    practiceMovesOn();
    assertEquals(1,retention().run().released());
    assertEquals(0,count("receipt")+count("artifact")+count("evaluation")+count("session"));
  }

  @Test void whatAnAcceptedModelCitesNeverExpires() throws Exception {
    send(f.request);
    var proofs = new RowModelProofs(db);
    proofs.cite(f.tenant,Set.of(assessment()));
    practiceMovesOn();
    age("3650 days");
    clearInvocations(f.gateway);
    assertEquals(0,retention().run().released());
    verifyNoInteractions(f.gateway);
    assertEquals(1,count("receipt"));
    assertEquals(2,count("artifact"));
    // A model cannot leave with a proof that has expired: the owner verifies the column again.
    assertThrows(RowModelRemote.StaleProof.class,() -> proofs.cite(f.tenant,Set.of(assessment(),UUID.randomUUID().toString())));
  }

  @ParameterizedTest @ValueSource(strings = {"HTTP_503","HTTP_429","GATEWAY_TOKEN_REJECTED","MALFORMED_RESPONSE"})
  void anOwnerThatCannotAnswerNeverCausesALoss(String code) throws Exception {
    send(f.request);
    when(f.gateway.verificationPinV2(any(),anyInt(),any(),isNull()))
        .thenThrow(new RowModelGateway.Unavailable(Duration.ZERO,code,"PIN"));
    for (int i=0;i<3;i++) {
      age("30 days");
      assertEquals(0,retention().run().released());
    }
    assertEquals(1,count("receipt"));
    assertEquals(2,count("artifact"));
  }

  @Test void aRefusalCountsOnlyWhenItLastsForAWholeRetention() throws Exception {
    send(f.request);
    doThrow(new RowModelGateway.Unavailable(Duration.ZERO,"HTTP_403","PIN"))
        .when(f.gateway).verificationPinV2(any(),anyInt(),any(),isNull());
    age("8 days");
    assertEquals(0,retention().run().released());
    age("1 day");
    assertEquals(0,retention().run().released());
    // The grant comes back: the count starts again.
    doReturn(JSON.writeValueAsBytes(f.owner)).when(f.gateway).verificationPinV2(any(),anyInt(),any(),isNull());
    age("7 days");
    assertEquals(0,retention().run().released());
    doThrow(new RowModelGateway.Unavailable(Duration.ZERO,"HTTP_403","PIN"))
        .when(f.gateway).verificationPinV2(any(),anyInt(),any(),isNull());
    age("8 days");
    assertEquals(0,retention().run().released());
    age("8 days");
    assertEquals(1,retention().run().released());
    assertEquals(0,count("receipt"));
  }

  @Test void retryAfterOutlivesTheRetentionLease() throws Exception {
    send(f.request);
    age("8 days");
    clearInvocations(f.gateway);
    doThrow(new RowModelGateway.Unavailable(Duration.ofHours(6),"PROVIDER_HTTP_429","PIN"))
        .when(f.gateway).verificationPinV2(any(),anyInt(),any(),isNull());
    assertEquals(0,retention().run().released());
    age("11 minutes");
    assertEquals(0,retention().run().released());
    verify(f.gateway,times(1)).verificationPinV2(any(),anyInt(),any(),isNull());
    assertTrue(db.queryForObject("select ask_not_before>now()+interval '5 hours' from ouf_sem.codelist_session "
        + "where tenant_id=? and ask_not_before is not null",Boolean.class,f.tenant));
    assertEquals(1,count("receipt"));
  }

  @Test void concurrentReplayCannotEraseTheOwnersDelay() throws Exception {
    var result = send(f.request);
    var pin = JSON.writeValueAsBytes(f.owner);
    age("8 days");
    doAnswer(call -> {
      doReturn(pin).when(f.gateway).verificationPinV2(any(),anyInt(),any(),isNull());
      assertEquals(canonical(result),canonical(send(f.request)));
      throw new RowModelGateway.Unavailable(Duration.ofHours(6),"PROVIDER_HTTP_429","PIN");
    }).when(f.gateway).verificationPinV2(any(),anyInt(),any(),isNull());
    assertEquals(0,retention().run().released());
    assertTrue(db.queryForObject("""
        select bool_and(used_at>=asked_at and ask_not_before>now()+interval '5 hours'
          and ask_not_before is not null) from ouf_sem.codelist_session where tenant_id=? and asked_at is not null
        """,Boolean.class,f.tenant));
    clearInvocations(f.gateway);
    age("61 minutes");
    var shortIdle = new CodelistArchive(LIMITS.bytes(),LIMITS.whenFull(),LIMITS.whenFull(),LIMITS.publications());
    assertEquals(0,retention(db,shortIdle).run().released());
    verifyNoInteractions(f.gateway);
    assertEquals(1,count("receipt"));
    assertEquals(2,count("artifact"));
  }

  @Test void twoProcessesReleaseOnceAndAskOnce() throws Exception {
    send(f.request);
    practiceMovesOn();
    age("8 days");
    clearInvocations(f.gateway);
    var both = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Callable<Integer> run = () -> {
        var one = retention();
        both.await(10,TimeUnit.SECONDS);
        return one.run().released();
      };
      var a = pool.submit(run);
      var b = pool.submit(run);
      assertEquals(1,a.get(30,TimeUnit.SECONDS)+b.get(30,TimeUnit.SECONDS));
    }
    verify(f.gateway,times(1)).verificationPinV2(any(),anyInt(),any(),isNull());
    assertEquals(0,count("receipt")+count("artifact")+count("session"));
  }

  /** Whoever arrives while the owner is being asked wins over the release. */
  @ParameterizedTest @ValueSource(strings = {"REPLAY","MODEL"})
  void aUseDuringTheQuestionKeepsTheProof(String use) throws Exception {
    var result = send(f.request);
    var pin = JSON.writeValueAsBytes(f.owner);
    age("8 days");
    var assessment = assessment();
    doAnswer(call -> {
      if (use.equals("MODEL")) new RowModelProofs(db).cite(f.tenant,Set.of(assessment));
      else {
        doReturn(pin).when(f.gateway).verificationPinV2(any(),anyInt(),any(),isNull());
        assertEquals(canonical(result),canonical(send(f.request)));
      }
      throw new RowModelGateway.Rejected();
    }).when(f.gateway).verificationPinV2(any(),anyInt(),any(),isNull());
    assertEquals(0,retention().run().released());
    assertEquals(1,count("receipt"));
    assertEquals(2,count("artifact"));
  }

  @Test void aStopDuringTheReleaseLosesNothingAndTheNextProcessFinishes() throws Exception {
    send(f.request);
    practiceMovesOn();
    age("8 days");
    var broken = spy(db);
    doThrow(new TransientDataAccessResourceException("stopped"))
        .when(broken).update(eq("delete from ouf_sem.codelist_receipt where tenant_id=? and operation=?"),any(Object[].class));
    assertThrows(TransientDataAccessResourceException.class,() -> retention(broken,LIMITS).run());
    assertEquals(1,count("receipt"));
    assertEquals(2,count("artifact"));
    assertEquals(1,count("evaluation"));
    // The stopped process still holds the lease for a while.
    assertEquals(0,retention().run().released());
    age("11 minutes");
    assertEquals(1,retention().run().released());
    assertEquals(0,count("receipt")+count("artifact")+count("evaluation")+count("session"));
  }

  @Test void expiredPagesAreCollectedAgainFromTheStart() throws Exception {
    var page = f.page();
    var hashes = f.owner.get("evidenceHashes").deepCopy();
    send(page);
    practiceMovesOn();
    age("8 days");
    // The confirmation of the page may still be there without the page.
    db.update("update ouf_sem.codelist_session set used_at=now() where tenant_id=?",f.tenant);
    retention().run();
    assertEquals(0,count("upload"));
    assertEquals(1,count("session"));
    f.owner.set("evidenceHashes",hashes);
    var next = page.deepCopy();
    next.remove("pageHash");
    next.put("offset",1);
    ((ArrayNode)next.get("observations")).remove(0);
    next.put("pageHash",hash(next));
    assertThrows(RowModelRemote.PagesExpired.class, () -> send(next));
    assertThrows(RowModelRemote.PagesExpired.class, () -> send(CodelistExchangeStore.binding(page)));
    send(page);
    assertEquals(1,count("chunk"));
    assertTrue(send(CodelistExchangeStore.binding(page)).has("published"));
  }

  @Test void unreadablePagesAreKept() throws Exception {
    send(f.page());
    practiceMovesOn();
    age("8 days");
    db.update("update ouf_sem.codelist_chunk set sealed=sealed||'x'::bytea where tenant_id=?",f.tenant);
    retention().run();
    assertEquals(1,count("chunk"));
  }

  @Test void oldIndexesOfTheFirstFormatExpireUnlessAProofUsesThem() {
    for (String ref : List.of("free","used","evaluated")) {
      db.update("""
          insert into ouf_sem.codelist_index(tenant_id,publication_set,scheme,revision,format_version,projection_hash,index_ref,
            catalog_hash,generation) values (?,gen_random_uuid(),'s',gen_random_uuid(),1,'p',?,'c','g')
          """,f.tenant,ref);
      db.update("insert into ouf_sem.codelist_page values (?,?,0,'h','{}')",f.tenant,ref);
    }
    db.update("insert into ouf_sem.codelist_receipt(tenant_id,operation,assessment_ref,pin_hash,index_ref,receipt,receipt_hash,cited_at) "
        + "values (?,'o',gen_random_uuid(),'p','used','{}','h',null)",f.tenant);
    db.update("insert into ouf_sem.codelist_evaluation values (?,'e','b',?::jsonb,'h')",f.tenant,
        "{\"summary\":{},\"candidate\":{\"rule\":{\"vocabulary\":{\"indexRef\":\"evaluated\"}}}}");
    db.update("insert into ouf_sem.codelist_value_index(tenant_id,generation,scheme,index_hash,manifest) values (?,'g','s','h','{}')",f.tenant);
    db.update("insert into ouf_sem.codelist_value_page values (?,'g','h',0,'[]')",f.tenant);
    assertEquals(0,retention().run().released());
    for (String table : List.of("index","value_index"))
      db.update("update ouf_sem.codelist_"+table+" set used_at=now()-interval '8 days' where tenant_id=?",f.tenant);
    retention().run();
    assertEquals(List.of("evaluated","used"),db.queryForList(
        "select index_ref from ouf_sem.codelist_page where tenant_id=? order by 1",String.class,f.tenant));
    assertEquals(0,count("value_index")+count("value_page"));
  }

  /** The first exchange has the same answer for a closed practice and for a missing grant. */
  @Test void theOwnerOfTheFirstFormatIsUnderstoodToo() throws Exception {
    var pins = new RowModelPins(f.tenant,f.catalog,f.gateway,db,Clock.systemUTC());
    var id = UUID.fromString(f.owner.at("/unitProfileRef/profileId").asText());
    var attestation = f.owner.at("/evidenceHashes/0").asText();
    f.owner.putArray("extensions").add(CODELIST);
    var active = JSON.writeValueAsBytes(f.owner);
    var revoked = JSON.writeValueAsBytes(f.owner.deepCopy().put("state","REVOKED"));
    var foreign = JSON.writeValueAsBytes(f.owner.deepCopy().put("tenant","other"));
    when(f.gateway.verificationPin(eq(id),eq(1),any(),isNull())).thenReturn(active,active,revoked,foreign,new byte[]{'{'})
        .thenThrow(new RowModelGateway.Rejected()).thenThrow(new RowModelGateway.Unavailable(Duration.ZERO,"HTTP_500","PIN"));
    var answers = new ArrayList<RowModelPins.Citation>();
    for (String asked : List.of(attestation,hash(f.owner),attestation,attestation,attestation,attestation,attestation))
      answers.add(pins.cites(id,1,CODELIST,null,f.owner.get("practiceRef").asText(),asked));
    assertEquals(List.of(RowModelPins.Citation.CITED,RowModelPins.Citation.GONE,RowModelPins.Citation.GONE,
        RowModelPins.Citation.UNREACHABLE,RowModelPins.Citation.UNREACHABLE,RowModelPins.Citation.DENIED,
        RowModelPins.Citation.UNREACHABLE),answers);
  }

  @Test void aModelWithAnExpiredProofAsksForANewVerification() {
    var command = JSON.createObjectNode().put("practiceRef",UUID.randomUUID().toString()).put("analysisId",UUID.randomUUID().toString());
    var basis = command.putObject("basis");
    basis.putObject("source").put("sourceId","s");
    var code = basis.putObject("plan").putArray("leaves").addObject().putObject("codelist");
    code.putObject("rule");
    code.putObject("verification").put("assessmentRef",UUID.randomUUID().toString()).put("receiptHash","h");
    var pins = new RowModelPins(f.tenant,f.catalog,f.gateway,db,Clock.systemUTC());
    assertThrows(RowModelRemote.StaleProof.class,() -> pins.membership(command));
  }

  @Test void limitsAreChecked() {
    var day = Duration.ofDays(1);
    var hour = Duration.ofHours(1);
    assertEquals(CodelistArchive.DEFAULT,CodelistArchive.configured(1L<<30,Duration.ofDays(7),hour,8));
    for (Executable wrong : List.<Executable>of(() -> CodelistArchive.configured(1L<<20,day,hour,8),
        () -> CodelistArchive.configured(1L<<30,hour,hour,8), () -> CodelistArchive.configured(1L<<30,day,Duration.ofDays(2),8),
        () -> CodelistArchive.configured(1L<<30,day,Duration.ZERO,8), () -> CodelistArchive.configured(1L<<30,day,hour,0)))
      assertThrows(IllegalArgumentException.class,wrong::execute);
  }

  private interface Executable extends org.junit.jupiter.api.function.Executable {}

  private void owner(RuntimeException e) throws Exception {
    doThrow(e).when(f.gateway).verificationPinV2(any(),anyInt(),any(),isNull());
  }
  /** The real private method of RowModelRemote, with the status the evaluator gave. */
  private void leave(RowModelAssessmentService.Status status) throws Exception {
    var command = JSON.createObjectNode();
    var basis = command.putObject("basis").put("tenant",f.tenant);
    var code = basis.putObject("plan").putArray("leaves").addObject().putObject("codelist");
    code.putObject("rule");
    code.putObject("verification").put("assessmentRef",assessment());
    var result = new RowModelAssessmentService.Result(status,null,List.of());
    var method = RowModelRemote.class.getDeclaredMethod("cite",ObjectNode.class,RowModelAssessmentService.Receipt.class);
    method.setAccessible(true);
    method.invoke(service(),command,new RowModelAssessmentService.Receipt(null,null,result));
  }

  @ParameterizedTest @ValueSource(strings = {"PASS","VERIFICATO_SU_SCHEMA"})
  void everyApprovableModelKeepsItsProof(String status) throws Exception {
    send(f.request);
    leave(RowModelAssessmentService.Status.valueOf(status));
    practiceMovesOn();
    age("8 days");
    retention().run();
    assertEquals(1,count("receipt"));
  }

  @Test void previousWriterOmittingCitationKeepsItsProof() throws Exception {
    send(f.request);
    assertNull(db.queryForObject("select cited_at from ouf_sem.codelist_receipt where tenant_id=?",java.sql.Timestamp.class,f.tenant));
    // Reinsert the same receipt with the column list known to the previous writer.
    tx.executeWithoutResult(status -> {
      db.execute("create temp table old_receipt on commit drop as select * from ouf_sem.codelist_receipt with no data");
      db.update("insert into old_receipt select * from ouf_sem.codelist_receipt where tenant_id=?",f.tenant);
      db.update("delete from ouf_sem.codelist_artifact where tenant_id=?",f.tenant);
      db.update("delete from ouf_sem.codelist_receipt where tenant_id=?",f.tenant);
      db.update("""
          insert into ouf_sem.codelist_receipt(tenant_id,operation,assessment_ref,pin_hash,index_ref,receipt,receipt_hash,
              candidate,descriptor,attestation,batch_id,expected_revision)
          select tenant_id,operation,assessment_ref,pin_hash,index_ref,receipt,receipt_hash,
              candidate,descriptor,attestation,batch_id,expected_revision from old_receipt
          """);
    });
    f.owner.put("state","CLOSED");
    age("8 days");
    retention().run();
    assertEquals(1,count("receipt"));
    assertNotNull(db.queryForObject("select cited_at from ouf_sem.codelist_receipt where tenant_id=?",java.sql.Timestamp.class,f.tenant));
  }

  @ParameterizedTest @ValueSource(strings = {"missingCatalog","foreignPractice","unknownState"})
  void malformedPinsCannotReleaseProofs(String defect) throws Exception {
    send(f.request);
    practiceMovesOn();
    switch (defect) {
      case "missingCatalog" -> f.owner.remove("catalog");
      case "foreignPractice" -> f.owner.put("practiceRef",UUID.randomUUID().toString());
      case "unknownState" -> f.owner.put("state","UNKNOWN");
    }
    age("8 days");
    retention().run();
    assertEquals(1,count("receipt"));
  }
  // A refusal must last: a day of 403, a week of outage, a minute of 403.
  @Test void outageRestartsTheRefusalPeriod() throws Exception {
    send(f.request);
    age("8 days");
    owner(new RowModelGateway.Unavailable(Duration.ZERO,"HTTP_403","PIN"));
    retention().run();
    owner(new RowModelGateway.Unavailable(Duration.ZERO,"HTTP_503","PIN"));
    for (int i=0;i<8;i++) { age("1 day"); retention().run(); }
    owner(new RowModelGateway.Unavailable(Duration.ZERO,"HTTP_403","PIN"));
    age("11 minutes");
    retention().run();
    assertEquals(1,count("receipt"));
  }
  // A proxy in between answers 302, 400, 405...: RowModelGatewayClient.acceptJoint says Rejected.
  @Test void unexpectedHttpResponseNeedsAFullRefusalPeriod() throws Exception {
    send(f.request);
    age("8 days");
    owner(new RowModelGateway.Rejected());
    retention().run();
    assertEquals(1,count("receipt"));
    age("8 days");
    assertEquals(1,retention().run().released());
  }

  /** Another operating system process sends models while this one releases. */
  public static class Citer {
    public static void main(String[] a) throws Exception {
      var source = new org.springframework.jdbc.datasource.SingleConnectionDataSource(
          System.getenv("OUF_SEM_DB_URL"),System.getenv("OUF_SEM_DB_USER"),System.getenv("OUF_SEM_DB_PASSWORD"),true);
      var proofs = new RowModelProofs(new JdbcTemplate(source));
      var in = new BufferedReader(new InputStreamReader(System.in));
      System.out.println("READY");
      for (String id; (id = in.readLine()) != null && !id.isEmpty();) {
        String out;
        try { proofs.cite(a[0],Set.of(id)); out = "CITED"; }
        catch (RowModelRemote.StaleProof gone) { out = "STALE"; }
        System.out.println(id+" "+out);
      }
    }
  }
  @Test void oneLeaseAtATimeWithFiveRowsWithoutStatistics() throws Exception {
    send(f.request);
    duplicateProofs(4);
    age("8 days");
    clearInvocations(f.gateway);
    tx.executeWithoutResult(status -> {
      // Temporary tables have no auto-analyze. Keep the planner test isolated from other tenants.
      for (String table : List.of("session","receipt")) {
        db.execute("create temp table idle_"+table+" (like ouf_sem.codelist_"+table+" including indexes) on commit drop");
        db.update("insert into idle_"+table+" select * from ouf_sem.codelist_"+table+" where tenant_id=?",f.tenant);
      }
      db.execute("set local enable_material = off");
      db.execute("set local enable_hashjoin = off");
      db.execute("set local enable_mergejoin = off");
      var isolated = new JdbcTemplate(db.getDataSource()) {
        @Override public <T> List<T> query(String sql, org.springframework.jdbc.core.RowMapper<T> mapper, Object... args) {
          if (!sql.contains("returning due_id") || !sql.contains("codelist_session")) return super.query(sql,mapper,args);
          var rows = super.query(sql.replace("ouf_sem.codelist_session","idle_session")
              .replace("ouf_sem.codelist_receipt","idle_receipt"),mapper,args);
          assertTrue(rows.size() <= 1);
          return rows;
        }
      };
      retention(isolated,LIMITS).run();
      assertEquals(5,db.queryForObject("select count(*) from idle_session where asked_at is not null",Integer.class));
    });
    verify(f.gateway,times(5)).verificationPinV2(any(),anyInt(),any(),isNull());
  }

  @Test void concurrentCitationAndReleaseAcrossProcesses() throws Exception {
    send(f.request);
    duplicateProofs(600);
    raceCitationAndRelease();
  }

  private void duplicateProofs(int n) {
    for (String t : List.of("session","evaluation","receipt","artifact")) {
      var cols = db.queryForList("select column_name from information_schema.columns where table_schema='ouf_sem' and table_name=? order by ordinal_position",
          String.class,"codelist_"+t);
      var pick = new ArrayList<String>();
      for (var c : cols) pick.add(c.equals("operation") ? "operation||'-'||n" : c.equals("assessment_ref") ? "gen_random_uuid()" : c);
      db.update("insert into ouf_sem.codelist_"+t+"("+String.join(",",cols)+") select "+String.join(",",pick)
          +" from ouf_sem.codelist_"+t+",generate_series(1,?) n where tenant_id=?",n,f.tenant);
    }
  }

  private void raceCitationAndRelease() throws Exception {
    f.owner.putArray("evidenceHashes");
    age("8 days");
    for (String t : List.of("session","receipt")) db.execute("analyze ouf_sem.codelist_"+t);
    String cp = System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
    var args = java.nio.file.Files.createTempFile("cp",".txt");
    args.toFile().deleteOnExit();
    java.nio.file.Files.writeString(args,"-cp \""+cp.replace('\\','/')+"\"");
    var child = new ProcessBuilder(System.getProperty("java.home")+"/bin/java","@"+args,Citer.class.getName(),
        f.tenant).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    var out = new BufferedReader(new InputStreamReader(child.getInputStream()));
    String line;
    while (!"READY".equals(line = out.readLine())) assertNotNull(line);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var sink = new PrintStream(child.getOutputStream(),true,StandardCharsets.UTF_8);
      var asked = Collections.synchronizedSet(new LinkedHashSet<String>());
      var chance = new Random(501);
      // The other process cites the very proof whose owner is being asked, a few milliseconds before or after the release.
      doAnswer(call -> {
        String id = db.queryForObject("""
            select r.assessment_ref::text from ouf_sem.codelist_session s join ouf_sem.codelist_receipt r using(tenant_id,operation)
            where tenant_id=? order by s.asked_at desc nulls last limit 1
            """,String.class,f.tenant);
        asked.add(id);
        sink.println(id);
        Thread.sleep(0,chance.nextInt(1000000));
        if (chance.nextBoolean()) Thread.sleep(chance.nextInt(8));
        return JSON.writeValueAsBytes(f.owner);
      }).when(f.gateway).verificationPinV2(any(),anyInt(),any(),isNull());
      var release = pool.submit(() -> {
        try {
          int released = 0;
          for (int i=0;i<14;i++) released += retention().run().released();
          return released;
        } finally { sink.println(); }
      });
      var said = new HashMap<String,String>();
      while ((line = out.readLine()) != null) { var p = line.split(" "); said.put(p[0],p[1]); }
      var ids = new ArrayList<>(asked);
      assertEquals(601,ids.size());
      int cited=0,stale=0;
      int released = release.get(120,TimeUnit.SECONDS);
      var left = new HashSet<>(db.queryForList("select assessment_ref::text from ouf_sem.codelist_receipt where tenant_id=?",String.class,f.tenant));
      for (var id : ids) {
        if ("CITED".equals(said.get(id))) { cited++; assertTrue(left.contains(id),"citata e cancellata"); }
        else { stale++; assertFalse(left.contains(id)); }
      }
      assertEquals(stale,released);
      assertEquals(ids.size(),cited+stale);
      assertEquals(cited,left.size());
      assertEquals(cited*2,count("artifact"));
    }
  }
}

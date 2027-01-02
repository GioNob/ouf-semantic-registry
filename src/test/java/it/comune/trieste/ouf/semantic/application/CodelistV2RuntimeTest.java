package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={"ouf.semantic.row-model.live-catalog=true",
    "ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.catalogs="})
@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
class CodelistV2RuntimeTest extends IsolatedDiscoveryContext {
  private static final String TENANT = "d181";
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  @Autowired DiscoveryService discovery;
  @Autowired ProposalCommandService commands;
  @Autowired GovernanceService governance;
  private Callable<RowModelCatalog.Release> follow;
  @TempDir Path temp;

  private byte[] bytesWithDrift(CodelistV2Index index) throws Exception {
    var page = index.pages().getFirst().deepCopy();
    ((ObjectNode)page.at("/concepts/0")).putArray("notations").add("changed");
    return JSON.writeValueAsBytes(page);
  }

  private CodelistV2Worker restart() {
    return new CodelistV2Worker(db,tx,TENANT,new RowModelNegotiation(true,List.of()));
  }

  private RowModelCatalog.Release publish(int epoch) throws Exception { return publish(epoch,""); }

  private RowModelCatalog.Release publish(int epoch, String statements) throws Exception {
    var dir = temp.resolve("mirror"+epoch);
    RowModelMirror.load(dir,OntopiaReleaseTest.TTL + """
        m:elemento a x:Strumento ; skos:inScheme m:elenco ; skos:notation "entry-%d" ; skos:exactMatch m:ref .
        m:empty a skos:ConceptScheme .
        m:invalid a skos:ConceptScheme .
        m:malformed a skos:Concept ; skos:inScheme m:invalid ; skos:notation m:ref .
        """.formatted(epoch) + statements);
    var settings = RowModelMirror.settings(dir);
    var mirror = new OntopiaMirrorProvider(settings,true);
    var publisher = spy(new OntopiaPublication(db,discovery,settings,"D-180"));
    var clock = Clock.systemUTC();
    var outbox = new RowModelOutbox(db,tx,TENANT,"e".repeat(64),clock);
    var base = JSON.createObjectNode().put("version","v1").put("publicationSetId",new UUID(0,0).toString());
    base.put("turtle","").putArray("valueMaps");
    var catalog = Files.writeString(temp.resolve("catalog"),canonical(base));
    var pins = Files.writeString(temp.resolve("release"),JSON.createObjectNode().put("epoch",epoch)
        .put("catalogHash",hash(base)).put("mirrorManifestSha256",settings.manifestSha256()).toString());
    var worker = new RowModelCatalog(pins,catalog,settings,outbox,mirror,
        new RowModelCatalogAttempts(db,tx,TENANT,clock),new LiveCatalog(db,TENANT,publisher));
    var gateway = mock(RowModelGateway.class);
    var baseRelease = worker.poll();
    outbox.deliver(gateway,baseRelease.revision());
    var published = worker.poll();
    assertEquals(OntopiaPublicationWorker.Phase.PUBLISHED,worker.publicationPhase());
    outbox.deliver(gateway,published.revision());
    follow = () -> {
      outbox.deliver(gateway,worker.poll().revision());
      return worker.admittedForIndex();
    };
    return worker.admittedForIndex();
  }

  private UUID publishLocal(String name) {
    java.util.function.Function<Object,UUID> id = value -> UUID.fromString(value.toString());
    java.util.function.Supplier<String> key = () -> UUID.randomUUID().toString();
    String ns = "https://example.test/id/terms/", analysis = "analisi";
    var body = new CreateArtifact(ns+name,"CLASS",ns,name,"owner","authority","1.0.0",Map.of("it",name),Map.of());
    var revision = id.apply(commands.create(TENANT,"author","HUMAN",key.get(),body,analysis).get("revisionId"));
    var validation = commands.validate(TENANT,"author",key.get(),revision,0);
    var review = commands.review(TENANT,"author","HUMAN",key.get(),revision,0,id.apply(validation.get("validation_run_id")),analysis);
    var decision = governance.decide(id.apply(review.get("challengeId")),"APPROVED","reviewer","HUMAN","fixture",analysis);
    return id.apply(governance.publish(revision,id.apply(decision.get("decisionId")),key.get(),
        (String)review.get("targetContentHash"),"author","HUMAN",analysis).get("publicationSetId"));
  }

  private RowModelRemote verifyAndServe(CodelistV2ExchangeTest f, RowModelCatalog.Release release,
                                        String scheme, String entry) throws Exception {
    when(f.catalog.snapshot()).thenReturn(release);
    String property = OntopiaReleaseTest.B+"strumento", range = OntopiaReleaseTest.A+"Strumento";
    var store = new CodelistV2Store(db,TENANT,f.catalog,1<<20);
    var view = release.view();
    var published = store.compatible(TENANT,view,property,range);
    assertEquals(1,published.size());
    var identity = published.getFirst().at("/pages/0/concepts/0/identities/0");
    var grant = CodelistV2BridgeTest.grant(scheme).put("authority",
        java.net.URI.create(OntopiaReleaseTest.B).resolve("/").toString().replaceFirst("/$",""));
    for (String key : List.of("predicate","source")) grant.set(key,identity.required(key));
    var grants = CodelistV2BridgeTest.configure(temp,grant);
    var proposal = f.fixture.proposal;
    ((ObjectNode)proposal.get("target")).put("schemeIri",scheme).put("propertyIri",property)
        .put("rangeIri",range).putNull("branchIri").putNull("level");
    ((ObjectNode)proposal.get("validity")).put("requireInterval",false);
    f.fixture.observations.removeAll();
    f.fixture.observe(entry,3);
    var generation = CodelistEvidenceReader.generation(view);
    var profile = hash(f.request.get("profileId"));
    ((ObjectNode)f.fixture.evidence.get("context")).put("tenant",TENANT).put("profileHash",profile)
        .put("generation",generation).put("catalogHash",view.catalog().hash());
    f.owner.put("tenant",TENANT).put("profileHash",profile).put("generation",generation)
        .set("catalog",JSON.valueToTree(view.catalog()));
    f.owner.putArray("evidenceHashes").add(CodelistV2Exchange.attestation(f.request));
    var remote = new RowModelRemote(f.catalog,f.gateway,f.config,new RowModelProofs(db,grants),
        new RowModelCsvStore(db,null,f.key,Clock.systemUTC()),new RowModelPins(TENANT,f.catalog,f.gateway,db,Clock.systemUTC()));
    remote.enable(new CodelistV2Exchange(store,db,grants));
    byte[] body = JSON.writeValueAsBytes(f.request);
    var result = remote.codelist(body,TENANT,ref -> {});
    assertEquals(3,result.at("/summary/rows/matched").asInt());
    assertTrue(result.at("/published/rule").has("identityPolicy"));
    assertEquals(canonical(result),canonical(remote.codelist(body,TENANT,ref -> {})));
    assertEquals(f.fixture.proposal.get("field"),result.at("/summary/field"));
    // The vocabulary is not a published artifact, yet the owner must confirm the revision named by the rule.
    var confirm = JSON.createObjectNode().set("catalog",JSON.valueToTree(view.catalog()));
    ((ObjectNode)confirm).put("generation",generation).putArray("terms").add(scheme);
    var term = remote.terms(JSON.writeValueAsBytes(confirm),ref -> {},mock(SemanticReadService.class)).at("/terms/0");
    assertEquals("VOCABULARY",term.path("artifactType").asText());
    for (String key : List.of("revisionId","publicationSetId"))
      assertEquals(result.at("/published/rule/"+key),term.get(key));
    assertFalse(term.path("semanticVersion").asText().isBlank());
    assertNull(store.vocabulary(view,scheme+"-other"));
    var query = JSON.createObjectNode();
    query.putArray("extensions").add(CodelistV2Contract.PROFILE);
    for (var key : List.of("indexRef","indexHash")) query.set(key,result.at("/published/rule/"+key));
    for (int ordinal : List.of(-1,0)) {
      var response = remote.indexPage(JSON.writeValueAsBytes(query.put("ordinal",ordinal)),TENANT,ref -> {});
      assertTrue(response.equals(ordinal<0 ? published.getFirst().get("manifest") : published.getFirst().at("/pages/0")));
    }
    return remote;
  }

  @org.junit.jupiter.api.Order(2)
  @Test void pausesOnDrainStorageAndErrorsAndSwapsOnlyAtCompletion() throws Exception {
    var release = publish(4);
    var set = release.view().catalog().publicationSetId();
    var generation = release.view().generation();
    var scheme = OntopiaReleaseTest.B+"elenco";
    var publisher = release.live().publisher;
    doThrow(new ArtifactService.Conflict(DiscoveryFrame.DENIED))
        .doThrow(new org.springframework.dao.DataAccessResourceFailureException("storage",
            new java.sql.SQLException("storage","53100")))
        .doThrow(new org.springframework.dao.DataAccessResourceFailureException("credentials",
            new java.sql.SQLException("credentials","28P01")))
        .doThrow(new org.springframework.dao.QueryTimeoutException("timeout"))
        .doThrow(new AssertionError()).doCallRealMethod().when(publisher).checkFrame();
    for (int attempt=1;attempt<=5;attempt++) {
      restart().advance(release);
      var status = CodelistV2Store.status(db,TENANT,set);
      assertEquals("PAUSED",status.get("state"));
      assertEquals((long)attempt,status.get("attempts"));
      restart().advance(release);
      assertEquals((long)attempt,CodelistV2Store.status(db,TENANT,set).get("attempts"));
      db.update("update ouf_sem.codelist_v2_run set next_at=now()-interval '1 minute' where publication_set_id=?",set);
    }
    restart().advance(release);
    var store = new CodelistV2Store(db,TENANT);
    var original = store.index(scheme,generation);
    var levels = new ArrayList<RowModelNegotiation.Vocabulary>();
    var config = new RowModelNegotiation(true,List.of(),false,true,levels);
    var replacement = new CodelistV2Worker(db,tx,TENANT,config);
    var catalog = db.queryForObject("select catalog_hash from ouf_sem.row_model_catalog_outbox where tenant_id=? order by epoch desc limit 1",String.class,TENANT);
    levels.add(new RowModelNegotiation.Vocabulary(catalog,generation,null,null,scheme,null,null,null,null,null,
        "urn:fixture:level",null,null));
    doCallRealMethod().doThrow(new ArtifactService.Conflict(DiscoveryFrame.DENIED))
        .doCallRealMethod().when(publisher).checkFrame();
    replacement.advance(release);
    assertEquals("PAUSED",CodelistV2Store.status(db,TENANT,set).get("state"));
    assertTrue(original.equals(store.index(scheme,generation)));
    assertTrue(db.queryForObject("select count(*)>0 from ouf_sem.codelist_v2_checkpoint",Boolean.class));
    // Another profile supersedes the partially built one before its retry is due.
    levels.clear();
    levels.add(new RowModelNegotiation.Vocabulary(catalog,generation,null,null,scheme,null,null,null,null,null,
        "urn:fixture:other",null,null));
    new CodelistV2Worker(db,tx,TENANT,config).advance(release);
    assertEquals("DONE",CodelistV2Store.status(db,TENANT,set).get("state"));
    assertFalse(original.manifest().get("indexHash").equals(store.index(scheme,generation).manifest().get("indexHash")));
    assertEquals(1,db.queryForObject("select count(*) from ouf_sem.codelist_v2_run where serving and is_current and publication_set_id=?",Integer.class,set));
    assertEquals(1,db.queryForObject("select count(*) from ouf_sem.codelist_v2_run where state='BLOCKED' and token is null and not is_current and publication_set_id=?",Integer.class,set));
  }

  @org.junit.jupiter.api.Order(4)
  @Test void discardsAlteredCheckpointAndRebuildsAfterRestart() throws Exception {
    var release = publish(6);
    var set = release.view().catalog().publicationSetId();
    doCallRealMethod().doThrow(new ArtifactService.Conflict(DiscoveryFrame.DENIED))
        .doCallRealMethod().when(release.live().publisher).checkFrame();
    restart().advance(release);
    assertEquals(1,db.update("""
        update ouf_sem.codelist_v2_run set checkpoint_hash=repeat('0',64),next_at=now()
        where publication_set_id=? and checkpoint_hash is not null
        """,set));
    restart().advance(release);
    assertTrue(db.queryForObject("""
        select state='PAUSED' and reason='CLOSURE_INVALID' and checkpoint_hash is null and chunks is null
          and not exists(select from ouf_sem.codelist_v2_checkpoint where run_id=r.id)
        from ouf_sem.codelist_v2_run r where publication_set_id=?
        """,Boolean.class,set));
    db.update("update ouf_sem.codelist_v2_run set next_at=now()-interval '1 minute' where publication_set_id=?",set);
    restart().advance(release);
    assertEquals("DONE",CodelistV2Store.status(db,TENANT,set).get("state"));
  }

  @org.junit.jupiter.api.Order(3)
  @Test void restoresReadFailureAndLegacyStopWithoutOperator() throws Exception {
    var release = publish(5);
    var set = release.view().catalog().publicationSetId();
    var path = temp.resolve("mirror5/closure.json");
    var bytes = Files.readAllBytes(path);
    Files.writeString(path,"{");
    restart().advance(release);
    assertEquals("PAUSED",CodelistV2Store.status(db,TENANT,set).get("state"));
    Files.write(path,bytes);
    db.update("update ouf_sem.codelist_v2_run set state='BLOCKED' where publication_set_id=?",set);
    restart().advance(release);
    assertEquals("DONE",CodelistV2Store.status(db,TENANT,set).get("state"));
  }

  @org.junit.jupiter.api.Order(1)
  @Test void restartAfterFencedFailureAndPreserveOlderGenerations() throws Exception {
    var release = publish(1);
    var store = new CodelistV2Store(db,TENANT);
    var scheme = OntopiaReleaseTest.B+"elenco";
    var generation = release.view().generation();
    var set = release.view().catalog().publicationSetId();
    var publisher = release.live().publisher;
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(release);
    var port = new CodelistV2Store(db,TENANT,catalog,1<<20);
    assertThrows(RowModelCatalog.Temporary.class,() -> port.compatible(TENANT,release.view(),
        OntopiaReleaseTest.B+"strumento",OntopiaReleaseTest.A+"Strumento"));
    // Lose the DB after the first page insert. Neither the page nor READY may commit.
    doCallRealMethod().doThrow(new TransientDataAccessResourceException("unavailable"))
        .doThrow(new TransientDataAccessResourceException("unavailable")).doCallRealMethod()
        .when(publisher).checkFrame();
    restart().advance(release);
    assertEquals(0,db.queryForObject("select count(*) from ouf_sem.codelist_v2_page",Integer.class));
    assertEquals("PAUSED",CodelistV2Store.status(db,TENANT,set).get("state"));
    assertThrows(IllegalArgumentException.class, () -> store.index(scheme,generation));
    assertTrue(db.queryForObject("select count(*)>0 from ouf_sem.codelist_v2_checkpoint",Boolean.class));
    db.update("update ouf_sem.codelist_v2_run set attempts=128,started_at=now()-interval '2 days',next_at=now()");
    restart().advance(release);
    assertTrue(db.queryForObject("""
        select state='PAUSED' and attempts=129 and next_at>now()+interval '14 minutes'
        from ouf_sem.codelist_v2_run
        """,Boolean.class));
    assertEquals(true,CodelistV2Store.status(db,TENANT,set).get("incidentOpen"));
    db.update("update ouf_sem.codelist_v2_run set next_at=now()-interval '1 minute'");
    Files.writeString(temp.resolve("mirror1/closure.json")," ",StandardOpenOption.APPEND);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var a = pool.submit(() -> restart().advance(release));
      var b = pool.submit(() -> restart().advance(release));
      a.get(30,TimeUnit.SECONDS);
      b.get(30,TimeUnit.SECONDS);
    }
    restart().advance(release);
    var status = CodelistV2Store.status(db,TENANT,set);
    var publication = new OntopiaPublicationStatus(db,RowModelMirror.settings(temp.resolve("mirror1")),true,TENANT,true);
    assertTrue(status.equals(publication.read().get("codelistV2")));
    assertEquals(130L,status.get("attempts"));
    assertEquals(1L,status.get("ready"));
    assertEquals(2L,status.get("degraded"));
    assertEquals(0L,status.get("building"));
    assertEquals(Map.of("EMPTY",1L,"INVALID_PROJECTION",1L),status.get("reasons"));
    var previous = store.index(scheme,generation);
    verifyAndServe(new CodelistV2ExchangeTest(),release,scheme,"entry-1");
    var id = db.queryForObject("select id from ouf_sem.codelist_v2_scheme where scheme=?",UUID.class,scheme);
    var clean = db.queryForObject("select content from ouf_sem.codelist_v2_page where scheme_id=?",byte[].class,id);
    db.update("update ouf_sem.codelist_v2_page set content=? where scheme_id=?",bytesWithDrift(previous),id);
    assertThrows(IllegalArgumentException.class, () -> store.index(scheme,generation));
    assertEquals(true,CodelistV2Store.status(db,TENANT,set).get("incidentOpen"));
    db.update("update ouf_sem.codelist_v2_page set content=? where scheme_id=?",clean,id);
    restart().advance(release);
    assertThrows(IllegalArgumentException.class, () -> store.index(scheme,generation));
    db.update("update ouf_sem.codelist_v2_scheme set retry_at=now() where id=?",id);
    restart().advance(release);
    assertTrue(previous.equals(store.index(scheme,generation)));
    assertEquals(1,previous.pages().size());
    assertThrows(IllegalArgumentException.class, () -> new CodelistV2Store(db,"other").index(scheme,generation));
    var next = publish(2);
    restart().advance(next);
    assertEquals(1,store.index(scheme,next.view().generation()).pages().size());
    assertTrue(previous.equals(store.index(scheme,generation)));
    db.update("""
        delete from ouf_sem.codelist_v2_page where scheme_id in
        (select s.id from ouf_sem.codelist_v2_scheme s join ouf_sem.codelist_v2_run r
         on r.id=s.run_id where r.publication_set_id=?)
        """,set);
    assertThrows(IllegalArgumentException.class, () -> store.index(scheme,generation));
    assertEquals(1,store.index(scheme,next.view().generation()).pages().size());
    assertEquals(0L,CodelistV2Store.status(db,TENANT,set).get("ready"));
    var bad = publish(3);
    Files.writeString(temp.resolve("mirror3/closure.json")," ",StandardOpenOption.APPEND);
    restart().advance(bad);
    restart().advance(bad);
    var blocked = CodelistV2Store.status(db,TENANT,bad.view().catalog().publicationSetId());
    assertEquals("CLOSURE_INVALID",blocked.get("reason"));
    assertEquals(1L,blocked.get("attempts"));
    assertEquals("PAUSED",blocked.get("state"));
    assertEquals(true,blocked.get("incidentOpen"));
    assertEquals(3L,blocked.get("building"));
    assertThrows(IllegalArgumentException.class, () -> store.index(scheme,bad.view().generation()));
    assertEquals(1,store.index(scheme,next.view().generation()).pages().size());
    assertEquals(0,db.queryForObject("select count(*) from ouf_sem.approval_decision",Integer.class));
  }

  @org.junit.jupiter.api.Order(5)
  @Test void dualPublicationKeepsV2SealAndReusesOneGeneration() throws Exception {
    var release = publish(7);
    var generation = release.view().generation();
    var scheme = OntopiaReleaseTest.B+"elenco";
    restart().advance(release);
    var store = new CodelistV2Store(db,TENANT);
    var original = store.index(scheme,generation);
    var config = new RowModelNegotiation(true,List.of(),false,true,List.of(),false,true);
    new CodelistV2Worker(db,tx,TENANT,config).advance(release);
    assertEquals(original,store.index(scheme,generation));
    var current = store.index(scheme,generation,true);
    assertEquals(CodelistV2Contract.MANIFEST3,current.manifest().get("contract").asText());
    assertNotEquals(original.manifest().get("indexHash"),current.manifest().get("indexHash"));
    assertTrue(current.pages().getFirst().at("/concepts/0/parents").isArray());
    assertEquals(1,db.queryForObject("""
        select count(distinct r.id) from ouf_sem.codelist_v2_run r
        join ouf_sem.codelist_v2_scheme s on s.run_id=r.id
        where r.serving and r.publication_set_id=? and s.scheme=? and s.state='READY'
        """,Integer.class,release.view().catalog().publicationSetId(),scheme));
    new CodelistV2Worker(db,tx,TENANT,config).advance(release);
    assertEquals(current,store.index(scheme,generation,true));
  }

  // A republication of unchanged content keeps the generation and opens another publication set.
  @org.junit.jupiter.api.Order(6)
  @Test void unchangedContentIsRebuiltForTheNextPublication() throws Exception {
    var scheme = OntopiaReleaseTest.B+"elenco";
    for (boolean finished : List.of(true,false)) {
      var earlier = publish(finished ? 8 : 10);
      if (!finished) doThrow(new ArtifactService.Conflict(DiscoveryFrame.DENIED)).when(earlier.live().publisher).checkFrame();
      restart().advance(earlier);
      var old = earlier.view().catalog().publicationSetId();
      assertEquals(finished ? "DONE" : "PAUSED",CodelistV2Store.status(db,TENANT,old).get("state"));
      var release = publish(finished ? 9 : 11);
      var set = release.view().catalog().publicationSetId();
      assertEquals(1,db.update("update ouf_sem.codelist_v2_run set generation=? where publication_set_id=?",
          CodelistEvidenceReader.generation(release.view()),old));
      restart().advance(release);
      assertEquals("DONE",CodelistV2Store.status(db,TENANT,set).get("state"));
      var catalog = mock(RowModelCatalog.class);
      when(catalog.snapshot()).thenReturn(release);
      var term = new CodelistV2Store(db,TENANT,catalog,1<<20).vocabulary(release.view(),scheme);
      assertEquals(set,term.publicationSetId());
      // Practices bound to the earlier publication keep a finished index. A partial one is never served.
      assertEquals(finished,db.queryForObject("""
          select serving and not is_current and token is null from ouf_sem.codelist_v2_run where publication_set_id=?
          """,Boolean.class,old));
      restart().advance(release);
      assertEquals(1L,CodelistV2Store.status(db,TENANT,set).get("attempts"));
    }
  }

  @org.junit.jupiter.api.Order(10)
  @Test void receiptKeepsTheExactIndexAcrossLocalPublication() throws Exception {
    var scheme = OntopiaReleaseTest.B+"elenco";
    var extra = new StringBuilder();
    for (int i=0; i<256; i++) extra.append("""
        m:voce%d a skos:Concept, x:Strumento ; skos:inScheme m:elenco ; skos:notation "other-%d" .
        """.formatted(i,i));
    var national = publish(31,extra.toString());
    restart().advance(national);
    var f = new CodelistV2ExchangeTest();
    var remote = verifyAndServe(f,national,scheme,"entry-31");
    var store = new CodelistV2Store(db,TENANT);
    var original = store.index(scheme,national.view().generation());
    assertEquals(2,original.pages().size());
    var set = publishLocal("Locale31");
    var local = follow.call();
    restart().advance(local);
    when(f.catalog.snapshot()).thenReturn(local);
    var current = store.index(scheme,local.view().generation());
    assertEquals(set.toString(),current.manifest().get("publicationSetId").asText());
    assertEquals(original.manifest().get("snapshotHash"),current.manifest().get("snapshotHash"));
    var query = JSON.createObjectNode().put("ordinal",-1);
    query.putArray("extensions").add(CodelistV2Contract.PROFILE);
    for (var key : List.of("indexRef","indexHash")) {
      assertNotEquals(original.manifest().get(key),current.manifest().get(key));
      query.set(key,current.manifest().get(key));
    }
    assertThrows(RowModelRemote.Stale.class,() -> remote.indexPage(JSON.writeValueAsBytes(query),TENANT,ref -> {}));
    db.update("update ouf_sem.codelist_v2_run set used_at=now()-interval '8 days' where tenant_id=? and publication_set_id=?",
        TENANT,national.view().catalog().publicationSetId());
    new CodelistRetention(db,tx,TENANT,null,null,
        new CodelistArchive(1L<<30,java.time.Duration.ofDays(7),java.time.Duration.ofHours(1),1)).run();
    for (var key : List.of("indexRef","indexHash")) query.set(key,original.manifest().get(key));
    for (int ordinal=-1; ordinal<original.pages().size(); ordinal++) {
      var expected = ordinal<0 ? original.manifest() : original.pages().get(ordinal);
      var actual = remote.indexPage(JSON.writeValueAsBytes(query.put("ordinal",ordinal)),TENANT,ref -> {});
      assertArrayEquals(JSON.writeValueAsBytes(expected),JSON.writeValueAsBytes(actual));
    }
    var manifest = JSON.writeValueAsBytes(query.put("ordinal",-1));
    var page = JSON.writeValueAsBytes(query.put("ordinal",0));
    var next = publish(32);
    when(f.catalog.snapshot()).thenReturn(next);
    assertThrows(RowModelRemote.Stale.class,() -> remote.indexPage(manifest,TENANT,ref -> {}));
    when(f.catalog.snapshot()).thenReturn(local);
    assertEquals(1,db.update("""
        update ouf_sem.codelist_v2_page p set content=? from ouf_sem.codelist_v2_scheme s
        where p.scheme_id=s.id and p.ordinal=0 and s.index_hash=?
        """,bytesWithDrift(original),original.manifest().get("indexHash").asText()));
    assertThrows(IllegalArgumentException.class,() -> remote.indexPage(page,TENANT,ref -> {}));
    assertThrows(RowModelRemote.Stale.class,() -> remote.indexPage(manifest,TENANT,ref -> {}));
  }

  // The national lists stay usable after a person publishes a local term, without reading the sources again.
  @org.junit.jupiter.api.Order(9)
  @Test void aLocalPublicationKeepsTheNationalLists() throws Exception {
    var scheme = OntopiaReleaseTest.B+"elenco";
    var worker = new CodelistV2Worker(db,tx,TENANT,new RowModelNegotiation(true,List.of()));
    var national = publish(30);
    worker.advance(national);
    var original = national.view().catalog().publicationSetId();
    var before = CodelistV2Store.status(db,TENANT,original);
    var previous = national;
    for (int round = 0; round<2; round++) {
      // The second time the earlier build was interrupted after its lists were sealed: they are still good.
      if (round==1) db.update("update ouf_sem.codelist_v2_run set state='PAUSED',next_at=now() where publication_set_id=?",
          previous.view().catalog().publicationSetId());
      var set = publishLocal("Locale"+round);
      var release = follow.call();
      assertEquals(set,release.view().catalog().publicationSetId());
      assertEquals(national.view().generation(),release.view().generation());
      // Nothing is read from the national copy: it can even be unavailable.
      if (round==1) Files.delete(temp.resolve("mirror30/closure.json"));
      worker.advance(release);
      // A replica still on the earlier catalog changes nothing.
      worker.advance(previous);
      previous = release;
      var catalog = mock(RowModelCatalog.class);
      when(catalog.snapshot()).thenReturn(release);
      var store = new CodelistV2Store(db,TENANT,catalog,1<<20);
      var term = store.vocabulary(release.view(),scheme);
      assertEquals(set,term.publicationSetId());
      var index = store.compatible(TENANT,release.view(),OntopiaReleaseTest.B+"strumento",OntopiaReleaseTest.A+"Strumento");
      assertEquals(1,index.size());
      assertEquals(set.toString(),index.getFirst().at("/manifest/publicationSetId").asText());
      // Same content, hence the same revision: open practices do not see a changed vocabulary.
      assertEquals(db.queryForObject("""
          select convert_from(manifest,'UTF8')::jsonb->>'revisionId' from ouf_sem.codelist_v2_scheme s
          join ouf_sem.codelist_v2_run r on r.id=s.run_id where r.publication_set_id=? and s.scheme=?
          """,String.class,original,scheme),term.revisionId().toString());
      for (var key : List.of("state","ready","degraded","reasons"))
        assertEquals(before.get(key),CodelistV2Store.status(db,TENANT,original).get(key));
    }
  }

  @org.junit.jupiter.api.Order(7)
  @Test void publishedVocabularyIsNamedByItsRevision() throws Exception {
    String scheme = OntopiaReleaseTest.B+"elenco", unnamed = OntopiaReleaseTest.B+"muto";
    String statements = """
        m:elenco rdfs:label "Elenco di prova"@it , "Sample list"@en ; rdfs:comment "Voci di prova"@it ;
          dct:publisher <https://example.test/ente> .
        m:muto a skos:ConceptScheme ; rdfs:label "Unnamed list"@en .
        m:duplice a skos:ConceptScheme ; dct:title "Elenco a due mani"@it ;
          dct:publisher <https://example.test/ente> , <https://example.test/altro> .
        m:voce a x:Strumento , skos:Concept ; skos:inScheme m:muto , m:duplice ; skos:notation "1" .
        """;
    var release = publish(12,statements);
    restart().advance(release);
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(release);
    var store = new CodelistV2Store(db,TENANT,catalog,1<<20);
    var set = release.view().catalog().publicationSetId();
    var named = store.vocabulary(release.view(),scheme);
    var silent = store.vocabulary(release.view(),unnamed).revisionId();
    var artifact = db.queryForObject("""
        select ar.revision_id from ouf_sem.semantic_artifact a join ouf_sem.artifact_active_revision ar using(artifact_id)
        where a.semantic_id=?
        """,UUID.class,OntopiaReleaseTest.B+"Opera");
    var unknown = UUID.randomUUID();
    var reads = new SemanticReadService(org.springframework.jdbc.core.simple.JdbcClient.create(db),JSON,262144);
    reads.configureVocabularies(Optional.of(store));

    var ids = List.of(silent,named.revisionId(),unknown,artifact);
    var answer = reads.publishedTerms(ids);
    assertEquals(List.of(silent,unknown),answer.missing());
    assertEquals(List.of(named.revisionId(),artifact),
        answer.terms().stream().map(SemanticReadService.PublishedTerm::revisionId).toList());
    assertEquals(new SemanticReadService.PublishedTerm(named.revisionId(),scheme,"VOCABULARY",named.semanticVersion(),
        new SemanticReadService.LocalizedText("Elenco di prova","Sample list"),
        new SemanticReadService.LocalizedText("Voci di prova",null),"https://example.test/ente",null,
        "licenza mancante",set,"ACTIVE"),answer.terms().getFirst());

    // A name declared only as dct:title counts, also with two declared publishers.
    var shared = reads.publishedTerms(List.of(store.vocabulary(release.view(),OntopiaReleaseTest.B+"duplice").revisionId()));
    assertEquals("Elenco a due mani",shared.terms().getFirst().label().it());
    assertEquals("D-180",shared.terms().getFirst().publisher());

    // A practice under review keeps the revision of the publication it was opened with.
    var next = publish(13,statements);
    restart().advance(next);
    when(catalog.snapshot()).thenReturn(next);
    assertNotEquals(named.revisionId(),store.vocabulary(next.view(),scheme).revisionId());
    assertEquals(answer.terms().getFirst(),reads.publishedTerms(ids).terms().getFirst());

    var foreign = new SemanticReadService(org.springframework.jdbc.core.simple.JdbcClient.create(db),JSON,262144);
    foreign.configureVocabularies(Optional.of(new CodelistV2Store(db,"other",catalog,0)));
    assertEquals(List.of(silent,named.revisionId(),unknown),foreign.publishedTerms(ids).missing());

    // Without the national copy only the names of the vocabularies are lost.
    doThrow(new RowModelCatalog.Temporary()).when(catalog).snapshot();
    answer = reads.publishedTerms(ids);
    assertEquals(List.of(silent,named.revisionId(),unknown),answer.missing());
    assertEquals(artifact,answer.terms().getFirst().revisionId());
  }

  @org.junit.jupiter.api.Order(8)
  @Test void oldIndexesExpireExceptTheLatestAndTheCitedOnes() throws Exception {
    var scheme = OntopiaReleaseTest.B+"elenco";
    var cited = publish(20);
    restart().advance(cited);
    var old = publish(21);
    restart().advance(old);
    var latest = publish(22);
    restart().advance(latest);
    var store = new CodelistV2Store(db,TENANT);
    var index = store.index(scheme,cited.view().generation());
    var rule = JSON.createObjectNode().put("contract","ouf.codelist.rule.v2");
    rule.putObject("rule").set("indexHash",index.manifest().get("indexHash"));
    db.update("""
        insert into ouf_sem.codelist_receipt(tenant_id,operation,assessment_ref,pin_hash,receipt,receipt_hash,candidate,cited_at)
        values (?,'retention',gen_random_uuid(),'p','{}','h',cast(? as jsonb),now())
        """,TENANT,canonical(rule));
    try {
      var retention = new CodelistRetention(db,tx,TENANT,null,null,
          new CodelistArchive(1L<<30,java.time.Duration.ofDays(7),java.time.Duration.ofHours(1),1));
      retention.run();
      assertNotNull(store.index(scheme,old.view().generation()));
      db.update("update ouf_sem.codelist_v2_run set used_at=now()-interval '8 days' where tenant_id=?",TENANT);
      while (retention.run().released()>0);
      assertEquals(index,store.index(scheme,cited.view().generation()));
      assertThrows(IllegalArgumentException.class,() -> store.index(scheme,old.view().generation()));
      assertNotNull(store.index(scheme,latest.view().generation()));
      assertEquals("DONE",CodelistV2Store.status(db,TENANT,latest.view().catalog().publicationSetId()).get("state"));
      var counts = new ArrayList<Long>();
      for (var release : List.of(cited,old,latest)) counts.add(db.queryForObject("""
          select count(s.id)+count(distinct r.id) from ouf_sem.codelist_v2_run r left join ouf_sem.codelist_v2_scheme s
          on s.run_id=r.id where r.tenant_id=? and r.publication_set_id=?
          """,Long.class,TENANT,release.view().catalog().publicationSetId()));
      assertEquals(List.of(2L,0L,4L),counts);
      // The next publication is indexed as before.
      var next = publish(23);
      restart().advance(next);
      assertNotNull(store.index(scheme,next.view().generation()));
    } finally { db.update("delete from ouf_sem.codelist_receipt where tenant_id=? and operation='retention'",TENANT); }
  }
}

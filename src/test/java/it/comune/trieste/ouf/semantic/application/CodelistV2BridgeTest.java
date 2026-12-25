package it.comune.trieste.ouf.semantic.application;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.*;
import java.sql.ResultSet;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.jdbc.core.*;

class CodelistV2BridgeTest {
  @TempDir Path temp;

  @Test void featureSwitchWiresTheConcreteReaderBuilderAndRemote() throws Exception {
    var file = Files.write(temp.resolve("key"),new byte[32]);
    var dir = temp.resolve("mirror");
    RowModelMirror.load(dir,OntopiaReleaseTest.TTL);
    var settings = RowModelMirror.settings(dir);
    var context = RowModelRecoveryTest.remoteContext(temp,file,mock(RowModelRemote.class))
        .withBean(ApplicationAvailability.class,() -> mock(ApplicationAvailability.class))
        .withBean(DiscoveryService.class,() -> mock(DiscoveryService.class))
        .withPropertyValues("ouf.semantic.providers.ontopia-mirror.enabled=true",
            "ouf.semantic.providers.ontopia-mirror.snapshot-directory="+dir,
            "ouf.semantic.providers.ontopia-mirror.manifest-sha256="+settings.manifestSha256())
        .withBean(OntopiaMirrorProvider.class,() -> new OntopiaMirrorProvider(settings,true))
        .withPropertyValues("ouf.semantic.row-model.v2-enabled=true","ouf.semantic.row-model.live-catalog=true",
            "ouf.semantic.row-model.codelist-v1-enabled=true","ouf.semantic.ontopia-publication.enabled=true",
            "ouf.semantic.ontopia-publication.policy-ref=D-180",
            "ouf.semantic.row-model.remote.pin-uri=https://gateway.invalid/api/internal/v2/onboarding/row-model/pin");
    context.run(ctx -> {
      assertNull(ctx.getStartupFailure());
      assertTrue(ctx.getBeansOfType(CodelistV2Indexes.class).isEmpty());
      assertFalse(ctx.containsBean("codelistV2Worker"));
      assertTrue(ctx.containsBean("codelistRetention"));
      assertEquals(CodelistArchive.DEFAULT,ctx.getBean(CodelistArchive.class));
    });
    for (String wrong : java.util.List.of("codelist-store-bytes=1024","codelist-retention=PT1H","codelist-index-publications=0",
        "csv.max-bytes=1024"))
      context.withPropertyValues("ouf.semantic.row-model."+wrong).run(ctx -> assertNotNull(ctx.getStartupFailure(),wrong));
    context.withPropertyValues("ouf.semantic.row-model.codelist-v3-enabled=true").run(ctx -> {
      assertNull(ctx.getStartupFailure());
      assertTrue(ctx.getBean(RowModelNegotiation.class).codelistV3Enabled());
      assertEquals(1,ctx.getBeansOfType(CodelistV2Indexes.class).size());
      assertTrue(ctx.containsBean("codelistV2Worker"));
    });
    var enabled = context.withPropertyValues("ouf.semantic.row-model.codelist-v2-enabled=true");
    enabled.run(ctx -> {
      assertNull(ctx.getStartupFailure());
      assertInstanceOf(CodelistV2Store.class,ctx.getBean(CodelistV2Indexes.class));
      assertTrue(ctx.containsBean("codelistV2Worker"));
      assertInstanceOf(RowModelRemote.class,ctx.getBean("rowModelRemote"));
    });
    enabled.withPropertyValues("ouf.semantic.row-model.codelist-v2-identities-file="+file)
        .run(ctx -> assertNotNull(ctx.getStartupFailure()));
  }

  static ObjectNode grant(String scheme) {
    return JSON.createObjectNode().put("schemeIri",scheme).put("predicate","urn:test:direct")
        .put("source","urn:test:source").put("authority","https://identity.invalid").put("decisionRef","urn:test:decision");
  }

  static CodelistV2Identities configure(Path temp, ObjectNode... items) throws Exception {
    var root = JSON.createObjectNode();
    root.putArray("policies").addAll(List.of(items));
    return CodelistV2Identities.load(Files.writeString(temp.resolve("policies"),canonical(root)).toString());
  }

  @Test void grantsAreClosedUniqueAndValidatedWithoutEcho() {
    var valid = grant("urn:test:scheme");
    assertThrows(IllegalArgumentException.class,() -> configure(temp,valid,valid));
    for (var key : List.of("predicate","schemeIri","source","authority","decisionRef","extra")) {
      var error = assertThrows(IllegalArgumentException.class,() -> configure(temp,valid.deepCopy().put(key,"invalid")));
      assertEquals("CODELIST_IDENTITY_CONFIGURATION",error.getMessage());
    }
    for (var origin : List.of("https://identity.invalid/path","https://a@identity.invalid","https://identity.invalid:0",
        "https://identity.invalid?query","urn:test:authority","https://identity.invalid#fragment"))
      assertThrows(IllegalArgumentException.class,() -> configure(temp,valid.deepCopy().put("authority",origin)));
  }

  static ObjectNode link(ObjectNode concept, String suffix) {
    return concept.withArray("identities").addObject().put("source","urn:test:source")
        .put("predicate","urn:test:direct").put("iri","https://identity.invalid/"+suffix);
  }

  @Test void onlyUniqueAuthorizedLinksSupplementTheDatedConceptAndFenceReplay() throws Exception {
    var f = new CodelistV2ExchangeTest().fixture;
    var scheme = f.manifest.get("schemeIri").asText();
    var grants = configure(temp,grant(scheme));
    for (int i=0;i<7;i++) {
      var c = (ObjectNode)f.pages.at("/0/concepts/"+i);
      var link = link(c,"one");
      switch(i) {
        case 0 -> ((ObjectNode)c.at("/intervals/0")).put("until","2025-01-01");
        case 1 -> link(c,"two");
        case 2 -> link.put("source","urn:test:other");
        case 3 -> link.put("predicate","urn:test:other");
        case 4 -> link.put("iri","https://identity.invalid.example/one");
        case 5 -> ((ObjectNode)c.at("/intervals/0")).put("until","2024-06-01");
        case 6 -> link.put("iri","https://identity.invalid:8443/one");
      }
    }
    CodelistV2SelectionTest.seal(f.base);
    CodelistV2Indexes port = (t,v,p,r) -> List.of(f.base);
    var selection = port.select(null,null,null,null);
    var result = CodelistV2Verification.evaluate(f.proposal,f.evidence,selection,grants,() -> {});
    assertEquals("DIRECT_UNIQUE",result.at("/published/rule/identityPolicy/algorithm").asText());
    assertEquals(1,result.at("/summary/stableReference/distinct").asInt());
    assertEquals(2,result.at("/summary/stableReference/rows").asInt());
    var response = result.deepCopy();
    CodelistV2Verification.prepareResponse(response,f.proposal,f.evidence);
    assertTrue(response.at("/summary/explanation").asText().contains("Valori con riferimento stabile (distinti 1, righe 2)"));
    assertFalse(response.path("summary").has("stableReference"));
    assertFalse(canonical(result.get("summary")).contains("identity.invalid"));
    CodelistV2Exchange.check(result.get("published"),result.get("receipt"),grants);
    assertThrows(RowModelRemote.Stale.class,() -> CodelistV2Exchange.check(
        result.get("published"),result.get("receipt"),CodelistV2Identities.NONE));
    var resolver = CodelistV2Resolver.checked(result.setAll(f.base.deepCopy().retain("manifest","pages","evidence")));
    for (int i=0;i<8;i++) {
      var value = resolver.resolve(f.observations.get(i).get("input"));
      assertEquals(i==0,value.has("stableIri"));
      if (i==5) assertEquals("OUT_OF_PERIOD",value.get("reason").asText());
      else assertEquals(f.pages.at("/0/concepts/"+i+"/iri"),value.get("iri"));
    }
    var other = configure(temp,grant("urn:test:other"));
    assertFalse(CodelistV2Verification.evaluate(f.proposal,f.evidence,selection,other,() -> {})
        .at("/published/rule").has("identityPolicy"));
    assertNotEquals(new CodelistV2Exchange(port,null,grants).binding("pin",selection),
        new CodelistV2Exchange(port,null,other).binding("pin",selection));
  }

  @Test void headersBeforePagesSharedCacheIsolationAndByteLimit() throws Exception {
    var f = new CodelistV2ExchangeTest();
    if (Boolean.getBoolean("codelist.scale")) {
      for (int i=8;i<35700;i++) f.fixture.concept(i);
      CodelistV2SelectionTest.seal(f.fixture.base);
    }
    var db = mock(JdbcTemplate.class);
    var eval = mock(RowModelAssessmentService.class);
    var index = mock(RowModelIndex.class);
    when(eval.second()).thenReturn(index);
    var live = mock(LiveCatalog.class);
    var release = new RowModelCatalog.Release(null,f.view,null,eval,null,live);
    when(f.catalog.snapshot()).thenReturn(release);
    var m = f.fixture.manifest;
    String scheme = m.get("schemeIri").asText();
    when(index.schemes("p")).thenReturn(List.of(new RowModelIndex.Scheme("r",scheme,"first"),
        new RowModelIndex.Scheme("r","another","second"),new RowModelIndex.Scheme("other","third","third")));
    when(live.vocabularies(any(),eq("p"))).thenReturn(TableOntology.Vocabularies.ANY);
    var id = UUID.randomUUID();
    var first = mock(ResultSet.class);
    var second = mock(ResultSet.class);
    var pages = new ArrayList<ResultSet>();
    for (var content : f.fixture.pages) {
      var page = mock(ResultSet.class);
      when(page.getInt(1)).thenReturn(pages.size());
      for (int column : new int[]{1,2}) when(page.getBytes(column)).thenReturn(JSON.writeValueAsBytes(content));
      pages.add(page);
    }
    when(first.getString(1)).thenReturn("BUILDING");
    when(first.getString(2)).thenReturn(m.get("extractionProfileHash").asText());
    when(first.getString(3)).thenReturn(scheme);
    when(first.getString(4)).thenReturn("READY");
    when(first.getObject(6,UUID.class)).thenReturn(id);
    when(first.getString(7)).thenReturn(m.get("indexHash").asText());
    when(first.getBytes(8)).thenReturn(JSON.writeValueAsBytes(m));
    when(second.getString(3)).thenReturn("another");
    when(second.getString(4)).thenReturn("BUILDING");
    var reads = new AtomicInteger();
    when(db.query(any(PreparedStatementCreator.class),any(RowMapper.class))).thenAnswer(call -> {
      RowMapper<?> mapper = call.getArgument(1);
      return List.of(mapper.mapRow(first,0),mapper.mapRow(second,1));
    });
    when(db.query(contains("codelist_v2_page"),any(RowMapper.class),eq(id),anyInt())).thenAnswer(call -> {
      reads.incrementAndGet();
      return List.of(call.<RowMapper<?>>getArgument(1).mapRow(pages.get(call.<Integer>getArgument(3)),0));
    });
    when(db.query(contains("codelist_v2_page"),any(RowMapper.class),eq(id))).thenAnswer(call -> {
      var result = new ArrayList<>();
      for (var page : pages) result.add(call.<RowMapper<?>>getArgument(1).mapRow(page,result.size()));
      return result;
    });
    var store = new CodelistV2Store(db,f.tenant,f.catalog,64L<<20);
    assertTrue(store.compatible(f.tenant,f.view,"other","r").isEmpty());
    assertThrows(SecurityException.class,() -> store.compatible("other",f.view,"p","r"));
    assertThrows(RowModelRemote.Stale.class,() -> store.compatible(f.tenant,
        new RowModelCatalog.View(f.view.catalog(),"other"),"p","r"));
    var waiting = assertThrows(RowModelCatalog.Temporary.class,() -> store.compatible(f.tenant,f.view,"p","r"));
    assertEquals("CATALOG",RowModelFailure.exchangeRetry(waiting).dependency());
    assertEquals(0,reads.get());
    when(second.getString(4)).thenReturn("DEGRADED");
    when(second.getString(5)).thenReturn("INVALID_INTERVAL");
    assertEquals(pages.size(),store.compatible(f.tenant,f.view,"p","r").getFirst().get("pages").size());
    for (var page : pages) clearInvocations(page);
    var selection = store.select(f.tenant,f.view,"p","r");
    selection.ready().getFirst().manifest().removeAll();
    assertEquals(0,reads.get());
    var result = CodelistV2Verification.evaluate(f.fixture.proposal,f.fixture.evidence,selection,CodelistV2Identities.NONE,() -> {});
    assertEquals(1,result.at("/summary/degraded/INVALID_INTERVAL").asInt());
    CodelistV2Verification.prepareResponse(result,f.fixture.proposal,f.fixture.evidence);
    assertFalse(result.path("summary").has("degraded"));
    assertTrue(result.at("/summary/explanation").asText().contains("Vocabolari non verificabili (1)"));
    assertEquals(16,result.at("/receipt/rows/matched").asInt());
    // The second search finds the vocabulary in memory. Each page was read once.
    CodelistV2Verification.evaluate(f.fixture.proposal,f.fixture.evidence,store.select(f.tenant,f.view,"p","r"),
        CodelistV2Identities.NONE,() -> {});
    for (var page : pages) verify(page,times(1)).getBytes(1);
    assertEquals(pages.size(),reads.get());
    // The limit counts what is in memory, and neither the selection nor the readers need it.
    var tiny = new CodelistV2Store(db,f.tenant,f.catalog,1);
    var last = tiny.select(f.tenant,f.view,"p","r").ready().getFirst();
    assertEquals(f.fixture.pages.get(0),last.page(0));
    assertEquals(m,last.manifest());
    assertEquals(pages.size()+1,reads.get());
    when(first.getString(4)).thenReturn("BUILDING");
    assertThrows(RowModelCatalog.Temporary.class,() -> store.compatible(f.tenant,f.view,"p","r"));
    when(live.vocabularies(any(),eq("p"))).thenReturn(new TableOntology.Vocabularies(Set.of("third"),true));
    assertTrue(store.compatible(f.tenant,f.view,"p","r").isEmpty());
    assertEquals(pages.size()+1,reads.get());
  }

  @Test void persistedReaderIsTheReleasePort() {
    assertTrue(CodelistV2Indexes.class.isAssignableFrom(CodelistV2Store.class));
  }

  @Test void reportsStableCoverageEvenWithoutGrants() throws Exception {
    var f = new CodelistV2ExchangeTest().fixture;
    var result = f.verify(f.base);
    assertFalse(result.at("/published/rule").has("identityPolicy"));
    assertEquals(0,result.at("/summary/stableReference/rows").asInt(-1));
  }
}

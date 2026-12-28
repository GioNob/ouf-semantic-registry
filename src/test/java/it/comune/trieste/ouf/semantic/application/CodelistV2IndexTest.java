package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CodelistV2IndexTest {
  private ObjectNode fixture() throws Exception {
    return read(Files.readAllBytes(Path.of("contracts/ouf.codelist.v2/index.json")));
  }

  @Test void badLinksAreLocal(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
    var mirror = RowModelMirror.load(dir.resolve("mirror"),OntopiaReleaseTest.TTL + """
        @prefix clv: <https://w3id.org/italia/onto/CLV/> .
        m:elemento skos:inScheme m:elenco ; skos:notation "good" .
        m:badId a skos:Concept ; skos:inScheme m:elenco ; skos:notation "badId" ; clv:hasIdentifier m:missing .
        m:badTime a skos:Concept ; skos:inScheme m:elenco ; skos:notation "badTime" ; clv:hasSOValidity m:missing .
        """);
    var data = OntopiaValuesV2.read(mirror,new RowModelIndex(mirror).values());
    var index = CodelistV2Index.build(CodelistV2Index.Pins.from(fixture().get("manifest")),
        data.concepts(OntopiaReleaseTest.B+"elenco",null));
    assertEquals(2,index.manifest().at("/anomalies/invalidIntervals").asInt());
    var periods = new CodelistV2Contract.Anomalies();
    int usable = 0;
    for (var concept : index.pages().getFirst().get("concepts")) {
      var interval = periods.period(concept.get("intervals"));
      if (interval.absent() || interval.usable()) usable++;
    }
    assertEquals(1,usable);
  }

  @Test void oversizedPageIsALocalLimit() throws Exception {
    var sample = new CodelistV2SelectionTest();
    for (int i=0;i<256;i++) {
      var row = sample.concept(i);
      for (int j=0;j<12;j++) row.withArray("labels").addObject()
          .put("language","it").put("kind","PREF").put("value",j+"x".repeat(900));
    }
    var failure = assertThrows(RowModelRemote.TooLarge.class, () ->
        CodelistV2Index.build(CodelistV2Index.Pins.from(sample.manifest),sample.pages.at("/0/concepts")));
    assertEquals("LIMIT",CodelistV2Worker.degradation(failure));
  }

  @Test void malformedPageOrForeignCoordinatesFailClosed() throws Exception {
    var expected = fixture();
    var pins = CodelistV2Index.Pins.from(expected.path("manifest"));
    var row = (ObjectNode)expected.at("/pages/0/concepts/0");
    var rows = JSON.createArrayNode().add(row);
    var index = CodelistV2Index.build(pins,rows);
    index.pages().getFirst().put("generation",pins.schemeIri());
    assertThrows(IllegalArgumentException.class, () -> index.verify(pins));
    row.put("extra",true);
    assertThrows(IllegalArgumentException.class, () -> CodelistV2Index.build(pins,rows));
    row.remove("extra");
    var type = (ObjectNode)row.at("/identifiers/0/identifierType");
    type.put("datatype",pins.schemeIri());
    assertThrows(IllegalArgumentException.class, () -> CodelistV2Index.build(pins,rows));
  }

  static boolean hasMirror() {
    return !System.getProperty("ouf.test.mirror",System.getenv().getOrDefault("OUF_TEST_MIRROR","")).isBlank();
  }

  @Test @org.junit.jupiter.api.condition.EnabledIf("hasMirror")
  void realGeneration() throws Exception {
    var grants = CodelistV2Identities.load(System.getenv().getOrDefault("OUF_SEM_ROW_MODEL_CODELIST_V2_IDENTITIES_FILE",""));
    var runtime = Runtime.getRuntime();
    long start = System.nanoTime();
    var settings = RowModelMirror.settings(Path.of(System.getProperty("ouf.test.mirror",System.getenv("OUF_TEST_MIRROR"))));
    var mirror = new OntopiaMirrorProvider(settings);
    var index = new RowModelIndex(mirror);
    var values = index.values();
    var projection = OntopiaValuesV2.read(mirror,values);
    long loaded = System.nanoTime(), bytes = 0, heap = 0, verify = 0;
    int count = 0, ready = 0, largest = 0;
    var reasons = new TreeMap<String,Integer>();
    CodelistV2Index biggest = null;
    var sample = CodelistV2Index.Pins.from(fixture().path("manifest"));
    for (String scheme : values.schemes()) {
      var pins = new CodelistV2Index.Pins(sample.indexRef(),sample.revisionId(),"sha256:"+index.generation(),
          sample.publicationSetId(),scheme,values.edition(scheme,sample.edition()),sample.extractionProfileHash());
      CodelistV2Index doc;
      try { doc = CodelistV2Index.build(pins,projection.concepts(scheme,null)); }
      catch (RuntimeException error) {
        reasons.merge(CodelistV2Worker.degradation(error),1,Integer::sum);
        continue;
      }
      if (doc.pages().isEmpty()) { reasons.merge("EMPTY",1,Integer::sum); continue; }
      ready++;
      count += doc.manifest().path("conceptCount").intValue();
      if (doc.manifest().get("conceptCount").asInt()>largest) {
        biggest = doc;
        largest = doc.manifest().get("conceptCount").asInt();
      }
      bytes += JSON.writeValueAsBytes(doc.manifest()).length;
      for (var page : doc.pages()) bytes += JSON.writeValueAsBytes(page).length;
      long before = System.nanoTime();
      doc.verify(pins);
      verify += System.nanoTime()-before;
      heap = Math.max(heap,runtime.totalMemory()-runtime.freeMemory());
    }
    int degraded = reasons.values().stream().mapToInt(Integer::intValue).sum();
    System.out.printf(Locale.ROOT,"ready=%d degraded=%d reasons=%s concepts=%d largest=%d loadMs=%d buildMs=%d "
        +"sealCheckMs=%d bytes=%d sampledHeapBytes=%d%n",ready,degraded,reasons,count,largest,(loaded-start)/1000000,
        (System.nanoTime()-loaded-verify)/1000000,verify/1000000,bytes,heap);
    assertTrue(ready>0);
    assertEquals(values.schemes().size(),ready+degraded);
    measure(biggest,grants);
  }

  // Sample all three lexical routes on the same field. Never print an observation or an IRI.
  private static ObjectNode measure(CodelistV2Index index, CodelistV2Identities grants) throws Exception {
    var sample = new CodelistV2SelectionTest();
    var manifest = index.manifest();
    var target = (ObjectNode)sample.proposal.get("target");
    target.set("schemeIri",manifest.get("schemeIri"));
    target.putNull("branchIri").putNull("level");
    ((ObjectNode)sample.evidence.get("context")).set("generation",manifest.get("generation"));
    ((ObjectNode)sample.proposal.get("validity")).put("requireInterval",false);
    ((com.fasterxml.jackson.databind.node.ArrayNode)sample.proposal.at("/labelPolicy/languages")).addNull();
    String date = sample.proposal.at("/validity/date").asText();
    var periods = new CodelistV2Contract.Anomalies();
    var policy = grants.policy(manifest.get("schemeIri").asText());
    int unique = 0, authorized = 0;
    var values = new LinkedHashSet<String>();
    for (var page : index.pages()) for (var c : page.get("concepts")) {
      var entry = CodelistV2Entries.of(List.of(c)).getFirst();
      var refs = new HashSet<String>();
      for (var link : c.get("identities")) refs.add(link.get("iri").asText());
      if (refs.size()==1) unique++;
      if (policy!=null && CodelistV2Resolver.identity(entry,policy)!=null) authorized++;
      if (values.size()>=300 || c.get("types").isEmpty() || c.get("notations").isEmpty()
          || c.get("identifiers").isEmpty()) continue;
      var period = periods.period(c.get("intervals"));
      if (!period.absent() && (!period.usable() || !CodelistV2Contract.inside(date,period.from(),period.until()))) continue;
      for (var label : c.get("labels")) {
        if (!(label.get("language").isNull() || "it".equals(label.get("language").asText()))
            || !Set.of("PREF","ALT").contains(label.path("kind").asText()))
          continue;
        if (values.isEmpty()) target.set("rangeIri",c.at("/types/0"));
        if (!entry.eligible(target)) break;
        values.add(c.at("/notations/0").asText());
        values.add(label.get("value").asText());
        values.add(c.at("/identifiers/0/value").asText());
        break;
      }
    }
    assertTrue(values.size()>=3,"THREE_ROUTES_UNAVAILABLE");
    for (var value : values) sample.observe(value,1);
    var selection = new CodelistV2Indexes.Selection(List.of(CodelistV2Projection.verified(index)),Map.of());
    long start = System.nanoTime();
    var result = CodelistV2Verification.evaluate(sample.proposal,sample.evidence,selection,grants,() -> {});
    System.out.printf(Locale.ROOT,"verifyMs=%d observations=%d matched=%d directUnique=%d authorized=%d%n",
        (System.nanoTime()-start)/1000000,values.size(),result.at("/summary/rows/matched").asLong(),unique,authorized);
    return result;
  }

  @Test void sampleUsesTheThreeRoutesAndDoesNotNeedAnIdentityGrant() throws Exception {
    var f = new CodelistV2SelectionTest();
    for (int i=0;i<8;i++) {
      var concept = f.concept(i);
      concept.withArray("labels").addObject().put("language","it").put("kind","PREF").put("value","Title "+i);
      concept.withArray("identifiers").addObject().put("value","linked-"+i)
          .putObject("identifierType").put("predicate","urn:test:kind").put("value","id");
    }
    var doc = CodelistV2Index.build(CodelistV2Index.Pins.from(f.manifest),f.pages.at("/0/concepts"));
    var result = measure(doc,CodelistV2Identities.NONE);
    assertEquals(3,result.at("/published/rule/routes").size());
    assertEquals(24,result.at("/summary/rows/matched").asInt());
  }

  @Test void ownerProjectionAndAllThreeSeals() throws Exception {
    var expected = fixture();
    var pins = CodelistV2Index.Pins.from(expected.path("manifest"));
    var index = CodelistV2Index.build(pins, expected.at("/pages/0/concepts"));
    assertTrue(expected.equals(JSON.valueToTree(index)));
    index.verify(pins);
    index.pages().getFirst().withArray("concepts").remove(0);
    assertThrows(IllegalArgumentException.class, () -> index.verify(pins));
  }

  @Test void emptyLastPageOrderAndRecomputedAnomalies() throws Exception {
    var expected = fixture();
    var pins = CodelistV2Index.Pins.from(expected.path("manifest"));
    var rows = JSON.createArrayNode();
    var empty = CodelistV2Index.build(pins, rows);
    assertTrue(empty.pages().isEmpty());
    empty.verify(pins);
    for (int i=0; i<257; i++) {
      var row = (ObjectNode) expected.at("/pages/0/concepts/0").deepCopy();
      rows.add(row.put("iri",row.path("iri").asText() + (1000+i)));
    }
    var index = CodelistV2Index.build(pins,rows);
    var snapshot = JSON.createObjectNode().put("schemeIri",pins.schemeIri())
        .put("edition",pins.edition()).put("revisionId",pins.revisionId());
    snapshot.set("concepts",rows);
    assertTrue(hash(snapshot).equals(index.manifest().path("snapshotHash").textValue()));
    assertEquals(2,index.pages().size());
    assertEquals(1,index.pages().getLast().path("concepts").size());
    assertEquals(257,index.manifest().at("/anomalies/emptyIntervals").intValue());
    var manifest = index.manifest();
    manifest.withObject("/anomalies").put("emptyIntervals",0);
    manifest.remove("indexHash");
    manifest.put("indexHash",hash(manifest));
    assertThrows(IllegalArgumentException.class, () -> index.verify(pins));
    rows.add(rows.get(0));
    assertThrows(IllegalArgumentException.class, () -> CodelistV2Index.build(pins,rows));
  }
}

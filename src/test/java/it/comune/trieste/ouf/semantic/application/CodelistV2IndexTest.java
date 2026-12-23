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

  @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="ouf.test.mirror",matches=".+")
  void realGeneration() throws Exception {
    var runtime = Runtime.getRuntime();
    long start = System.nanoTime();
    var settings = RowModelMirror.settings(Path.of(System.getProperty("ouf.test.mirror")));
    var mirror = new OntopiaMirrorProvider(settings);
    var index = new RowModelIndex(mirror);
    var values = index.values();
    var projection = OntopiaValuesV2.read(mirror,values);
    long loaded = System.nanoTime(), bytes = 0, heap = 0, verify = 0;
    int count = 0, empty = 0, ready = 0, largest = 0;
    var sample = CodelistV2Index.Pins.from(fixture().path("manifest"));
    for (String scheme : values.schemes()) {
      var pins = new CodelistV2Index.Pins(sample.indexRef(),sample.revisionId(),"sha256:"+index.generation(),
          sample.publicationSetId(),scheme,values.edition(scheme,sample.edition()),sample.extractionProfileHash());
      var doc = CodelistV2Index.build(pins,projection.concepts(scheme,null));
      if (doc.pages().isEmpty()) { empty++; continue; }
      ready++;
      count += doc.manifest().path("conceptCount").intValue();
      largest = Math.max(largest,doc.pages().size());
      bytes += JSON.writeValueAsBytes(doc.manifest()).length;
      for (var page : doc.pages()) bytes += JSON.writeValueAsBytes(page).length;
      long before = System.nanoTime();
      doc.verify(pins);
      verify += System.nanoTime()-before;
      heap = Math.max(heap,runtime.totalMemory()-runtime.freeMemory());
    }
    System.out.printf(Locale.ROOT,"ready=%d empty=%d concepts=%d maxPages=%d loadMs=%d buildMs=%d "
        +"verifyMs=%d bytes=%d sampledHeapBytes=%d%n",ready,empty,count,largest,(loaded-start)/1000000,
        (System.nanoTime()-loaded-verify)/1000000,verify/1000000,bytes,heap);
    assertTrue(ready>0);
    assertEquals(values.schemes().size(),ready+empty);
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

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.CodelistDiscoveryTest.*;
import static org.junit.jupiter.api.Assertions.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CodelistValuesTest {
  private static RowModelIndex index(String extra) {
    return new RowModelIndex(RowModelMirror.synthetic(RDF + extra,"g")).forV2();
  }

  @Test void censusQuarantineAndSharedProjection() {
    var index = index("""
        :q a o:ObjectProperty ; r:domain :row ; r:range :range .
        :x a o:ObjectProperty ; r:domain :row ; r:range :other .
        :empty a s:ConceptScheme .
        :old a s:Concept ; s:inScheme :s ; o:deprecated true .
        :orphan a s:Concept ; s:notation "X-A" .
        :top a s:Concept ; s:topConceptOf :s .
        """);
    var values = index.values();
    assertEquals(List.of(NS+"empty", NS+"s"),values.schemes());
    var empty = values.scheme(NS+"empty");
    assertEquals(0,empty.manifest().conceptCount());
    assertTrue(empty.manifest().pages().isEmpty());
    assertEquals("IRI_DEPRECATED",values.quarantine().get(NS+"old"));
    assertEquals("MEMBERSHIP_MISSING",values.quarantine().get(NS+"orphan"));
    var direct = values.scheme(NS+"s");
    assertEquals(2,direct.manifest().conceptCount());
    assertSame(direct,index.builder(NS+"p",NS+"range",NS+"s",NS+"s").source());
    assertSame(direct,index.builder(NS+"q",NS+"range",NS+"s",NS+"s").source());
    assertEquals(List.of(),index.schemes(NS+"x"));
    assertEquals(1,index.schemes(NS+"p").size());
    assertThrows(UnsupportedOperationException.class, () -> direct.page(0).clear());
    assertThrows(UnsupportedOperationException.class, () -> direct.page(0).getFirst().notations().clear());
    assertSame(values,index.forV2().values());
  }

  @Test void isolateCyclesMissingParentsAndPropagateOnlyDependentDamage() {
    var index = index("""
        :item s:broader :a, :safe .
        :a a s:Concept ; s:inScheme :s ; s:broader :b .
        :b a s:Concept ; s:inScheme :s ; s:broader :a .
        :safe a s:Concept ; s:inScheme :s .
        :child1 a s:Concept, :child ; s:inScheme :s ; s:broader :item .
        :missingPath a s:Concept, :child ; s:inScheme :s ; s:broader :unknown .
        """);
    var scheme = index.values().scheme(NS+"s");
    assertEquals(List.of("ANCESTOR_CYCLE"),scheme.member(NS+"child1").issues());
    assertEquals(List.of("CONCEPT_UNRESOLVED"),scheme.member(NS+"missingPath").issues());
    assertEquals(List.of(),scheme.member(NS+"safe").issues());
    assertEquals(Set.of(NS+"item", NS+"child1"),index.vocabulary(NS+"p",NS+"range",NS+"s",NS+"safe").keySet());
    assertTrue(index.vocabulary(NS+"p",NS+"range",NS+"s",NS+"a").isEmpty());
    assertEquals(3,index.builder(NS+"p",NS+"range",NS+"s",NS+"s").size());
  }

  @Test void orderedPagesAndReconstructionRejectTampering() {
    var sample = index("").values().scheme(NS+"s").member(NS+"item");
    var members = new ArrayList<CodelistValues.Member>();
    for (int i=0;i<257;i++) members.add(new CodelistValues.Member(NS+"i%03d".formatted(i),
        sample.types(),sample.notations(),sample.labels(),List.of(),List.of(),List.of()));
    var direct = CodelistIndexStore.direct(NS+"s",members);
    var pins = direct.manifest().pages();
    assertEquals(List.of(256,1),pins.stream().map(p -> p.count()).toList());
    var pages = List.of(direct.page(0), direct.page(1));
    direct.verify(pages);
    assertThrows(IllegalArgumentException.class, () -> direct.verify(List.of(pages.getFirst())));
    assertThrows(IllegalArgumentException.class, () -> direct.verify(List.of(pages.getFirst(),List.of(sample))));
    assertThrows(IllegalArgumentException.class, () -> CodelistIndexStore.direct(NS+"s",members.reversed()));
    assertNotEquals(direct.hash(),CodelistIndexStore.direct(NS+"other",members).hash());
  }

  @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="ouf.test.mirror",matches=".+")
  void realMirror() throws Exception {
    var runtime = Runtime.getRuntime();
    var start = System.nanoTime();
    var mirror = new OntopiaMirrorProvider(RowModelMirror.settings(java.nio.file.Path.of(System.getProperty("ouf.test.mirror"))));
    var index = new RowModelIndex(mirror).forV2();
    System.gc();
    long baseline = runtime.totalMemory()-runtime.freeMemory(), loaded = System.nanoTime();
    var values = index.values();
    long bytes = 0;
    int populated = 0, count = 0, maxPages = 0, degraded = 0;
    for (var iri : values.schemes()) {
      var direct = values.scheme(iri);
      var manifest = direct.manifest();
      if (manifest.conceptCount()>0) populated++;
      if (manifest.hierarchyAffected()>0) degraded++;
      count += manifest.conceptCount();
      maxPages = Math.max(maxPages,manifest.pages().size());
      bytes += direct.bytes();
    }
    long built = System.nanoTime();
    System.gc();
    long heap = runtime.totalMemory()-runtime.freeMemory();
    System.out.printf(Locale.ROOT,"schemas=%d populated=%d degraded=%d members=%d quarantine=%d pagesMax=%d "
        +"loadMs=%d indexMs=%d bytes=%d heap=%d heapDelta=%d%n",values.schemes().size(),populated,degraded,
        count,values.quarantine().size(),maxPages,(loaded-start)/1000000,(built-loaded)/1000000,bytes,heap,heap-baseline);
    assertEquals(45,values.schemes().size());
    assertEquals(42,populated);
    assertEquals(42407,count);
    assertEquals(20,values.quarantine().size());
    assertEquals(140,maxPages);
    assertEquals(3,degraded);
    assertEquals(17,Collections.frequency(values.quarantine().values(),"IRI_DEPRECATED"));
    String property = "https://w3id.org/italia/onto/CLV/hasCity";
    String cities = "https://w3id.org/italia/controlled-vocabulary/territorial-classifications/cities";
    var pair = index.schemes(property).stream().filter(p -> p.schemeIri().equals(cities)).findFirst().orElseThrow();
    var builder = index.builder(property,pair.rangeIri(),cities,cities);
    assertEquals(35708,builder.size());
    assertSame(values.scheme(cities),builder.source());
    assertEquals(1155,builder.source().manifest().hierarchyAffected());
    assertEquals(1155,builder.source().members().stream()
        .filter(m -> m.issues().contains("CONCEPT_UNRESOLVED")).count());
    assertEquals(11,builder.source().notation("015146").size());
    assertEquals(11,builder.source().label("MILANO").size());
    java.lang.ref.Reference.reachabilityFence(index);
  }
}

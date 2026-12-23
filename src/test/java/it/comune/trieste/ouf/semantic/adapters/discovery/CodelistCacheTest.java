package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.junit.jupiter.api.Assertions.*;

import it.comune.trieste.ouf.semantic.application.CodelistIndexStore;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CodelistCacheTest {
  @Test void reuseByHashAndEvictByPayloadBytes() {
    var a = CodelistIndexStore.direct("urn:a",List.of());
    var b = CodelistIndexStore.direct("urn:b",List.of());
    var c = CodelistIndexStore.direct("urn:c",List.of());
    var cache = new CodelistValues.Cache(a.bytes()+b.bytes());
    cache.admit(a);
    cache.admit(b);
    assertSame(a,cache.admit(CodelistIndexStore.direct("urn:a",List.of())));
    cache.admit(c);
    assertNull(cache.get(b.hash()));
    var huge = CodelistIndexStore.direct("urn:"+"x".repeat(1000),List.of());
    assertSame(huge,cache.admit(huge));
    assertNull(cache.get(huge.hash()));
    assertSame(a,cache.get(a.hash()));
    assertSame(c,cache.get(c.hash()));
  }

  @Test void concurrentViewsReadLinkedEvidenceOnceAndKeepItOutsideV1() throws Exception {
    var mirror = RowModelMirror.synthetic("""
        @prefix : <urn:fixture:> . @prefix s: <urn:ns:skos:> .
        @prefix r: <urn:ns:rdfs:> . @prefix o: <urn:ns:owl:> .
        :p a o:ObjectProperty ; r:range s:Concept ; r:domain :class .
        :scheme a s:ConceptScheme .
        :item a s:Concept ; s:inScheme :scheme ; s:notation "002" .
        ""","g");
    var calls = new AtomicInteger();
    var facts = new ArrayList<CodelistValues.LinkedFact>();
    facts.add(new CodelistValues.LinkedFact("urn:linked","urn:predicate","01","it",null));
    var base = new RowModelIndex(mirror,(iri,rdf) -> {
      calls.incrementAndGet();
      return facts;
    });
    String scheme = "urn:fixture:scheme";
    try (var pool = Executors.newFixedThreadPool(4)) {
      var jobs = new ArrayList<Future<CodelistIndexStore.Direct>>();
      for (int i=0;i<16;i++) jobs.add(pool.submit(() -> base.forV2().values().scheme(scheme)));
      var first = jobs.getFirst().get();
      for (var job : jobs) assertSame(first,job.get());
      assertEquals(1,calls.get());
      facts.clear();
      assertEquals(1,first.members().getFirst().linked().size());
      var plain = new RowModelIndex(mirror).forV2();
      assertNotEquals(first.hash(),plain.values().scheme(scheme).hash());
      String range = org.apache.jena.vocabulary.SKOS.Concept.getURI();
      assertEquals(plain.builder("urn:fixture:p",range,scheme,scheme).page(0,1,null,null,null),
          base.forV2().builder("urn:fixture:p",range,scheme,scheme).page(0,1,null,null,null));
    }
  }
}

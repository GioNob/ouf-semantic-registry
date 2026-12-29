package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static it.comune.trieste.ouf.semantic.application.ColumnMeaning.*;
import java.util.*;
import java.nio.file.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import org.junit.jupiter.api.Test;

class ColumnMeaningTest {
  private static final String A = OntopiaReleaseTest.A, B = OntopiaReleaseTest.B;
  static final String GRAPH = OntopiaReleaseTest.TTL + """
      @prefix l: <https://w3id.org/italia/onto/l0/> .
      @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
      l: a owl:Ontology ; dct:publisher <https://example.test/owner> .
      l:name a owl:DatatypeProperty ; rdfs:isDefinedBy l: ; rdfs:domain owl:Thing ; rdfs:range rdfs:Literal .
      l:identifier a owl:DatatypeProperty ; rdfs:isDefinedBy l: .
      m:Rotore a owl:Class ; rdfs:isDefinedBy m: ; rdfs:subClassOf m:Opera .
      m:Luna a owl:Class ; rdfs:isDefinedBy m: .
      m:rotore a owl:ObjectProperty ; rdfs:isDefinedBy m: ; rdfs:domain x:Occultazione ; rdfs:range m:Rotore .
      m:luna a owl:ObjectProperty ; rdfs:isDefinedBy m: ; rdfs:domain x:Occultazione, owl:Thing ; rdfs:range m:Luna .
      m:orbita a owl:ObjectProperty ; rdfs:isDefinedBy m: ; rdfs:domain m:Rotore ; rdfs:range m:Luna .
      m:ritorno a owl:ObjectProperty ; rdfs:isDefinedBy m: ; rdfs:domain m:Luna ; rdfs:range x:Occultazione .
      m:latitudine a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:domain m:Luna ; rdfs:range xsd:integer .
      m:temperatura a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:domain m:Opera ; rdfs:range xsd:int .
      m:giornata a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:domain m:Opera ; rdfs:range xsd:date .
      m:duplice a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:domain m:Opera ; rdfs:range xsd:integer, xsd:date .
      m:contrasto a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:domain m:Opera ; rdfs:range xsd:string, xsd:integer .
      m:buio a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:domain m:Opera ; rdfs:range m:Ignoto .
      m:chiave a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:subPropertyOf l:identifier ;
        rdfs:domain [ owl:intersectionOf (m:Opera m:Rotore) ] ; rdfs:range xsd:string .
      m:tinta a owl:DatatypeProperty ; rdfs:isDefinedBy m: ;
        rdfs:domain [ owl:unionOf (m:Rotore m:Opera) ] ; rdfs:range xsd:string .
      m:ignota a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:domain [ owl:complementOf m:Luna ] .
      m:persa a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:subPropertyOf m:Assente .
      m:ereditata a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:subPropertyOf m:temperatura .
      """;

  private static ColumnIndex index;
  private static Map<String,OntopiaRelease.Item> plan;
  private static Map<String,ColumnIndex.Term> terms;

  @org.junit.jupiter.api.BeforeAll static void build(@org.junit.jupiter.api.io.TempDir Path temp) throws Exception {
    var provider = RowModelMirror.load(temp.resolve("graph"),GRAPH);
    plan = OntopiaRelease.prepare(provider,true);
    terms = ColumnMeasureTest.project(plan);
    index = new ColumnIndex(terms,ColumnMeasureTest.GENERICS);
    var legacy=OntopiaRelease.prepare(provider);
    assertThat(OntopiaPublication.payload(OntopiaRelease.prepare(provider,false)))
        .isEqualTo(OntopiaPublication.payload(legacy));
    assertThat(OntopiaPublication.identity("digest","scope",false)).isEqualTo("digest\nscope");
    assertThat(legacy.get(ColumnMeasureTest.GENERICS.identifier()).reason())
        .isEqualTo("DOMAIN_MISSING");
  }

  private static Request query(String root,Intent intent) {
    return new Request(ColumnMeasureTest.SET,root,3,5,List.of(intent));
  }

  private static Result find(String root,String title) {
    return index.search(query(root,ColumnMeasureTest.intent(title))).results().getFirst();
  }

  @Test void admissionRequiresACompleteProof() {
    assertThat(plan.get(B+"ignota").reason()).isEqualTo("DOMAIN_EXPRESSION_UNRESOLVED");
    assertThat(plan.get(B+"persa").reason()).isEqualTo("DOMAIN_EXPRESSION_UNRESOLVED");
    assertThat(plan.get(B+"ereditata").domain().named()).containsExactly(B+"Opera");
    assertThat(plan.get(ColumnMeasureTest.GENERICS.identifier()).derivation().get("domain"))
        .containsExactly("DOMAIN_UNRESTRICTED");
    assertThat(terms).containsKeys(ColumnMeasureTest.GENERICS.identifier(),ColumnMeasureTest.GENERICS.name());
    assertThat(find(B+"Opera","chiave").hits()).extracting(Hit::semanticId).doesNotContain(B+"chiave");
    assertThat(find(B+"Rotore","chiave").hits()).extracting(Hit::semanticId).contains(B+"chiave");
    assertThat(find(B+"Opera","tinta").hits()).extracting(Hit::semanticId).contains(B+"tinta");
    assertThat(find(B+"Rotore","temperatura").hits()).extracting(Hit::semanticId).contains(B+"temperatura");
  }

  @Test void multiplePathsRemainDistinctAndUncertainShapeDoesNotFilter() {
    var r=find(A+"Occultazione","luna latitudine");
    assertThat(r.hits()).extracting(Hit::path).contains(
        List.of(B+"luna",B+"latitudine"),List.of(B+"rotore",B+"orbita",B+"latitudine"));
    var uncertain=find(B+"Opera","contrasto");
    assertThat(uncertain.hits().getFirst().reasons()).doesNotContain("TYPE_COMPATIBLE");
    var outside=new Intent("i","temperatura",List.of("it"),TableDiscovery.DataType.STRING,Shape.INTEGER,true,"INTEGER_V1");
    assertThat(index.search(query(B+"Opera",outside)).results().getFirst().hits()).isEmpty();
  }

  @Test void nonMinimalPathsIntermediateLabelsCyclesAndLimits() {
    var result = find(A+"Occultazione","rotore orbita latitudine");
    assertThat(result.hits().getFirst().path()).containsExactly(B+"rotore",B+"orbita",B+"latitudine");
    assertThat(result.hits().getFirst().reasons()).contains("LINK_LABEL","CLASS_LABEL","PROPERTY_LABEL");
    // The way back to the class it left is no destination.
    var cycle = find(A+"Occultazione","luna ritorno name");
    assertThat(cycle.hits()).noneMatch(h -> h.path().containsAll(List.of(B+"luna",B+"ritorno")));
    assertThat(find(A+"Occultazione","luna name").hits()).anyMatch(h -> h.path().contains(B+"luna"));
    assertThat(find(A+"Occultazione","zzzzzzz").state()).isEqualTo("NONE");
    var req = query(A+"Occultazione",ColumnMeasureTest.intent("luna latitudine"));
    var cut = ColumnRanking.search(index,req,1).results().getFirst();
    assertThat(cut.state()).isEqualTo("INCOMPLETE");
    assertThat(cut.complete()).isFalse();
    var restricted = new HashMap<>(terms);
    restricted.remove(B+"rotore");
    var other = new ColumnIndex(restricted,ColumnMeasureTest.GENERICS);
    assertThat(other.search(query(A+"Occultazione",ColumnMeasureTest.intent("rotore orbita latitudine")))
        .results().getFirst().hits()).noneMatch(h -> h.path().contains(B+"rotore"));
    assertThatThrownBy(() -> other.search(query(B+"Missing",ColumnMeasureTest.intent("name"))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test void independentReadersConjunctionAndUnknown() {
    for (String title : List.of("temperatura","giornata","duplice","contrasto","buio")) {
      var intent = new Intent("i",title,List.of("it"),TableDiscovery.DataType.STRING,Shape.INTEGER,false,"INTEGER_V1");
      var hits = index.search(query(B+"Opera",intent)).results().getFirst().hits();
      switch (title) {
        case "temperatura" -> assertThat(hits.getFirst().reader()).isEqualTo("INTEGER_V1");
        case "buio" -> assertThat(hits.getFirst().reasons()).doesNotContain("TYPE_COMPATIBLE");
        default -> assertThat(hits).isEmpty();
      }
    }
    var date = new Intent("i","giornata",List.of("it"),TableDiscovery.DataType.STRING,Shape.DATE,false,"DATE_ISO_V1");
    assertThat(index.search(query(B+"Opera",date)).results().getFirst().hits().getFirst().reader()).isEqualTo("DATE_ISO_V1");
    assertThat(find(B+"Opera","giornata").hits().getFirst().reader()).isEqualTo("IDENTITY");
    var code = new Intent("i","temperatura",List.of("it"),TableDiscovery.DataType.STRING,Shape.CODE,false,null);
    assertThat(index.search(query(B+"Opera",code)).results().getFirst().hits()).isEmpty();
    assertThat(find(B+"Opera","temperat").hits().getFirst().reasons()).contains("ABBREVIATION");
  }
  @Test void labelsFitOneLine(@org.junit.jupiter.api.io.TempDir Path temp) throws Exception {
    // Published labels may span lines. The caller refuses the whole batch on a control character.
    var provider = RowModelMirror.load(temp.resolve("labels"),GRAPH
        +"m:tinta rdfs:label \"Tinta\\n\\t della\\r\\nsuperficie \"@it .\n");
    var search = new ColumnIndex(ColumnMeasureTest.project(OntopiaRelease.prepare(provider,true)),ColumnMeasureTest.GENERICS)
        .search(query(B+"Opera",ColumnMeasureTest.intent("tinta superficie")));
    assertThat(search.results().getFirst().hits()).filteredOn(h -> h.semanticId().equals(B+"tinta"))
        .extracting(Hit::label).containsExactly("Tinta della superficie");
  }

  @Test void homonymsFivePlusOnePathsAndDeterministicTies() {
    var many = new HashMap<>(terms);
    String root=A+"Occultazione";
    var source=terms.get(B+"luna");
    for (int i=6;i>=0;i--) {
      String iri=B+"edge"+i;
      many.put(iri,new ColumnIndex.Term(iri,UUID.randomUUID(),"1",source.kind(),B,source.labels(),
          source.forms(),Set.of(),source.domains(),source.ranges(),false,
          new ColumnIndex.Meaning(source.meaning().names(),"altra "+i,0)));
    }
    var graph=new ColumnIndex(many,ColumnMeasureTest.GENERICS);
    var request=new Request(ColumnMeasureTest.SET,root,1,5,List.of(ColumnMeasureTest.intent("luna latitudine")));
    var result=graph.search(request).results().getFirst();
    assertThat(result.hasMore()).isTrue();
    assertThat(result.complete()).isTrue();
    assertThat(result.hits()).hasSize(5);
    assertThat(result.hits()).extracting(Hit::revisionId).containsOnly(terms.get(B+"latitudine").revision());
    assertThat(result.hits()).extracting(h -> h.path().getFirst()).containsExactly(
        B+"edge0",B+"edge1",B+"edge2",B+"edge3",B+"edge4");
    assertThat(graph.search(request)).isEqualTo(graph.search(request));
    var other=new Request(request.publicationSetId(),root,1,1,request.intents());
    // Alone, it needs nothing to be told apart.
    assertThat(graph.search(other).results().getFirst().hits()).singleElement()
        .isEqualTo(new Hit(result.hits().getFirst().semanticId(),"1.0.0",result.hits().getFirst().revisionId(),
            result.hits().getFirst().path(),"luna → latitudine",result.hits().getFirst().score(),
            result.hits().getFirst().reasons(),"IDENTITY"));
    assertThat(result.hits()).extracting(Hit::label).doesNotHaveDuplicates().allMatch(l -> l.startsWith("luna → latitudine (…"));
  }

  @Test void directLexicalMatchCannotBypassGenericPenalty() {
    var base=find(B+"Opera","identifier");
    var own=find(B+"Rotore","identifier");
    var id=ColumnMeasureTest.GENERICS.identifier();
    assertThat(base.hits()).anyMatch(h -> h.semanticId().equals(id) && h.score()==9800);
    assertThat(own.hits()).anyMatch(h -> h.semanticId().equals(id) && h.score()==8000);
  }

  // Invented words. "kilu" is the code by family, "zorba" stands beside it without any family.
  private static List<String> searchInvented(java.util.function.Consumer<Map<String,ColumnIndex.Term>> change) {
    var g=ColumnMeasureTest.GENERICS;
    var words=new TreeMap<String,ColumnIndex.Term>();
    String string="http://www.w3.org/2001/XMLSchema#string", x="https://example.test/x/", y="https://example.test/y/";
    invent(words,g.name(),"nome",List.of(),null,string);
    invent(words,g.identifier(),"identificativo",List.of(),null,string);
    for (String subject : List.of(x+"Brina",x+"Falena",y+"Quarzo"))
      invent(words,subject+"Kilu","kilu "+subject.substring(subject.lastIndexOf('/')+1),List.of(g.identifier()),subject,string);
    for (String subject : List.of("Ortica","Bufera","Meteora")) {
      invent(words,x+subject,subject,List.of(),null,null);
      invent(words,x+subject+"Kilu","kilu "+subject,List.of(),x+subject,string);
      invent(words,x+subject+"Zorba","zorba "+subject,List.of(),x+subject,string);
    }
    invent(words,x+"Vela","vela",List.of(),null,null);
    change.accept(words);
    var request=new Request(ColumnMeasureTest.SET,x+"Vela",1,5,List.of(ColumnMeasureTest.intent("zorba")));
    return new ColumnIndex(words,g).search(request).results().getFirst().hits().stream().map(Hit::semanticId).toList();
  }

  private static void invent(Map<String,ColumnIndex.Term> terms,String iri,String label,List<String> parents,
                             String domain,String range) {
    int cut=iri.lastIndexOf('/')+1;
    terms.put(iri,new ColumnIndex.Term(iri,UUID.randomUUID(),"1",range==null ? ColumnIndex.Kind.CLASS : ColumnIndex.Kind.LITERAL,
        iri.substring(0,cut),Map.of("",label),ColumnLexicon.Forms.of(Map.of("it",List.of(label)),iri.substring(cut)),
        Set.copyOf(parents),range==null ? List.of() : List.of(Set.of(domain==null ? "http://www.w3.org/2002/07/owl#Thing" : domain)),
        range==null ? List.of() : List.of(Set.of(range)),false,new ColumnIndex.Meaning(Set.of(label),"",0)));
  }

  @Test void theOnlyTextBesideTheCodeTeachesTheWordForName() {
    String x="https://example.test/x/", string="http://www.w3.org/2001/XMLSchema#string";
    assertThat(searchInvented(words -> {})).containsExactly(ColumnMeasureTest.GENERICS.name());
    // Two classes are not enough, nor is a class without its code.
    assertThat(searchInvented(words -> words.remove(x+"BuferaZorba"))).isEmpty();
    assertThat(searchInvented(words -> words.remove(x+"BuferaKilu"))).isEmpty();
    // With another text on the same class nothing tells which one is the name.
    assertThat(searchInvented(words -> invent(words,x+"BuferaTundra","tundra Bufera",List.of(),x+"Bufera",string))).isEmpty();
    // A number is not a name. A declared family counts more than the position.
    assertThat(searchInvented(words -> invent(words,x+"BuferaZorba","zorba Bufera",List.of(),x+"Bufera",
        "http://www.w3.org/2001/XMLSchema#integer"))).isEmpty();
    assertThat(searchInvented(words -> {
      invent(words,x+"note","note",List.of(),null,string);
      for (String subject : List.of("Ortica","Bufera","Meteora"))
        invent(words,x+subject+"Zorba","zorba "+subject,List.of(x+"note"),x+subject,string);
    })).isEmpty();
  }

  @Test void coldIndexCoalescesAndRechecksAuthorizationAndPublication() throws Exception {
    var catalog=org.mockito.Mockito.mock(RowModelCatalog.class);
    var set=ColumnMeasureTest.SET;
    var pins=new RowModelCatalog.Pins(1,"hash","mirror");
    var view=new RowModelCatalog.View(new RowModelCatalog.Catalog("v1",set,"hash"),"g");
    var release=new RowModelCatalog.Release(pins,view,new byte[0],null);
    org.mockito.Mockito.when(catalog.live()).thenReturn(true);
    org.mockito.Mockito.when(catalog.snapshot()).thenReturn(release);
    var query=query(B+"Opera",ColumnMeasureTest.intent("identifier"));
    var id=ColumnMeasureTest.GENERICS.identifier();
    var gate=new java.util.concurrent.CountDownLatch(1);
    var builds=new java.util.concurrent.atomic.AtomicInteger();
    try (var service=new ColumnSearch(null,RowModelJson.JSON,Optional.of(catalog),
        ColumnMeasureTest.GENERICS.name(),id,false) {
      @Override Key key(UUID pin,java.util.function.Predicate<UUID> visible) {
        var revisions=new HashMap<String,UUID>();
        terms.forEach((iri,term) -> { if (visible.test(term.revision())) revisions.put(iri,term.revision()); });
        return new Key(pin,"g",Map.copyOf(revisions));
      }
      @Override ColumnIndex load(Key key) {
        builds.incrementAndGet();
        try { gate.await(5,java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException stopped) { throw new IllegalStateException(); }
        var copy=new HashMap<>(terms);
        copy.keySet().retainAll(key.revisions().keySet());
        return new ColumnIndex(copy,ColumnMeasureTest.GENERICS);
      }
    }) {
      for (int i=0;i<10;i++) assertThatThrownBy(() -> service.search(query,rev -> true))
          .isInstanceOf(RowModelCatalog.Temporary.class);
      gate.countDown();
      assertThat(ready(service,query,rev -> true).hits()).extracting(Hit::semanticId).contains(id);
      assertThat(builds.get()).isOne();
      assertThat(ready(service,query,rev -> !terms.get(id).revision().equals(rev)).hits())
          .extracting(Hit::semanticId).doesNotContain(id);
      assertThat(builds.get()).isEqualTo(2);
      var changed=new RowModelCatalog.View(new RowModelCatalog.Catalog("v2",UUID.randomUUID(),"new"),"g");
      org.mockito.Mockito.when(catalog.snapshot()).thenReturn(release,
          new RowModelCatalog.Release(pins,changed,new byte[0],null));
      assertThatThrownBy(() -> service.search(query,rev -> true)).isInstanceOf(RowModelRemote.Stale.class);
    }
  }

  @Test void transientBuildRecoversWithoutASecondLaunchOrHoldingTheCaller() throws Exception {
    var catalog=org.mockito.Mockito.mock(RowModelCatalog.class);
    var set=ColumnMeasureTest.SET;
    var pins=new RowModelCatalog.Pins(1,"hash","mirror");
    var view=new RowModelCatalog.View(new RowModelCatalog.Catalog("v1",set,"hash"),"g");
    org.mockito.Mockito.when(catalog.live()).thenReturn(true);
    org.mockito.Mockito.when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(pins,view,new byte[0],null));
    var builds=new java.util.concurrent.atomic.AtomicInteger();
    var resumed=new java.util.concurrent.CountDownLatch(1);
    var key=new ColumnSearch.Key(set,"g",Map.of());
    try (var service=new ColumnSearch(null,RowModelJson.JSON,Optional.of(catalog),
        ColumnMeasureTest.GENERICS.name(),ColumnMeasureTest.GENERICS.identifier(),false) {
      @Override ColumnIndex load(Key scope) {
        if (builds.incrementAndGet()==1) throw new org.springframework.dao.QueryTimeoutException("pause");
        resumed.countDown();
        return index;
      }
    }) {
      assertThatThrownBy(() -> service.acquire(key)).isInstanceOfSatisfying(RowModelCatalog.Temporary.class,
          wait -> assertThat(wait.retrySeconds()).isGreaterThanOrEqualTo(5));
      assertThat(resumed.await(15,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      for (int i=0;i<100;i++) {
        try {
          assertThat(service.acquire(key)).isSameAs(index);
          assertThat(builds.get()).isEqualTo(2);
          return;
        } catch (RowModelCatalog.Temporary building) { Thread.sleep(10); }
      }
      fail("index did not recover");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.MethodSource("interruptions")
  void everyInterruptedBuildRecoversAlone(Throwable cause) throws Exception {
    var builds=new java.util.concurrent.atomic.AtomicInteger();
    try (var service=new ColumnSearch(null,RowModelJson.JSON,Optional.of(liveCatalog()),
        ColumnMeasureTest.GENERICS.name(),ColumnMeasureTest.GENERICS.identifier(),false) {
      @Override ColumnIndex load(Key scope) {
        if (builds.incrementAndGet()==1) {
          if (cause instanceof Error error) throw error;
          throw (RuntimeException)cause;
        }
        return index;
      }
    }) {
      var key=new ColumnSearch.Key(ColumnMeasureTest.SET,"g",Map.of());
      long limit=System.nanoTime()+15_000_000_000L;
      while (System.nanoTime()<limit) {
        try {
          assertThat(service.acquire(key)).isSameAs(index);
          assertThat(builds.get()).isEqualTo(2);
          return;
        } catch (RowModelCatalog.Temporary building) { Thread.sleep(20); }
      }
      fail("index did not recover, builds="+builds.get());
    }
  }

  @Test void manyFailingProjectionsShareTheSamePace() throws Exception {
    var builds=new java.util.concurrent.atomic.AtomicInteger();
    try (var service=new ColumnSearch(null,RowModelJson.JSON,Optional.of(liveCatalog()),
        ColumnMeasureTest.GENERICS.name(),ColumnMeasureTest.GENERICS.identifier(),false) {
      @Override ColumnIndex load(Key scope) {
        builds.incrementAndGet();
        throw new IllegalStateException("SEM_BATCH_CATALOG_INVALID");
      }
    }) {
      var keys=new ArrayList<ColumnSearch.Key>();
      for (int i=0;i<12;i++) keys.add(new ColumnSearch.Key(ColumnMeasureTest.SET,"g",Map.of("urn:test:"+i,new UUID(0,i))));
      for (var key : keys.subList(0,4)) assertThatThrownBy(() -> service.acquire(key))
          .isInstanceOf(RowModelCatalog.Temporary.class);
      for (int i=0;i<200 && builds.get()<4;i++) Thread.sleep(10);
      Thread.sleep(200);
      for (int round=0;round<5;round++) for (var key : keys) assertThatThrownBy(() -> service.acquire(key))
          .isInstanceOf(RowModelCatalog.Temporary.class);
      Thread.sleep(500);
      assertThat(builds.get()).isEqualTo(4);
      // The second failure of the same slots lengthens the wait.
      for (int i=0;i<800 && builds.get()<8;i++) Thread.sleep(10);
      Thread.sleep(200);
      assertThat(builds.get()).isEqualTo(8);
      for (var key : keys) assertThatThrownBy(() -> service.acquire(key))
          .isInstanceOfSatisfying(RowModelCatalog.Temporary.class,
              wait -> assertThat(wait.retrySeconds()).isBetween(10L,20L));
    }
  }

  static java.util.stream.Stream<Throwable> interruptions() {
    // The last one also breaks its own handling, before the next attempt is recorded.
    var twice=new RowModelCatalog.Temporary() {
      private boolean thrown;
      @Override public long retrySeconds() {
        if (thrown) return super.retrySeconds();
        thrown=true;
        throw new OutOfMemoryError("synthetic");
      }
    };
    return java.util.stream.Stream.of(
        new org.springframework.jdbc.CannotGetJdbcConnectionException("synthetic",
            new java.sql.SQLException("synthetic","28P01")),
        new org.springframework.jdbc.UncategorizedSQLException("synthetic",null,
            new java.sql.SQLException("synthetic","57014")),
        new IllegalStateException("SEM_BATCH_CATALOG_INVALID"),
        new OutOfMemoryError("synthetic"),twice);
  }

  private static RowModelCatalog liveCatalog() {
    var catalog=org.mockito.Mockito.mock(RowModelCatalog.class);
    var pins=new RowModelCatalog.Pins(1,"hash","mirror");
    var view=new RowModelCatalog.View(new RowModelCatalog.Catalog("v1",ColumnMeasureTest.SET,"hash"),"g");
    org.mockito.Mockito.when(catalog.live()).thenReturn(true);
    org.mockito.Mockito.when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(pins,view,new byte[0],null));
    return catalog;
  }

  private static Result ready(ColumnSearch service,Request query,java.util.function.Predicate<UUID> visible)
      throws Exception {
    for (int i=0;i<500;i++) {
      try { return service.search(query,visible).results().getFirst(); }
      catch (RowModelCatalog.Temporary building) { Thread.sleep(10); }
    }
    throw new AssertionError("index not available");
  }

  @Test void shortestDomainAndConjunction() {
    var distances = Map.of("a", 0, "b", 1, "c", 2);
    assertThat(ColumnIndex.distance(List.of(Set.of("b","a"),Set.of("c")), distances)).isZero();
    assertThat(ColumnIndex.distance(List.of(Set.of("a"),Set.of("d")), distances)).isNegative();
  }

  @Test void closedSummaryCountsAndReaderShapes() throws Exception {
    var json=RowModelJson.JSON;
    var args=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(getClass().getResourceAsStream("/column-request.json"));
    var request=parse(args);
    assertThat(request.intents()).extracting(Intent::shape).containsExactly(Shape.TEXT,Shape.UNCERTAIN);
    for (String pointer : List.of("", "/intents/0","/intents/0/summary","/intents/0/summary/readers",
        "/intents/0/summary/readers/INTEGER_V1","/intents/0/summary/readers/DATE_ISO_V1")) {
      var wrong=args.deepCopy();
      ((com.fasterxml.jackson.databind.node.ObjectNode)wrong.at(pointer)).put("sample",0);
      assertThatThrownBy(() -> parse(wrong)).isInstanceOf(IllegalArgumentException.class);
    }
    for (String key : List.of("rowClassRef","rowCount","publicationSetId","limitPerIntent","maxDepth","intents")) {
      var wrong=args.deepCopy().putNull(key);
      assertThatThrownBy(() -> parse(wrong)).isInstanceOf(IllegalArgumentException.class);
    }
    var summary=(com.fasterxml.jackson.databind.node.ObjectNode)args.at("/intents/0/summary");
    var integers=(com.fasterxml.jackson.databind.node.ObjectNode)summary.at("/readers/INTEGER_V1");
    // A single number among the words, and the values have no clear shape.
    integers.put("validCount",1).put("invalidCount",99);
    assertThat(parse(args).intents().getFirst().shape()).isEqualTo(Shape.UNCERTAIN);
    integers.put("validCount",100);
    assertThatThrownBy(() -> parse(args)).isInstanceOf(IllegalArgumentException.class);
    integers.put("invalidCount",0);
    assertThat(parse(args).intents().getFirst().shape()).isEqualTo(Shape.INTEGER);
    integers.put("leadingZeroCount",1);
    assertThat(parse(args).intents().getFirst().shape()).isEqualTo(Shape.CODE);
    integers.put("leadingZeroCount",101);
    assertThatThrownBy(() -> parse(args)).isInstanceOf(IllegalArgumentException.class);
    summary.remove("readers");
    summary.put("distinctCount",101);
    assertThatThrownBy(() -> parse(args)).isInstanceOf(IllegalArgumentException.class);
    summary.put("distinctCount",0);
    args.put("rowCount",9007199254740992L);
    assertThatThrownBy(() -> parse(args)).isInstanceOf(IllegalArgumentException.class);
    args.put("rowCount",100).put("limitPerIntent",6);
    assertThatThrownBy(() -> parse(args)).isInstanceOf(IllegalArgumentException.class);
    args.put("limitPerIntent",5).withArray("intents").add(args.at("/intents/0").deepCopy());
    assertThatThrownBy(() -> parse(args)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void reservedColumnsKeepTheOrderAndRejectMixedEvidence() throws Exception {
    var args=(com.fasterxml.jackson.databind.node.ObjectNode)RowModelJson.JSON.readTree(
        getClass().getResourceAsStream("/column-request.json"));
    args.put("rowClassRef",B+"Opera");
    args.withArray("intents").remove(1);
    var item=(com.fasterxml.jackson.databind.node.ObjectNode)args.at("/intents/0");
    var summary=(com.fasterxml.jackson.databind.node.ObjectNode)item.get("summary");
    for (String title : List.of("temperatura","giornata","tinta","ereditata","chiave")) {
      args.put("rowClassRef",B+(title.equals("chiave") ? "Rotore" : "Opera"));
      item.put("intent",title);
      var cells=Collections.nCopies(100,switch(title) {
        case "giornata" -> "2024-02-29";
        case "tinta" -> "verde";
        case "chiave" -> "007";
        default -> "42";
      });
      var proof=CsvReaderProofs.sealed(CsvReaderProofs.PROOFS_V1,"profile",0,cells);
      proof.remove(List.of("ordinal","columnHash","nullCount"));
      summary.set("readers",proof);
      var before=index.search(parse(args)).results().getFirst().hits();
      assertThat(before).as(title).extracting(Hit::semanticId).startsWith(B+title);
      var reduced=args.deepCopy();
      reduced.remove("rowCount");
      var s=(com.fasterxml.jackson.databind.node.ObjectNode)reduced.at("/intents/0/summary");
      s.remove(List.of("nullCount","distinctCount"));
      var reader=s.putObject("readers");
      if (title.equals("tinta") || title.equals("chiave")) reader.put("reader","IDENTITY");
      else reader.put("reader",title.equals("giornata") ? "DATE_ISO_V1" : "INTEGER_V1").put("partial",false);
      var after=index.search(parse(reduced)).results().getFirst().hits();
      assertThat(after).as(title).extracting(Hit::path).containsExactlyElementsOf(before.stream().map(Hit::path).toList());
      for (var field : List.of("nullCount","distinctCount","fileHash","sample")) {
        s.putNull(field);
        assertThatThrownBy(() -> parse(reduced)).isInstanceOf(IllegalArgumentException.class);
        s.remove(field);
      }
      reader.put("validCount",0);
      assertThatThrownBy(() -> parse(reduced)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test void isolatedLexicon() throws Exception {
    try (var files = Files.list(Path.of("src/main/java/it/comune/trieste/ouf/semantic/application"))) {
      for (var file : files.filter(p -> p.getFileName().toString().startsWith("Column")).toList())
        assertThat(Files.readString(file)).doesNotContain("ItalianDiscoveryText", "SM/URL", "w3id.org");
    }
  }
}

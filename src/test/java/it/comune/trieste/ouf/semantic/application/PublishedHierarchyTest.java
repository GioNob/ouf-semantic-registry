package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.PublishedBatchSearch.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.apache.jena.vocabulary.OWL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

class PublishedHierarchyTest {
  static final String NS = "https://w3id.org/italia/onto/Orbite/";
  static final String THING = OWL.Thing.getURI();
  static final String HASH = "a".repeat(64);
  static final ObjectMapper JSON = new ObjectMapper();
  static final String TREE = LiveCatalogTest.TURTLE + """
      x:Child a owl:Class ; rdfs:subClassOf x:Parent, x:Absent .
      x:Parent a owl:Class ; rdfs:subClassOf x:Root .
      x:Root a owl:Class ; rdfs:subClassOf x:Parent .
      x:Other a owl:Class .
      """;

  @Test void flagOffCsvEvaluatorRetainsAssertedLeaf(@TempDir Path temp) throws Exception {
    var provider = RowModelMirror.load(temp.resolve("mirror"), TREE);
    var evaluator = new RowModelAssessmentService(provider, "sha256:"+HASH);
    assertThat(evaluator.table().subclassProof(NS+"Child", NS+"Absent"))
        .extracting(TableOntology.Triple::object).containsExactly(NS+"Absent");
  }

  static Intent intent(String row, String value) {
    return new Intent("csv", "segnale", List.of("it"), new Filter(ArtifactType.PROPERTY, NS, row, value));
  }

  static OntopiaMirrorProvider fullMirror() { return new OntopiaMirrorProvider(fullMirrorSettings()); }

  static OntopiaMirrorProperties fullMirrorSettings() {
    return new OntopiaMirrorProperties(true, Path.of(System.getProperty("mirror.dir")),
        System.getProperty("mirror.sha256", "33cf72b7f9f268c7f00a8022c949367d83d5d7b5a2f85da055ebf1bab59f8811"), null,
        List.of("https://w3id.org/italia/onto/"), 10);
  }

  @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="mirror.dir", matches=".+")
  void hierarchyBudgetOnFullMirror() throws Exception {
    var provider = fullMirror();
    var table = new TableOntology(provider,true);
    var classes = MirrorTerms.all(provider).filter(t -> t.artifactType().equals("CLASS"))
        .map(t -> t.canonicalUri()).sorted().toList();
    assertThat(classes).hasSize(777);
    var times = new long[21];
    int misses = 0;
    for (int pass = 0; pass <= times.length; pass++) {
      long start = System.nanoTime();
      // Force traversal of every reachable parent.
      for (String iri : classes) if (table.subclassProof(iri,NS+"Missing") == null) misses++;
      if (pass > 0) times[pass-1] = System.nanoTime()-start;
    }
    Arrays.sort(times);
    System.out.printf(Locale.ROOT, "Hierarchy: classes=%d p50=%.3f ms p95=%.3f ms%n",
        classes.size(), times[10]/1e6, times[19]/1e6);
    assertThat(misses).isEqualTo(classes.size()*(times.length+1));
  }

  @Test void proofsRespectTheModeEvenWithMissingClassesAndCycles(@TempDir Path temp) throws Exception {
    var provider = RowModelMirror.load(temp.resolve("mirror"), TREE);
    var ontology = new TableOntology(provider,true);
    var child = NS+"Child";
    new ApplicationContextRunner().withBean(OntopiaMirrorProvider.class, () -> provider)
        .withUserConfiguration(TableOntology.class).run(context ->
            assertThat(context.getBean(TableOntology.class).subclassProof(child,NS+"Absent"))
                .extracting(TableOntology.Triple::object).containsExactly(NS+"Absent"));
    assertThat(ontology.subclassProof(child,NS+"Absent")).isNull();
    assertThat(ontology.subclassProof(child,NS+"Other")).isNull();
    assertThat(ontology.subclassProof(child,THING)).isEmpty();
    assertThat(ontology.subclassProof(child,NS+"Root")).extracting(TableOntology.Triple::object)
        .containsExactly(NS+"Parent",NS+"Root");
    assertThat(ontology.subclassProof(NS+"Root",NS+"Parent")).hasSize(1);
    assertThat(ontology.subclassProof(NS+"Root",child)).isNull();
  }

  @Test void consultationUsesMirrorAncestorsAndIncludesUnrestrictedProperties(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"),TREE),true);
    var db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    when(db.sql(anyString()).query(UUID.class).list()).thenReturn(List.of());
    var query = db.sql(anyString()).params(anyMap()).withFetchSize(16);
    var lexical = new java.util.concurrent.atomic.AtomicBoolean(true);
    String turtle = """
        @prefix x: <%s> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        x:inherited a owl:ObjectProperty ; rdfs:domain x:Root ; rdfs:range x:Parent .
        """.formatted(NS);
    var bytes = turtle.getBytes(StandardCharsets.UTF_8);
    var digest = SemanticReadService.definitionSha256(turtle);
    doAnswer(call -> {
      var rows = mock(ResultSet.class);
      var metadata = mock(ResultSetMetaData.class);
      var position = new java.util.concurrent.atomic.AtomicInteger(-1);
      var iris = List.of(NS+"inherited",NS+"unrestricted",NS+"zDirect");
      var definitions = List.of("{}", "{\"rangeRefs\":[\""+NS+"Root\"]}", definition(NS+"Child"));
      when(rows.next()).thenAnswer(c -> position.incrementAndGet() < iris.size());
      when(rows.getMetaData()).thenReturn(metadata);
      when(metadata.getColumnCount()).thenReturn(1);
      when(metadata.getColumnLabel(1)).thenReturn("semantic_id");
      when(rows.getObject(1)).thenAnswer(c -> iris.get(position.get()));
      when(rows.getString("semantic_id")).thenAnswer(c -> iris.get(position.get()));
      when(rows.getString("definition")).thenAnswer(c -> definitions.get(position.get()));
      when(rows.getString("rdf_hash")).thenAnswer(c -> position.get() == 0 ? digest : null);
      when(rows.getString("rdf_media")).thenReturn("text/turtle");
      when(rows.getBytes("rdf_bytes")).thenReturn(bytes);
      when(rows.getObject("revision_id",UUID.class)).thenAnswer(c -> UUID.randomUUID());
      when(rows.getString("artifact_type")).thenReturn("PROPERTY");
      when(rows.getDouble("score")).thenReturn(8.0);
      when(rows.getBoolean("lexical_match")).thenAnswer(c -> lexical.get());
      return call.getArgument(0,ResultSetExtractor.class).extractData(rows);
    }).when(query).query(any(ResultSetExtractor.class));
    var reads = new SemanticReadService(db,JSON,262144);
    ReflectionTestUtils.setField(reads,"live",true);
    reads.configureSearch(Optional.of(table),Optional.empty());
    var results = reads.search("segnale","ACTIVE",10,"PROPERTY",NS,NS+"Child",null);
    assertThat(results).extracting(r -> r.get("semantic_id")).containsExactly(NS+"zDirect",NS+"inherited",NS+"unrestricted");
    assertThat(results.getFirst()).containsEntry("applicableVia",NS+"Child");
    assertThat(reads.search("segnale","ACTIVE",10,"PROPERTY",NS,NS+"Child",NS+"Child"))
        .anySatisfy(r -> assertThat(r).containsEntry("semantic_id",NS+"inherited")
            .containsEntry("applicableViaByRole",Map.of("domain",NS+"Root","range",NS+"Parent")));
    assertThat(results.get(1)).containsEntry("domainRefs",List.of(NS+"Root")).containsEntry("applicableVia",NS+"Root");
    assertThat(results.getLast()).containsEntry("domainRefs",List.of()).containsEntry("applicableVia",null);
    assertThat(reads.search("segnale","ACTIVE",10,"PROPERTY",NS,NS+"Child",NS+"Child"))
        .anySatisfy(r -> assertThat(r).containsEntry("semantic_id",NS+"unrestricted").containsEntry("applicableVia",NS+"Root"));
    lexical.set(false);
    for (String q : List.of(NS+"Parent","Parent")) {
      assertThat(reads.search(q,"ACTIVE",10,"PROPERTY",NS,null,NS+"Child"))
          .singleElement().satisfies(r -> assertThat(r).containsEntry("semantic_id",NS+"inherited")
              .containsEntry("rangeRefs",List.of(NS+"Parent")).containsEntry("applicableVia",NS+"Parent"));
    }
  }

  @Test void publishedHierarchyJoinsNativeAndImportedEdgesAndReusesTheVersion(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"),TREE),true);
    var db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    String leaf = "urn:test:Leaf", parent = "urn:test:Imported";
    var nativeRow = mock(ResultSet.class);
    when(nativeRow.getString("semantic_id")).thenReturn(leaf);
    when(nativeRow.getString("definition")).thenReturn(JSON.writeValueAsString(Map.of("superClassRefs",List.of(parent))));
    var rdfRow = mock(ResultSet.class);
    var turtle = "<"+parent+"> <"+org.apache.jena.vocabulary.RDFS.subClassOf.getURI()+"> <"+NS+"Child> .";
    var bytes = turtle.getBytes(StandardCharsets.UTF_8);
    when(rdfRow.getString("semantic_id")).thenReturn(parent);
    when(rdfRow.getString("rdf_hash")).thenReturn(SemanticReadService.definitionSha256(turtle));
    when(rdfRow.getString("rdf_media")).thenReturn("text/turtle");
    when(rdfRow.getBytes("rdf_bytes")).thenReturn(bytes);

    var rows=new HashMap<>(Map.of(leaf,nativeRow,parent,rdfRow));
    var loads=indexed(db,rows);
    var hierarchy = new PublishedClassHierarchy(db,JSON);
    var first = hierarchy.current(table);
    assertThat(first.get(leaf)).containsEntry(NS+"Child",2).doesNotContainKeys(NS+"Root",NS+"Absent");
    assertThat(hierarchy.current(table).get(leaf)).containsEntry(NS+"Child",2);
    rows.remove(parent);
    assertThat(hierarchy.current(table).get(leaf)).doesNotContainKeys(NS+"Child",NS+"Root");
    assertThat(loads.get()).isEqualTo(2);
  }

  @Test void transitivePathsCannotCrossMirrorReleases(@TempDir Path temp) throws Exception {
    var previous = RowModelMirror.load(temp.resolve("old"),TREE);
    var current = RowModelMirror.load(temp.resolve("new"),TREE
        .replace("x:Parent, x:Absent", "x:Other")
        .replace("x:Parent a owl:Class ; rdfs:subClassOf x:Root", "x:Parent a owl:Class ; rdfs:subClassOf x:DifferentRoot"));
    var old = new TableOntology(previous).csvCandidate(NS+"Child","CLASS");
    var db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    var row = mock(ResultSet.class);
    when(row.getString("semantic_id")).thenReturn(NS+"Child");
    when(row.getString("rdf_hash")).thenReturn(SemanticReadService.definitionSha256(new String(old.content(),StandardCharsets.UTF_8)));
    when(row.getString("rdf_media")).thenReturn(old.mediaType());
    when(row.getBytes("rdf_bytes")).thenReturn(old.content());
    when(row.getString("provider_id")).thenReturn(previous.providerId());
    when(row.getString("source_url")).thenReturn(old.sourceLocation());
    when(row.getBytes("ontology_rdf")).thenReturn(old.ontologyProvenance());
    when(row.getString("ontology_sha256")).thenReturn(
        SemanticReadService.definitionSha256(new String(old.ontologyProvenance(),StandardCharsets.UTF_8)));
    indexed(db,Map.of(NS+"Child",row));
    var hierarchy = new PublishedClassHierarchy(db,JSON);
    assertThat(hierarchy.current(new TableOntology(previous)).get(NS+"Child"))
        .containsEntry(NS+"Root",2);
    assertThat(hierarchy.current(new TableOntology(current)).get(NS+"Child"))
        .containsEntry(NS+"Parent",1).containsEntry(NS+"Absent",1).containsEntry(NS+"Other",1)
        .doesNotContainKeys(NS+"Root",NS+"DifferentRoot");
  }

  static ApplicationContextRunner live(JdbcTemplate db, TableOntology ontology) {
    return new ApplicationContextRunner().withPropertyValues("ouf.semantic.row-model.live-catalog=true")
        .withBean(TableOntology.class, () -> ontology)
        .withBean(ObjectMapper.class, () -> JSON)
        .withBean(JdbcTemplate.class, () -> db)
        .withBean(org.springframework.jdbc.core.simple.JdbcClient.class,
            () -> org.springframework.jdbc.core.simple.JdbcClient.create(db))
        .withUserConfiguration(PublishedBatchSearch.class, SemanticReadService.class);
  }

  @Test void releaseChangeDiscardsTheWholeBatch(@TempDir Path temp) throws Exception {
    var provider = RowModelMirror.load(temp.resolve("mirror"), TREE);
    var set = UUID.randomUUID();
    var catalog = mock(RowModelCatalog.class);
    var evaluator = new RowModelAssessmentService(provider, "sha256:"+HASH, true);
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("v1", set, "sha256:"+HASH), evaluator.generation());
    var release = new RowModelCatalog.Release(null, view, null, evaluator);
    when(catalog.live()).thenReturn(true);
    when(catalog.snapshot()).thenReturn(release).thenThrow(new RowModelCatalog.Temporary());
    var db = mock(JdbcTemplate.class);
    live(db, evaluator.table()).withBean(RowModelCatalog.class, () -> catalog).run(context -> {
      var service = context.getBean(PublishedBatchSearch.class);
      assertThatThrownBy(() -> service.search(List.of(intent(NS+"Child", null)), 5, ignored -> true, set))
          .isInstanceOf(RowModelCatalog.Temporary.class);
    });
  }

  private static String definition(String domain) {
    return JSON.valueToTree(Map.of("domainRefs",List.of(domain))).toString();
  }

  @Test void proximityBreaksTextTiesBeforeTruncationAndAfterVisibility(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), TREE),true);
    var db = mock(JdbcTemplate.class);
    var hidden = UUID.randomUUID();
    doAnswer(call -> {
      var callback = call.getArgument(1,RowCallbackHandler.class);
      var row = mock(ResultSet.class);
      when(row.getInt("idx")).thenReturn(1);
      when(row.getInt("score")).thenReturn(100,100,100,100,60);
      when(row.getString("semantic_version")).thenReturn("1.0.0");
      when(row.getString("semantic_id")).thenReturn("a","a","b","b","c","c","d","d","e","e");
      when(row.getString("artifact_type")).thenReturn("PROPERTY");
      when(row.getString("definition")).thenReturn(
          definition(THING),definition(NS+"Root"),definition(NS+"Parent"),definition(NS+"Child"),definition(NS+"Child"));
      when(row.getObject("revision_id",UUID.class)).thenAnswer(c -> UUID.randomUUID());
      when(row.getObject("artifact_id",UUID.class)).thenReturn(UUID.randomUUID());
      for (int i = 0; i < 5; i++) callback.processRow(row);
      when(row.getObject("artifact_id",UUID.class)).thenReturn(hidden);
      when(row.getInt("score")).thenReturn(100);
      when(row.getString("semantic_id")).thenReturn("0");
      callback.processRow(row);
      return null;
    }).when(db).query(any(PreparedStatementCreator.class),any(RowCallbackHandler.class));
    live(db,table).run(context -> {
      var search = context.getBean(PublishedBatchSearch.class);
      var result = search.search(List.of(intent(NS+"Child",null)),3,id -> !hidden.equals(id)).results().getFirst();
      assertThat(result.hits()).extracting(Hit::semanticId).containsExactly("d","c","b");
      assertThat(result.hasMore()).isTrue();
      assertThat(result.state()).isEqualTo(State.AMBIGUOUS);
    });
  }

  @Test void onlyRequestedClassIsTraversedEvenOnTenThousandNodes() {
    var visits = new java.util.concurrent.atomic.AtomicInteger();
    Map<String,Set<String>> chain = new HashMap<>();
    for (int i=0; i<10_000; i++) {
      var parents = new HashSet<String>() {
        @Override public Iterator<String> iterator() {
          if (visits.incrementAndGet() > 40_000) fail("Repeated traversal of the graph");
          return super.iterator();
        }
      };
      if (i<9_999) parents.add("c"+(i+1));
      chain.put("c"+i,parents);
    }
    var table = mock(TableOntology.class);
    when(table.hasClass("c0")).thenReturn(true);
    when(table.classParents(anyString())).thenAnswer(call->chain.get(call.getArgument(0)));
    when(table.classRelease()).thenReturn("test");
    var db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    when(db.sql(anyString()).query(UUID.class).list()).thenReturn(List.of());
    var paths = new PublishedClassHierarchy(db,JSON).current(table);
    assertThat(paths.get("c0")).hasSize(10_000).containsEntry("c9999",9_999);
    verify(db,atMost(160)).sql(contains("a.semantic_id in (:children)"));
  }


  @Test void stableLargeCatalogDoesNotReloadAllRevisionsOrDefinitions() throws Exception {
    var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    var rows=new HashMap<String,ResultSet>();
    var row=mock(ResultSet.class);
    when(row.getString("semantic_id")).thenReturn("urn:test:requested");
    when(row.getString("definition")).thenReturn("{}");
    rows.put("urn:test:requested",row);
    for(int i=0;i<50_000;i++)rows.put("urn:test:"+i,null);
    var loads=indexed(db,rows);
    var hierarchy=new PublishedClassHierarchy(db,JSON);
    for(int i=0;i<2;i++)assertThat(hierarchy.current(null).get("urn:test:requested"))
        .containsOnly(entry("urn:test:requested",0));
    assertThat(loads.get()).isOne();
    verify(db,never()).sql(argThat(sql->sql!=null && sql.contains("artifact_type='CLASS'")
        && !sql.contains("a.semantic_id in") && !sql.contains("r.revision_id in")));
  }

  private static java.util.concurrent.atomic.AtomicInteger indexed(JdbcClient db,Map<String,ResultSet> catalog) {
    var rows=new HashMap<UUID,ResultSet>();
    var loads=new java.util.concurrent.atomic.AtomicInteger();
    var versions=mock(JdbcClient.StatementSpec.class);
    var definitions=mock(JdbcClient.StatementSpec.class);
    when(db.sql(contains("a.semantic_id in (:children)"))).thenReturn(versions);
    when(db.sql(contains("r.revision_id in (:ids)"))).thenReturn(definitions);
    when(versions.param(eq("children"),anyList())).thenAnswer(call->{
      var children=call.<List<String>>getArgument(1);
      assertThat(children).hasSizeLessThanOrEqualTo(64);
      var ids=new ArrayList<UUID>();
      for(String child:children)if(catalog.containsKey(child)){
        var id=UUID.nameUUIDFromBytes(child.getBytes(StandardCharsets.UTF_8));
        var row=Objects.requireNonNull(catalog.get(child));
        when(row.getObject("revision_id",UUID.class)).thenReturn(id);
        rows.put(id,row);
        ids.add(id);
      }
      var query=mock(JdbcClient.StatementSpec.class,RETURNS_DEEP_STUBS);
      when(query.query(UUID.class).list()).thenReturn(ids);
      return query;
    });
    when(definitions.param(eq("ids"),anyList())).thenAnswer(call->{
      var ids=call.<List<UUID>>getArgument(1);
      var query=mock(JdbcClient.StatementSpec.class);
      doAnswer(read->{
        for(var id:ids){
          loads.incrementAndGet();
          read.getArgument(0,RowCallbackHandler.class).processRow(rows.get(id));
        }
        return null;
      }).when(query).query(any(RowCallbackHandler.class));
      return query;
    });
    return loads;
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.PublishedBatchSearch.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.apache.jena.vocabulary.OWL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.*;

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
}

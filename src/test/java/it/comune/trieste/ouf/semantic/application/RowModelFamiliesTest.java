package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.JSON;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelMirror;
import it.comune.trieste.ouf.semantic.adapters.discovery.FamilyHierarchy;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;

class RowModelFamiliesTest {
  private static final String NS = "urn:test:";
  private final UUID set = UUID.randomUUID();
  private final RowModelCatalog catalog = mock(RowModelCatalog.class);
  private final SemanticReadService reads = mock(SemanticReadService.class);
  private final RowModelRemote remote = new RowModelRemote(catalog, null,
      new RowModelNegotiation(true, List.of()), null, null);
  private final RowModelCatalog.View view = new RowModelCatalog.View(
      new RowModelCatalog.Catalog("1", set, "hash"), "generation");
  private final ObjectNode request = JSON.valueToTree(view);
  private final Map<String, SemanticReadService.ReleaseTerm> rows = new TreeMap<>();
  private RowModelCatalog.Release release;

  @BeforeEach void setup() {
    var mirror = RowModelMirror.synthetic("""
        @prefix : <urn:test:> .
        @prefix owl: <urn:ns:owl:> .
        @prefix rdfs: <urn:ns:rdfs:> .
        :A a owl:Class ; rdfs:subClassOf :B, :Other .
        :B a owl:Class ; rdfs:subClassOf :C .
        :C a owl:Class ; rdfs:subClassOf :B, :Person .
        :Person a owl:Class ; owl:equivalentClass :Alias .
        :Alias a owl:Class .
        :Other a owl:Class .
        :Place a owl:Class .
        :Person owl:equivalentClass [ owl:unionOf (:Member :Second) ] ;
            owl:unionOf (:Direct :Second) ; owl:disjointUnionOf (:Disjoint :Second) ;
            owl:equivalentClass [ owl:intersectionOf (:Part :Second) ] .
        :Member a owl:Class .
        :Second a owl:Class .
        :Direct a owl:Class .
        :Disjoint a owl:Class .
        :Part a owl:Class .
        :Outside a owl:Class ; rdfs:subClassOf :Absent .
        :Child a owl:Class ; rdfs:subClassOf :Outside .
        :external a owl:ObjectProperty ; rdfs:range :Absent .
        :plain a owl:DatatypeProperty .
        :holder a owl:ObjectProperty ; rdfs:range :Person ;
            owl:inverseOf :reverse ; owl:equivalentProperty :similar .
        :reverse a owl:ObjectProperty .
        :similar a owl:ObjectProperty .
        :inverse a owl:ObjectProperty ; owl:inverseOf :holder .
        :equal a owl:ObjectProperty ; owl:equivalentProperty :holder .
        :sub a owl:ObjectProperty ; rdfs:subPropertyOf :holder .
        :both a owl:ObjectProperty ; rdfs:range :Other ; rdfs:subPropertyOf :sub, :cycle .
        :cycle a owl:ObjectProperty ; owl:inverseOf :both .
        :Mixed a owl:Class ; owl:equivalentClass [ owl:unionOf (:Member :Alias) ] .
        :domain a owl:ObjectProperty ; rdfs:domain :Person .
        :range a owl:ObjectProperty ; rdfs:range :A .
        :union a owl:ObjectProperty ; rdfs:domain [ owl:unionOf (:Place :Person) ] .
        :nested a owl:ObjectProperty ; rdfs:range [ owl:intersectionOf (:Place [ owl:unionOf (:Other :Alias) ]) ] .
        """, view.generation());
    var evaluator = mock(RowModelAssessmentService.class);
    var table = new TableOntology(mirror);
    when(evaluator.table()).thenReturn(table);
    release = new RowModelCatalog.Release(null, view, null, evaluator);
    when(catalog.snapshot()).thenReturn(release);
    for (String name : List.of("A", "Alias", "Mixed", "Other", "Person", "Place", "domain", "nested", "range", "union")) {
      String iri = NS + name;
      rows.put(iri, new SemanticReadService.ReleaseTerm(iri, "1", UUID.randomUUID(), set,
          Character.isUpperCase(name.charAt(0)) ? "CLASS" : "PROPERTY"));
    }
    request.set("terms", JSON.valueToTree(rows.keySet()));
    request.putArray("roots").add(NS + "Absent").add(NS + "Other").add(NS + "Person");
    when(reads.releaseTerms(set, List.copyOf(rows.keySet()))).thenReturn(rows);
  }

  private ObjectNode lookup() throws Exception {
    return remote.families(JSON.writeValueAsBytes(request), ref -> {}, reads);
  }

  @Test void followsOnlyDeclaredPathsInOrderAndKeepsEmptyResults() throws Exception {
    var checks = new ArrayList<String>();
    var result = remote.families(JSON.writeValueAsBytes(request), checks::add, reads);
    assertThat(checks).containsExactly(null, null);
    var expected = JSON.<ObjectNode>valueToTree(view);
    var families = expected.putArray("families");
    for (String iri : rows.keySet()) {
      var roots = families.addObject().put("iri", iri).putArray("roots");
      if (Set.of("A", "Other", "nested", "range").contains(iri.substring(NS.length()))) roots.add(NS + "Other");
      if (!iri.equals(NS + "Place") && !iri.equals(NS + "Other")) roots.add(NS + "Person");
    }
    assertThat(result).isEqualTo(expected);
  }

  private void check(String name, String... expected) throws Exception {
    String id = NS + name;
    var ids = List.of(id);
    rows.computeIfAbsent(id, key -> new SemanticReadService.ReleaseTerm(key, "1", UUID.randomUUID(), set,
        Character.isUpperCase(name.charAt(0)) ? "CLASS" : "PROPERTY"));
    request.set("terms", JSON.valueToTree(ids));
    when(reads.releaseTerms(set, ids)).thenReturn(rows);
    var roots = JSON.createArrayNode();
    for (String root : expected) roots.add(NS + root);
    assertThat(lookup().at("/families/0/roots")).as(name).isEqualTo(roots);
  }

  @Test void accumulatesPropertySidesAcrossCyclesAndBothDirections() throws Exception {
    for (String name : List.of("sub", "inverse", "reverse", "equal", "similar", "holder"))
      check(name, "Person");
    check("both", "Other", "Person");
    check("cycle", "Other", "Person");
    check("plain");
    check("Place");
  }

  @Test void onlyUnionMembersImplyMembership() throws Exception {
    for (String name : List.of("Member", "Second", "Direct", "Disjoint")) check(name, "Person");
    check("Part");
  }

  @Test void namedRootsNeedNoMirrorEntry() throws Exception {
    for (String name : List.of("Child", "Outside", "external")) check(name, "Absent");
  }

  @Test void insufficientPublishedDefinitionKeepsEveryRoot() throws Exception {
    check("Absent", "Absent", "Other", "Person");
    check("missingProperty", "Absent", "Other", "Person");
    var graph = new FamilyHierarchy();
    var definition = JSON.createObjectNode();
    definition.putArray("superClassRefs").add(NS + "Unresolved");
    graph.addNative(NS + "Absent", "CLASS", definition);
    when(reads.familyDefinitions(set, List.of(rows.get(NS + "Absent").revisionId()))).thenReturn(graph);
    check("Absent", "Absent", "Other", "Person");
  }

  // What the release publishes about one term that the mirror does not have.
  private void published(String name, String type, String turtle) {
    String id = NS + name;
    var row = new SemanticReadService.ReleaseTerm(id, "1", UUID.randomUUID(), set, type);
    rows.put(id, row);
    var model = org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
    org.apache.jena.riot.RDFParser.fromString("""
        @prefix : <urn:test:> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
        """ + turtle).lang(org.apache.jena.riot.Lang.TURTLE).parse(model);
    var graph = new FamilyHierarchy();
    graph.add(model.getResource(id), type);
    model.close();
    when(reads.familyDefinitions(set, List.of(row.revisionId()))).thenReturn(graph);
  }

  @Test void publishedReferenceToAnUnknownTermKeepsEveryRoot() throws Exception {
    for (String link : List.of("rdfs:subPropertyOf", "owl:equivalentProperty", "owl:inverseOf")) {
      published("local", "PROPERTY", ":local rdfs:domain :Place ; " + link + " :unknown .");
      check("local", "Absent", "Other", "Person");
      published("local", "PROPERTY", ":local rdfs:domain :Place ; " + link + " :holder .");
      check("local", "Person");
      published("local", "PROPERTY", ":local rdfs:domain :Place ; " + link + " :plain .");
      check("local");
    }
    published("local", "PROPERTY", ":local rdfs:domain :Place ; rdfs:subPropertyOf owl:topObjectProperty .");
    check("local");
    // The member is known only as a member: that says nothing about its other families.
    published("Local", "CLASS", ":Local rdfs:subClassOf :Place ; owl:equivalentClass [ owl:unionOf (:Place :Unknown) ] .");
    check("Local", "Absent", "Other", "Person");
  }

  @Test void datatypesAreNotUnknownClasses() throws Exception {
    for (String range : List.of("xsd:string", "xsd:date", "rdfs:Literal", "rdf:langString", ":Code",
        "[ a rdfs:Datatype ; owl:unionOf (xsd:string :Code) ]")) {
      String declared = " ; rdfs:range " + range + " . :Code a rdfs:Datatype .";
      published("local", "PROPERTY", ":local rdfs:domain :Place" + declared);
      check("local");
      published("local", "PROPERTY", ":local rdfs:domain :Person" + declared);
      check("local", "Person");
      // The datatype alone does not say which things have the property.
      published("local", "PROPERTY", ":local a owl:DatatypeProperty" + declared);
      check("local", "Absent", "Other", "Person");
    }
    published("local", "PROPERTY", ":local rdfs:domain :Place ; rdfs:range :Undeclared .");
    check("local", "Absent", "Other", "Person");
    var definition = JSON.createObjectNode();
    definition.putArray("domainRefs").add(NS + "Place");
    definition.putArray("rangeRefs").add(org.apache.jena.vocabulary.XSD.xstring.getURI());
    var graph = new FamilyHierarchy();
    graph.addNative(NS + "local", "PROPERTY", definition);
    when(reads.familyDefinitions(set, List.of(rows.get(NS + "local").revisionId()))).thenReturn(graph);
    check("local");
  }

  @Test void publishedDefinitionsOutsideMirrorReachTheirDeclaredFamilies() throws Exception {
    var db = mock(JdbcClient.class);
    var service = new SemanticReadService(db, JSON, 4096);
    for (String name : List.of("Absent", "published")) {
      String id = NS + name;
      var row = new SemanticReadService.ReleaseTerm(id, "1", UUID.randomUUID(), set,
          name.equals("Absent") ? "CLASS" : "PROPERTY");
      rows.put(id, row);
      var statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
      when(db.sql(anyString())).thenReturn(statement);
      var result = mock(java.sql.ResultSet.class);
      when(result.getString("semantic_id")).thenReturn(id);
      when(result.getString("artifact_type")).thenReturn(row.artifactType());
      if (name.equals("Absent")) {
        when(result.getString("definition")).thenReturn("{\"superClassRefs\":[\"urn:test:B\"]}");
      } else {
        var rdf = ("<" + id + "> <" + org.apache.jena.vocabulary.RDFS.range.getURI() + "> <urn:test:B> .")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        when(result.getBytes("rdf_bytes")).thenReturn(rdf);
        when(result.getString("rdf_media")).thenReturn("application/n-triples");
        when(result.getString("rdf_hash")).thenReturn(HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256").digest(rdf)));
      }
      doAnswer(call -> {
        call.getArgument(0, RowCallbackHandler.class).processRow(result);
        return null;
      }).when(statement).query(any(RowCallbackHandler.class));
      var revisions = List.of(row.revisionId());
      var published = service.familyDefinitions(set, revisions);
      verify(statement).param("set", set);
      verify(statement).param("revisions", revisions);
      when(reads.familyDefinitions(set, revisions)).thenReturn(published);
      if (name.equals("Absent")) check(name, "Absent", "Person");
      else check(name, "Person");
    }
    check("Place");
  }

  @Test void firstGraphConstructionReportsElapsedTime() {
    var table = release.evaluator().table();
    long start = System.nanoTime();
    var matches = table.familyRoots(NS + "A", "CLASS", List.of(NS + "Person"));
    System.out.printf("Synthetic family graph, first lookup: %.3f ms%n", (System.nanoTime() - start) / 1e6);
    assertThat(matches).containsExactly(NS + "Person");
  }

  @Test void emptyRootsRejectedBeforeLookup() {
    request.putArray("roots");
    assertThatIllegalArgumentException().isThrownBy(this::lookup).withMessage("ROW_ROOTS");
    verifyNoInteractions(reads);
  }

  @Test void termsKeepsItsWireBytesAfterFamilyLookup() throws Exception {
    var input = request.deepCopy();
    input.remove("roots");
    var before = JSON.writeValueAsBytes(remote.terms(JSON.writeValueAsBytes(input), ref -> {}, reads));
    lookup();
    request.remove("roots");
    var expected = JSON.<ObjectNode>valueToTree(view);
    expected.set("terms", JSON.valueToTree(rows.values()));
    var result = remote.terms(JSON.writeValueAsBytes(request), ref -> {}, reads);
    assertThat(JSON.writeValueAsBytes(result)).isEqualTo(JSON.writeValueAsBytes(expected));
    assertThat(JSON.writeValueAsBytes(result)).isEqualTo(before);
  }

  @Test void staleBeforeOrDuringLookup() {
    request.put("generation", "old");
    assertThatThrownBy(this::lookup).isInstanceOf(RowModelRemote.Stale.class);
    request.put("generation", view.generation());
    var original = request.replace("catalog", JSON.createObjectNode());
    assertThatThrownBy(this::lookup).isInstanceOf(RowModelRemote.Stale.class);
    request.set("catalog", original);
    verifyNoInteractions(reads);
    when(catalog.snapshot()).thenReturn(release, mock(RowModelCatalog.Release.class));
    assertThatThrownBy(this::lookup).isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void missingTermRejectsTheWholeBatch() {
    rows.remove(NS + "Place");
    assertThatThrownBy(this::lookup).isInstanceOf(RowModelRemote.TermNotInRelease.class);
  }

  @Test void boundsAndOrderingAreCheckedBeforeReading() {
    assertThatThrownBy(() -> remote.families(new byte[RowModelRemote.LIMIT + 1], ref -> {}, reads))
        .isInstanceOf(RowModelRemote.TooLarge.class);
    for (String field : List.of("roots", "terms")) {
      var original = request.get(field);
      for (var invalid : List.of(List.of("urn:z", "urn:a"), List.of("urn:a", "urn:a"), List.of("relative"))) {
        request.set(field, JSON.valueToTree(invalid));
        assertThatIllegalArgumentException().isThrownBy(this::lookup);
      }
      var excess = request.putArray(field);
      for (int i = 0; i <= (field.equals("terms") ? 512 : 32); i++) excess.add(NS + (1000 + i));
      assertThatIllegalArgumentException().isThrownBy(this::lookup);
      request.set(field, original);
    }
    request.remove("roots");
    assertThatIllegalArgumentException().isThrownBy(this::lookup);
    verifyNoInteractions(reads);
  }
}

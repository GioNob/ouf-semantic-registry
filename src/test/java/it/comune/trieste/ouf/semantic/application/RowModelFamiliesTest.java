package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.JSON;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelMirror;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import java.util.*;
import org.junit.jupiter.api.*;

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
        :Mixed a owl:Class ; owl:equivalentClass [ owl:unionOf (:Place :Alias) ] .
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

  @Test void publishedClassOutsideTheMirrorOnlyMatchesItself() throws Exception {
    String id = NS + "Absent";
    rows.put(id, new SemanticReadService.ReleaseTerm(id, "1", UUID.randomUUID(), set, "CLASS"));
    var ids = List.of(id, NS + "Place");
    request.set("terms", JSON.valueToTree(ids));
    when(reads.releaseTerms(set, ids)).thenReturn(rows);
    var result = lookup();
    assertThat(result.at("/families/0/roots")).isEqualTo(JSON.createArrayNode().add(id));
    assertThat(result.at("/families/1/roots")).isEqualTo(JSON.createArrayNode());
  }

  @Test void termsKeepsItsWireBytesAfterFamilyLookup() throws Exception {
    lookup();
    request.remove("roots");
    var expected = JSON.<ObjectNode>valueToTree(view);
    expected.set("terms", JSON.valueToTree(rows.values()));
    var result = remote.terms(JSON.writeValueAsBytes(request), ref -> {}, reads);
    assertThat(JSON.writeValueAsBytes(result)).isEqualTo(JSON.writeValueAsBytes(expected));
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

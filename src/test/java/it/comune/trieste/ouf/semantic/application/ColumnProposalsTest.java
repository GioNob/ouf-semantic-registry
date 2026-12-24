package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ColumnMeaning.*;
import static it.comune.trieste.ouf.semantic.application.ColumnMeasureTest.*;
import static org.assertj.core.api.Assertions.assertThat;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

/** Invented subjects. A person must be able to tell the proposals apart, and every path must be readable downstream. */
class ColumnProposalsTest {
  private static final String B = "https://w3id.org/italia/onto/Boschi/";
  private static final String NAME = GENERICS.name(), CODE = GENERICS.identifier();
  private static final String GRAPH = """
      @prefix b: <https://w3id.org/italia/onto/Boschi/> .
      @prefix w: <https://w3id.org/italia/controlled-vocabulary/boschi/> .
      @prefix l: <https://w3id.org/italia/onto/l0/> .
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
      @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
      @prefix dct: <http://purl.org/dc/terms/> .
      l: a owl:Ontology ; dct:publisher <https://example.test/owner> .
      l:name a owl:DatatypeProperty ; rdfs:label "nome"@it ; rdfs:isDefinedBy l: ; rdfs:domain owl:Thing ; rdfs:range rdfs:Literal .
      l:identifier a owl:DatatypeProperty ; rdfs:label "codice"@it ; rdfs:isDefinedBy l: ; rdfs:domain owl:Thing ; rdfs:range rdfs:Literal .
      b: a owl:Ontology ; dct:publisher <https://example.test/boschi> .
      b:Luogo a owl:Class ; rdfs:label "Luogo"@it ; rdfs:isDefinedBy b: .
      b:Rifugio a owl:Class ; rdfs:label "Rifugio"@it ; rdfs:isDefinedBy b: ; rdfs:subClassOf b:Luogo .
      b:Borgo a owl:Class ; rdfs:label "Borgo"@it ; rdfs:isDefinedBy b: .
      b:Valle a owl:Class ; rdfs:label "Valle"@it ; rdfs:isDefinedBy b: .
      b:Casella a owl:Class ; rdfs:label "Casella"@it ; rdfs:isDefinedBy b: .
      b:haBorgo a owl:ObjectProperty ; rdfs:label "ha borgo"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range b:Borgo .
      b:haValle a owl:ObjectProperty ; rdfs:label "ha valle"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range b:Valle .
      b:sigla a owl:DatatypeProperty ; rdfs:label "codice della valle"@it ; rdfs:isDefinedBy b: ;
        rdfs:subPropertyOf l:identifier ; rdfs:domain b:Valle ; rdfs:range xsd:string .
      b:haCasella a owl:ObjectProperty ; rdfs:label "ha casella"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Luogo ; rdfs:range b:Casella .
      """;

  private record Search(ColumnIndex index, TableOntology table) {
    List<Hit> hits(String row, String title, Shape shape) {
      var intent = new Intent("i",title,List.of("it"),TableDiscovery.DataType.STRING,shape,false);
      var hits = index.search(new Request(SET,row,3,5,List.of(intent))).results().getFirst().hits();
      for (var hit : hits) {
        // The caller reads a row, its links, their classes and the column: a repeated term makes a receipt unreadable.
        boolean link = table.property(hit.semanticId()).objectProperty();
        assertThat(table.csvTerms(row,hit.path(),null,null,link)).as(hit.label()).hasSize(2*hit.path().size());
      }
      // The caller refuses a page that is not in this order.
      assertThat(hits).isSortedAccordingTo(Comparator.comparingInt(Hit::score).reversed()
          .thenComparingInt(h -> h.path().size()).thenComparing(h -> String.join("\0",h.path())));
      assertThat(hits).allSatisfy(h -> assertThat(h.label().codePointCount(0,h.label().length())).isLessThanOrEqualTo(90));
      return hits;
    }
    List<List<String>> paths(String title, Shape shape) {
      return hits(B+"Rifugio",title,shape).stream().map(Hit::path).toList();
    }
  }

  private static Search search(Path dir, String more) throws Exception { return search(RowModelMirror.load(dir,GRAPH+more)); }

  private static Search search(OntopiaMirrorProvider provider) {
    var plan = OntopiaRelease.prepare(provider,true);
    return new Search(new ColumnIndex(project(plan,provider),GENERICS),new TableOntology(provider,true,Map.of()));
  }

  private static String text(String local, String more) {
    return "b:"+local+" a owl:DatatypeProperty ; rdfs:isDefinedBy b: ; rdfs:label \"marca\"@it ; rdfs:domain b:Rifugio ; "+more+" .\n";
  }

  @ParameterizedTest @ValueSource(strings = {"alfa beta","beta alfa"})
  void theSameMeaningIsProposedOnce(String names, @TempDir Path temp) throws Exception {
    // Whichever of the two declares more is kept. Its name does not count.
    String rich = names.split(" ")[0], poor = names.split(" ")[1];
    String same = "rdfs:range xsd:string ; rdfs:comment \"Segno inciso.\"@it";
    var search = search(temp.resolve("m"),
        text(rich,same+" ; rdfs:label \"marchio a fuoco\"@it ; rdfs:subPropertyOf l:identifier")+text(poor,same));
    assertThat(search.paths("marca",Shape.UNCERTAIN)).contains(List.of(B+rich)).doesNotContain(List.of(B+poor));
    var equal = search(temp.resolve("e"),text(rich,same)+text(poor,same));
    assertThat(equal.paths("marca",Shape.UNCERTAIN)).contains(List.of(B+"alfa")).doesNotContain(List.of(B+"beta"));
  }

  @Test void twinLinksReachTheirObjectOnce(@TempDir Path temp) throws Exception {
    String link = " a owl:ObjectProperty ; rdfs:label \"ha borgo\"@it ; rdfs:isDefinedBy b: ; rdfs:domain b:Rifugio ; rdfs:range b:Borgo ";
    var search = search(temp.resolve("m"),"b:conBorgo"+link+"; rdfs:subPropertyOf b:haBorgo .\n");
    assertThat(search.paths("borgo",Shape.UNCERTAIN))
        .containsExactlyInAnyOrder(List.of(B+"conBorgo",NAME),List.of(B+"conBorgo",CODE));
  }

  @ParameterizedTest @CsvSource(delimiter = '|', value = {
      "rdfs:comment \"Segno inciso a mano.\"@it ; rdfs:range xsd:string | rdfs:comment \"Segno inciso a macchina.\"@it ; rdfs:range xsd:string | macchina",
      "rdfs:range xsd:string  | rdfs:range xsd:boolean                                       | boolean",
      "rdfs:range xsd:string  | rdfs:domain b:Luogo ; rdfs:range xsd:string                  | Luogo",
      "rdfs:range xsd:string ; rdfs:label \"marchio\"@it | rdfs:range xsd:string ; rdfs:label \"marchietto\"@it | marchietto"})
  void aRealDifferenceIsKeptAndShown(String first, String second, String shown, @TempDir Path temp) throws Exception {
    var hits = search(temp.resolve("m"),text("alfa",first)+text("beta",second)).hits(B+"Rifugio","marca",Shape.UNCERTAIN)
        .stream().filter(h -> h.path().size()==1 && h.path().getFirst().startsWith(B)).toList();
    assertThat(hits).extracting(Hit::semanticId).containsExactlyInAnyOrder(B+"alfa",B+"beta");
    assertThat(hits).extracting(Hit::label).doesNotHaveDuplicates().allSatisfy(l -> assertThat(l).startsWith("marca"));
    assertThat(hits).filteredOn(h -> h.semanticId().equals(B+"beta")).singleElement()
        .satisfies(h -> assertThat(h.label()).contains(shown));
  }

  @ParameterizedTest @EnumSource(Shape.class)
  void theShapeOfTheValuesOrdersNameAndCode(Shape shape, @TempDir Path temp) throws Exception {
    var search = search(temp.resolve("m"),"");
    boolean words = shape==Shape.TEXT, code = shape==Shape.CODE || shape==Shape.INTEGER;
    // Generic on both sides: without a clear shape the order is that of the path.
    var borgo = search.paths("borgo",shape);
    assertThat(borgo).containsExactlyElementsOf(words ? List.of(List.of(B+"haBorgo",NAME),List.of(B+"haBorgo",CODE))
        : List.of(List.of(B+"haBorgo",CODE),List.of(B+"haBorgo",NAME)));
    // The code of the class is declared as such by its family.
    var valle = search.paths("valle",shape);
    int own = valle.indexOf(List.of(B+"haValle",B+"sigla")), name = valle.indexOf(List.of(B+"haValle",NAME));
    if (words) assertThat(name).isNotNegative().isLessThan(own);
    if (code) assertThat(own).isZero();
    // A title that says which one it wants is not overruled.
    assertThat(search.paths("codice borgo",shape).getFirst()).containsExactly(B+"haBorgo",CODE);
    assertThat(search.paths("codice valle",shape).getFirst()).containsExactly(B+"haValle",B+"sigla");
    if (!code) assertThat(search.paths("nome valle",shape).getFirst()).containsExactly(B+"haValle",NAME);
  }
}

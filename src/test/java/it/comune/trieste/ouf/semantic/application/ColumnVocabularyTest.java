package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ColumnMeaning.*;
import static it.comune.trieste.ouf.semantic.application.ColumnMeasureTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** Invented subjects. A link whose category has an active vocabulary is itself a destination. */
class ColumnVocabularyTest {
  static final String F = "https://w3id.org/italia/onto/Fari/", V = "https://w3id.org/italia/controlled-vocabulary/fari/";
  static final String GRAPH = """
      @prefix f: <https://w3id.org/italia/onto/Fari/> .
      @prefix v: <https://w3id.org/italia/controlled-vocabulary/fari/> .
      @prefix l: <https://w3id.org/italia/onto/l0/> .
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
      @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
      @prefix dct: <http://purl.org/dc/terms/> .
      l: a owl:Ontology ; dct:publisher <https://example.test/owner> .
      l:name a owl:DatatypeProperty ; rdfs:label "nome"@it ; rdfs:isDefinedBy l: ; rdfs:domain owl:Thing ; rdfs:range rdfs:Literal .
      l:identifier a owl:DatatypeProperty ; rdfs:label "codice"@it ; rdfs:isDefinedBy l: ; rdfs:domain owl:Thing ; rdfs:range rdfs:Literal .
      f: a owl:Ontology ; dct:publisher <https://example.test/fari> .
      f:Faro a owl:Class ; rdfs:label "Faro costiero presidiato"@it ; rdfs:isDefinedBy f: .
      f:Molo a owl:Class ; rdfs:label "Molo"@it ; rdfs:isDefinedBy f: .
      f:Approdo a owl:Class ; rdfs:label "Approdo"@it ; rdfs:isDefinedBy f: .
      f:Porto a owl:Class ; rdfs:label "Porto"@it ; rdfs:isDefinedBy f: .
      f:Lampada a owl:Class ; rdfs:label "Tipologia di lampada"@it ; rdfs:isDefinedBy f: .
      f:Ottica a owl:Class ; rdfs:label "Ottica"@it ; rdfs:isDefinedBy f: .
      f:Guardiano a owl:Class ; rdfs:label "Guardiano"@it ; rdfs:isDefinedBy f: .
      f:Cosa a owl:Class ; rdfs:label "Cosa"@it ; rdfs:isDefinedBy f: .
      f:Bacino a owl:Class ; rdfs:label "Bacino"@it ; rdfs:isDefinedBy f: .
      f:haBacino a owl:ObjectProperty ; rdfs:label "ha bacino"@it ; rdfs:isDefinedBy f: ;
        rdfs:domain [ owl:unionOf (f:Faro f:Bacino) ] ; rdfs:range f:Bacino .
      v:bacini a skos:ConceptScheme ; rdfs:label "Bacini"@it .
      v:b1 a skos:Concept, f:Bacino ; skos:inScheme v:bacini ; skos:prefLabel "Cinque"@it ; skos:notation "5" .
      f:haMolo a owl:ObjectProperty ; rdfs:label "ha molo"@it ; rdfs:isDefinedBy f: ; rdfs:domain f:Faro ; rdfs:range f:Molo .
      f:haApprodo a owl:ObjectProperty ; rdfs:label "ha approdo"@it ; rdfs:isDefinedBy f: ;
        rdfs:domain [ owl:unionOf (f:Faro f:Molo) ] ; rdfs:range f:Approdo .
      f:haPorto a owl:ObjectProperty ; rdfs:label "ha porto"@it ; rdfs:isDefinedBy f: ; rdfs:domain f:Approdo ; rdfs:range f:Porto .
      f:haLampada a owl:ObjectProperty ; rdfs:label "ha tipologia lampada"@it ; rdfs:isDefinedBy f: ; rdfs:domain f:Faro ; rdfs:range f:Lampada .
      f:Pattern a owl:Class ; rdfs:label "Modello di faro costiero presidiato"@it ; rdfs:isDefinedBy f: .
      f:hasPattern a owl:ObjectProperty ; rdfs:label "ha modello di faro costiero presidiato"@it ; rdfs:isDefinedBy f: ;
        rdfs:domain f:Faro ; rdfs:range f:Pattern .
      f:haOttica a owl:ObjectProperty ; rdfs:label "ha ottica"@it ; rdfs:isDefinedBy f: ; rdfs:domain f:Faro ; rdfs:range f:Ottica ;
        f:hasControlledVocabulary v:altrove .
      f:haGuardiano a owl:ObjectProperty ; rdfs:label "ha guardiano"@it ; rdfs:isDefinedBy f: ; rdfs:domain f:Faro ; rdfs:range f:Guardiano .
      f:haCosa a owl:ObjectProperty ; rdfs:label "ha cosa"@it ; rdfs:isDefinedBy f: ; rdfs:domain f:Faro ; rdfs:range f:Cosa .
      f:colore a owl:DatatypeProperty ; rdfs:label "colore"@it ; rdfs:isDefinedBy f: ; rdfs:domain f:Faro ; rdfs:range xsd:string .
      f:fondale a owl:DatatypeProperty ; rdfs:label "fondale"@it ; rdfs:isDefinedBy f: ; rdfs:domain f:Porto ; rdfs:range xsd:string .
      f:stazza a owl:DatatypeProperty ; rdfs:label "stazza"@it ; rdfs:isDefinedBy f: ; rdfs:domain f:Porto ; rdfs:range xsd:string .
      v:porti a skos:ConceptScheme ; rdfs:label "Porti"@it .
      v:p1 a skos:Concept, f:Porto ; skos:inScheme v:porti ; skos:prefLabel "Uno"@it ; skos:notation "1" .
      v:lampade a skos:ConceptScheme ; rdfs:label "Lampade"@it .
      v:l1 a skos:Concept, f:Lampada ; skos:inScheme v:lampade ; skos:prefLabel "Due"@it ; skos:notation "2" .
      v:modelli a skos:ConceptScheme ; rdfs:label "Modelli"@it .
      v:m1 a skos:Concept, f:Pattern ; skos:inScheme v:modelli ; skos:prefLabel "Quattro"@it ; skos:notation "4" .
      v:ottiche a skos:ConceptScheme ; rdfs:label "Ottiche"@it .
      v:o1 a skos:Concept, f:Ottica ; skos:inScheme v:ottiche ; skos:prefLabel "Tre"@it ; skos:notation "3" .
      """;
  private static ColumnIndex index;
  private static Map<String,ColumnIndex.Term> terms;

  static OntopiaMirrorProvider mirror(Path dir) throws java.io.IOException {
    var graph=new StringBuilder(GRAPH);
    for (int i=0;i<=AssessmentRules.MAX_SCHEMES;i++) graph.append("v:s%1$d a skos:ConceptScheme . v:c%1$d a skos:Concept, f:Cosa ; skos:inScheme v:s%1$d .\n".formatted(i));
    return RowModelMirror.load(dir,graph.toString());
  }

  @BeforeAll static void build(@TempDir Path temp) throws Exception {
    var provider=mirror(temp.resolve("fari"));
    terms=project(OntopiaRelease.prepare(provider,true),provider);
    index=new ColumnIndex(terms,GENERICS);
  }

  private static Result find(ColumnIndex index,Intent intent) {
    return index.search(new Request(SET,F+"Faro",3,5,List.of(intent))).results().getFirst();
  }

  private static List<List<String>> paths(String title) {
    return find(index,intent(title)).hits().stream().map(Hit::path).toList();
  }

  private static boolean link(List<String> path) { return terms.get(path.getLast()).kind()==ColumnIndex.Kind.LINK; }

  @Test void nativeEnumAndUnitSurviveColumnRanking() throws Exception {
    var all=new HashMap<>(terms);
    var vector=RowModelJson.JSON.readTree(getClass().getResourceAsStream("/review-batch/term-details.json"));
    String category="urn:ouf:structure", unit="urn:ouf:unit";
    String scheme=vector.at("/hitDetails/1/vocabularyRef").asText();
    var codec=new it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec(
        new it.comune.trieste.ouf.semantic.domain.SafeRdfParser());
    for (String id : List.of(category,unit)) {
      var definition=RowModelJson.JSON.createObjectNode();
      definition.putArray("domainRefs").add(F+"Faro");
      if (id.equals(category)) definition.put("vocabularyRef",scheme);
      else definition.put("datatype",vector.at("/terms/0/definition/datatype").asText())
          .set("unit",vector.at("/terms/0/definition/unit"));
      var model=codec.nativeView(id,"PROPERTY",null,null,definition);
      try {
        all.put(id,ColumnIndex.project(id,UUID.randomUUID(),"1.0.0","PROPERTY",
            Map.of("it",id.equals(category)?"Materiale":"Quantità"),model,null,all.keySet(),
            p -> List.of(new RowModelIndex.Scheme(org.apache.jena.vocabulary.SKOS.Concept.getURI(),
                scheme,"Materiali"))));
      } finally { model.close(); }
    }
    var catalog=new ColumnIndex(all,GENERICS);
    var number=new Intent("n","Quantità",List.of("it"),TableDiscovery.DataType.INTEGER,Shape.INTEGER,false,null);
    var json=RowModelJson.JSON;
    var legacy=json.valueToTree(catalog.search(new Request(SET,F+"Faro",3,5,List.of(intent("materiale"),number))));
    assertThat(legacy.findValues("semanticId")).hasSizeGreaterThanOrEqualTo(2);
    assertThat(legacy.findValues("unit")).isEmpty();
    assertThat(legacy.findValues("vocabularyRef")).isEmpty();
    var args=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(getClass().getResourceAsStream("/column-request.json"));
    args.put("rowClassRef",F+"Faro").set("includeTermDetails",vector.get("includeTermDetails"));
    ((com.fasterxml.jackson.databind.node.ObjectNode)args.at("/intents/0")).put("intent","materiale");
    assertThat(catalog.search(parse(args)).results().getFirst().hits().getFirst().vocabularyRef())
        .isEqualTo(scheme);
    var details=catalog.search(new Request(SET,F+"Faro",3,5,List.of(number),true));
    var hit=details.results().getFirst().hits().getFirst();
    assertThat(json.valueToTree(hit).get("unit")).isEqualTo(vector.at("/hitDetails/0/unit"));
    assertThat(json.valueToTree(hit).has("vocabularyRef")).isFalse();
    assertThat(hit.revisionId()).isEqualTo(all.get(unit).revision());
    assertThat(catalog.search(new Request(SET,F+"Faro",3,5,List.of(number),true))).isEqualTo(details);
    args.put("includeTermDetails",false);
    assertThat(json.valueToTree(catalog.search(parse(args))).findValues("vocabularyRef")).isEmpty();
    args.put("includeTermDetails","true");
    assertThatThrownBy(() -> parse(args)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void onlyActiveSelectiveVocabulariesMakeADestination() {
    assertThat(terms.values()).filteredOn(ColumnIndex.Term::vocabulary).extracting(ColumnIndex.Term::iri)
        .containsExactlyInAnyOrder(F+"haPorto",F+"haLampada",F+"hasPattern",F+"haBacino");
  }

  @Test void aCategoryIsProposedBeforeItsTexts() {
    var hits=find(index,intent("tipologia lampada")).hits();
    assertThat(hits.getFirst().path()).containsExactly(F+"haLampada");
    assertThat(hits.getFirst().semanticId()).isEqualTo(F+"haLampada");
    assertThat(hits.getFirst().revisionId()).isEqualTo(terms.get(F+"haLampada").revision());
    assertThat(hits.getFirst().reader()).isEqualTo("IDENTITY");
    assertThat(hits.getFirst().reasons()).contains("LINK_LABEL","CLASS_LABEL");
    assertThat(hits).extracting(Hit::path).contains(List.of(F+"haLampada",GENERICS.name()),List.of(F+"haLampada",GENERICS.identifier()));
  }

  @Test void theTitleNeedNotRepeatWhatTheRowIs() {
    assertThat(paths("modello")).startsWith(List.of(F+"hasPattern"));
    assertThat(paths("modello di faro costiero presidiato")).startsWith(List.of(F+"hasPattern"));
  }

  @Test void aLinkedObjectIsProposedOnceBeforeItsTexts() {
    // Going through the pier reaches the same port with a link the title does not justify.
    assertThat(paths("porto")).containsExactly(List.of(F+"haApprodo",F+"haPorto"),
        List.of(F+"haApprodo",F+"haPorto",GENERICS.identifier()),List.of(F+"haApprodo",F+"haPorto",GENERICS.name()));
    assertThat(paths("molo porto").getFirst()).containsExactly(F+"haMolo",F+"haApprodo",F+"haPorto");
    for (String title : List.of("codice porto","nome porto"))
      assertThat(paths(title).getFirst()).containsExactly(F+"haApprodo",F+"haPorto");
  }

  /** A link that also leaves its own destination would name itself twice, and one such path makes the whole answer unreadable. */
  @Test void aLinkIsNeverTakenTwice() {
    assertThat(paths("bacino")).startsWith(List.of(F+"haBacino")).allSatisfy(path -> assertThat(path).doesNotHaveDuplicates());
  }

  @Test void aRealTextRemainsText() {
    assertThat(paths("colore")).containsExactly(List.of(F+"colore"));
    assertThat(paths("fondale porto").getFirst()).containsExactly(F+"haApprodo",F+"haPorto",F+"fondale");
    assertThat(paths("fondale")).noneMatch(ColumnVocabularyTest::link);
  }

  @Test void withoutAUsableVocabularyOnlyTheTextsAreProposed() {
    // None, constrained to a missing one, and a range that says nothing about the category.
    for (String title : List.of("guardiano","ottica","cosa"))
      assertThat(paths(title)).isNotEmpty().noneMatch(ColumnVocabularyTest::link);
  }

  @Test void onlyAStringColumnThatIsNotADateCanUseAVocabulary() {
    for (var shape : Shape.values()) {
      var hits=find(index,new Intent("i","porto",List.of("it"),TableDiscovery.DataType.STRING,shape,false,shape==Shape.INTEGER ? "INTEGER_V1" : shape==Shape.DATE ? "DATE_ISO_V1" : null)).hits();
      assertThat(hits.stream().anyMatch(h -> link(h.path()))).as("%s",shape).isEqualTo(shape!=Shape.DATE);
    }
    assertThat(find(index,new Intent("i","porto",List.of("it"),TableDiscovery.DataType.INTEGER,Shape.UNCERTAIN,false,null)).hits())
        .noneMatch(h -> link(h.path()));
  }

  @Test void manyVocabulariesNeverHideTheTexts() {
    var many=new HashMap<>(terms);
    var source=terms.get(F+"haLampada");
    for (int i=0;i<7;i++) many.put(F+"altra"+i,new ColumnIndex.Term(F+"altra"+i,UUID.randomUUID(),"1",source.kind(),F,
        source.labels(),source.forms(),Set.of(),source.domains(),source.ranges(),true,
        new ColumnIndex.Meaning(source.meaning().names(),"altra "+i,0)));
    var result=find(new ColumnIndex(many,GENERICS),intent("tipologia lampada"));
    assertThat(result.hits()).hasSize(5);
    assertThat(result.hasMore()).isTrue();
    assertThat(result.hits()).filteredOn(h -> h.path().size()==1).hasSize(4);
    // The remaining text belongs to the first link.
    assertThat(result.hits().getLast().path()).startsWith(result.hits().getFirst().path().getFirst());
  }

  @Test void aVocabularyThatIsNotReadyIsAWait() {
    var catalog=org.mockito.Mockito.mock(RowModelCatalog.class);
    var view=new RowModelCatalog.View(new RowModelCatalog.Catalog("v1",SET,"hash"),"g");
    var release=new RowModelCatalog.Release(new RowModelCatalog.Pins(1,"hash","mirror"),view,new byte[0],null);
    org.mockito.Mockito.when(catalog.live()).thenReturn(true);
    org.mockito.Mockito.when(catalog.snapshot()).thenReturn(release);
    try (var search=new ColumnSearch(null,RowModelJson.JSON,Optional.of(catalog),GENERICS.name(),GENERICS.identifier(),true)) {
      assertThatThrownBy(() -> search.load(new ColumnSearch.Key(SET,"g",Map.of()))).isInstanceOf(RowModelCatalog.Temporary.class);
      assertThatThrownBy(() -> search.load(new ColumnSearch.Key(SET,"old",Map.of()))).isInstanceOf(RowModelRemote.Stale.class);
    }
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.PublishedCompatibilityTest.fits;
import static it.comune.trieste.ouf.semantic.application.PublishedHierarchyTest.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import org.apache.jena.vocabulary.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Search, assessment and final verifier share one reading of class unions. */
class ClassUnionTest {
  private static final String ROW = NS+"Child", ID = NS+"segnale";
  private static final String PREFIX = "@prefix rdf: <"+RDF.getURI()+"> .\n@prefix xsd: <"+XSD.xstring.getNameSpace()+"> .\n";

  private static OntopiaMirrorProvider mirror(Path dir, String extra, boolean live) throws Exception {
    RowModelMirror.load(dir, PREFIX+TREE+extra);
    return new OntopiaMirrorProvider(RowModelMirror.settings(dir), live);
  }

  private static SemanticDiscoveryProvider.SearchResult search(OntopiaMirrorProvider provider, String row) {
    return provider.searchWithNamespaceFilter(new SemanticDiscoveryProvider.Query("PROPERTY", "segnale", List.of("it"),
        Instant.now().plusSeconds(60), new SemanticDiscoveryProvider.Context(row, List.of()))).fetched();
  }

  private static String verify(RowModelIndex index, String iri, String row, String value) {
    try {
      if (value == null) index.literal(iri, new RowModelIndex.Subject(row, false), false);
      else index.step(iri, row, value, false);
      return null;
    } catch (RowModelIndex.Violation violation) { return violation.code; }
  }

  private static AssessmentRules.Result evaluate(TableOntology table, List<String> path, String row, String value) {
    var type = value == null ? DataType.STRING : DataType.IRI;
    var context = new AssessContext(new Profile("id",1,"table:0",HASH,HASH),HASH,row,HASH,
        new TargetProfile(0,"row",type,1L,0L,value),null,null);
    var request = new AssessRequest("test",1L,new CandidateRef(null,null,UUID.randomUUID()),
        new Target(0,"row",path,new Transform("IDENTITY",1,JSON.createObjectNode())));
    return AssessmentRules.evaluate(table,request,context,table.property(path.getLast()),true);
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(delimiter = '|', value = {
      "direct member            | [ a owl:Class ; owl:unionOf (x:Child x:Other) ]                            | true",
      "subclass of a member     | [ a owl:Class ; owl:unionOf (x:Other x:Root) ]                             | true",
      "owl:Thing member         | [ owl:unionOf (x:Other owl:Thing) ]                                        | true",
      "unrelated class          | [ a owl:Class ; owl:unionOf (x:Other x:Strumento) ]                        | false",
      "named and union          | x:Root, [ a owl:Class ; owl:unionOf (x:Child x:Other) ]                    | true",
      "union hides no domain    | x:Other, [ a owl:Class ; owl:unionOf (x:Child x:Parent) ]                  | false",
      "both unions hold         | [ owl:unionOf (x:Child x:Other) ], [ owl:unionOf (x:Parent x:Strumento) ]  | true",
      "one union fails          | [ owl:unionOf (x:Child x:Other) ], [ owl:unionOf (x:Other x:Strumento) ]   | false",
      "nested union             | [ owl:unionOf (x:Child [ a owl:Class ; owl:unionOf (x:Other x:Parent) ]) ] | false",
      "nested intersection      | [ owl:unionOf (x:Child [ owl:intersectionOf (x:Other x:Parent) ]) ]        | false",
      "intersection             | [ a owl:Class ; owl:intersectionOf (x:Child x:Parent) ]                    | false",
      "complement               | [ a owl:Class ; owl:complementOf x:Other ]                                 | false",
      "restriction              | [ a owl:Restriction ; owl:onProperty x:focale ; owl:minCardinality 1 ]     | false",
      "union with a restriction | [ owl:unionOf (x:Child x:Other) ; owl:onProperty x:focale ]                | false",
      "empty union              | [ a owl:Class ; owl:unionOf () ]                                           | false",
      "missing list             | [ a owl:Class ]                                                            | false",
      "unfinished list          | [ owl:unionOf [ rdf:first x:Child ] ]                                      | false",
      "forked list              | [ owl:unionOf [ rdf:first x:Child, x:Other ; rdf:rest () ] ]               | false",
      "literal member           | [ owl:unionOf (x:Child 'Parent') ]                                         | false",
      "cycle                    | _:u                                                                        | false",
  })
  void everyConsumerReadsTheSameDomain(String name, String domain, boolean expected, @TempDir Path temp) throws Exception {
    String extra = "x:segnale a owl:DatatypeProperty ; rdfs:label \"Segnale\"@it ; rdfs:range xsd:string ; rdfs:domain "
        +domain+" .\n"+(name.equals("cycle") ? "_:u owl:unionOf _:l . _:l rdf:first x:Child ; rdf:rest _:l .\n" : "");
    var provider = mirror(temp.resolve("mirror"),extra,true);
    var table = new TableOntology(provider,true);
    var term = table.property(ID);
    assertThat(search(provider,ROW).candidates()).extracting(c -> c.canonicalUri()).as("search")
        .isEqualTo(expected ? List.of(ID) : List.of());
    assertThat(AssessmentRules.match(table,term,ROW,null) != null).as("published search").isEqualTo(expected);
    assertThat(fits(table,term,ROW,null,DataType.STRING)).as("assessment").isEqualTo(expected);
    assertThat(verify(new RowModelIndex(provider).forV2(),ID,ROW,null) == null).as("verifier").isEqualTo(expected);

    // With the switch off neither the search nor the receipt changes.
    var off = new OntopiaMirrorProvider(RowModelMirror.settings(temp.resolve("mirror")));
    assertThat(search(off,ROW).candidates()).isEmpty();
    assertThat(search(off,ROW).diagnostics().explanation()).contains("dominio assente o non risolto: 1.");
    var historical = evaluate(new TableOntology(off,false),List.of(ID),ROW,null);
    assertThat(historical.gaps()).containsExactly("DOMAIN_EXPRESSION_UNRESOLVED");
    assertThat(off.checkpointIdentity()).isNotEqualTo(provider.checkpointIdentity());
    assertThat(new TableOntology(off,false).generation()).isEqualTo(table.generation());
    assertThat(table.csvCandidate(ID,"PROPERTY").ontologyProvenance())
        .isEqualTo(new TableOntology(off,false).csvCandidate(ID,"PROPERTY").ontologyProvenance());
  }

  @Test void receiptKeepsTheUnionAndTheMemberThatSatisfiesIt(@TempDir Path temp) throws Exception {
    var table = new TableOntology(mirror(temp.resolve("mirror"),"""
        x:segnale a owl:DatatypeProperty ; rdfs:range xsd:string ; rdfs:domain x:Root, [ owl:unionOf (x:Other x:Parent) ] .
        """,true),true);
    assertThat(table.property(ID).domains()).containsExactly(NS+"Root");
    var result = evaluate(table,List.of(ID),ROW,null);
    assertThat(result.verdict()).isEqualTo(Verdict.FIT);
    var union = result.evidence().stream().filter(e -> e.code().equals("ASSERTED_DOMAIN_UNION")).toList();
    assertThat(union).singleElement().satisfies(e -> assertThat(JSON.valueToTree(e.details()).path("unionOf"))
        .isEqualTo(JSON.valueToTree(List.of(NS+"Other",NS+"Parent"))));
    assertThat(result.evidence()).filteredOn(e -> e.code().equals("DOMAIN_UNION_MEMBER")).singleElement()
        .satisfies(e -> assertThat(JSON.valueToTree(e.details()).path("classRef").asText()).isEqualTo(NS+"Parent"));
    assertThat(result.evidence()).filteredOn(e -> e.code().equals("ASSERTED_DOMAIN")).hasSize(1);
  }

  @Test void unionRangeAcceptsAProvenValueButNeverProvesTheNextStep(@TempDir Path temp) throws Exception {
    var provider = mirror(temp.resolve("mirror"),"""
        x:segnale a owl:ObjectProperty ; rdfs:domain x:Child ; rdfs:range [ owl:unionOf (x:Parent x:Strumento) ] .
        x:testo a owl:DatatypeProperty ; rdfs:domain x:Child ; rdfs:range [ owl:unionOf (xsd:string xsd:date) ] .
        x:via a owl:ObjectProperty ; rdfs:range x:Strumento ; rdfs:domain [ owl:unionOf (x:Parent x:Other) ] .
        """,true);
    var table = new TableOntology(provider,true);
    var index = new RowModelIndex(provider).forV2();
    for (var value : Map.of(ROW,true,NS+"Strumento",true,NS+"Root",true,NS+"Other",false,NS+"Occultazione",false).entrySet()) {
      assertThat(fits(table,table.property(ID),ROW,value.getKey(),DataType.IRI)).as(value.getKey()).isEqualTo(value.getValue());
      assertThat(verify(index,ID,ROW,value.getKey()) == null).as(value.getKey()).isEqualTo(value.getValue());
    }
    assertThat(table.csvTerms(ROW,List.of(ID),NS+"Strumento")).extracting(CsvTerm::iri)
        .containsExactly(ROW,ID,NS+"Strumento");
    // focale belongs to Strumento, only one of the two alternatives.
    assertThat(evaluate(table,List.of(ID,NS+"focale"),ROW,null).gaps()).containsExactly("RANGE_EXPRESSION_UNRESOLVED");
    assertThat(evaluate(table,List.of(NS+"testo"),ROW,null).gaps()).containsExactly("RANGE_EXPRESSION_UNRESOLVED");
    assertThat(verify(index,NS+"testo",ROW,null)).isEqualTo("RANGE_UNRESOLVED");
    // A union domain is sound on a link: only its gaps on the terminal remain.
    assertThat(evaluate(table,List.of(NS+"via",NS+"focale"),ROW,null).reasons()).containsExactly("RANGE_TYPE_INCOMPATIBLE");
    var via = table.property(NS+"via");
    assertThat(DiscoveryAssessmentService.provesLink(via,via)).isTrue();
    assertThat(DiscoveryAssessmentService.provesLink(via,new TableOntology.Term(via.iri(),via.type(),via.rdfTypes(),
        ClassExpressions.named(Set.of(NS+"Parent",NS+"Other")),via.range(),via.release()))).isFalse();
  }

  @Test void unionIsNoEvidenceForTheClassOfTheRow(@TempDir Path temp) throws Exception {
    for (boolean union : List.of(false,true)) {
      var table = new TableOntology(mirror(temp.resolve("m"+union),
          "x:segnale a owl:DatatypeProperty ; rdfs:label \"Segnale\"@it ; rdfs:range xsd:string ; rdfs:domain "
          +(union ? "[ owl:unionOf (x:Child x:Other) ]" : "x:Child")+" .\n",true),true);
      var request = new RowClassesRequest("test",new Profile("id",1,"table:0",HASH,HASH),HASH,
          new ProfileSummary(1L,List.of(new Column(0,"segnale",DataType.STRING,1L))),List.of());
      assertThat(table.rowClasses(request).candidates()).extracting(RowClass::classRef)
          .isEqualTo(union ? List.of() : List.of(ROW));
    }
  }

  @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="mirror.dir", matches=".+")
  void everyUnionOfTheMirrorAgreesOnEveryClass() {
    var provider = new OntopiaMirrorProvider(fullMirrorSettings(),true);
    var table = new TableOntology(provider,true);
    var index = new RowModelIndex(provider).forV2();
    var classes = MirrorTerms.all(provider).filter(t -> t.artifactType().equals("CLASS")).map(t -> t.canonicalUri()).sorted().toList();
    var active = classes.stream().filter(c -> { try { index.checkClass(c); return true; }
        catch (RowModelIndex.Violation v) { return false; } }).toList();
    var hop = MirrorTerms.domainSearch(provider);
    var domains = new TreeSet<String>();
    var complete = new TreeSet<String>();
    var unions = new TreeSet<String>();
    var differences = new TreeSet<String>();
    var residual = new TreeMap<String,Set<String>>();
    for (var candidate : MirrorTerms.all(provider).filter(t -> t.artifactType().equals("PROPERTY")).toList()) {
      var term = table.property(candidate.canonicalUri());
      if (!term.domain().anonymous()) continue;
      unions.add(term.iri());
      assertThat(term.domain().union()).as(term.iri()).isTrue();
      for (String row : active) {
        boolean assessed = AssessmentRules.match(table,term,row,null) != null;
        if (hop.test(row,term.iri()) != assessed) differences.add("search "+term.iri()+" "+row);
        if (term.range().declarations() == null || term.range().declarations().isEmpty()) {
          // Both stop on the value before any decision on the class of the row.
          assertThat(verify(index,term.iri(),row,term.objectProperty() ? row : null)).isEqualTo("RANGE_UNRESOLVED");
          if (assessed) {
            domains.add(term.iri());
            residual.computeIfAbsent("RANGE_UNRESOLVED",k -> new TreeSet<>()).add(term.iri());
          }
          continue;
        }
        String code = verify(index,term.iri(),row,term.objectProperty() ? row : null);
        boolean verified = code == null || code.startsWith("RANGE");
        if (assessed != verified) differences.add(code+" "+term.iri()+" "+row);
        if (!assessed || !verified) continue;
        domains.add(term.iri());
        // Now the whole proof, with a value that the first declared range should accept.
        String range = term.range().declarations().getFirst().iterator().next();
        String value = term.objectProperty() ? table.hasClass(range) ? range : row : null;
        var type = value != null ? DataType.IRI : Arrays.stream(DataType.values()).filter(t -> t != DataType.IRI
            && AssessmentRules.acceptsLiteral(t,AssessmentRules.expectedLiteral(t,range,true)) && t != DataType.UNKNOWN)
            .findFirst().orElse(DataType.UNKNOWN);
        boolean fit = fits(table,term,row,value,type);
        String last = verify(index,term.iri(),row,value);
        if (fit && last == null) complete.add(term.iri());
        else residual.computeIfAbsent(fit+"/"+last+" "+(value == null ? range : ""),k -> new TreeSet<>()).add(term.iri());
      }
    }
    System.out.printf("Unions=%d domain=%d complete=%d classes=%d/%d differences=%s%n",
        unions.size(),domains.size(),complete.size(),active.size(),classes.size(),differences);
    residual.forEach((code,terms) -> System.out.printf("Unions residual %s: %d %s%n",code,terms.size(),terms));
    assertThat(unions).hasSize(165);
    assertThat(differences).isEmpty();
    assertThat(domains).isEqualTo(unions);
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.CsvReaderProofs.XSD;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.assertThat;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.application.ColumnMeaning.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Any text is a lexical xsd:anyURI (XSD 1.1, part 2, 3.3.17). It is accepted as it is, and the receipt says so. */
class TextAddressTest {
  private static final String NS = OntopiaReleaseTest.B, ROW = NS+"Opera", TERM = NS+"brillio", HASH = "a".repeat(64);

  private static OntopiaMirrorProvider mirror(Path dir, String range) throws Exception {
    return RowModelMirror.load(dir, OntopiaReleaseTest.TTL+"""
        @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
        m:brillio a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:label "Brillio"@it ;
          rdfs:domain m:Opera ; rdfs:range\s"""+range+" .\n");
  }

  private static AssessmentRules.Result assess(TableOntology table, String row, List<String> path, DataType type, long invalid) {
    var profile = new TargetProfile(0,"row",type,2L,invalid,null);
    var context = new AssessContext(new Profile("id",1,"table:0",HASH,HASH),HASH,row,HASH,profile,null,null);
    var target = new Target(0,"row",path,new Transform("IDENTITY",1,RowModelJson.JSON.createObjectNode()));
    var request = new AssessRequest("test",1L,new CandidateRef(null,null,UUID.randomUUID()),target);
    return AssessmentRules.evaluate(table,request,context,table.property(path.getLast()),true);
  }

  private static List<Evidence> address(AssessmentRules.Result result) {
    return result.evidence().stream().filter(e -> e.code().equals("TEXT_IN_ANY_URI")).toList();
  }

  @ParameterizedTest(name = "{index} {0} {1}")
  @CsvSource(delimiter = '|', value = {
      "xsd:anyURI                                     | STRING  | FIT          | true",
      "[ owl:unionOf (xsd:anyURI xsd:date) ]          | STRING  | FIT          | true",
      "[ owl:unionOf (xsd:anyURI m:Opera) ]           | STRING  | FIT          | true",
      "xsd:anyURI, [ owl:unionOf (xsd:string xsd:date) ] | STRING | FIT        | true",
      // A text needs no exception where text is admitted.
      "[ owl:unionOf (xsd:anyURI xsd:string) ]        | STRING  | FIT          | false",
      "[ owl:unionOf (xsd:anyURI rdfs:Literal) ]      | STRING  | FIT          | false",
      "xsd:anyURI                                     | URI     | FIT          | false",
      // Every declaration holds, and a number is not a text.
      "xsd:anyURI, xsd:date                           | STRING  | INCOMPATIBLE | true",
      "xsd:date                                       | STRING  | INCOMPATIBLE | false",
      "xsd:anyURI                                     | INTEGER | INCOMPATIBLE | false",
      "xsd:anyURI                                     | DATE    | INCOMPATIBLE | false",
      "xsd:anyURI                                     | UNKNOWN | INSUFFICIENT_EVIDENCE | false",
  })
  void textTowardsAnAddress(String range, DataType type, Verdict verdict, boolean evidence, @TempDir Path temp) throws Exception {
    var provider = mirror(temp.resolve("mirror"),range);
    var table = new TableOntology(provider,true,Map.of());
    var result = assess(table,ROW,List.of(TERM),type,0);
    assertThat(result.verdict()).as(result.toString()).isEqualTo(verdict);
    assertThat(address(result)).hasSize(evidence ? 1 : 0);
    for (var e : address(result)) {
      assertThat(e.ordinal()).isZero();
      assertThat(e.details()).isEqualTo(Map.of("rangeIri",XSD+"anyURI","dataType",DataType.STRING,
          "converted",false,"addressChecked",false));
    }
    // Only a receipt that needed the rule names it. The others keep their version and their key.
    var target = new Target(0,"row",List.of(TERM),new Transform("IDENTITY",1,RowModelJson.JSON.createObjectNode()));
    var term = table.property(TERM);
    String before = AssessmentRules.version(table,target,term);
    assertThat(result.version(before)).isEqualTo(evidence ? "d129-assess-v8" : before);
    assertThat(result.version("d129-assess-v6")).isEqualTo(evidence ? "d129-assess-v9" : "d129-assess-v6");
  }

  @Test void withoutTheAutomaticRulesNothingChanges(@TempDir Path temp) throws Exception {
    var provider = mirror(temp.resolve("mirror"),"xsd:anyURI");
    for (var table : List.of(new TableOntology(provider,true),new TableOntology(provider,false))) {
      var result = assess(table,ROW,List.of(TERM),DataType.STRING,0);
      assertThat(result.reasons()).containsExactly("RANGE_TYPE_INCOMPATIBLE");
      assertThat(address(result)).isEmpty();
      assertThat(result.version("d129-assess-v2")).isEqualTo("d129-assess-v2");
    }
  }

  @Test void theOtherChecksRemain(@TempDir Path temp) throws Exception {
    var table = new TableOntology(mirror(temp.resolve("mirror"),"xsd:anyURI"),true,Map.of());
    assertThat(assess(table,ROW,List.of(TERM),DataType.STRING,1).reasons()).containsExactly("TARGET_VALUES_INVALID");
    assertThat(assess(table,OntopiaReleaseTest.A+"Occultazione",List.of(TERM),DataType.STRING,0).gaps())
        .containsExactly("DOMAIN_NOT_ESTABLISHED");
  }

  private static Hit find(ColumnIndex index, DataType type, Shape shape) {
    var intent = new Intent("i","brillio",List.of("it"),type,shape,false,
        shape==Shape.INTEGER ? "INTEGER_V1" : shape==Shape.DATE ? "DATE_ISO_V1" : null);
    return index.search(new Request(ColumnMeasureTest.SET,ROW,1,5,List.of(intent))).results().getFirst().hits().stream()
        .filter(h -> h.semanticId().equals(TERM)).findFirst().orElse(null);
  }

  @Test void theSearchSaysThatTheValuesAreOnlyText(@TempDir Path temp) throws Exception {
    for (var range : List.of("xsd:anyURI","[ owl:unionOf (xsd:anyURI xsd:date) ]","xsd:string")) {
      var provider = mirror(temp.resolve("m"+Integer.toHexString(range.hashCode())),range);
      var index = new ColumnIndex(ColumnMeasureTest.project(OntopiaRelease.prepare(provider,true)),ColumnMeasureTest.GENERICS);
      boolean address = range.contains("anyURI");
      for (var shape : List.of(Shape.TEXT,Shape.UNCERTAIN)) {
        var hit = find(index,DataType.STRING,shape);
        assertThat(hit.reader()).isEqualTo("IDENTITY");
        // The person reads "the format suggests a text" and not "the type is compatible".
        assertThat(hit.reasons().contains("TEXT_SHAPE")).as(range).isEqualTo(address);
        assertThat(hit.reasons()).doesNotContain("TYPE_COMPATIBLE");
      }
      // A column of whole numbers is no address.
      if (range.equals("xsd:anyURI")) for (var shape : List.of(Shape.INTEGER,Shape.CODE,Shape.DATE))
        assertThat(find(index,DataType.STRING,shape)).isNull();
      // Dates read as dates on the same union are not text.
      else if (address) assertThat(find(index,DataType.STRING,Shape.DATE)).satisfies(hit -> {
        assertThat(hit.reader()).isEqualTo("DATE_ISO_V1");
        assertThat(hit.reasons()).contains("TYPE_COMPATIBLE").doesNotContain("TEXT_SHAPE");
      });
      if (address) assertThat(find(index,DataType.URI,Shape.UNCERTAIN).reasons())
          .contains("TYPE_COMPATIBLE").doesNotContain("TEXT_SHAPE");
    }
  }

  @Test @EnabledIfSystemProperty(named = "column.mirror.dir", matches = ".+")
  void theEmailOfAnOnlineContactPoint() throws Exception {
    var provider = new OntopiaMirrorProvider(RowModelMirror.settings(Path.of(System.getProperty("column.mirror.dir"))),true);
    var plan = OntopiaRelease.prepare(provider,true);
    var proofs = new HashMap<String,TableOntology.Proof>();
    plan.forEach((iri,item) -> { if (item.reason()==null && !item.derivation().isEmpty()) proofs.put(iri,
        new TableOntology.Proof(UUID.randomUUID(),item.domain(),item.range(),item.derivation())); });
    var table = new TableOntology(provider,true,proofs);
    String sm = "https://w3id.org/italia/onto/SM/";
    var result = assess(table,sm+"OnlineContactPoint",List.of(sm+"hasEmail",sm+"emailAddress"),DataType.STRING,0);
    assertThat(result.verdict()).as(result.toString()).isEqualTo(Verdict.FIT);
    assertThat(address(result)).hasSize(1);
  }
}

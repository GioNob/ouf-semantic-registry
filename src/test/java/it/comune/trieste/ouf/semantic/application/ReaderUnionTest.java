package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.CsvReaderProofs.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.application.ColumnMeaning.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Search and assessment choose the same reader, and the same alternative, when a range is a union of datatypes. */
class ReaderUnionTest {
  private static final String NS = OntopiaReleaseTest.B, ROW = NS+"Opera", TERM = NS+"brillio";
  private static final String HASH = "a".repeat(64);
  private static final List<String> DAYS = List.of("2024-02-29","2026-12-24"), WHOLE = List.of("7","-12"),
      BIG = List.of("7","2147483648"), WORDS = List.of("alba","sera"), MIXED = List.of("2024-02-29","sera");
  private static final Map<String,List<String>> CELLS = Map.of("DAYS",DAYS,"WHOLE",WHOLE,"BIG",BIG,"WORDS",WORDS,"MIXED",MIXED);

  private static OntopiaMirrorProvider mirror(Path dir, String range) throws Exception {
    return RowModelMirror.load(dir, OntopiaReleaseTest.TTL+"""
        @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
        m:brillio a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:label "Brillio"@it ;
          rdfs:domain m:Opera ; rdfs:range\s"""+range+" .\n");
  }

  private static ColumnIndex index(OntopiaMirrorProvider provider) {
    return new ColumnIndex(ColumnMeasureTest.project(OntopiaRelease.prepare(provider,true)),ColumnMeasureTest.GENERICS);
  }

  private static Hit find(ColumnIndex index, String row, String term, String title, List<String> cells) {
    var c = CsvReaderProofs.column(CsvReaderProofs.PROOFS_V1,0,cells);
    int n = c.get("nonNullCount").intValue();
    var shape = c.at("/DATE_ISO_V1/validCount").intValue() == n ? Shape.DATE
        : c.at("/INTEGER_V1/validCount").intValue() == n ? Shape.INTEGER : Shape.UNCERTAIN;
    var intent = new Intent("i",title,List.of("it"),DataType.STRING,shape,
        c.at("/INTEGER_V1/outsideIntCount").intValue() > 0,
        shape == Shape.DATE ? DATE : shape == Shape.INTEGER ? INTEGER : null);
    return index.search(new Request(ColumnMeasureTest.SET,row,1,5,List.of(intent))).results().getFirst().hits().stream()
        .filter(h -> h.semanticId().equals(term)).findFirst().orElse(null);
  }

  private static CsvReaderProofs proofs(List<String> cells) {
    var transport = JSON.createObjectNode().put("contract",PROOFS_V1);
    transport.putArray("columns").add(CsvReaderProofs.column(CsvReaderProofs.PROOFS_V1,0,cells).put("columnHash","sha256:"+HASH));
    return new CsvReaderProofs(transport,hash(transport));
  }

  private static Target target(String term, String reader, CsvReaderProofs proofs) {
    var args = JSON.createObjectNode();
    if (CsvReaderProofs.reader(reader)) args.put("proofHash",proofs.digest());
    return new Target(0,"row",List.of(term),new Transform(reader,1,args));
  }

  @Test void declaredWktHasItsOwnAssessmentAndNeedsBothParameters(@TempDir Path temp) throws Exception {
    var provider = mirror(temp.resolve("geometry"), "<http://www.opengis.net/ont/geosparql#geoJSONLiteral>");
    var table = new TableOntology(provider, true, Map.of());
    var profile = new TargetProfile(0,"row",DataType.GEOMETRY,155L,1L,null);
    var context = new AssessContext(new Profile("id",1,"table:0",HASH,HASH),HASH,ROW,HASH,profile,null,null);
    var args = JSON.createObjectNode().put("crs","EPSG:32633").put("sourceAxisOrder","XY");
    var target = new Target(0,"row",List.of(TERM),new Transform("WKT_V1",1,args));
    var request = new AssessRequest("test",1L,new CandidateRef(null,null,UUID.randomUUID()),target);
    var term = table.property(TERM);
    assertThat(AssessmentRules.version(table,target,term)).isEqualTo("d129-assess-v10");
    assertThat(AssessmentRules.evaluate(table,request,context,term,true).verdict()).isEqualTo(Verdict.FIT);
    assertThat(AssessmentRules.match(table,term,ROW,RowGeometry.RANGE)).isNotNull();
    args.remove("crs");
    assertThat(AssessmentRules.evaluate(table,request,context,term,true).verdict()).isNotEqualTo(Verdict.FIT);
    var identity = new AssessRequest("test",1L,request.candidate(),target(TERM,"IDENTITY",null));
    assertThat(AssessmentRules.evaluate(table,identity,context,term,true).verdict()).isNotEqualTo(Verdict.FIT);
  }

  private static AssessmentRules.Result assess(TableOntology table, String row, String term, String reader, List<String> cells) {
    var proofs = proofs(cells);
    var c = proofs.transport().at("/columns/0");
    var type = reader.equals(INTEGER) ? DataType.INTEGER : reader.equals(DATE) ? DataType.DATE : DataType.STRING;
    var profile = new TargetProfile(0,"row",type,c.get("nonNullCount").longValue(),
        c.path(reader).path("invalidCount").longValue(),null);
    var context = new AssessContext(new Profile("id",1,"table:0",HASH,HASH),HASH,row,HASH,profile,null,null);
    var request = new AssessRequest("test",1L,new CandidateRef(null,null,UUID.randomUUID()),target(term,reader,proofs));
    return AssessmentRules.evaluate(table,request,context,table.property(term),true,proofs);
  }

  @ParameterizedTest(name = "{index} {0} {1}")
  @CsvSource(delimiter = '|', value = {
      // The order of the alternatives never matters.
      "DAYS  | [ owl:unionOf (xsd:time xsd:dateTime xsd:date) ]                         | DATE_ISO_V1 | date    | FIT",
      "DAYS  | [ owl:unionOf (xsd:date) ]                                               | DATE_ISO_V1 | date    | FIT",
      "DAYS  | [ owl:unionOf (xsd:string xsd:date) ]                                    | DATE_ISO_V1 | date    | FIT",
      "DAYS  | xsd:date, [ owl:unionOf (xsd:date xsd:dateTime) ]                        | DATE_ISO_V1 | date    | FIT",
      "DAYS  | [ owl:unionOf (xsd:date xsd:time) ], [ owl:unionOf (xsd:date xsd:int) ]  | DATE_ISO_V1 | date    | FIT",
      "DAYS  | [ owl:unionOf (xsd:date rdfs:Literal) ]                                  | DATE_ISO_V1 | date    | FIT",
      "WHOLE | [ owl:unionOf (xsd:date xsd:integer) ]                                   | INTEGER_V1  | integer | FIT",
      "WHOLE | [ owl:unionOf (xsd:date xsd:int) ]                                       | INTEGER_V1  | int     | FIT",
      "BIG   | [ owl:unionOf (xsd:int xsd:integer) ]                                    | INTEGER_V1  | integer | FIT",
      // An alternative nobody can read leaves a doubt.
      "DAYS  | [ owl:unionOf (xsd:date m:Opera) ]                                       | IDENTITY    |         | INSUFFICIENT_EVIDENCE",
      "DAYS  | [ owl:unionOf (xsd:dateTime m:Opera) ]                                   | IDENTITY    |         | INSUFFICIENT_EVIDENCE",
      // The single range is what it was.
      "DAYS  | xsd:date                                                                 | DATE_ISO_V1 | date    | FIT",
      // A day never becomes an instant.
      "DAYS  | [ owl:unionOf (xsd:dateTime xsd:time) ]                                  |             |         | INCOMPATIBLE",
      "WHOLE | [ owl:unionOf (xsd:date xsd:dateTime) ]                                  |             |         | INCOMPATIBLE",
      "BIG   | [ owl:unionOf (xsd:int xsd:date) ]                                       |             |         | INSUFFICIENT_EVIDENCE",
  })
  void searchAndAssessmentAgreeOnTheAlternative(String cells, String range, String reader, String member, Verdict verdict,
      @TempDir Path temp) throws Exception {
    var values = CELLS.get(cells);
    var provider = mirror(temp.resolve("mirror"),range);
    var table = new TableOntology(provider,true,Map.of());
    var hit = find(index(provider),ROW,TERM,"brillio",values);
    if (reader == null) assertThat(hit).isNull();
    else {
      assertThat(hit.reader()).isEqualTo(reader);
      // The search never promises a type that the assessment leaves in doubt.
      assertThat(hit.reasons().contains("TYPE_COMPATIBLE")).isEqualTo(verdict == Verdict.FIT);
    }
    var result = assess(table,ROW,TERM,reader == null ? "IDENTITY" : reader,values);
    assertThat(result.verdict()).as(result.toString()).isEqualTo(verdict);
    if (member == null) return;
    var proven = result.evidence().stream().filter(e -> e.code().equals("CSV_READER_PROVEN")).toList();
    assertThat(proven).singleElement().satisfies(e -> assertThat(JSON.valueToTree(e.details()).path("rangeIri").asText())
        .isEqualTo(XSD+member));
  }

  @Test void everyOtherCheckOfTheReaderHoldsInsideAUnion(@TempDir Path temp) throws Exception {
    var table = new TableOntology(mirror(temp.resolve("mirror"),
        "[ owl:unionOf (xsd:date xsd:dateTime xsd:time xsd:int) ]"),true,Map.of());
    assertThat(assess(table,ROW,TERM,DATE,MIXED).reasons()).contains("TARGET_VALUES_INVALID").doesNotContain("RANGE_TYPE_INCOMPATIBLE");
    assertThat(assess(table,ROW,TERM,DATE,MIXED).verdict()).isEqualTo(Verdict.INCOMPATIBLE);
    assertThat(assess(table,ROW,TERM,DATE,List.of("")).gaps()).contains("VALUE_EVIDENCE_MISSING");
    assertThat(assess(table,ROW,TERM,INTEGER,BIG).reasons()).containsExactly("CSV_INT32_OUT_OF_RANGE");
    assertThat(assess(table,ROW,TERM,INTEGER,List.of("007")).reasons()).containsExactly("CSV_READER_LEADING_ZERO");
    assertThat(assess(table,ROW,TERM,INTEGER,List.of("1".repeat(257))).gaps()).containsExactly("CSV_READER_LIMIT");
    var union = assess(table,ROW,TERM,DATE,DAYS).evidence().stream().filter(e -> e.code().equals("ASSERTED_RANGE_UNION")).toList();
    assertThat(union).singleElement().satisfies(e -> assertThat(strings(JSON.valueToTree(e.details()).path("unionOf")))
        .containsExactlyInAnyOrder(XSD+"date",XSD+"dateTime",XSD+"time",XSD+"int"));
  }

  @Test void textAndMixedDatesTowardsATemporalUnion(@TempDir Path temp) throws Exception {
    var provider = mirror(temp.resolve("mirror"),"[ owl:unionOf (xsd:date xsd:dateTime xsd:time) ]");
    var table = new TableOntology(provider,true,Map.of());
    var index = index(provider);
    for (var cells : List.of(WORDS,MIXED)) {
      var hit = find(index,ROW,TERM,"brillio",cells);
      assertThat(hit.reader()).isEqualTo("IDENTITY");
      assertThat(hit.reasons()).doesNotContain("TYPE_COMPATIBLE");
      assertThat(assess(table,ROW,TERM,"IDENTITY",cells).verdict()).isEqualTo(Verdict.INCOMPATIBLE);
    }
  }

  @Test void onlyTheReceiptsThatCanChangeNameNewRules(@TempDir Path temp) throws Exception {
    var single = mirror(temp.resolve("single"),"xsd:date");
    var union = mirror(temp.resolve("union"),"[ owl:unionOf (xsd:date xsd:dateTime) ]");
    var broken = mirror(temp.resolve("broken"),"[ owl:complementOf m:Opera ]");
    var typed = target(TERM,DATE,proofs(DAYS));
    var live = new TableOntology(union,true,Map.of());
    assertThat(AssessmentRules.version(live,typed,live.property(TERM))).isEqualTo("d129-assess-csv-typed-v2");
    assertThat(AssessmentRules.version(live,target(TERM,"IDENTITY",null),live.property(TERM))).isEqualTo("d129-assess-v5");
    for (var other : List.of(new TableOntology(single,true,Map.of()),new TableOntology(broken,true,Map.of()),
        new TableOntology(union,true),new TableOntology(union,false)))
      assertThat(AssessmentRules.version(other,typed,other.property(TERM))).isEqualTo("d129-assess-csv-typed-v1");
    // Without the automatic rules a union of datatypes stays unread, with the same receipt as before.
    for (var historical : List.of(new TableOntology(union,true),new TableOntology(union,false)))
      assertThat(assess(historical,ROW,TERM,DATE,DAYS).gaps())
          .containsExactly("DATATYPE_RANGE_UNSUPPORTED","RANGE_EXPRESSION_UNRESOLVED");
    // A property that also needs the column rules keeps that requirement under its own version.
    var revision = UUID.randomUUID();
    for (var provider : List.of(single,union)) {
      var term = new TableOntology(provider,true,Map.of()).property(TERM);
      var proof = new TableOntology.Proof(revision,ClassExpressions.NONE,term.range(),Map.of("domain",List.of("DOMAIN_UNRESTRICTED")));
      var column = new TableOntology(provider,true,Map.of(TERM,proof));
      assertThat(AssessmentRules.version(column,typed,column.property(TERM)))
          .isEqualTo(provider == union ? "d129-assess-v7" : "d129-assess-v6");
      assertThat(assess(column,ROW,TERM,DATE,DAYS).verdict()).isEqualTo(Verdict.FIT);
    }
  }

  @Test @EnabledIfSystemProperty(named = "mirror.dir", matches = ".+")
  void everyDatatypeUnionOfTheMirrorAcceptsAColumnOfDays() {
    var provider = new OntopiaMirrorProvider(PublishedHierarchyTest.fullMirrorSettings(),true);
    var plan = OntopiaRelease.prepare(provider,true);
    var index = new ColumnIndex(ColumnMeasureTest.project(plan),ColumnMeasureTest.GENERICS);
    var proofs = new HashMap<String,TableOntology.Proof>();
    plan.forEach((iri,item) -> { if (item.reason() == null && !item.derivation().isEmpty()) proofs.put(iri,
        new TableOntology.Proof(UUID.randomUUID(),item.domain(),item.range(),item.derivation())); });
    var table = new TableOntology(provider,true,proofs);
    var thing = org.apache.jena.vocabulary.OWL.Thing.getURI();
    String any = plan.entrySet().stream().filter(e -> e.getValue().reason() == null
        && e.getValue().candidate().artifactType().equals("CLASS")).map(Map.Entry::getKey).sorted().findFirst().orElseThrow();
    var checked = new TreeSet<String>();
    var skipped = new TreeSet<String>();
    plan.forEach((iri,item) -> {
      var term = item.candidate().artifactType().equals("PROPERTY") ? table.property(iri) : null;
      if (term == null || term.objectProperty() || !term.range().union()) return;
      if (item.reason() != null) { skipped.add(iri+" "+item.reason()); return; }
      var domains = term.domain().declarations();
      String first = domains.isEmpty() ? thing : domains.getFirst().iterator().next(), row = first.equals(thing) ? any : first;
      if (!table.hasClass(row) || domains.stream().anyMatch(d -> !d.contains(row) && !d.contains(thing))) {
        skipped.add(iri+" "+domains);
        return;
      }
      var label = item.candidate().labels().getOrDefault("it",item.name());
      var hit = find(index,row,iri,label,DAYS);
      if (hit != null) assertThat(hit.reader()).as(iri).isEqualTo(DATE);
      assertThat(assess(table,row,iri,DATE,DAYS).verdict()).as(iri).isEqualTo(Verdict.FIT);
      assertThat(assess(table,row,iri,"IDENTITY",WORDS).verdict()).as(iri).isEqualTo(Verdict.INCOMPATIBLE);
      checked.add(iri+(hit == null ? " (solo verifica)" : ""));
    });
    System.out.println("READER_UNION "+checked+" SKIPPED "+skipped);
    assertThat(checked).isNotEmpty();
  }
}

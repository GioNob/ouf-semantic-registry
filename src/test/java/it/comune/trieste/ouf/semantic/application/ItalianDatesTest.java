package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.CsvReaderProofs.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

/** Contract v2 of the reader proofs, beside v1. The practice names the contract, never the code. */
class ItalianDatesTest {
  private static final Path CONTRACTS = Path.of("contracts");
  private static final List<String> READERS = List.of("INTEGER_V1","DATE_ISO_V1","DATE_DMY_V1","DATE_DMY_DASH_V1");
  static final String NS = OntopiaReleaseTest.B, ROW = NS+"Opera", TERM = NS+"brillio";
  private static final String HASH = "a".repeat(64), PROFILE = "sha256:"+"b".repeat(64);

  private static ObjectNode file(String name) throws Exception { return read(Files.readAllBytes(CONTRACTS.resolve(name))); }

  static Stream<Arguments> vectors() throws Exception {
    var file = file(PROOFS_V2+"/vectors/date.json");
    assertThat(file.get("contract").asText()).isEqualTo(PROOFS_V2);
    assertThat(file.get("vectors")).hasSize(28);
    return StreamSupport.stream(file.get("vectors").spliterator(),false)
        .map(v -> Arguments.of(v.get("id").intValue()+" "+v.get("name").asText(),file.get("profileHash").asText(),v));
  }

  static ObjectNode pin(JsonNode transport) {
    var pin = JSON.createObjectNode();
    for (String key : List.of("fileHash","profileHash","unitProfileRef")) pin.set(key,transport.get(key));
    pin.set("readerProofs",transport);
    pin.putObject("typedColumns").put("contract",transport.get("contract").asText()).put("proofHash",hash(transport));
    return pin;
  }

  static ObjectNode transport(String contract, List<String> cells) {
    var s = JSON.createObjectNode().put("contract",contract).put("fileHash",PROFILE).put("profileHash",PROFILE)
        .put("rowCount",cells.size());
    s.putObject("unitProfileRef").put("unitRef","table:0");
    s.putArray("columns").add(sealed(contract,PROFILE,0,cells));
    return s;
  }

  private static CsvReaderProofs proofs(String contract, List<String> cells) {
    return CsvReaderProofs.from(pin(transport(contract,cells)),RowModelLimits.CONTRACT);
  }

  @ParameterizedTest(name = "{0}") @MethodSource("vectors")
  void everyCommonVector(String name, String profileHash, JsonNode vector) {
    var cells = strings(vector.get("cells"));
    assertThat(CsvReaderProofs.column(PROOFS_V2,0,cells)).isEqualTo(vector.get("proofsColumn"));
    var column = sealed(PROOFS_V2,profileHash,0,cells);
    assertThat(column).isEqualTo(vector.get("transportColumn"));
    var complete = READERS.stream().filter(id -> problem(column,id,id.startsWith("INTEGER") ? XSD+"integer" : XSD+"date") == null).toList();
    assertThat(complete).isEqualTo(vector.get("completeReader").isNull() ? List.of() : List.of(vector.get("completeReader").asText()));
    boolean date = !complete.isEmpty() && !complete.getFirst().equals(INTEGER);
    assertThat(!date ? "NO" : column.at("/"+complete.getFirst()+"/ambiguousCount").asInt() > 0 ? "DUBBIA" : "CERTA")
        .isEqualTo(vector.get("class").asText());
    for (int i = 0; i < cells.size(); i++) {
      var expected = vector.get("dates").get(i);
      String cell = cells.get(i);
      if (!expected.isNull()) assertThat(RowModelValues.keyPart(cell,expected.get("reader").asText())).hasToString(expected.get("value").asText());
      // The one conversion that is wider than the proof.
      else if (!cell.equals("01-01-0000")) for (String id : READERS.subList(1,4)) assertThat(RowModelValues.keyPart(cell,id)).isNull();
    }
    var transport = transport(PROOFS_V2,cells);
    var proofs = CsvReaderProofs.from(pin(transport),RowModelLimits.CONTRACT);
    proofs.verify(0,cells);
    var other = new ArrayList<>(cells);
    other.set(0,"04/03/2026".equals(cells.getFirst()) ? "" : "04/03/2026");
    assertThatThrownBy(() -> proofs.verify(0,other)).hasMessage(MISMATCH);
  }

  @ParameterizedTest @ValueSource(strings = {PROOFS_V1,PROOFS_V2})
  void theCompleteCaseOfEachContract(String contract) throws Exception {
    var c = file(contract+"/01.json");
    var transport = c.get("transport");
    assertThat(hash(transport)).isEqualTo(c.get("proofHash").asText());
    var proofs = CsvReaderProofs.from(pin(transport),RowModelLimits.CONTRACT);
    proofs.checkSource(c.get("source"));
    try (var parser = org.apache.commons.csv.CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true)
        .setDelimiter(c.at("/source/projection/delimiter").asText()).get().parse(new java.io.StringReader(c.get("csv").asText()))) {
      var rows = parser.getRecords();
      for (int i = 0; i < transport.get("columns").size(); i++) {
        int at = i;
        var cells = rows.stream().map(r -> r.get(at)).toList();
        proofs.verify(i,cells);
        assertThat(CsvReaderProofs.column(contract,i,cells)).isEqualTo(c.at("/proofs/columns/"+i));
      }
    }
  }

  // Both digests include evidence[].details.triple.release. Only that manifest pin changed
  // when the builder began attesting unclassifiedSubjects: [] for these fixtures.
  @Test void theFirstContractIsUntouched() throws Exception {
    assertThat(Files.readAllBytes(CONTRACTS.resolve(PROOFS_V2+"/vectors/v1-01.json"))).isEqualTo(Files.readAllBytes(CONTRACTS.resolve(PROOFS_V1+"/01.json")));
    // Results recorded before the second contract existed.
    var table = table("xsd:date");
    var outcomes = JSON.createArrayNode();
    for (var cells : List.of(List.of("2024-02-29","2026-12-24"),List.of("22/10/1999"),List.of("")))
      outcomes.add(JSON.<JsonNode>valueToTree(assess(table,"DATE_ISO_V1",proofs(PROOFS_V1,cells))));
    outcomes.add(JSON.<JsonNode>valueToTree(assess(table("xsd:int"),"INTEGER_V1",proofs(PROOFS_V1,List.of("7","-12")))));
    assertThat(hash(outcomes)).isEqualTo("sha256:83a56ac11314fc99e09ac2bf1cac544c1c621f77a25c5c5aff273921abc30403");
  }

  @Test void theSecondContractIsUntouched() throws Exception {
    // Results recorded before the third contract existed. An unreadable cell still refuses the column.
    var table = table("xsd:date");
    var outcomes = JSON.createArrayNode();
    var many = new ArrayList<>(Collections.nCopies(297,"22/10/1999"));
    many.addAll(List.of("n.d.","-","31/02/2026"));
    for (var cells : List.of(List.of("22/10/1999","03/04/2026"),List.of("03/04/2026"),List.of("22/10/1999","n.d."),many,List.of("")))
      outcomes.add(JSON.<JsonNode>valueToTree(assess(table,"DATE_DMY_V1",proofs(PROOFS_V2,cells))));
    outcomes.add(JSON.<JsonNode>valueToTree(assess(table,"DATE_DMY_DASH_V1",proofs(PROOFS_V2,List.of("22-10-1999")))));
    outcomes.add(JSON.<JsonNode>valueToTree(assess(table("xsd:int"),"INTEGER_V1",proofs(PROOFS_V2,List.of("7","-12","n.d.")))));
    assertThat(hash(outcomes)).isEqualTo("sha256:8a6d0df972b3f20929e6d2c7a8716f28b477a9803c1949004a1023bc303111ca");
  }

  @Test void aProofNeverMixesTheContracts() {
    var cells = List.of("22/10/1999","03/04/2026");
    for (String contract : List.of(PROOFS_V1,PROOFS_V2)) {
      var other = contract.equals(PROOFS_V1) ? PROOFS_V2 : PROOFS_V1;
      refused(contract,cells,s -> s.put("contract",other));
      refused(contract,cells,s -> s.put("contract","ouf.csv-reader-proofs.unknown"));
      var pin = pin(transport(contract,cells));
      ((ObjectNode)pin.get("typedColumns")).put("contract",other);
      assertThatThrownBy(() -> CsvReaderProofs.from(pin,RowModelLimits.CONTRACT)).hasMessage(MISMATCH);
    }
    for (String id : READERS.subList(2,4)) {
      refused(PROOFS_V2,cells,s -> ((ObjectNode)s.at("/columns/0")).remove(id));
      refused(PROOFS_V1,cells,s -> ((ObjectNode)s.at("/columns/0")).putObject(id).put("validCount",0).put("invalidCount",2).put("ambiguousCount",0));
      refused(PROOFS_V2,cells,s -> ((ObjectNode)s.at("/columns/0/"+id)).remove("ambiguousCount"));
      refused(PROOFS_V2,cells,s -> ((ObjectNode)s.at("/columns/0/"+id)).put("ambiguousCount",3));
      refused(PROOFS_V2,cells,s -> ((ObjectNode)s.at("/columns/0/"+id)).put("min","1999-10-22"));
    }
    refused(PROOFS_V2,cells,s -> ((ObjectNode)s.at("/columns/0/DATE_ISO_V1")).put("ambiguousCount",0));
    // A value has one form only.
    refused(PROOFS_V2,cells,s -> ((ObjectNode)s.at("/columns/0/DATE_DMY_DASH_V1")).put("validCount",2).put("invalidCount",0));
  }

  private static void refused(String contract, List<String> cells, Consumer<ObjectNode> change) {
    var s = transport(contract,cells);
    CsvReaderProofs.from(pin(s),RowModelLimits.CONTRACT);
    change.accept(s);
    assertThatThrownBy(() -> CsvReaderProofs.from(pin(s),RowModelLimits.CONTRACT)).hasMessage(MISMATCH);
  }

  @TempDir Path temp;

  private OntopiaMirrorProvider mirror(String range) throws Exception { return mirror(temp,range); }

  static OntopiaMirrorProvider mirror(Path temp, String range) throws Exception {
    return RowModelMirror.load(temp.resolve(definition(range)),OntopiaReleaseTest.TTL+"""
        @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
        m:brillio a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:label "Brillio"@it ;
          rdfs:domain m:Opera ; rdfs:range\s"""+range+" .\n");
  }

  private static String definition(String range) { return SemanticReadService.definitionSha256(range); }

  private TableOntology table(String range) throws Exception { return new TableOntology(mirror(range),true,Map.of()); }

  private static Target target(String reader, String digest) {
    var args = JSON.createObjectNode();
    if (digest != null) args.put("proofHash",digest);
    return new Target(0,"row",List.of(TERM),new Transform(reader,1,args));
  }

  private static AssessmentRules.Result assess(TableOntology table, String reader, CsvReaderProofs proofs) {
    return assess(table,target(reader,proofs.digest()),reader.equals(INTEGER) ? DataType.INTEGER : DataType.DATE,proofs);
  }

  private static AssessmentRules.Result assess(TableOntology table, Target target, DataType type, CsvReaderProofs proofs) {
    var c = proofs.transport().at("/columns/0");
    var profile = new TargetProfile(0,"row",type,c.get("nonNullCount").longValue(),
        c.path(target.transform().id()).path("invalidCount").longValue(),null);
    var context = new AssessContext(new Profile("id",1,"table:0",HASH,HASH),HASH,ROW,HASH,profile,null,null);
    var request = new AssessRequest("test",1L,new CandidateRef(null,null,UUID.fromString("11111111-2222-4333-8444-555555555555")),target);
    return AssessmentRules.evaluate(table,request,context,table.property(TERM),true,proofs);
  }

  private static JsonNode proven(AssessmentRules.Result result) {
    var found = result.evidence().stream().filter(e -> e.code().equals("CSV_READER_PROVEN")).toList();
    assertThat(found).as(result.toString()).hasSize(1);
    return JSON.valueToTree(found.getFirst().details());
  }

  /** The published request, with the counts of the column. */
  static ObjectNode request(String contract, List<String> cells) throws Exception {
    return request(sealed(contract,PROFILE,0,cells),cells.size());
  }

  static ObjectNode request(JsonNode counts, int rows) throws Exception {
    var args = read(Files.readAllBytes(Path.of("src/test/resources/column-request.json"))).put("rowClassRef",ROW).put("rowCount",rows);
    var intent = ((ObjectNode)args.at("/intents/0")).put("intent","brillio");
    var column = (ObjectNode)counts.deepCopy();
    var summary = ((ObjectNode)intent.get("summary")).put("nullCount",column.get("nullCount").intValue()).put("distinctCount",1);
    column.remove(List.of("ordinal","nullCount","columnHash"));
    summary.set("readers",column);
    args.putArray("intents").add(intent);
    return args;
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "22/10/1999,03/04/2026 | xsd:date                                            | DATE_DMY_V1      | 0",
      "03/04/2026,05/06/2026 | xsd:date                                            | DATE_DMY_V1      | 2",
      "22-10-1999,03-04-2026 | xsd:date                                            | DATE_DMY_DASH_V1 | 0",
      "03-04-2026,01-01-2026 | xsd:date                                            | DATE_DMY_DASH_V1 | 1",
      "22/10/1999,03/04/2026 | [ owl:unionOf (xsd:date xsd:dateTime) ]             | DATE_DMY_V1      | 0",
      "03/04/2026,05/06/2026 | [ owl:unionOf (xsd:time xsd:dateTime xsd:date) ]    | DATE_DMY_V1      | 2",
      "2024-02-29,2026-12-24 | [ owl:unionOf (xsd:date xsd:dateTime) ]             | DATE_ISO_V1      |",
      "2024-02-29,2026-12-24 | xsd:date                                            | DATE_ISO_V1      |",
  })
  void searchAndAssessmentChooseTheReaderOfTheColumn(String text, String range, String reader, Integer ambiguous) throws Exception {
    var cells = List.of(text.split(","));
    var provider = mirror(range);
    var index = new ColumnIndex(ColumnMeasureTest.project(OntopiaRelease.prepare(provider,true)),ColumnMeasureTest.GENERICS);
    var hit = index.search(ColumnMeaning.parse(request(PROOFS_V2,cells))).results().getFirst().hits().stream()
        .filter(h -> h.semanticId().equals(TERM)).findFirst().orElseThrow();
    assertThat(hit.reader()).isEqualTo(reader);
    assertThat(hit.reasons()).contains("TYPE_COMPATIBLE");
    var result = assess(new TableOntology(provider,true,Map.of()),reader,proofs(PROOFS_V2,cells));
    assertThat(result.verdict()).as(result.toString()).isEqualTo(Verdict.FIT);
    var details = proven(result);
    assertThat(details.get("contract").asText()).isEqualTo(PROOFS_V2);
    assertThat(details.get("reader").asText()).isEqualTo(reader);
    assertThat(details.get("rangeIri").asText()).isEqualTo(XSD+"date");
    // The doubt never blocks. It travels with the receipt up to the person.
    assertThat(details.has("ambiguousCount")).isEqualTo(ambiguous != null);
    if (ambiguous != null) assertThat(details.get("ambiguousCount").intValue()).isEqualTo(ambiguous);
  }

  @Test void anotherReaderOrContractIsRefused() throws Exception {
    var table = table("xsd:date");
    var cells = List.of("22/10/1999","03/04/2026");
    assertThatThrownBy(() -> assess(table,"DATE_DMY_V1",proofs(PROOFS_V1,cells))).hasMessage(CONTEXT);
    assertThat(assess(table,"DATE_DMY_DASH_V1",proofs(PROOFS_V2,cells)).reasons()).contains("TARGET_VALUES_INVALID");
    assertThat(assess(table,"DATE_DMY_V1",proofs(PROOFS_V2,List.of("22/10/1999","n.d."))).verdict()).isEqualTo(Verdict.INCOMPATIBLE);
    assertThat(assess(table("[ owl:unionOf (xsd:dateTime xsd:time) ]"),"DATE_DMY_V1",proofs(PROOFS_V2,cells)).gaps()).contains("DATATYPE_RANGE_UNSUPPORTED");
    // Without a proof an Italian reader is what it was: a transformation nobody has verified.
    var plain = AssessmentRules.evaluate(table,new AssessRequest("test",1L,new CandidateRef(null,null,UUID.randomUUID()),target("DATE_DMY_V1",null)),
        new AssessContext(new Profile("id",1,"table:0",HASH,HASH),HASH,ROW,HASH,new TargetProfile(0,"row",DataType.DATE,2L,0L,null),null,null),
        table.property(TERM),true);
    assertThat(plain.gaps()).contains("TRANSFORM_UNSUPPORTED");
  }

  @Test void theSearchReadsBothSummaries() throws Exception {
    var cells = List.of("03/04/2026","05/06/2026");
    // The first contract does not read these dates: it only sees that no cell is a number or an ISO date.
    assertThat(ColumnMeaning.parse(request(PROOFS_V1,cells)).intents().getFirst().shape()).isEqualTo(ColumnMeaning.Shape.TEXT);
    var intent = ColumnMeaning.parse(request(PROOFS_V2,cells)).intents().getFirst();
    assertThat(intent.shape()).isEqualTo(ColumnMeaning.Shape.DATE);
    assertThat(intent.reader()).isEqualTo("DATE_DMY_V1");
    assertThat(ColumnMeaning.parse(request(PROOFS_V2,List.of("007","012"))).intents().getFirst()).satisfies(i -> {
      assertThat(i.shape()).isEqualTo(ColumnMeaning.Shape.CODE);
      assertThat(i.reader()).isNull();
    });
    List<Consumer<ObjectNode>> changes = List.of(r -> r.remove("DATE_DMY_V1"), r -> r.remove("DATE_DMY_DASH_V1"),
        r -> r.put("sample",0), r -> ((ObjectNode)r.get("DATE_DMY_V1")).put("ambiguousCount",3),
        r -> ((ObjectNode)r.get("DATE_DMY_V1")).remove("ambiguousCount"), r -> ((ObjectNode)r.get("DATE_DMY_DASH_V1")).put("sample",0),
        r -> ((ObjectNode)r.get("DATE_DMY_DASH_V1")).put("validCount",2).put("invalidCount",0));
    for (var change : changes) {
      var wrong = request(PROOFS_V2,cells);
      change.accept((ObjectNode)wrong.at("/intents/0/summary/readers"));
      assertThatThrownBy(() -> ColumnMeaning.parse(wrong)).hasMessage("SEM_BATCH_ARGUMENTS_INVALID");
    }
  }

  @Test void theExchangeOfVocabulariesAdmitsBothContracts() throws Exception {
    var pin = (ObjectNode)file("ouf.codelist-exchange.v1/vectors.json").at("/PIN_CSV_MIXED/response/body");
    exchange(pin,"pinCsv");
    var first = pin.deepCopy();
    var proof = (ObjectNode)pin.get("readerProofs");
    proof.put("contract",PROOFS_V2);
    ((ObjectNode)pin.get("typedColumns")).put("contract",PROOFS_V2);
    assertThatThrownBy(() -> exchange(pin,"pinCsv")).hasMessage("CODELIST_EXCHANGE_pinCsv");
    for (var column : proof.get("columns")) for (String id : READERS.subList(2,4))
      ((ObjectNode)column).putObject(id).put("validCount",0).put("invalidCount",column.get("nonNullCount").intValue()).put("ambiguousCount",0);
    exchange(pin,"pinCsv");
    ((ObjectNode)proof.at("/columns/0")).remove("DATE_DMY_V1");
    assertThatThrownBy(() -> exchange(pin,"pinCsv")).hasMessage("CODELIST_EXCHANGE_pinCsv");
    ((ObjectNode)first.at("/readerProofs/columns/0")).set("DATE_DMY_V1",proof.at("/columns/1/DATE_DMY_V1"));
    assertThatThrownBy(() -> exchange(first,"pinCsv")).hasMessage("CODELIST_EXCHANGE_pinCsv");
  }
}

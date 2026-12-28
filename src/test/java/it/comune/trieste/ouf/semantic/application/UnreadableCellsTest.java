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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

/** Contract v3 of the reader proofs: a column keeps its type when only a few cells are unreadable. */
class UnreadableCellsTest {
  static final String V3 = "ouf.csv-reader-proofs.v3";
  private static final Path CONTRACT = Path.of("contracts",V3);
  private static final List<String> READERS = List.of("INTEGER_V1","DATE_ISO_V1","DATE_DMY_V1","DATE_DMY_DASH_V1");
  private static final String ROW = ItalianDatesTest.ROW, TERM = ItalianDatesTest.TERM;

  // Not read(): among the refusals there is a number that no message may carry.
  private static ObjectNode file(String name) throws Exception { return (ObjectNode)JSON.readTree(Files.readAllBytes(CONTRACT.resolve(name))); }

  /** The column of the transport, made from the private one without the code under test. */
  static ObjectNode seal(String contract, String profileHash, JsonNode column) {
    var sealed = (ObjectNode)column.deepCopy();
    sealed.put("columnHash",hash(JSON.createArrayNode().add(contract).add(profileHash).add(column)));
    for (String id : READERS) ((ObjectNode)sealed.get(id)).remove(List.of("min","max"));
    return sealed;
  }

  static Stream<Arguments> vectors() throws Exception {
    var file = file("vectors/partial.json");
    assertThat(file.get("contract").asText()).isEqualTo(V3);
    var vectors = (com.fasterxml.jackson.databind.node.ArrayNode)file.remove("vectors");
    assertThat(vectors).hasSize(78);
    file.remove("negative");
    return StreamSupport.stream(vectors.spliterator(),false)
        .map(v -> Arguments.of(v.get("id").intValue()+" "+v.get("name").asText(),file,v));
  }

  private static JsonNode vector(int id) throws Exception { return file("vectors/partial.json").at("/vectors/"+(id-1)); }

  private static List<String> cells(JsonNode vector) {
    var cells = new ArrayList<String>();
    for (var run : vector.get("runs")) cells.addAll(Collections.nCopies(run.get(1).intValue(),run.get(0).textValue()));
    return cells;
  }

  private static ObjectNode transport(ObjectNode head, JsonNode vector) {
    var s = head.deepCopy().put("rowCount",cells(vector).size());
    s.set("partialRule",vector.get("partialRule"));
    s.putArray("columns").add(vector.get("transportColumn"));
    return s;
  }

  private static CsvReaderProofs proofs(JsonNode transport) {
    return CsvReaderProofs.from(ItalianDatesTest.pin(transport),RowModelLimits.CONTRACT);
  }

  private static CsvReaderProofs proofs(int id) throws Exception {
    var head = file("vectors/partial.json");
    head.remove(List.of("vectors","negative"));
    return proofs(transport(head,vector(id)));
  }

  private static List<String> applicable(JsonNode column) {
    return READERS.stream().filter(id -> problem(column,id,id.equals(INTEGER) ? XSD+"integer" : XSD+"date") == null).toList();
  }

  @ParameterizedTest(name = "{0}") @MethodSource("vectors")
  void everyCommonVector(String name, ObjectNode head, JsonNode vector) throws Exception {
    var cells = cells(vector);
    var column = vector.get("transportColumn");
    // columnHash covers the private column, extrema included.
    assertThat(seal(V3,head.get("profileHash").asText(),vector.get("proofsColumn"))).isEqualTo(column);
    var s = transport(head,vector);
    var proofs = proofs(s);
    assertThat(proofs.digest()).isEqualTo(vector.get("proofHash").asText());
    proofs.verify(0,cells);

    var reader = vector.get("reader").textValue();
    var expected = reader == null ? List.<String>of() : List.of(reader);
    assertThat(applicable(column)).isEqualTo(expected);
    assertThat(reader == null || reader.equals(INTEGER) ? "NO"
        : column.at("/"+reader+"/ambiguousCount").asInt() > 0 ? "DUBBIA" : "CERTA").isEqualTo(vector.get("class").asText());
    var intent = ColumnMeaning.parse(ItalianDatesTest.request(column,cells.size())).intents().getFirst();
    assertThat(intent.reader()).isEqualTo(reader);

    // What the proof counts as unreadable is exactly what the conversion leaves out.
    if (vector.get("partial").booleanValue())
      assertThat(cells.stream().filter(c -> !RowModelValues.trim(c).isEmpty() && RowModelValues.keyPart(c,reader) == null).count())
          .isEqualTo(column.at("/"+reader+"/invalidCount").longValue()).isPositive();

    // The opposite answer, sealed again, never passes.
    var other = (ObjectNode)vector.get("proofsColumn").deepCopy();
    other.put("partial",!vector.get("partial").booleanValue());
    s.putArray("columns").add(seal(V3,head.get("profileHash").asText(),other));
    assertThatThrownBy(() -> proofs(s).verify(0,cells)).hasMessage(MISMATCH);
  }

  private static List<List<String>> columns(JsonNode complete) throws Exception {
    try (var parser = org.apache.commons.csv.CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true)
        .setDelimiter(complete.at("/source/projection/delimiter").asText()).get().parse(new java.io.StringReader(complete.get("csv").asText()))) {
      var rows = parser.getRecords();
      return IntStream.range(0,complete.at("/transport/columns").size())
          .mapToObj(i -> rows.stream().map(r -> r.get(i)).toList()).toList();
    }
  }

  private static void recount(JsonNode transport, List<List<String>> columns) {
    var proofs = proofs(transport);
    for (int i = 0; i < columns.size(); i++) proofs.verify(i,columns.get(i));
  }

  @Test void theCompleteCase() throws Exception {
    var c = file("01.json");
    assertThat(hash(c.get("transport"))).isEqualTo(c.get("proofHash").asText());
    proofs(c.get("transport")).checkSource(c.get("source"));
    recount(c.get("transport"),columns(c));
  }

  private static void apply(ObjectNode document, JsonNode changes) {
    for (var change : changes) {
      JsonNode node = document;
      var path = change.get("path");
      for (int i = 0; i < path.size()-1; i++) node = path.get(i).isInt() ? node.get(path.get(i).intValue()) : node.get(path.get(i).asText());
      String key = path.get(path.size()-1).asText();
      if (change.has("value")) ((ObjectNode)node).set(key,change.get("value"));
      else assertThat(((ObjectNode)node).remove(key)).isNotNull();
    }
  }

  static Stream<Arguments> refusals() throws Exception {
    var all = file("vectors/partial.json").get("negative");
    assertThat(all).hasSize(39);
    // The form of the private document is checked by its owner: only its cells matter here.
    var found = StreamSupport.stream(all.spliterator(),false)
        .filter(n -> !n.get("document").asText().equals("proofs") || n.get("rejectedBy").asText().equals("CELLS")).toList();
    assertThat(found).hasSize(35);
    return found.stream().map(n -> Arguments.of(n.get("id").intValue()+" "+n.get("name").asText(),n));
  }

  @ParameterizedTest(name = "{0}") @MethodSource("refusals")
  void everyCommonRefusal(String name, JsonNode negative) throws Exception {
    boolean older = negative.get("document").asText().equals("v2-transport");
    var complete = file(older ? "vectors/v2-01.json" : "01.json");
    var columns = columns(complete);
    var s = (ObjectNode)complete.get(older ? "transport" : negative.get("document").asText());
    if (!negative.get("document").asText().equals("proofs")) recount(s,columns);
    apply(s,negative.get("change"));
    if (negative.get("document").asText().equals("proofs")) {
      var sealed = JSON.createArrayNode();
      for (var column : s.get("columns")) sealed.add(seal(V3,s.get("profileHash").asText(),column));
      s.set("columns",sealed);
    }
    assertThatThrownBy(() -> {
      if (negative.get("rejectedBy").asText().equals("SCHEMA")) proofs(s);
      else recount(s,columns);
    }).isInstanceOf(IllegalArgumentException.class);
  }

  /** What the counts alone deny is refused before any cell is read. */
  @Test void countsThatCannotBePartialAreRefusedAtOnce() throws Exception {
    var head = file("vectors/partial.json");
    head.remove(List.of("vectors","negative"));
    for (int id : List.of(2,4,12,15,17,21,31,36,37,70)) {
      var s = transport(head,vector(id));
      proofs(s);
      ((ObjectNode)s.at("/columns/0")).put("partial",true);
      assertThatThrownBy(() -> proofs(s)).as("%s",id).hasMessage(MISMATCH);
    }
  }

  @TempDir Path temp;

  private TableOntology table(String range) throws Exception {
    return new TableOntology(ItalianDatesTest.mirror(temp,range),true,Map.of());
  }

  private static AssessmentRules.Result assess(TableOntology table, String reader, CsvReaderProofs proofs, long invalid) {
    var c = proofs.transport().at("/columns/0");
    var target = new Target(0,"row",List.of(TERM),new Transform(reader,1,JSON.createObjectNode().put("proofHash",proofs.digest())));
    var profile = new TargetProfile(0,"row",reader.equals(INTEGER) ? DataType.INTEGER : DataType.DATE,
        c.get("nonNullCount").longValue(),invalid,null);
    String hash = "a".repeat(64);
    var context = new AssessContext(new Profile("id",1,"table:0",hash,hash),hash,ROW,hash,profile,null,null);
    var request = new AssessRequest("test",1L,new CandidateRef(null,null,UUID.fromString("11111111-2222-4333-8444-555555555555")),target);
    return AssessmentRules.evaluate(table,request,context,table.property(TERM),true,proofs);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "5 | INTEGER_V1       | xsd:integer",
      "6 | DATE_ISO_V1      | xsd:date",
      "7 | DATE_DMY_V1      | xsd:date",
      "7 | DATE_DMY_V1      | [ owl:unionOf (xsd:dateTime xsd:date) ]",
      "8 | DATE_DMY_DASH_V1 | xsd:date"})
  void theAssessmentFitsWithTheRealCount(int id, String reader, String range) throws Exception {
    var table = table(range);
    var proofs = proofs(id);
    var result = assess(table,reader,proofs,3);
    assertThat(result.verdict()).as(result.toString()).isEqualTo(Verdict.FIT);
    var proven = result.evidence().stream().filter(e -> e.code().equals("CSV_READER_PROVEN")).toList();
    assertThat(proven).hasSize(1);
    JsonNode details = JSON.valueToTree(proven.getFirst().details());
    assertThat(details.get("contract").asText()).isEqualTo(V3);
    assertThat(details.get("nonNullCount").intValue()).isEqualTo(300);
    assertThat(details.get("validCount").intValue()).isEqualTo(297);
    assertThat(details.get("invalidCount").intValue()).isEqualTo(3);
    // The receipt keeps the fields it had.
    assertThat(details.has("partial")).isFalse();
    for (long wrong : List.of(0L,2L,4L)) assertThatThrownBy(() -> assess(table,reader,proofs,wrong)).hasMessage(CONTEXT);
  }

  @Test void withoutThePermissionTheSameCountIsIncompatible() throws Exception {
    var table = table("xsd:date");
    // One cell below the share, and one cell in another form.
    assertThat(assess(table,"DATE_DMY_V1",proofs(9),4).reasons()).contains("TARGET_VALUES_INVALID");
    assertThat(assess(table,"DATE_DMY_V1",proofs(49),1).reasons()).contains("TARGET_VALUES_INVALID");
    // The permission belongs to the reader with the valid cells.
    assertThat(assess(table,"DATE_DMY_DASH_V1",proofs(7),300).reasons()).contains("TARGET_VALUES_INVALID");
    // The same cells in the second contract.
    var cells = cells(vector(7));
    var older = proofs(ItalianDatesTest.transport(PROOFS_V2,cells));
    assertThat(assess(table,"DATE_DMY_V1",older,3).verdict()).isEqualTo(Verdict.INCOMPATIBLE);
    assertThat(ColumnMeaning.parse(ItalianDatesTest.request(PROOFS_V2,cells)).intents().getFirst().reader()).isNull();
  }

  @Test void theSearchOffersThePropertyOfAPartialColumn() throws Exception {
    var index = new ColumnIndex(ColumnMeasureTest.project(OntopiaRelease.prepare(ItalianDatesTest.mirror(temp,"xsd:date"),true)),ColumnMeasureTest.GENERICS);
    var hit = index.search(ColumnMeaning.parse(ItalianDatesTest.request(vector(7).get("transportColumn"),300)))
        .results().getFirst().hits().stream().filter(h -> h.semanticId().equals(TERM)).findFirst().orElseThrow();
    assertThat(hit.reader()).isEqualTo("DATE_DMY_V1");
    assertThat(hit.reasons()).contains("TYPE_COMPATIBLE");
  }

  @Test void theSearchRefusesAnotherSummary() throws Exception {
    var column = vector(7).get("transportColumn");
    ColumnMeaning.parse(ItalianDatesTest.request(column,300));
    List<Consumer<ObjectNode>> changes = List.of(r -> r.putNull("partial"), r -> r.put("partial",1),
        r -> r.put("partial","true"), r -> r.put("partialRule",1), r -> { r.remove("partial"); r.put("sample",true); },
        // Counts that no rule admits.
        r -> ((ObjectNode)r.get("DATE_DMY_V1")).put("ambiguousCount",1),
        r -> ((ObjectNode)r.get("DATE_DMY_V1")).put("validCount",300).put("invalidCount",0),
        r -> ((ObjectNode)r.get("DATE_DMY_V1")).put("validCount",269).put("invalidCount",31),
        r -> ((ObjectNode)r.get("DATE_ISO_V1")).put("validCount",1).put("invalidCount",299));
    for (var change : changes) {
      var wrong = ItalianDatesTest.request(column,300);
      change.accept((ObjectNode)wrong.at("/intents/0/summary/readers"));
      assertThatThrownBy(() -> ColumnMeaning.parse(wrong)).hasMessage("SEM_BATCH_ARGUMENTS_INVALID");
    }
    // Without the field it is a summary of the second contract, where every cell counts.
    var second = ItalianDatesTest.request(column,300);
    ((ObjectNode)second.at("/intents/0/summary/readers")).remove("partial");
    assertThat(ColumnMeaning.parse(second).intents().getFirst().reader()).isNull();
    var first = ItalianDatesTest.request(PROOFS_V1,List.of("2024-02-29"));
    ColumnMeaning.parse(first);
    ((ObjectNode)first.at("/intents/0/summary/readers")).put("partial",false);
    assertThatThrownBy(() -> ColumnMeaning.parse(first)).hasMessage("SEM_BATCH_ARGUMENTS_INVALID");
  }

  @Test void theExchangeOfVocabulariesAdmitsTheContract() throws Exception {
    var pin = read(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")));
    var owner = (ObjectNode)pin.at("/PIN_CSV_MIXED/response/body");
    owner.set("readerProofs",file("01.json").get("transport"));
    ((ObjectNode)owner.get("typedColumns")).put("contract",V3);
    exchange(owner,"pinCsv");
    List<Consumer<ObjectNode>> changes = List.of(s -> s.remove("partialRule"), s -> ((ObjectNode)s.get("partialRule")).put("minValues",0),
        s -> ((ObjectNode)s.at("/columns/0")).remove("partial"), s -> s.put("contract",PROOFS_V2));
    for (var change : changes) {
      var wrong = owner.deepCopy();
      change.accept((ObjectNode)wrong.get("readerProofs"));
      assertThatThrownBy(() -> exchange(wrong,"pinCsv")).hasMessage("CODELIST_EXCHANGE_pinCsv");
    }
    // The rule never enters the earlier contracts.
    owner.set("readerProofs",file("vectors/v2-01.json").get("transport"));
    ((ObjectNode)owner.get("typedColumns")).put("contract",PROOFS_V2);
    exchange(owner,"pinCsv");
    ((ObjectNode)owner.get("readerProofs")).putObject("partialRule").put("minReadablePerMille",990).put("minValues",100);
    assertThatThrownBy(() -> exchange(owner,"pinCsv")).hasMessage("CODELIST_EXCHANGE_pinCsv");
  }
}

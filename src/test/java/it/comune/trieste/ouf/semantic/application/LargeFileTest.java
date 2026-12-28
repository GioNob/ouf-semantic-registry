package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.CsvReaderProofs.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/** The row ceiling of an installation, and the counts that another module already accepted. */
class LargeFileTest {
  private static final int MOST = 1_000_000;

  private static List<String> cells(int rows) {
    return IntStream.range(0,rows).mapToObj(Integer::toString).toList();
  }

  private static ObjectNode pin(String contract, int rows) {
    return ItalianDatesTest.pin(ItalianDatesTest.transport(contract,cells(rows)));
  }

  @Test void theInstallationChoosesTheCeilingUpToTheContract() {
    for (int rows : List.of(10_000,100_000,MOST)) {
      var limits = new RowModelLimits(rows,512,2_000_000,512);
      limits.check(rows,1);
      assertThatThrownBy(() -> limits.check(rows+1L,1)).isInstanceOf(RowModelRemote.TooLarge.class);
    }
    assertThatIllegalArgumentException().isThrownBy(() -> new RowModelLimits(MOST+1,512,2_000_000,512));
    assertThat(RowModelLimits.CONTRACT.rows()).isEqualTo(MOST);
  }

  @Test void whoSetsNothingKeepsTenThousandRows() throws Exception {
    var environment = new StandardEnvironment();
    new YamlPropertySourceLoader().load("application",new ClassPathResource("application.yml"))
        .forEach(environment.getPropertySources()::addLast);
    String name = "ouf.semantic.row-model.csv.max-rows";
    assertThat(environment.getProperty(name)).isEqualTo("10000");
    environment.getSystemProperties().put("OUF_SEM_ROW_MODEL_CSV_MAX_ROWS","100000");
    try { assertThat(environment.getProperty(name)).isEqualTo("100000"); }
    finally { environment.getSystemProperties().remove("OUF_SEM_ROW_MODEL_CSV_MAX_ROWS"); }
  }

  @ParameterizedTest @ValueSource(ints = {10_001,100_000})
  void theReaderProofsOfALargeFile(int rows) {
    for (String contract : List.of(PROOFS_V1,PROOFS_V2)) {
      var pin = pin(contract,rows);
      var proofs = CsvReaderProofs.from(pin,RowModelLimits.CONTRACT);
      proofs.verify(0,cells(rows));
      assertThatThrownBy(() -> CsvReaderProofs.from(pin,new RowModelLimits(10_000,512,2_000_000,512)))
          .isInstanceOf(RowModelRemote.TooLarge.class);
    }
  }

  @Test void noProofBeyondTheContract() {
    assertThatThrownBy(() -> CsvReaderProofs.from(pin(PROOFS_V2,MOST+1),RowModelLimits.CONTRACT)).hasMessage(MISMATCH);
  }

  @ParameterizedTest @ValueSource(ints = {10_001,100_000,MOST})
  void theMeaningOfAColumnOfALargeFile(int rows) throws Exception {
    var intent = ColumnMeaning.parse(ItalianDatesTest.request(PROOFS_V2,cells(rows))).intents().getFirst();
    assertThat(intent.reader()).isEqualTo(INTEGER);
  }

  @Test void noMeaningBeyondTheContract() throws Exception {
    var request = ItalianDatesTest.request(PROOFS_V2,cells(MOST+1));
    assertThatThrownBy(() -> ColumnMeaning.parse(request)).hasMessage("SEM_BATCH_ARGUMENTS_INVALID");
  }

  /** The published file keeps its numbers. Only the graph in memory admits the larger counts, never a larger rule. */
  @Test void theExchangeOfVocabulariesAdmitsTheCounts() throws Exception {
    var vectors = read(Files.readAllBytes(Path.of("contracts/ouf.codelist-exchange.v1/vectors.json")));
    var pin = (ObjectNode)vectors.at("/PIN_CSV_MIXED/response/body");
    for (String contract : List.of(PROOFS_V1,PROOFS_V2)) for (int rows : List.of(10_001,100_000,MOST)) {
      pin.set("readerProofs",count(pin,contract,rows));
      ((ObjectNode)pin.get("typedColumns")).put("contract",contract);
      exchange(pin,"pinCsv");
      pin.set("readerProofs",count(pin,contract,MOST+1));
      assertThatThrownBy(() -> exchange(pin,"pinCsv")).hasMessage("CODELIST_EXCHANGE_pinCsv");
    }
    var proofs = read(Files.readAllBytes(Path.of("contracts",PROOFS_V3,"01.json"))).get("transport");
    ((ObjectNode)pin.get("typedColumns")).put("contract",PROOFS_V3);
    pin.set("readerProofs",proofs);
    exchange(pin,"pinCsv");
    ((ObjectNode)proofs.get("partialRule")).put("minValues",10_001);
    assertThatThrownBy(() -> exchange(pin,"pinCsv")).hasMessage("CODELIST_EXCHANGE_pinCsv");
  }

  private static ObjectNode count(ObjectNode pin, String contract, int rows) {
    var transport = ItalianDatesTest.transport(contract,List.of("1")).put("rowCount",rows);
    for (String key : List.of("fileHash","profileHash","unitProfileRef")) transport.set(key,pin.get(key));
    var column = (ObjectNode)transport.at("/columns/0");
    column.put("nonNullCount",rows);
    for (var reader : column.properties()) if (reader.getValue().isObject())
      ((ObjectNode)reader.getValue()).put(reader.getKey().equals(INTEGER) ? "validCount" : "invalidCount",rows);
    return transport;
  }
}

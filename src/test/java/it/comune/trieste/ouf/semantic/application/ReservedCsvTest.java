package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReservedCsvTest {
  private static final String PROFILE = "sha256:"+"b".repeat(64);

  private ObjectNode pin(String contract) {
    var pin=JSON.createObjectNode().put("verification","PROFILE_VERIFIED").put("profileHash",PROFILE).put("columnCount",2);
    var body=pin.putObject("readerProofs").put("contract",contract).put("profileHash",PROFILE).put("columnCount",2);
    var columns=body.putArray("columns");
    columns.addObject().put("ordinal",0).put("reader","IDENTITY");
    columns.addObject().put("ordinal",1).put("reader","INTEGER_V1").put("partial",false).put("requiresBigInteger",true);
    pin.putObject("typedColumns").put("contract",contract).put("proofHash",hash(body));
    return pin;
  }

  @Test void vocabularySummariesNeverAcquireCoverage() {
    var csv=new CsvDiscoveryProfile(new Profile("id",1,"table:0","b".repeat(64),"c".repeat(64)),List.of("tipo"),null);
    for (int version=1;version<=3;version++) {
      var items=JSON.createArrayNode();
      var entry=items.addObject().put("contract","ouf.codelist.summary.v"+version).put("field","tipo")
          .put("status","VERIFIED").put("schemeIri","urn:fixture:Materiali");
      String extension="ouf.codelist.v"+version;
      csv.checkSummaries(items,extension);
      for (String key : List.of("rows","distinct","notFound","fileHash","sample","invalidCount")) {
        entry.put(key,0);
        assertThatThrownBy(()->csv.checkSummaries(items,extension)).hasMessage("CSV_VOCABULARY_SUMMARY_INVALID");
        entry.remove(key);
      }
      entry.put("field","altro");
      assertThatThrownBy(()->csv.checkSummaries(items,extension)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test void publishedTermsOmitOnlyTheMissingDetails() throws Exception {
    var vector=JSON.readTree(getClass().getResourceAsStream("/review-batch/term-details.json"));
    var id=java.util.UUID.randomUUID();
    var label=new SemanticReadService.LocalizedText("Posti",null);
    var plain=new SemanticReadService.PublishedTerm(id,"urn:fixture:Posti","PROPERTY","1.0.0",
        label,label,"fixture",null,null,id,"ACTIVE");
    var old=JSON.valueToTree(plain);
    assertThat(old.has("datatype") || old.has("unit") || old.has("vocabularyRef")).isFalse();
    var definition=vector.at("/terms/0/definition");
    var term=new SemanticReadService.PublishedTerm(id,"urn:fixture:Posti","PROPERTY","1.0.0",label,
        new SemanticReadService.LocalizedText(definition.at("/description/it").asText(),null),"fixture",null,null,id,
        "ACTIVE",definition.get("datatype").asText(),java.util.Map.of("label","posti"),null);
    var out=JSON.valueToTree(term);
    assertThat(out.get("unit")).isEqualTo(definition.get("unit"));
    assertThat(out.get("datatype")).isEqualTo(definition.get("datatype"));
    assertThat(out.at("/description/it")).isEqualTo(definition.at("/description/it"));
    assertThat(out.has("vocabularyRef")).isFalse();
  }

  @Test void ownerProvesOnlyTheDeclaredReaderAndRange() {
    for (String contract : CsvReaderProofs.CONTRACTS.keySet()) {
      var pin=pin(contract);
      var proofs=CsvReaderProofs.from(pin,RowModelLimits.CONTRACT);
      var profile=new TargetProfile(1,"urn:r",DataType.INTEGER,null,null,null);
      var args=JSON.createObjectNode().put("proofHash",proofs.digest());
      var target=new Target(1,"urn:r",List.of("urn:p"),new Transform("INTEGER_V1",1,args));
      var c=proofs.check(target,profile);
      assertThat(CsvReaderProofs.problem(c,"INTEGER_V1",CsvReaderProofs.XSD+"int")).isEqualTo("CSV_INT32_OUT_OF_RANGE");
      assertThat(CsvReaderProofs.problem(c,"INTEGER_V1",CsvReaderProofs.XSD+"integer")).isNull();
      assertThat(JSON.valueToTree(profile).has("nonNullCount")).isFalse();
      assertThatThrownBy(() -> proofs.check(target,new TargetProfile(1,"urn:r",DataType.INTEGER,1L,0L,null)))
          .isInstanceOf(IllegalArgumentException.class);
      args.put("proofHash",PROFILE);
      assertThatThrownBy(() -> proofs.check(target,profile)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test void alteredMixedAndUnverifiedAreRefusedEvenWithRehashedContents() {
    for (String key : List.of("fileHash","rowCount","columnHash","validCount","partial","requiresConfirmation",
        "ordinal","reader","profileHash","verification","proofHash")) {
      var pin=pin(CsvReaderProofs.PROOFS_V1);
      var body=(ObjectNode)pin.get("readerProofs");
      var c=(ObjectNode)body.at("/columns/1");
      switch(key) {
        case "fileHash","verification" -> pin.put(key,PROFILE);
        case "rowCount","profileHash" -> body.put(key,1);
        case "ordinal" -> c.put(key,0);
        case "reader" -> c.put(key,"DATE_DMY_V1");
        case "proofHash" -> c.remove("requiresBigInteger");
        default -> c.put(key,true);
      }
      if (!key.equals("proofHash")) ((ObjectNode)pin.get("typedColumns")).put("proofHash",hash(body));
      assertThatThrownBy(() -> CsvReaderProofs.from(pin,RowModelLimits.CONTRACT)).as(key)
          .isInstanceOf(IllegalArgumentException.class);
    }
  }
}

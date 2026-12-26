package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.time.*;

class CodelistVerificationTest {
  static final Path CONTRACT = Path.of("contracts", CODELIST);

  static ObjectNode vector(int number) throws Exception {
    try (var paths = Files.list(CONTRACT.resolve("vectors"))) {
      var directory = paths.filter(p -> p.getFileName().toString().startsWith("%02d-".formatted(number)))
          .findFirst().orElseThrow();
      return read(Files.readAllBytes(directory.resolve("case.json")));
    }
  }

  @Test void allFrozenOccurrencesReceiptsAndSummaries() throws Exception {
    for (int n = 1; n <= 18; n++) {
      var v = vector(n);
      if (n == 16) {
        assertEquals(v.get("expected").asText(), RowModelValues.codes(v.get("descriptor")).get(v.get("input").asText()));
        continue;
      }
      for (String key : List.of("proposal","evidence","index","receipt","summary")) validateCode(v.get(key), key);
      var proposal = v.get("proposal");
      CodelistEvidenceReader.dependencies(proposal, strings(proposal.get("dependsOn")));
      var rule = v.at("/published/rule");
      var resolver = new CodelistResolver(rule, v.get("index"), v.get("localMap"));
      assertEquals(hash(v.get("index")), rule.at("/vocabulary/indexHash").asText());
      var receipt = CodelistReceipt.compute(v.get("evidence"), hash(rule),
          UUID.fromString(v.at("/receipt/assessmentRef").asText()), resolver, null);
      assertEquals(canonical(v.get("receipt")), canonical(receipt), "receipt " + n);
      assertEquals(hash(receipt), v.at("/published/verification/receiptHash").asText());
      assertEquals(canonical(v.get("summary")), canonical(CodelistReceipt.summary(receipt)));
      for (var item : v.get("cases")) {
        ObjectNode o = item.get("input").deepCopy();
        var expected = item.get("expected");
        if (o.has("observedAt")) o.put("referenceDate",
            Instant.parse(o.get("observedAt").asText()).atZone(ZoneOffset.UTC).toLocalDate().toString());
        if (rule.at("/validity/field").isTextual())
          o.set("referenceDate", o.get(rule.at("/validity/field").asText()));
        if (rule.at("/match/descriptionField").isTextual())
          o.set("description", o.get(rule.at("/match/descriptionField").asText()));
        var actual = resolver.resolve(o);
        assertEquals(expected.path("reason").textValue(), actual.reason(), "reason " + n);
        assertEquals(expected.path("iri").textValue(), actual.iri(), "iri " + n);
      }
    }
  }

  @Test void negativeSchemaAndPrivacyVectors() throws Exception {
    for (int n : List.of(3,5,6,9,10,11,15)) {
      var base = vector(n);
      for (var reject : base.get("reject")) {
        String path = reject.get("path").asText();
        String kind = path.split("/")[1];
        if (!Set.of("proposal","summary","receipt","index","evidence").contains(kind)
            || !reject.path("error").asText().equals("schema")) continue;
        var copy = base.deepCopy();
        int slash = path.lastIndexOf('/');
        var parent = (ObjectNode) copy.at(path.substring(0, slash));
        if (reject.has("remove")) parent.remove(path.substring(slash+1));
        else parent.set(path.substring(slash+1), reject.get("set"));
        assertThrows(IllegalArgumentException.class, () -> validateCode(copy.get(kind), kind), path);
      }
    }
  }

  @Test void V01V03V28V40OwnerEvidenceAndLivePinAreMandatory() throws Exception {
    for (int n : List.of(1,6,11)) {
      var v = vector(n);
      var e = v.get("evidence");
      var source = new RowModelNegotiation.Source(e.get("sourceId").asText(), UUID.randomUUID(), 1,
          n == 11 ? "collection:0" : "table:0", hash(JSON.createObjectNode().put("unit", n)), e.get("profileHash").asText(),
          List.of(V2,"ouf.mapping-bundle.v1","ouf.lot-outcome.v1"), List.of(), List.of(), List.of());
      var pin = new RowModelPins.Pin(source, "pin", UUID.fromString(e.get("practiceRef").asText()), null,
          null, 1, JSON.createArrayNode().add(CodelistEvidenceReader.attestation(v.get("proposal"), e)));
      var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("1", UUID.randomUUID(),
          e.get("catalogHash").asText()), e.get("generation").asText());
      var request = JSON.createObjectNode().put("sourceId", source.sourceId()).put("contract", CODELIST)
          .put("profileVersion", 1).put("profileId", source.profileId().toString());
      request.putArray("extensions").add(CODELIST);
      request.set("proposal", v.get("proposal"));
      request.set("evidence", e);
      CodelistEvidenceReader.validateRequest(request, e.get("tenant").asText());
      CodelistEvidenceReader.verify(request, pin, view);
      var file = e.path("inputHash").textValue();
      var renewed = new RowModelPins.Pin(source,"new",pin.practice(),null,file,2,JSON.createArrayNode());
      assertThrows(RowModelRemote.StaleEvidence.class, () -> CodelistEvidenceReader.verify(request, renewed, view));
      var page = request.deepCopy();
      page.set("context", page.remove("evidence"));
      page.put("evidenceHash", hash(e));
      assertThrows(RowModelRemote.StaleEvidence.class, () -> CodelistEvidenceReader.verify(page, renewed, view));
      for (String field : List.of("sourceId","practiceRef","profileHash","basis","inputHash")) {
        if (field.equals("inputHash") && n == 11) continue;
        var changed = request.deepCopy();
        ((ObjectNode) changed.get("evidence")).put(field,"different");
        assertThrows(SecurityException.class, () -> CodelistEvidenceReader.verify(changed, renewed, view), field);
      }
      var missing = new RowModelPins.Pin(source,"same",pin.practice(),null,file,1,JSON.createArrayNode());
      assertThrows(SecurityException.class, () -> CodelistEvidenceReader.verify(request, missing, view));
      var future = request.deepCopy();
      ((ObjectNode) future.get("evidence")).put("pinVersion",2);
      var attested = new RowModelPins.Pin(source,"same",pin.practice(),null,file,1,
          JSON.createArrayNode().add(CodelistEvidenceReader.attestation(future.get("proposal"),future.get("evidence"))));
      assertThrows(SecurityException.class, () -> CodelistEvidenceReader.verify(future, attested, view));
      assertNotEquals(source.schemaHash(), e.get("schemaHash").asText());
      var otherSource = request.deepCopy();
      ((ObjectNode) otherSource.get("evidence")).put("profileHash", source.schemaHash());
      assertThrows(SecurityException.class, () -> CodelistEvidenceReader.verify(otherSource, pin, view));
      var changedClock = request.deepCopy();
      ((ObjectNode) changedClock.at("/proposal/validity")).put("clock", "FIELD_DATE").put("field", "f4");
      ((ObjectNode) changedClock.get("proposal")).withArray("dependsOn").add("f4");
      assertThrows(SecurityException.class, () -> CodelistEvidenceReader.verify(changedClock, pin, view));
      if (n == 6) {
        var changed = request.deepCopy();
        ((ObjectNode) changed.at("/proposal/match")).put("descriptionField", "f2");
        ((ObjectNode) changed.get("proposal")).putArray("dependsOn").add("f2");
        CodelistEvidenceReader.validateRequest(changed, e.get("tenant").asText());
        assertThrows(SecurityException.class, () -> CodelistEvidenceReader.verify(changed, pin, view));
      }
      assertThrows(SecurityException.class, () -> CodelistEvidenceReader.validateRequest(request, "other"));
      assertThrows(RowModelRemote.Stale.class, () -> CodelistEvidenceReader.verify(request, pin,
          new RowModelCatalog.View(view.catalog(), "changed")));
      ((ObjectNode) e.at("/observations/0")).put("frequency", 2);
      assertThrows(SecurityException.class, () -> CodelistEvidenceReader.verify(request, pin, view));
    }
  }

  @Test void inconsistentPairDoesNotCountAsFullyMatchedDistinct() throws Exception {
    var v = vector(6);
    var observations = (com.fasterxml.jackson.databind.node.ArrayNode) v.at("/evidence/observations");
    ObjectNode other = observations.get(0).deepCopy();
    observations.add(other.put("description","other").put("frequency", 3));
    var resolver = new CodelistResolver(v.at("/published/rule"), v.get("index"), null);
    var receipt = CodelistReceipt.compute(v.get("evidence"), hash(v.at("/published/rule")), UUID.randomUUID(),
        resolver, null);
    assertEquals("VERIFIED_PARTIAL", receipt.path("status").asText());
    assertEquals(0, receipt.at("/distinct/matched").asInt());
    assertEquals(3, receipt.at("/rows/unmatched").asInt());
    assertFalse(canonical(receipt).contains("description"));
  }
}

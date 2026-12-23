package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

final class CodelistReceipt {
  private record Distinct(String iri, boolean ambiguous) {
    Distinct merge(Distinct next) {
      return new Distinct(Objects.equals(iri, next.iri) ? iri : null, ambiguous || next.ambiguous);
    }
  }

  static ObjectNode compute(JsonNode evidence, String ruleHash, UUID id, CodelistResolver resolver, String abstention) {
    var receipt = JSON.createObjectNode().put("contract", "ouf.codelist.receipt.v1")
        .put("assessmentRef", id.toString()).put("ruleHash", ruleHash).put("evidenceHash", hash(evidence));
    for (var key : List.of("tenant","sourceId","practiceRef","analysisId","revision","field","profileHash",
        "pinVersion","catalogHash","generation","basis","evidenceRef")) receipt.set(key, evidence.get(key));
    var distinct = new HashMap<JsonNode,Distinct>();
    long total = 0, missing = 0, matched = 0, ambiguous = 0;
    for (var observation : evidence.path("observations")) {
      long count = observation.get("frequency").asLong();
      total = Math.addExact(total, count);
      require(total <= 9007199254740991L, "OBSERVATION_COUNT");
      var code = observation.get("original");
      if (code.isNull()) { missing += count; continue; }
      var outcome = resolver == null ? new CodelistResolver.Outcome(null, abstention) : resolver.resolve(observation);
      if (outcome.iri() != null) matched += count;
      if (outcome.ambiguous()) ambiguous += count;
      distinct.merge(code, new Distinct(outcome.iri(), outcome.ambiguous()), Distinct::merge);
    }
    long recognized = distinct.values().stream().filter(d -> d.iri() != null).count();
    receipt.putObject("distinct").put("total", distinct.size()).put("matched", recognized)
        .put("unmatched", distinct.size() - recognized)
        .put("ambiguous", distinct.values().stream().filter(Distinct::ambiguous).count());
    long unmatched = total - missing - matched;
    receipt.putObject("rows").put("total", total).put("missing", missing).put("matched", matched)
        .put("unmatched", unmatched).put("ambiguous", ambiguous);
    receipt.put("status", abstention != null ? abstention : total == missing ? "NO_EVIDENCE"
        : matched == 0 ? "NO_MATCH" : unmatched == 0 ? "VERIFIED" : "VERIFIED_PARTIAL");
    if (ruleHash == null) return summary(receipt);
    validateCode(receipt, "receipt");
    return receipt;
  }

  static ObjectNode summary(JsonNode receipt) {
    var result = JSON.createObjectNode().put("contract", "ouf.codelist.summary.v1");
    for (String key : List.of("field","status","distinct","rows")) result.set(key, receipt.get(key));
    validateCode(result, "summary");
    return result;
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;

final class CodelistVerification {
  static ObjectNode evaluate(ObjectNode request, RowModelCatalog.Release release, RowModelNegotiation config,
      CodelistIndexStore store, Runnable fence) {
    var proposal = request.get("proposal");
    var evidence = request.get("evidence");
    var choices = release.vocabularies(config, proposal);
    if (choices.size() > 1) {
      var result = abstain(evidence, "AMBIGUOUS_SCHEME");
      var alternatives = result.putArray("alternatives");
      choices.stream().map(RowModelNegotiation.Vocabulary::schemeIri).distinct().sorted().forEach(alternatives::add);
      return result;
    }
    if (choices.isEmpty() || !proposal.get("schemeIri").asText().equals(choices.getFirst().schemeIri()))
      return abstain(evidence, "INCOMPATIBLE");
    var v = choices.getFirst();
    String branch = Objects.requireNonNullElse(v.branchIri(), v.schemeIri());
    ObjectNode artifact;
    try {
      var builder = release.evaluator().second().builder(v.propertyIri(), v.rangeIri(), v.schemeIri(), branch);
      artifact = store.build(evidence.get("tenant").asText(), release.view(), v, builder, fence);
    } catch (RowModelIndex.Violation incompatible) {
      return abstain(evidence, "INCOMPATIBLE");
    }
    var match = proposal.get("match");
    if (match.has("level")) {
      boolean found = false;
      for (var c : artifact.get("concepts"))
        if (strings(c.path("levels")).contains(match.get("level").asText())) found = true;
      if (!found) return abstain(evidence, "INCOMPATIBLE");
    }
    if (match.has("localMapRef") && (!match.get("localMapRef").asText().equals(v.localMapRef())
        || v.localMap() == null || !hash(JSON.valueToTree(v.localMap())).equals(match.get("localMapHash").asText())))
      return abstain(evidence, "INCOMPATIBLE");
    var publication = CodelistIndexPublication.create(proposal, evidence, artifact, branch);
    var resolver = new CodelistResolver(publication.rule(), artifact, JSON.valueToTree(v.localMap()));
    var receipt = CodelistReceipt.compute(evidence, hash(publication.rule()), UUID.randomUUID(), resolver, null);
    var result = response(receipt);
    if (Set.of("VERIFIED","VERIFIED_PARTIAL").contains(receipt.get("status").asText())) {
      result.set("candidate", publication.candidate(receipt));
      result.set("descriptor", publication.descriptor());
      validateCandidate(result.get("candidate"), result.get("descriptor"));
    }
    return result;
  }

  private static ObjectNode abstain(JsonNode evidence, String status) {
    // The frozen receipt requires H(rule). No executable rule exists for this abstention.
    var result = JSON.createObjectNode();
    result.set("summary", CodelistReceipt.compute(evidence, null, UUID.randomUUID(), null, status));
    return result;
  }

  static ObjectNode response(JsonNode receipt) {
    var result = JSON.createObjectNode();
    result.set("receipt", receipt);
    result.set("summary", CodelistReceipt.summary(receipt));
    return result;
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

record CodelistIndexPublication(ObjectNode descriptor, ObjectNode rule) {
  static CodelistIndexPublication create(JsonNode proposal, JsonNode evidence, ObjectNode artifact, String branch) {
    String suffix = "@" + artifact.get("publicationSetId").asText();
    String vocabulary = artifact.get("schemeIri").asText() + suffix;
    var snapshot = JSON.createObjectNode();
    for (String key : List.of("schemeIri","edition","revisionId","concepts")) snapshot.set(key, artifact.get(key));
    var definition = JSON.createObjectNode().put("kind","INDEX_REF").put("targetVocabulary", vocabulary)
        .put("indexRef", artifact.get("indexRef").asText()).put("indexHash", hash(artifact));
    String digest = hash(definition).substring(7);
    String ref = "urn:ouf:codelist:map:" + digest + suffix;
    var descriptor = JSON.createObjectNode().put("valueMapRef", ref).put("targetVocabulary", vocabulary)
        .put("revisionId", artifact.get("revisionId").asText()).put("definitionSha256", digest);
    descriptor.set("definition", definition);
    var family = JSON.createArrayNode();
    for (String key : List.of("tenant","sourceId","practiceRef","field")) family.add(evidence.get(key));
    var rule = JSON.createObjectNode().put("ruleId", "urn:ouf:codelist:rule:" + hash(family))
        .put("ruleVersion", evidence.get("revision").asLong()).put("branchIri", branch)
        .put("valueMapRef", ref).put("unmatchedPolicy","KEEP_RAW");
    rule.set("publicationSetId", artifact.get("publicationSetId"));
    for (String key : List.of("field","node","propertyIri","rangeIri","match","validity","normalization"))
      rule.set(key, proposal.get(key));
    var pin = rule.putObject("vocabulary").put("indexHash", hash(artifact)).put("snapshotHash", hash(snapshot));
    for (String key : List.of("schemeIri","edition","revisionId","indexRef")) pin.set(key, artifact.get(key));
    return new CodelistIndexPublication(descriptor, rule);
  }

  ObjectNode candidate(JsonNode receipt) {
    var list = JSON.createObjectNode().put("contract", "ouf.codelist.rule.v1")
        .put("ruleHash", hash(rule)).put("evidenceRef", receipt.get("evidenceRef").asText());
    list.set("rule", rule);
    list.putObject("verification").put("assessmentRef", receipt.get("assessmentRef").asText())
        .put("receiptHash", hash(receipt));
    return list;
  }
}

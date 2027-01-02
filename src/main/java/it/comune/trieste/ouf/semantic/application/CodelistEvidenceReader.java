package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** The live owner attests the digest of the complete frozen population, including pairs and dates. */
final class CodelistEvidenceReader {
  static void dependencies(JsonNode rule, List<String> supplied) {
    var required = new HashSet<String>();
    var match = rule.path("match");
    var validity = rule.path("validity");
    if (match.has("descriptionField")) required.add(match.get("descriptionField").asText());
    if (validity.has("field")) required.add(validity.get("field").asText());
    require(!required.contains(rule.path("field").textValue()) && supplied.size() == required.size()
        && required.containsAll(supplied), "CODELIST_DEPENDENCY");
    CodelistResolver.interval(validity);
  }

  static void validateRequest(ObjectNode request, String tenant) {
    if (CodelistV2Exchange.selected(request)) {
      CodelistV2Exchange.validate(request,tenant);
      return;
    }
    boolean page = request.has("context");
    exchange(request, page ? request.has("offset") ? "chunk" : "finalize" : "verify");
    require(request.path("profileVersion").canConvertToInt(), "CODELIST_PROFILE_VERSION");
    var proposal = request.path("proposal");
    var evidence = request.path(page ? "context" : "evidence");
    if (request.has("practiceRef")) {
      require(request.get("practiceRef").equals(evidence.get("practiceRef"))
          && request.get("analysisId").equals(evidence.get("analysisId")), "CODELIST_SELECTORS");
    }
    if (request.has("offset")) {
      var unsigned = request.deepCopy();
      var digest = unsigned.remove("pageHash");
      require(hash(unsigned).equals(digest.textValue()) && request.get("offset").intValue()
          + request.get("observations").size() <= request.get("observationCount").intValue(), "CODELIST_PAGE");
    }
    validateCode(proposal, "proposal");
    if (!page) {
      validateCode(evidence, "evidence");
      // The assembled document can exceed the wire limit of a single VERIFY page.
      CodelistExchangeStore.result("evidence", hash(evidence), evidence);
    }
    try {
      dependencies(proposal, strings(proposal.path("dependsOn")));
    } catch (IllegalArgumentException wrong) { // Two checks only, both on what the proposal chose.
      throw new ProposalRefusal(wrong.getMessage(), "INVALID_INTERVAL".equals(wrong.getMessage())
          ? ProposalRefusal.Reason.CODELIST_PERIOD : ProposalRefusal.Reason.INPUT_DEPENDENCY);
    }
    if (!tenant.equals(evidence.path("tenant").textValue()) || !proposal.path("field").equals(evidence.get("field"))
        || !request.path("sourceId").equals(evidence.get("sourceId"))) throw new SecurityException();
  }

  static String generation(RowModelCatalog.View view) {
    String value = view.generation();
    return value.matches("[a-f0-9]{64}") ? "sha256:" + value : value;
  }

  static String attestation(JsonNode proposal, JsonNode evidence) {
    return attestation(proposal, hash(evidence));
  }

  static String attestation(JsonNode proposal, String evidenceHash) {
    var binding = JSON.createObjectNode().put("evidenceHash", evidenceHash);
    for (String key : List.of("node", "field", "dependsOn", "validity"))
      binding.set(key, proposal.get(key));
    if (proposal.path("match").has("descriptionField"))
      binding.set("descriptionField", proposal.at("/match/descriptionField"));
    return hash(binding);
  }

  static void verify(JsonNode request, RowModelPins.Pin pin, RowModelCatalog.View view) {
    var evidence = request.path(request.has("context") ? "context" : "evidence");
    // Only v1 carries a separate input digest.
    if ("table:0".equals(pin.source().unitRef()) && pin.fileHash() != null
        && !pin.fileHash().equals(evidence.path("inputHash").textValue())) throw new SecurityException();
    verifyPin(request, evidence, pin);
    if (!strings(pin.evidenceHashes()).contains(attestation(request.path("proposal"),
        request.has("context") ? request.get("evidenceHash").asText() : hash(evidence))))
      throw new SecurityException();
    if (!view.catalog().hash().equals(evidence.path("catalogHash").textValue())
        || !generation(view).equals(evidence.path("generation").textValue())) throw new RowModelRemote.StaleEvidence();
  }

  static void verifyPin(JsonNode request, JsonNode evidence, RowModelPins.Pin pin) {
    var source = pin.source();
    // RowModelCodelist hashes model.source separately from the catalog. A new profile is a new identity.
    // evidence.schemaHash belongs to the source document, pin.source().schemaHash() to the unit profile.
    // They always differ; profileHash already covers the whole source document.
    boolean csv = "table:0".equals(source.unitRef());
    if (!source.sourceId().equals(evidence.path("sourceId").textValue())
        || !source.profileHash().equals(evidence.path("profileHash").textValue())
        || !pin.practice().toString().equals(evidence.path("practiceRef").textValue())
        || !(csv ? "CSV_FILE" : "FIRST_API_LOT").equals(evidence.path("basis").textValue())
        || request.has("practiceRef") != (pin.proofs() != null)
        || pin.evidenceHashes() == null) throw new SecurityException();
    var version = evidence.path("pinVersion");
    if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() <= 0
        || version.longValue() > pin.version())
      throw new SecurityException();
    if (version.longValue() < pin.version()) throw new RowModelRemote.StaleEvidence();
  }
}

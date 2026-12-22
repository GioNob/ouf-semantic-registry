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
    require(request.size() == 7 && CODELIST.equals(request.path("contract").textValue())
        && JSON.createArrayNode().add(CODELIST).equals(request.get("extensions"))
        && request.path("profileVersion").isIntegralNumber() && request.path("profileVersion").canConvertToInt()
        && request.path("profileVersion").asInt() > 0, "CODELIST_REQUEST");
    RowModelRemote.uuid(request.path("profileId"));
    var proposal = request.path("proposal");
    var evidence = request.path("evidence");
    validateCode(proposal, "proposal");
    validateCode(evidence, "evidence");
    dependencies(proposal, strings(proposal.path("dependsOn")));
    if (!tenant.equals(evidence.path("tenant").textValue()) || !proposal.path("field").equals(evidence.get("field"))
        || !request.path("sourceId").equals(evidence.get("sourceId"))) throw new SecurityException();
  }

  static String generation(RowModelCatalog.View view) {
    String value = view.generation();
    return value.matches("[a-f0-9]{64}") ? "sha256:" + value : value;
  }

  static String attestation(JsonNode proposal, JsonNode evidence) {
    var binding = JSON.createObjectNode().put("evidenceHash", hash(evidence));
    for (String key : List.of("node", "field", "dependsOn", "validity"))
      binding.set(key, proposal.get(key));
    if (proposal.path("match").has("descriptionField"))
      binding.set("descriptionField", proposal.at("/match/descriptionField"));
    return hash(binding);
  }

  static void verify(JsonNode request, RowModelPins.Pin pin, RowModelCatalog.View view) {
    var evidence = request.path("evidence");
    var source = pin.source();
    boolean csv = "table:0".equals(source.unitRef());
    if (!source.sourceId().equals(evidence.path("sourceId").textValue())
        || !source.profileHash().equals(evidence.path("profileHash").textValue())
        || !source.schemaHash().equals(evidence.path("schemaHash").textValue())
        || !pin.practice().toString().equals(evidence.path("practiceRef").textValue())
        || !(csv ? "CSV_FILE" : "FIRST_API_LOT").equals(evidence.path("basis").textValue())
        || pin.evidenceHashes() == null) throw new SecurityException();
    if (pin.version() != evidence.path("pinVersion").asLong()
        || !view.catalog().hash().equals(evidence.path("catalogHash").textValue())
        || !generation(view).equals(evidence.path("generation").textValue())) throw new RowModelRemote.Stale();
    if (!strings(pin.evidenceHashes()).contains(attestation(request.path("proposal"), evidence)))
      throw new SecurityException();
  }
}

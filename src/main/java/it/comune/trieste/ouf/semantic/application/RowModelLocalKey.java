package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ProposalRefusal.Reason.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.RowModelProfile.include;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Cross-field checks for the closed CSV key grammar. No inference of a missing property. */
final class RowModelLocalKey {
  static final String POLICY = "urn:ouf:csv:access:v1";
  private static final String DATASET = "http://www.w3.org/ns/dcat#Dataset";
  private static final ProposalRefusal.Reason INVALID = CSV_LOCAL_KEY_INVALID;
  private static final ProposalRefusal.Reason USAGE = CSV_LOCAL_KEY_USAGE;

  static boolean technical(JsonNode leaf) {
    return "LOCAL_KEY".equals(leaf.at("/target/role").textValue());
  }

  static boolean present(JsonNode plan) {
    for (var leaf : plan.path("leaves")) if (technical(leaf)) return true;
    return false;
  }

  static boolean requested(JsonNode model) {
    for (var leaf : model.at("/plan/leaves")) {
      if (technical(leaf)) return true;
      // A damaged target in the new profile must fail the grammar, never become a local key.
      if (POLICY.equals(leaf.path("policyRef").textValue()) && leaf.has("target")
          && !leaf.path("target").has("propertyIri")) return true;
      for (var choice : leaf.path("alternatives")) if (technical(choice)) return true;
    }
    return false;
  }

  static boolean governed(JsonNode model) {
    for (var leaf : model.at("/plan/leaves"))
      if (POLICY.equals(leaf.path("policyRef").textValue())) return true;
    return false;
  }

  static boolean knownDataset(JsonNode model, boolean dynamic) {
    return dynamic && V2.equals(model.path("contract").textValue())
        && "CSV".equals(model.at("/source/mode").textValue())
        && DATASET.equals(model.at("/plan/roots/dataset").textValue());
  }

  static boolean recordProperty(JsonNode leaf) {
    return include(leaf) && "record".equals(leaf.at("/target/node").textValue())
        && leaf.at("/target/propertyIri").isTextual() && !"LIST".equals(leaf.at("/nativeList/kind").textValue())
        && Set.of("IDENTITY", "PROPERTY", "CONCEPT").contains(leaf.at("/target/role").asText());
  }

  static void check(JsonNode model) {
    require(knownDataset(model, true), "ROW_EXECUTION_PINS");
    var plan = model.path("plan");
    var projection = model.at("/source/projection");
    var leaves = index(plan.path("leaves"), "field");
    proposal(strings(projection.path("header")).equals(List.copyOf(leaves.keySet())), INVALID);
    var local = new HashSet<String>();
    var identities = new HashSet<String>();
    var properties = new HashSet<String>();
    for (var entry : leaves.entrySet()) {
      var leaf = entry.getValue();
      var field = entry.getKey();
      var target = leaf.path("target");
      boolean record = "record".equals(target.path("node").textValue());
      if (technical(leaf)) {
        proposal(include(leaf) && record && "string".equals(projection.path("columns").path(field).path("type").textValue())
            && !RowModelValues.trim(leaf.path("reason").asText("")).isEmpty(), INVALID);
        local.add(field);
        identities.add(field);
      } else if (include(leaf)) {
        if ("IDENTITY".equals(target.path("role").textValue())) {
          proposal(record, USAGE);
          identities.add(field);
        }
        proposal(target.path("propertyIri").isTextual(), INVALID);
        if (recordProperty(leaf))
          proposal(properties.add(target.get("propertyIri").textValue()), INVALID);
      }
    }

    proposal(!RowModelProfile.numberedCsv(model), CSV_ROW_NUMBER_USAGE);
    usage(plan, leaves.values(), local, identities);
    proposal(!properties.isEmpty(), CSV_RECORD_PROPERTY_REQUIRED);
    var file = index(model.path("evidence"), "id").get("file");
    require(file != null && "OBSERVED".equals(file.path("kind").textValue())
        && "table:0".equals(file.path("ref").textValue())
        && file.path("detail").equals(model.at("/source/observed/fileHash")), "EVIDENCE_REF");
  }

  private static void usage(JsonNode plan, Collection<JsonNode> leaves, Set<String> local, Set<String> identities) {
    var used = new HashSet<String>();
    var technicalGroups = new HashSet<String>();
    for (var group : plan.path("groups")) {
      for (var condition : group.path("when")) proposal(!local.contains(condition.path("field").asText()), USAGE);
      if (!include(group)) continue;
      var key = strings(group.path("key"));
      proposal("LOT".equals(group.path("scope").textValue()) && !key.isEmpty() && key.size() <= 3
          && new HashSet<>(key).size() == key.size() && identities.containsAll(key), USAGE);
      used.addAll(key);
      if (!Collections.disjoint(key, local)) technicalGroups.add(group.path("id").asText());
    }
    proposal(!used.isEmpty() && used.equals(identities), USAGE);
    for (var leaf : leaves) {
      proposal(Collections.disjoint(strings(leaf.path("dependsOn")), local)
          && !local.contains(leaf.at("/nativeList/listField").textValue())
          && !local.contains(leaf.at("/codelist/descriptionField").textValue()), USAGE);
      for (var input : leaf.at("/constructor/inputs"))
        proposal(!local.contains(input.path("fieldName").textValue()), USAGE);
    }
    for (var node : plan.path("nodes")) for (var step : node.path("path"))
      proposal(Collections.disjoint(strings(step.path("key")), local)
          && !technicalGroups.contains(step.path("recordGroup").textValue()), USAGE);
  }
}

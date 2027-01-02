package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.CsvReaderProofs.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.util.*;

/** A receipt reference only selects a record. All facts come from the authenticated pin and Semantic storage. */
final class CsvReaderBinding {
  static final String MARKER = "csv-typed-v1";
  /** Partial: the cells that the reader does not convert stay empty, instead of refusing the plan. */
  record Selection(int ordinal, String range, String field, String reader, boolean partial) {}
  private record Batch(String analysisId, long expectedRevision) {
    static Batch from(JsonNode request) {
      var id = request.path("analysisId");
      var revision = request.path("expectedRevision");
      require(id.isTextual() && id.textValue().matches("[a-f0-9]{64}")
          && revision.isIntegralNumber() && revision.canConvertToLong() && revision.longValue() >= 0, BINDING);
      return new Batch(id.textValue(), revision.longValue());
    }
  }
  interface Receipts { JsonNode load(UUID id, String hash); }

  static Map<String,Selection> bind(RowModelProfile profile, RowModelPins.Pin pin, Receipts receipts,
      DiscoveryAssessmentService.AuthorityGeneration authority, String generation,
      RowModelGateway.Selectors group) {
    return bind(profile,pin,receipts,authority,generation,group,false);
  }

  static Map<String,Selection> bind(RowModelProfile profile, RowModelPins.Pin pin, Receipts receipts,
      DiscoveryAssessmentService.AuthorityGeneration authority, String generation,
      RowModelGateway.Selectors group, boolean columns) {
    var proofs = pin.proofs();
    require((proofs != null) == (group != null), BINDING);
    if (proofs == null) {
      require(!profile.evidence.containsKey(MARKER), BINDING);
      return Map.of();
    }
    var s = proofs.transport();
    require(profile.rowCount == s.path("rowCount").longValue() && profile.header.size() == s.get("columns").size()
        && profile.header.stream().allMatch(name -> name.length() <= 256), MISMATCH);
    var file = profile.evidence.get("file");
    var marker = declared(profile, MARKER);
    require(file != null && "OBSERVED".equals(file.path("kind").asText()) && "table:0".equals(file.path("ref").asText())
        && pin.fileHash().equals(file.path("detail").textValue()) && proofs.contract().equals(marker.path("ref").textValue())
        && proofs.digest().equals(marker.path("detail").textValue()), MISMATCH);
    var keys = new HashSet<>(profile.keys);
    for (var node : profile.nodes.values()) for (var step : node.path("path")) keys.addAll(strings(step.path("key")));
    var result = new LinkedHashMap<String,Selection>();
    var batch = new Batch(group.batchId(), group.expectedRevision());
    var used = new HashSet<String>();
    String projectedProfile = null, projectedProof = null;
    for (int i = 0; i < profile.header.size(); i++) {
      String field = profile.header.get(i);
      var leaf = profile.leaves.get(field);
      var id = leaf.path("reader").asText();
      var refs = strings(leaf.path("evidenceRefs"));
      if (!reader(id)) {
        require(refs.stream().noneMatch(r -> MARKER.equals(r) || r.startsWith("reader-")), BINDING);
        continue;
      }
      require(proofs.readers().containsKey(id), BINDING);
      String assessment = "assessment-"+i, proof = "reader-"+i;
      used.add(proof);
      var target = leaf.path("target");
      require(!keys.contains(field) && RowModelProfile.include(leaf) && "FIT".equals(leaf.path("verdict").asText())
          && "string".equals(profile.columns.get(field).path("type").asText())
          && "PROPERTY".equals(target.path("role").asText()) && "FORWARD".equals(target.path("direction").asText())
          && refs.equals(List.of("file", MARKER, assessment, proof)), BINDING);
      for (String key : List.of("constructor","transformations","nativeList","codelist","valueMapRef","transformParams"))
        require(!leaf.has(key), BINDING);
      var c = s.get("columns").get(i);
      var range = declared(profile, proof);
      require(c.get("columnHash").equals(range.get("detail")), MISMATCH);
      String iri = range.path("ref").asText();
      String error = problem(c, id, iri);
      if (error != null) throw new IllegalArgumentException(error);
      var receipt = declared(profile, assessment);
      String hash = receipt.path("detail").asText();
      require(hash.matches("sha256:[0-9a-f]{64}"), BINDING);
      var binding = receipts.load(UUID.fromString(RowModelRemote.uuid(receipt.get("ref"))), hash.substring(7));
      var request = binding.path("request");
      var assessed = request.path("target");
      var path = path(profile, target);
      var assessedBatch = Batch.from(request);
      // A chat receipt carries the digest of the projection. The model still proves the full
      // file, column and reader above, and the same technical pin, batch and authority below.
      var facts=binding.at("/context/targetProfile");
      boolean reduced=facts.isObject() && !facts.has("nonNullCount") && !facts.has("invalidCount");
      if (reduced) {
        if (projectedProof==null) {
          projectedProfile=CsvDiscoveryProfile.profileHash(profile.source);
          projectedProof=hash(proofs.projection(projectedProfile));
        }
        require(projectedProfile.equals("sha256:"+binding.at("/context/profile/profileDigest").asText(""))
            && facts.path("ordinal").isInt() && facts.get("ordinal").intValue()==i
            && proofs.readers().get(id).type().name().equals(facts.path("dataType").textValue()),BINDING);
      }
      String expectedProof=reduced ? projectedProof : proofs.digest();
      // First what the proof is about: a proof of something else is refused and never verified again.
      require(batch.equals(assessedBatch) && authority != null
          && "FIT".equals(binding.at("/result/verdict").textValue())
          && profile.plan.at("/roots/record").equals(binding.at("/context/rowClassRef"))
          && path.equals(strings(assessed.path("path"))) && assessed.path("ordinal").asInt(-1) == i
          && id.equals(assessed.at("/transform/id").asText()) && assessed.at("/transform/version").asInt() == 1
          && expectedProof.equals(assessed.at("/transform/args/proofHash").textValue()), BINDING);
      // Then what it was verified under. When that has changed the proposal is not wrong, the proof is out of date.
      String rules = binding.path("rules").textValue();
      if (!(RULES.equals(rules) || UNION_RULES.equals(rules) || columns && AssessmentRules.columnRules(rules))
          || !pin.digest().equals(binding.path("pinHash").textValue())
          || !canonical(JSON.valueToTree(authority)).equals(canonical(binding.path("authority")))
          || !generation.equals(binding.path("mirrorGeneration").textValue())) throw new RowModelRemote.StaleProof();
      if (binding.hasNonNull("csv")) require(path.getLast().equals(binding.at("/csv/term/iri").asText())
          && "COLUMN".equals(binding.at("/csv/term/role").asText()), BINDING);
      int matches = 0;
      for (var item : binding.at("/result/evidence")) if ("CSV_READER_PROVEN".equals(item.path("code").asText())
          && item.path("ordinal").asInt(-1) == i && iri.equals(item.at("/details/rangeIri").asText())
          && id.equals(item.at("/details/reader").asText()) && (reduced ? !item.path("details").has("columnHash")
              : c.get("columnHash").equals(item.at("/details/columnHash")))
          && expectedProof.equals(item.at("/details/proofHash").asText())) matches++;
      require(matches == 1, BINDING);
      result.put(field, new Selection(i, iri, field, id, c.path("partial").booleanValue()));
    }
    for (String id : profile.evidence.keySet()) if (id.startsWith("reader-")) require(used.contains(id), BINDING);
    return Collections.unmodifiableMap(result);
  }

  private static JsonNode declared(RowModelProfile profile, String id) {
    var e = profile.evidence.get(id);
    require(e != null && "DECLARED".equals(e.path("kind").asText()) && e.path("ref").isTextual(), BINDING);
    return e;
  }

  private static List<String> path(RowModelProfile profile, JsonNode target) {
    var result = new LinkedList<String>();
    result.add(target.path("propertyIri").asText());
    String owner = target.path("node").asText();
    while (profile.nodes.containsKey(owner)) {
      var node = profile.nodes.get(owner);
      for (int i = node.path("path").size()-1; i >= 0; i--) {
        var step = node.get("path").get(i);
        require(!RowModelRules.inverse(step), BINDING);
        result.addFirst(step.path("propertyIri").asText());
      }
      owner = node.path("parent").asText();
    }
    require("record".equals(owner), BINDING);
    return result;
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.RowModelValues.trim;
import static it.comune.trieste.ouf.semantic.application.RowModelNegotiation.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import java.util.*;

final class RowModelCodelist {
  private final RowModelCatalog.Release release;
  private final Source source;
  private final String tenant, pinHash;
  private final RowModelProofs proofs;
  private final Runnable beforeProof;
  private final Map<String, JsonNode> maps;
  private static final long SAFE = (1L << 53) - 1;

  RowModelCodelist(RowModelCatalog.Release release, Source source, String tenant, RowModelProofs proofs) {
    this(release, source, tenant, proofs, null, () -> {});
  }

  RowModelCodelist(RowModelCatalog.Release release, Source source, String tenant, RowModelProofs proofs,
      String pinHash, Runnable beforeProof) {
    this.beforeProof = beforeProof;
    this.pinHash = pinHash;
    this.release = release;
    this.source = source;
    this.tenant = tenant;
    this.proofs = proofs;
    maps = index(read(release.manifest()).get("valueMaps"), "valueMapRef");
  }

  private UUID practice;

  private RowModelNegotiation config;
  private CodelistV2Exchange second;

  RowModelCodelist negotiated(UUID practice, RowModelNegotiation config) {
    return negotiated(practice,config,null);
  }

  RowModelCodelist negotiated(UUID practice, RowModelNegotiation config, CodelistV2Exchange second) {
    this.second = second;
    this.config = config;
    this.practice = practice;
    return this;
  }

  boolean negotiated() { return practice != null && pinHash != null; }

  void reconcile(JsonNode model, RowModelProfile profile, JsonNode leaf) {
    require(negotiated(), "CODELIST_NEGOTIATION");
    var list = leaf.path("codelist");
    var ref = UUID.fromString(list.at("/verification/assessmentRef").asText());
    var saved = proofs.load(tenant, pinHash, null, ref);
    var receipt = saved.path("receipt");
    var map = profile.maps.get(leaf.path("valueMapRef").asText());
    var rule = list.path("rule");
    if (indexedV2(leaf)) {
      require(second!=null && saved.has("published") && map!=null, "CODELIST_PROOF");
      var published = (ObjectNode)list.deepCopy();
      var evidence = published.remove("evidenceRef");
      require(published.equals(saved.get("published")) && evidence.equals(receipt.get("evidenceRef"))
          && tenant.equals(receipt.path("tenant").asText())
          && (profile.schema ? "FIRST_API_LOT" : "CSV_FILE").equals(receipt.path("basis").asText()),
          "CODELIST_PROOF");
      CodelistV2Exchange.check(published,receipt,second.identities);
      var choices = second.choices(tenant,release.view(),rule.get("target"));
      proofs.requireBinding(tenant,ref,second.binding(pinHash,choices));
      var manifest = choices.ready().stream().map(CodelistV2Projection::manifest)
          .filter(m -> m.get("indexHash").equals(rule.get("indexHash"))).findFirst()
          .orElseThrow(RowModelRemote.Stale::new);
      CodelistV2Contract.rule(rule,receipt,manifest);
      var definition = map.path("definition");
      require("INDEX_REF".equals(definition.path("kind").asText())
          && map.path("targetVocabulary").asText().equals(rule.at("/target/schemeIri").asText()
              + "@" + rule.get("publicationSetId").asText())
          && map.get("targetVocabulary").equals(definition.get("targetVocabulary"))
          && hash(definition).substring(7).equals(map.path("definitionSha256").asText()),"CODELIST_PROOF");
      CodelistV2Contract.same(map,rule,"valueMapRef","revisionId");
      CodelistV2Contract.same(definition,rule,"indexRef","indexHash");
    } else {
      proofs.requireBinding(tenant,ref,release.verificationBinding(config,rule,pinHash));
      require(saved.path("candidate").equals(list) && saved.path("descriptor").equals(map),"CODELIST_PROOF");
    }
    require(practice.toString().equals(receipt.path("practiceRef").asText())
        && receipt.path("sourceId").equals(model.at("/source/sourceId"))
        && receipt.path("profileHash").asText().equals(hash(model.path("source")))
        && receipt.path("analysisId").equals(model.path("analysisId"))
        && receipt.path("revision").asLong() == model.path("revision").asLong()
        && receipt.path("catalogHash").equals(model.at("/catalog/hash"))
        && receipt.path("generation").asText().equals(CodelistEvidenceReader.generation(release.view()))
        && (profile.schema || receipt.at("/rows/total").asLong() == profile.rowCount), "CODELIST_PROOF");
  }

  private static String text(JsonNode object, String field) {
    String value = object.path(field).textValue();
    require(value != null && !trim(value).isEmpty(), "CODELIST_" + field);
    return value;
  }

  private record Observation(String code, String description, long count) {}
  private record Coverage(long matched, long unmatched, long ambiguous) {
    void write(ObjectNode out) {
      out.put("matched", matched).put("unmatched", unmatched).put("ambiguous", ambiguous);
    }
  }
  private record Match(Classification policy, JsonNode map, Coverage distinct, Coverage rows) {}

  ObjectNode evaluate(ObjectNode request, boolean save) {
    require(request.size() == 10 && text(request, "sourceId").equals(source.sourceId())
        && text(request, "profileHash").equals(source.profileHash())
        && request.path("values").isArray() && !request.get("values").isEmpty(), "CODELIST_REQUEST");
    RowModelRemote.uuid(request.path("analysisId"));
    var view = release.view();
    if (!JSON.valueToTree(view.catalog()).equals(request.get("catalog"))
        || !view.generation().equals(request.path("generation").textValue())) throw new RowModelRemote.Stale();
    String criterion = text(request, "criterion");
    require(Set.of("NOTATION", "LABEL", "PAIR").contains(criterion), "CODELIST_CRITERION");
    String field = text(request, "field"), property = text(request, "propertyIri"), period = text(request, "period");
    boolean counts = request.get("values").get(0).has("count");
    require(counts || "collection:0".equals(source.unitRef()), "CSV_FREQUENCIES_REQUIRED");
    var observations = parse(request.get("values"), criterion, counts);
    var candidates = new ArrayList<Match>();
    var rejected = JSON.createArrayNode();
    var policies = source.classifications() == null ? List.<Classification>of() : source.classifications();
    boolean authorized = false;
    for (var policy : policies) {
      if (!field.equals(policy.field()) || !property.equals(policy.propertyIri())) continue;
      if (!view.catalog().hash().equals(policy.catalogHash()) || !view.generation().equals(policy.generation())) continue;
      require(policy.rangeIri() != null && policy.branch() != null && policy.level() != null
          && policy.edition() != null && policy.evidenceRef() != null, "CODELIST_CONFIGURATION");
      authorized = true;
      JsonNode map = maps.get(policy.valueMapRef());
      require(map != null, "MAP_PIN");
      String scheme = scheme(map);
      if (!period.equals(policy.period()) || criterion.equals("PAIR")
          && (policy.descriptionField() == null || policy.descriptionField().isBlank()
              || field.equals(policy.descriptionField()))) {
        reject(rejected, scheme, "PERIOD_OR_CRITERION");
        continue;
      }
      if (!counts && criterion.equals("PAIR") && !observations.equals(relation(policy))) {
        reject(rejected, scheme, "PAIR_UNPROVEN");
        continue;
      }
      try {
        var match = match(policy, map, scheme, observations, criterion);
        candidates.add(match);
        if (match.distinct.unmatched > 0) reject(rejected, scheme, "INCOMPLETE_COVERAGE");
      } catch (RowModelIndex.Violation failure) {
        reject(rejected, scheme, failure.code);
      }
    }
    if (!authorized) throw new SecurityException();
    var complete = candidates.stream().filter(m -> m.distinct.unmatched == 0).toList();
    var selected = complete.size() == 1 ? complete.getFirst() : null;
    if (complete.size() > 1) for (var candidate : complete) reject(rejected, scheme(candidate.map), "AMBIGUOUS_SCHEME");
    var best = selected != null ? selected : candidates.stream()
        .max(Comparator.comparingLong((Match m) -> m.distinct.matched).thenComparing(m -> m.policy.valueMapRef()))
        .orElse(null);
    long total = observations.stream().mapToLong(Observation::count).sum();
    int size = (int) observations.stream().map(Observation::code).distinct().count();
    var distinct = best == null ? new Coverage(0, size, 0) : complete.size() > 1 ? new Coverage(0, size, size) : best.distinct;
    var rows = best == null ? new Coverage(0, total, 0) : complete.size() > 1 ? new Coverage(0, total, total) : best.rows;
    var response = JSON.createObjectNode();
    distinct.write(response);
    response.set("rejected", rejected);
    response.putNull("candidate");
    var proof = request.deepCopy();
    proof.remove("values");
    proof.put("valuesHash", hash(values(observations, counts))).put("basis", counts ? "DISTINCT" : "ENUM");
    proof.put("distinctHash", hash(JSON.valueToTree(observations.stream().map(Observation::code).distinct().toList())));
    proof.put("policyHash", pinHash == null ? hash(JSON.valueToTree(source)) : pinHash);
    var coverage = proof.putObject("coverage");
    distinct.write(coverage);
    coverage.set("rejected", rejected);
    if (counts) rows.write(proof.putObject("rows"));
    if (best != null) proof.set("definitionSha256", best.map.get("definitionSha256"));
    beforeProof.run();
    String ref = save ? proofs.save(tenant, proof) : proofs.find(tenant, proof);
    response.put("assessmentRef", ref);
    if (selected != null) {
      var candidate = response.putObject("candidate");
      candidate.set("valueMap", selected.map);
      var p = selected.policy;
      var list = candidate.putObject("codelist").put("station", "CODELIST").put("propertyIri", property)
          .put("rangeIri", p.rangeIri()).put("codelistRef", scheme(selected.map)).put("branch", p.branch())
          .put("level", p.level()).put("edition", p.edition()).put("period", period).put("criterion", criterion)
          .put("evidenceRef", p.evidenceRef()).put("assessmentRef", ref).put("basis", counts ? "DISTINCT" : "ENUM")
          .put("unmatchedPolicy", "KEEP_RAW");
      if (criterion.equals("PAIR")) list.put("descriptionField", p.descriptionField());
      if (counts) rows.write(list.putObject("rows"));
      list.set("sentinels", JSON.valueToTree(p.sentinels() == null ? List.of() : p.sentinels()));
      list.set("rejected", rejected);
      distinct.write(list);
      RowModelJson.validateV2(list, "codelist");
    }
    return response;
  }

  private String scheme(JsonNode map) {
    String suffix = "@" + release.view().catalog().publicationSetId();
    String vocabulary = text(map, "targetVocabulary");
    require(vocabulary.endsWith(suffix) && text(map, "valueMapRef").endsWith(suffix), "CODELIST_PIN");
    return vocabulary.substring(0, vocabulary.length() - suffix.length());
  }

  private static void reject(ArrayNode rejected, String scheme, String reason) {
    var item = JSON.createObjectNode().put("codelistRef", scheme).put("reason", reason);
    for (var existing : rejected) if (existing.equals(item)) return;
    rejected.add(item);
  }

  private static List<Observation> parse(JsonNode values, String criterion, boolean counts) {
    var result = new ArrayList<Observation>();
    long total = 0;
    var seen = new HashSet<List<String>>();
    for (var value : values) {
      String code = trim(text(value, "code"));
      String description = value.has("description") ? text(value, "description") : "";
      proposal(!criterion.equals("PAIR") || !description.isEmpty(), "PAIR_DESCRIPTION", ProposalRefusal.Reason.PAIR_FIELD);
      require(value.size() == 1 + (counts ? 1 : 0) + (description.isEmpty() ? 0 : 1)
          && value.has("count") == counts && (!counts || value.get("count").isIntegralNumber()), "CODELIST_VALUES");
      long count = counts ? value.get("count").asLong() : 1;
      require(count > 0 && count <= SAFE - total && seen.add(List.of(code, description)), "CODELIST_COUNTS");
      total += count;
      result.add(new Observation(code, description, count));
    }
    result.sort(Comparator.comparing(Observation::code).thenComparing(Observation::description));
    return result;
  }

  private static ArrayNode values(List<Observation> observations, boolean counts) {
    var values = JSON.createArrayNode();
    for (var item : observations) {
      var value = values.addObject().put("code", item.code);
      if (!item.description.isEmpty()) value.put("description", item.description);
      if (counts) value.put("count", item.count);
    }
    return values;
  }

  // The relation is independent of the command, nested under the admitted source and release.
  private static List<Observation> relation(Classification policy) {
    var proof = policy.relation();
    if (proof == null || proof.values() == null || proof.evidenceHash() == null
        || !proof.evidenceHash().matches("sha256:[0-9a-f]{64}")) return List.of();
    var pairs = parse(JSON.valueToTree(proof.values()), "PAIR", false);
    return hash(values(pairs, false)).equals(proof.pairsHash()) ? pairs : List.of();
  }

  private ArrayNode schemaPairs(JsonNode list, String field, RowModelProfile profile) {
    String ref = list.path("evidenceRef").asText();
    String description = list.path("descriptionField").asText();
    var policies = source.classifications() == null ? List.<Classification>of() : source.classifications();
    var matches = policies.stream().filter(p -> field.equals(p.field()) && ref.equals(p.evidenceRef())
        && release.view().catalog().hash().equals(p.catalogHash()) && release.view().generation().equals(p.generation())
        && list.path("propertyIri").asText().equals(p.propertyIri()) && list.path("period").asText().equals(p.period())
        && profile.leaves.get(field).path("valueMapRef").asText().equals(p.valueMapRef())
        && description.equals(p.descriptionField()) && p.relation() != null
        && hash(profile.evidence.get(ref)).equals(p.relation().evidenceHash())).toList();
    require(matches.size() == 1, "PAIR_UNPROVEN");
    var pairs = relation(matches.getFirst());
    var codes = new HashSet<String>();
    for (var value : profile.columns.get(field).path("enum")) if (!value.isNull())
      require(codes.add(trim(value.textValue())), "PAIR_ENUM");
    var descriptions = profile.columns.get(description).path("enum");
    require(!pairs.isEmpty() && codes.size() == pairs.size(), "PAIR_COVERAGE");
    var allowed = new HashSet<String>();
    for (var value : descriptions) if (value.isTextual()) allowed.add(value.textValue());
    for (var pair : pairs)
      require(codes.remove(pair.code) && (descriptions.isMissingNode() || allowed.contains(pair.description)),
          "PAIR_COVERAGE");
    if (!descriptions.isMissingNode())
      require(allowed.equals(new HashSet<>(pairs.stream().map(Observation::description).toList())), "PAIR_COVERAGE");
    return values(pairs, false);
  }

  private Match match(Classification policy, JsonNode map, String scheme, List<Observation> values, String criterion) {
    RowModelJson.validateV2(map, "valueMap");
    var entries = RowModelValues.codes(map);
    var members = release.evaluator().second().vocabulary(policy.propertyIri(), policy.rangeIri(), scheme, policy.branch());
    if (!members.keySet().containsAll(entries.values())) throw new RowModelIndex.Violation("CONCEPT_SCHEME", scheme);
    var lookup = new HashMap<String, Set<String>>();
    members.forEach((iri, tokens) -> {
      var keys = criterion.equals("LABEL") ? tokens.labels() : tokens.notations();
      for (String key : keys) lookup.computeIfAbsent(trim(key), ignored -> new HashSet<>()).add(iri);
    });
    if (policy.sentinels() != null) for (String sentinel : policy.sentinels())
      if (!entries.containsKey(sentinel) || !Set.of(entries.get(sentinel)).equals(lookup.get(sentinel)))
        throw new RowModelIndex.Violation("SENTINEL_UNRESOLVED", scheme);
    var missing = new HashSet<String>();
    var ambiguous = new HashSet<String>();
    var weights = new HashMap<String, Long>();
    var descriptions = new HashMap<String, String>();
    for (var value : values) {
      String code = value.code;
      weights.merge(code, value.count, Long::sum);
      var choices = lookup.getOrDefault(code, Set.of());
      var previous = descriptions.putIfAbsent(code, value.description);
      if (previous != null && !previous.equals(value.description)) ambiguous.add(code);
      if (choices.size() > 1 || choices.size() == 1 && !value.description.isEmpty()
          && !members.get(choices.iterator().next()).labels().contains(value.description)) ambiguous.add(code);
      if (choices.size() != 1 || !Objects.equals(choices.iterator().next(), entries.get(code))
          || ambiguous.contains(code)) missing.add(code);
    }
    long matched = 0, unmatched = 0, ambiguousRows = 0;
    for (var item : weights.entrySet()) {
      if (missing.contains(item.getKey())) unmatched += item.getValue();
      else matched += item.getValue();
      if (ambiguous.contains(item.getKey())) ambiguousRows += item.getValue();
    }
    return new Match(policy, map, new Coverage(weights.size() - missing.size(), missing.size(), ambiguous.size()),
        new Coverage(matched, unmatched, ambiguousRows));
  }

  void attestations(RowModelProfile profile) {
    profile.leaves.forEach((field, leaf) -> {
      if (RowModelProfile.include(leaf) && "LIST".equals(leaf.at("/nativeList/kind").textValue())
          && RowModelV2Checks.LIST_IDENTIFIER.equals(leaf.at("/target/propertyIri").textValue()))
        require(pinHash != null, "LIST_TARGET");
      var scope = leaf.at("/nativeList/scope");
      boolean point = "POINT_FROM_LAT_LON_V1".equals(leaf.at("/constructor/constructorId").textValue());
      if (!point && scope.isMissingNode()) return;
      var hashes = strings(leaf.get("evidenceRefs")).stream().filter(id -> profile.kind(id).equals("ATTESTED"))
          .map(profile.evidence::get).map(RowModelJson::hash).toList();
      if (point) {
        if (source.points() == null) return;
        for (var pin : source.points()) {
          if (field.equals(pin.field()) && leaf.at("/target/propertyIri").asText().equals(pin.propertyIri())
              && hashes.contains(pin.evidenceHash()) && pin.rangeIri() != null)
            require(profile.pointRanges.put(field, pin.rangeIri()) == null, "POINT_AMBIGUOUS");
        }
      } else {
        require(source.sharedLists() != null && source.sharedLists().stream().anyMatch(pin ->
            field.equals(pin.field()) && scope.asText().equals(pin.scope()) && hashes.contains(pin.evidenceHash())),
            "LIST_ATTESTATION");
      }
    });
  }

  void verify(JsonNode model, RowModelProfile profile) {
    // Only dynamic reviews carry the owner's execution pin. Installed sources have no pin.
    profile.knownDataset = RowModelLocalKey.knownDataset(model, pinHash != null);
    attestations(profile);
    profile.leaves.forEach((field, leaf) -> {
      if (indexed(leaf)) {
        reconcile(model, profile, leaf);
        return;
      }
      if (!leaf.has("codelist") || !profile.schema && !profile.values.keySet().containsAll(profile.included)) return;
      var list = leaf.get("codelist");
      var request = JSON.createObjectNode().put("field", field).put("generation", release.view().generation())
          .put("sourceId", source.sourceId()).put("profileHash", hash(model.get("source")));
      for (var key : List.of("analysisId", "catalog")) request.set(key, model.get(key));
      for (var key : List.of("propertyIri", "criterion", "period")) request.set(key, list.get(key));
      var values = request.putArray("values");
      String description = list.path("descriptionField").textValue();
      if (profile.schema) {
        require(list.path("basis").asText().equals("ENUM"), "CODELIST_BASIS");
        if (description != null) values.addAll(schemaPairs(list, field, profile));
        else for (var value : profile.columns.get(field).path("enum"))
          if (!value.isNull()) values.addObject().set("code", value);
      } else {
        require(list.path("basis").asText().equals("DISTINCT"), "CODELIST_BASIS");
        var frequencies = new LinkedHashMap<ObjectNode, Long>();
        for (int i = 0; i < profile.rowCount; i++) {
          String raw = profile.values.get(field).get(i);
          if (raw == null) continue;
          var item = JSON.createObjectNode().put("code", trim(raw));
          if (description != null) item.put("description", profile.values.get(description).get(i));
          frequencies.merge(item, 1L, Long::sum);
        }
        frequencies.forEach((item, count) -> values.add(item.deepCopy().put("count", count.longValue())));
      }
      var candidate = evaluate(request, false).get("candidate");
      proposal(candidate.isObject() && list.path("matched").asLong() == candidate.at("/codelist/matched").asLong(),
          ProposalRefusal.Reason.CODELIST_COVERAGE);
      require(canonical(list).equals(canonical(candidate.get("codelist")))
          && profile.maps.get(leaf.get("valueMapRef").asText()).equals(candidate.path("valueMap")), "CODELIST_PROOF");
    });
  }
}

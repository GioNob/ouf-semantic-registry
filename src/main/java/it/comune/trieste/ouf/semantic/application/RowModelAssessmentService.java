package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Local assessment only. Does not issue adoption grants, attest THS or initiate an ingestion. */
@Service
@ConditionalOnProperty(name = "ouf.semantic.row-model.enabled", havingValue = "true")
@ConditionalOnProperty(name = "ouf.semantic.row-model.remote-enabled", havingValue = "false", matchIfMissing = true)
public final class RowModelAssessmentService {
  public enum Status { VERIFICATO_SU_SCHEMA, DA_RIVEDERE, BLOCKED, PASS;

    boolean approvable() { return this == PASS || this == VERIFICATO_SU_SCHEMA; }
  }
  public record Binding(String profileHash, String planHash, String basisHash) {}
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Rule(String code, String status, String severity, String owner, String phase,
                     List<String> fields, List<String> proof, String counterexample, String obligation) {}
  public record Result(Status status, Binding binding, List<Rule> rules) {}
  public record Receipt(String generation, String catalogHash, Result result) {}

  private final OntopiaMirrorProvider mirror;
  private final RowModelIndex index;
  private static final class TableIndex {
    private final boolean live;
    private final Map<String, TableOntology.Proof> proofs;
    TableIndex(boolean live) { this(live, null); }
    TableIndex(boolean live, Map<String, TableOntology.Proof> proofs) {
      this.live = live;
      this.proofs = proofs;
    }
    private TableOntology value;
    synchronized TableOntology get(OntopiaMirrorProvider mirror, RowModelIndex index) {
      if (value == null) value = new TableOntology(mirror, live, proofs, index);
      return value;
    }
  }
  private final TableIndex table;
  TableOntology table() { return table.get(mirror,index); }
  private final String catalogHash;
  private final RowModelIndex second;

  boolean live() { return table.live; }
  RowModelIndex second() { return second; }

  public RowModelAssessmentService(OntopiaMirrorProvider mirror, String catalogHash) {
    this(mirror, catalogHash, false);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public RowModelAssessmentService(OntopiaMirrorProvider mirror,
      @Value("${ouf.semantic.row-model.catalog-hash:}") String catalogHash,
      @Value("${ouf.semantic.row-model.live-catalog:false}") boolean live) {
    require(catalogHash.matches("sha256:[0-9a-f]{64}"), "CATALOG_PIN_REQUIRED");
    this.catalogHash = catalogHash;
    this.mirror = mirror;
    this.table = new TableIndex(live);
    this.index = new RowModelIndex(mirror);
    this.second = index.forV2();
  }

  // Bind the new manifest without rebuilding any mirror projection.
  private RowModelAssessmentService(RowModelAssessmentService base, String hash) {
    mirror = base.mirror;
    index = base.index;
    second = base.second;
    table = base.table;
    catalogHash = hash;
  }

  RowModelAssessmentService rebind(String hash) { return new RowModelAssessmentService(this, hash); }

  RowModelAssessmentService(RowModelAssessmentService base, Map<String,TableOntology.Proof> proofs) {
    this(base, proofs, base.index);
  }

  RowModelAssessmentService(RowModelAssessmentService base, Map<String,TableOntology.Proof> proofs,
                            List<RowModelIndex.Published> rows) {
    this(base,proofs,base.index.published(rows));
  }

  private RowModelAssessmentService(RowModelAssessmentService base, Map<String,TableOntology.Proof> proofs,
                                    RowModelIndex published) {
    mirror = base.mirror;
    index = published;
    catalogHash = base.catalogHash;
    second = index.forV2(proofs);
    table = new TableIndex(true, proofs);
  }
  // Only the two negotiated formats per active scheme. A new release starts with an empty cache.
  private final Map<String,CodelistV2Projection> vocabularies = new java.util.concurrent.ConcurrentHashMap<>();

  CodelistV2Projection localVocabulary(RowModelCatalog.View view,String property,String range,String scheme,boolean third) {
    require(catalogHash.equals(view.catalog().hash()),"CATALOG_HASH");
    return vocabularies.computeIfAbsent(third+":"+scheme,
        ignored -> CodelistV2Store.localVocabulary(view,second,property,range,scheme,third));
  }

  OntopiaMirrorProvider mirror() { return mirror; }

  String generation() { return index.generation(); }

  /** CSV columns are the owner's ordered projections, null for a missing cell. Never supply rows for SCHEMA. */
  public Receipt assess(byte[] document, byte[] catalog, Map<String, List<String>> csvColumns) {
    return assess(document, catalog, csvColumns, null);
  }

  Receipt assess(byte[] document, byte[] catalog, Map<String, List<String>> csvColumns, RowModelCodelist codes) {
    return assess(document, catalog, new RowModelCsv.Evidence(csvColumns, new BitSet()), codes);
  }

  Receipt assess(byte[] document, byte[] catalog, RowModelCsv.Evidence csvColumns, RowModelCodelist codes) {
    var model = read(document);
    require(V2.equals(model.path("contract").asText()) == (codes != null), "ROW_MODEL_NEGOTIATION");
    validate(model, false, codes != null && codes.negotiated());
    var manifest = read(catalog);
    JsonNode pin = model.get("catalog");
    require(catalogHash.equals(hash(manifest)) && catalogHash.equals(pin.get("hash").textValue())
        && pin.get("publicationSetId").equals(manifest.get("publicationSetId"))
        && pin.get("version").equals(manifest.get("version")), "CATALOG_HASH");
    var binding = binding(model);
    var profile = new RowModelProfile(model, csvColumns);
    if (model.has("result")) checkPrior(model.get("result"), binding, profile);
    if (codes != null) codes.verify(model, profile);
    var result = new RowModelRules(profile.v2 ? second : index, profile, manifest).evaluate(binding);
    return new Receipt(index.generation(), catalogHash, result);
  }

  public void requireCurrent(Receipt receipt, byte[] document, byte[] catalog, Map<String, List<String>> csvColumns) {
    require(assess(document, catalog, csvColumns).equals(receipt), "STALE_BINDING");
  }

  static Binding binding(ObjectNode model) {
    var source = model.get("source");
    var projection = JSON.createObjectNode();
    projection.set("schemaVersion", source.get("schemaVersion"));
    projection.set("projection", source.get("projection"));
    require(hash(projection).equals(source.path("schemaHash").asText()), "SCHEMA_HASH");
    var basis = model.deepCopy();
    basis.remove("result");
    return new Binding(hash(source), hash(model.get("plan")), hash(basis));
  }

  private static void checkPrior(JsonNode result, Binding binding, RowModelProfile profile) {
    require(result.get("binding").equals(JSON.valueToTree(binding)), "STALE_BINDING");
    var rules = result.get("rules");
    if (result.has("approval")) {
      var approval = result.get("approval");
      require(binding.basisHash().equals(approval.get("basisHash").asText()), "STALE_APPROVAL");
      require(hash(rules).equals(approval.get("rulesHash").asText()), "STALE_RULES");
    }
    var pending = new HashSet<String>();
    for (var rule : rules) {
      require(profile.columns.keySet().containsAll(strings(rule.get("fields"))), "RULE_FIELD");
      boolean deferred = "DEFERRED".equals(rule.get("status").asText());
      for (String id : strings(rule.path("proof"))) {
        require(profile.evidence.containsKey(id), "RULE_PROOF");
        require(profile.kind(id).equals("DEFERRED") == deferred, "PROOF_KIND");
      }
      if (deferred) pending.add(rule.path("code").asText() + "/" + rule.path("owner").asText()
          + "/" + rule.path("phase").asText());
    }
    if (profile.schema) for (var obligation : RowModelRules.BASE)
      require(pending.contains(obligation.code() + "/" + obligation.owner() + "/" + obligation.phase()), "LOT_OBLIGATIONS");
  }
}

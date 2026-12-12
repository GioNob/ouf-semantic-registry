package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RowModelV2Test {
  private static final Path ROOT = Path.of("contracts/ouf.row-model.v2");
  private static ObjectNode manifest;
  private static RowModelCatalog.Release release;
  private static String generation;
  private final RowModelCatalog catalog = mock(RowModelCatalog.class);
  private final RowModelGateway owner = mock(RowModelGateway.class);
  private final RowModelProofs store = mock(RowModelProofs.class);
  private final Set<String> persisted = new HashSet<>();
  private RowModelRemote remote;
  private ObjectNode basis, expected, sent;
  private String tenant;
  private int pages;

  static ObjectNode vector(String file) throws Exception {
    return read(Files.readAllBytes(ROOT.resolve(file + ".json")));
  }

  @BeforeAll static void verifyInventoryBeforeBuildingIndex() throws Exception {
    var inventory = vector("impronte");
    assertThat(inventory.size()).isEqualTo(51);
    for (var entry : inventory.properties())
      assertThat(hash(read(Files.readAllBytes(ROOT.resolve(entry.getKey()))))).as(entry.getKey())
          .isEqualTo(entry.getValue().asText());
    manifest = vector("catalogo");
    generation = vector("esempi/bundle-attesa").get("generation").asText();
    var mirror = RowModelMirror.synthetic(manifest.get("turtle").asText(), generation);
    var pin = new RowModelCatalog.Catalog(manifest.get("version").asText(),
        UUID.fromString(manifest.get("publicationSetId").asText()), hash(manifest));
    release = new RowModelCatalog.Release(null, new RowModelCatalog.View(pin, generation), bytes(manifest),
        new RowModelAssessmentService(mirror, pin.hash()));
  }

  private static byte[] bytes(JsonNode value) { return canonical(value).getBytes(UTF_8); }

  private void prepare(String name) throws Exception {
    var input = vector(name);
    basis = input.has("model") ? (ObjectNode) input.get("model") : input;
    expected = (ObjectNode) basis.remove("result");
    tenant = basis.get("tenant").asText();
    when(catalog.snapshot()).thenReturn(release);
    var sample = vector("casi-riferimento/prima").at("/model/plan/leaves/1");
    var list = sample.get("codelist");
    var policy = new RowModelNegotiation.Classification(hash(manifest), generation, sample.get("field").asText(),
        list.get("propertyIri").asText(), list.get("rangeIri").asText(), sample.get("valueMapRef").asText(),
        list.get("branch").asText(), list.get("level").asText(), list.get("edition").asText(),
        list.get("period").asText(), "/nome", list.get("evidenceRef").asText(), List.of());
    var lists = vector("casi-riferimento/liste").get("model");
    var shared = new RowModelNegotiation.SharedList(lists.at("/plan/leaves/1/field").asText(),
        lists.at("/plan/leaves/1/nativeList/scope").asText(), hash(lists.at("/evidence/1")));
    var source = new RowModelNegotiation.Source(basis.at("/source/sourceId").asText(),
        UUID.fromString(basis.at("/source/unitProfileRef/profileId").asText()), 1,
        List.of(V2, "ouf.mapping-bundle.v1", "ouf.lot-outcome.v1"), List.of(policy), List.of(shared), List.of());
    remote = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of(source)), store);
    when(store.save(eq(tenant), any())).thenAnswer(call -> {
      var proof = call.getArgument(1, ObjectNode.class);
      assertThat(proof.has("values")).isFalse();
      persisted.add(hash(proof));
      return list.get("assessmentRef").asText();
    });
    when(store.find(eq(tenant), any())).thenAnswer(call -> {
      if (!persisted.contains(hash(call.getArgument(1, ObjectNode.class)))) throw new RowModelRemote.Stale();
      return list.get("assessmentRef").asText();
    });
    when(owner.attest(any())).thenAnswer(call -> {
      sent = read(call.getArgument(0, byte[].class));
      assertThat(sent.get("manifest")).isEqualTo(manifest);
      assertThat(sent.get("generation").asText()).isEqualTo(generation);
      assertThat(sent.at("/model/result").has("approval")).isFalse();
      assertThat(sent.at("/model/result/binding")).isEqualTo(expected.get("binding"));
      return bytes(ack());
    });
    if (input.at("/input/csv").isTextual()) {
      var lines = input.at("/input/csv").asText().lines().toList();
      when(owner.csvEvidence(any())).thenAnswer(call -> {
        var request = read(call.getArgument(0, byte[].class));
        assertThat(request.size()).isEqualTo(6);
        assertThat(request.path("profileHash").asText()).isEqualTo(hash(basis.get("source")));
        assertThat(request.get("offset").asInt()).isEqualTo(pages);
        var page = JSON.createObjectNode().put("offset", pages).put("profileHash", hash(basis.get("source")));
        var columns = page.putObject("columns");
        var names = List.of(lines.getFirst().split(";"));
        String[] row = lines.get(++pages).split(";", -1);
        for (var leaf : basis.at("/plan/leaves")) if (RowModelProfile.include(leaf)) {
          String field = leaf.get("field").asText();
          columns.putArray(field).add(row[names.indexOf(field)]);
        }
        if (pages == lines.size() - 1) page.putNull("nextOffset");
        else page.put("nextOffset", pages);
        return bytes(page);
      });
    }
  }

  private ObjectNode ack() {
    var ack = JSON.createObjectNode().put("version", 4).put("state", sent.at("/model/result/status").asText())
        .put("receiptRef", UUID.randomUUID().toString());
    ack.putObject("next").put("contract", "ouf.next-step.v1").put("action", "DONE")
        .put("reasonCode", "ROW_MODEL_RECORDED").put("outcome", "SUCCEEDED").put("userMessage", "Verifica registrata.");
    return ack;
  }

  private byte[] command() {
    var request = JSON.createObjectNode().put("practiceRef", UUID.randomUUID().toString()).put("expectedVersion", 3);
    request.set("analysisId", basis.get("analysisId"));
    request.set("basis", basis);
    return bytes(request);
  }

  private ObjectNode codes() {
    var leaf = basis.at("/plan/leaves/1");
    var request = JSON.createObjectNode().put("sourceId", basis.at("/source/sourceId").asText())
        .put("profileHash", hash(basis.get("source"))).put("generation", generation)
        .put("field", leaf.get("field").asText());
    for (String key : List.of("propertyIri", "criterion", "period")) request.set(key, leaf.get("codelist").get(key));
    for (String key : List.of("analysisId", "catalog")) request.set(key, basis.get(key));
    var values = request.putArray("values");
    for (var value : basis.at("/source/projection/document/properties/tono/enum"))
      values.addObject().set("code", value);
    return request;
  }

  private ObjectNode assess() { return remote.assess(command(), tenant, id -> {}); }

  @ParameterizedTest
  @ValueSource(strings = {"casi-riferimento/array", "casi-riferimento/array-errore", "casi-riferimento/prima",
      "casi-riferimento/rettifica", "casi-riferimento/attesa", "casi-riferimento/esclusione", "casi-riferimento/liste",
      "casi-riferimento/csv", "casi-riferimento/csv-errore", "casi-riferimento/decimali", "esempi/numero", "esempi/composizione"})
  void ownerRoundTrip(String name) throws Exception {
    prepare(name);
    if (!basis.at("/plan/valueMaps").isEmpty()) {
      assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
      var assessment = remote.codelist(bytes(codes()), tenant, id -> {});
      assertThat(canonical(assessment.at("/candidate/codelist"))).isEqualTo(canonical(basis.at("/plan/leaves/1/codelist")));
      assertThat(assessment.at("/candidate/valueMap")).isEqualTo(basis.at("/plan/valueMaps/0"));
    }
    var response = assess();
    assertThat(response.size()).isEqualTo(3);
    assertThat(response.has("next")).isFalse();
    assertThat(response.path("state").asText()).isEqualTo(name.endsWith("attesa")
        ? "VERIFICATO_SU_SCHEMA" : expected.get("status").asText());
    if ("SCHEMA".equals(basis.at("/source/mode").asText())) verify(owner, never()).csvEvidence(any());
    else assertThat(pages).isEqualTo(2);
    for (var rule : expected.get("rules")) if (!"PASS".equals(rule.get("status").asText()))
      assertThat(sent.at("/model/result/rules").findValuesAsText("code")).contains(rule.get("code").asText());
  }

  @ParameterizedTest
  @ValueSource(strings = {"ambigui","residui","v1","lettore","mix","dipendenza","ambito","copertura","decimale","passo","input"})
  void rejectsBadPlans(String name) throws Exception {
    prepare("esempi/no-" + name);
    if (name.equals("copertura")) remote.codelist(bytes(codes()), tenant, id -> {});
    assertThatIllegalArgumentException().isThrownBy(this::assess);
    verify(owner, never()).attest(any());
  }

  @Test void noEvidenceAndNoPartialSuccess() throws Exception {
    prepare("casi-riferimento/csv");
    doReturn(new byte[0]).when(owner).csvEvidence(any());
    assertThat(assess().get("state").asText()).isEqualTo("BLOCKED");
    assertThat(sent.at("/model/result/rules").findValuesAsText("code")).contains("VALUE_EVIDENCE_MISSING");
    var bad = ack();
    ((ObjectNode) bad.get("next")).put("action", "POLL");
    doReturn(bytes(bad)).when(owner).attest(any());
    assertThatThrownBy(this::assess).isInstanceOf(RowModelGateway.Rejected.class);
    bad.remove("next");
    doReturn(bytes(bad)).when(owner).attest(any());
    assertThatThrownBy(this::assess).isInstanceOf(RowModelGateway.Rejected.class);
  }

  @Test void noPartialMapOrCrossGenerationProof() throws Exception {
    prepare("casi-riferimento/prima");
    var request = codes();
    ((ArrayNode) request.get("values")).addObject().put("code", " Z ");
    var result = remote.codelist(bytes(request), tenant, id -> {});
    assertThat(result.get("candidate").isNull()).isTrue();
    assertThat(result.get("matched").asLong()).isEqualTo(2);
    assertThat(result.get("unmatched").asLong()).isOne();
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
    assertThatThrownBy(() -> remote.codelist(bytes(request.put("generation", "old")), tenant, id -> {}))
        .isInstanceOf(RowModelRemote.Stale.class);
    var pair = codes().put("criterion", "PAIR");
    for (var value : pair.get("values")) ((ObjectNode) value).put("count", 2).put("description", "other");
    var mismatch = remote.codelist(bytes(pair), tenant, id -> {});
    assertThat(mismatch.get("ambiguous").asLong()).isEqualTo(2);
    assertThat(mismatch.get("unmatched").asLong()).isEqualTo(2);
    assertThat(mismatch.get("candidate").isNull()).isTrue();
    verifyNoInteractions(owner);
  }

  @Test void changedGenerationStopsBeforeAttestingEvenWhenTheCatalogIsUnchanged() throws Exception {
    prepare("casi-riferimento/array");
    var other = new RowModelCatalog.Release(null, new RowModelCatalog.View(release.view().catalog(), "next"),
        release.manifest(), release.evaluator());
    when(catalog.snapshot()).thenReturn(release, other);
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
    verifyNoInteractions(owner);
  }

  @Test void weightedDistinctAndPairProofsUseEveryRow() throws Exception {
    prepare("casi-riferimento/prima");
    var request = codes();
    ((ObjectNode) request.at("/values/0")).put("count", 2);
    assertThatIllegalArgumentException().isThrownBy(() -> remote.codelist(bytes(request), tenant, id -> {}));
    ((ObjectNode) request.at("/values/1")).put("count", 5);
    var result = remote.codelist(bytes(request), tenant, id -> {});
    assertThat(result.at("/candidate/codelist/rows/matched").asLong()).isEqualTo(7L);
    assertThat(result.at("/candidate/codelist/basis").asText()).isEqualTo("DISTINCT");
    ((ObjectNode) request.at("/values/1")).put("code", "0R");
    assertThat(remote.codelist(bytes(request), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void wrongCsvOffsetOrFrequenciesNeverAttest() throws Exception {
    prepare("casi-riferimento/csv");
    var page = JSON.createObjectNode().put("profileHash", hash(basis.get("source"))).put("offset", 1).putNull("nextOffset");
    var cols = page.putObject("columns");
    cols.putArray("sigla").add("M01").add("M02");
    cols.putArray("titolo").add("Luce").add("changed");
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("CSV_PAGE");
    doReturn(bytes(page.put("offset", 0))).when(owner).csvEvidence(any());
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("CSV_FREQUENCIES");
    verify(owner, never()).attest(any());
  }

  @Test void policyRevocationBetweenPagesStopsBeforeAttestation() throws Exception {
    prepare("casi-riferimento/liste");
    assertThatThrownBy(() -> remote.assess(command(), tenant, id -> {
      if (pages > 0) throw new SecurityException();
    })).isInstanceOf(SecurityException.class);
    assertThat(pages).isOne();
    verify(owner, never()).attest(any());
  }

  @Test void unionAllowsSubclassButConflictingOrDeprecatedTypesFail() {
    var mirror = RowModelMirror.synthetic(manifest.path("turtle").asText() + """
        :Special a owl:Class ; rdfs:subClassOf :Modulo .
        :Other a owl:Class ; owl:disjointWith :Modulo .
        :Broken a owl:Class ; rdfs:subClassOf :Other, :Modulo .
        :Old a owl:Class ; owl:deprecated true .
        :link a owl:ObjectProperty ; rdfs:domain [ owl:unionOf (:Modulo :Punto) ] ; rdfs:range :Ente .
        """, generation);
    var index = new RowModelIndex(mirror).forV2();
    String base = "urn:fixture:prisma:";
    index.step(base + "link", base + "Special", base + "Ente", false);
    assertThatThrownBy(() -> index.step(base + "link", base + "Broken", base + "Ente", false))
        .isInstanceOf(RowModelIndex.Violation.class);
    assertThatThrownBy(() -> index.checkClass(base + "Old")).isInstanceOf(RowModelIndex.Violation.class);
    assertThatThrownBy(() -> index.step(base + "link", base + "Other", base + "Ente", false))
        .isInstanceOf(RowModelIndex.Violation.class);
  }

  @Test void switchAndSourceVersionFenceAllCallbacks() throws Exception {
    prepare("casi-riferimento/prima");
    var off = new RowModelRemote(catalog, owner);
    assertThatThrownBy(() -> off.assess(command(), tenant, id -> {})).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> off.codelist(bytes(codes()), tenant, id -> {})).isInstanceOf(SecurityException.class);
    ((ObjectNode) basis.at("/source/unitProfileRef")).put("profileVersion", 2);
    assertThatThrownBy(this::assess).isInstanceOf(SecurityException.class);
    verifyNoInteractions(owner, store, catalog);
  }

  @Test void disabledCsvDoesNotReadAnyPage() throws Exception {
    prepare("casi-riferimento/csv");
    var off = new RowModelRemote(catalog, owner);
    assertThatThrownBy(() -> off.assess(command(), tenant, id -> {})).isInstanceOf(SecurityException.class);
    verifyNoInteractions(owner, store, catalog);
  }
}

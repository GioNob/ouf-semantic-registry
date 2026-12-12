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
  static RowModelCatalog.Release release;
  private static String generation;
  private final RowModelCatalog catalog = mock(RowModelCatalog.class);
  private final RowModelGateway owner = mock(RowModelGateway.class);
  private final RowModelProofs store = mock(RowModelProofs.class);
  private final RowModelCsvStore csv = mock(RowModelCsvStore.class);
  private final Set<String> persisted = new HashSet<>();
  private RowModelRemote remote;
  private RowModelNegotiation.Source source;
  private ObjectNode proof;
  private ObjectNode basis, expected, sent;
  private String tenant;
  private int pages;

  static ObjectNode vector(String file) throws Exception {
    return read(Files.readAllBytes(ROOT.resolve(file + ".json")));
  }

  @BeforeAll static void verifyInventoryBeforeBuildingIndex() throws Exception {
    RowModelParity.inventory();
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
        list.get("period").asText(), "/nome", list.get("evidenceRef").asText(), List.of(), null);
    var lists = vector("casi-riferimento/liste").get("model");
    var shared = new RowModelNegotiation.SharedList(lists.at("/plan/leaves/1/field").asText(),
        lists.at("/plan/leaves/1/nativeList/scope").asText(), hash(lists.at("/evidence/1")));
    source = new RowModelNegotiation.Source(basis.at("/source/sourceId").asText(),
        UUID.fromString(basis.at("/source/unitProfileRef/profileId").asText()), 1,
        basis.at("/source/unitProfileRef/unitRef").asText(), basis.at("/source/unitProfileRef/schemaHash").asText(),
        hash(basis.get("source")), List.of(V2, "ouf.mapping-bundle.v1", "ouf.lot-outcome.v1"), List.of(policy), List.of(shared), List.of());
    remote = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of(source)), store, csv);
    when(csv.open(any(), any())).thenReturn(new RowModelCsvStore.Claim("scope", "pin", UUID.randomUUID(), 1,
        java.time.Instant.MAX, new RowModelCsvStore.Cursor(0, 0, 0)));
    when(store.save(eq(tenant), any())).thenAnswer(call -> {
      proof = call.getArgument(1, ObjectNode.class);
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
    if (name.startsWith("casi-riferimento/")) {
      RowModelParity.compare("v2", name.substring(name.indexOf('/') + 1), vector(name), sent.at("/model/result"));
    } else assertThat(sent.at("/model/result/rules").findValuesAsText("status")).doesNotContain("FAIL");
  }

  @ParameterizedTest
  @ValueSource(strings = {"ambigui","residui","v1","lettore","mix","dipendenza","ambito","copertura","decimale","passo","input"})
  void rejectsBadPlans(String name) throws Exception {
    prepare("esempi/no-" + name);
    if (name.equals("copertura")) remote.codelist(bytes(codes()), tenant, id -> {});
    var reason = vector("esempi/motivi").path("no-" + name + ".json").get("error").asText();
    var failure = Assertions.assertThrows(IllegalArgumentException.class, this::assess);
    assertThat(failure).as(name).isNotNull();
    if (reason.equals("SCHEMA")) assertThat(failure.getMessage()).startsWith("$");
    else assertThat(failure.getMessage()).isEqualTo(reason);
    if (name.equals("ambigui") || name.equals("residui"))
      assertThat(failure.getMessage()).isEqualTo("$.plan.leaves[1].codelist."
          + (name.equals("ambigui") ? "ambiguous" : "unmatched") + ":const");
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

  @Test void realSourceIsTheOnlyV2GrantAndUnitPinIsIndependentOfProjection() throws Exception {
    prepare("casi-riferimento/prima");
    var grants = new ArrayList<String>();
    remote.codelist(bytes(codes()), tenant, grants::add);
    remote.assess(command(), tenant, grants::add);
    assertThat(grants).hasSize(5).containsOnly(source.sourceId());
    var wrong = codes().put("profileHash", hash(manifest));
    assertThatThrownBy(() -> remote.codelist(bytes(wrong), tenant, grants::add)).isInstanceOf(SecurityException.class);
    ((ObjectNode) basis.at("/source/unitProfileRef")).put("schemaHash", hash(manifest));
    assertThatThrownBy(this::assess).isInstanceOf(SecurityException.class);
    var updated = new RowModelNegotiation.Source(source.sourceId(), source.profileId(), 1, source.unitRef(),
        hash(manifest), hash(basis.get("source")), source.contracts(), List.of(), List.of(), List.of());
    assertThat(new RowModelNegotiation(true, List.of(updated)).check(basis)).isEqualTo(updated);
    ((ObjectNode) basis.get("source")).put("sourceId", "foreign");
    assertThatThrownBy(this::assess).isInstanceOf(SecurityException.class);
    verify(owner, times(1)).attest(any());
  }

  private ObjectNode pairRequest() {
    var pair = codes().put("criterion", "PAIR");
    ((ObjectNode) pair.at("/values/0")).put("description", "Blu");
    ((ObjectNode) pair.at("/values/1")).put("description", "Rosso");
    return pair;
  }

  @Test void schemaPairMustResolveAttestedRelationWithEveryEnumCode() throws Exception {
    prepare("casi-riferimento/prima");
    var request = pairRequest();
    assertThat(remote.codelist(bytes(request), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThat(proof.at("/coverage/rejected/0/reason").asText()).isEqualTo("PAIR_UNPROVEN");
    var evidence = ((ArrayNode) basis.get("evidence")).addObject().put("kind", "ATTESTED")
        .put("id", "pair").put("ref", "synthetic:pair").put("detail", "Relazione completa.");
    var leaf = (ObjectNode) basis.at("/plan/leaves/1");
    leaf.putArray("dependsOn").add("/nome");
    ((ArrayNode) leaf.get("evidenceRefs")).add("pair");
    var pairs = List.of(new RowModelNegotiation.Pair("R", "Rosso"), new RowModelNegotiation.Pair("B", "Blu"));
    var relation = new RowModelNegotiation.PairRelation(hash(request.get("values")), hash(evidence), pairs);
    var p = source.classifications().getFirst();
    var policy = new RowModelNegotiation.Classification(p.catalogHash(), generation, p.field(), p.propertyIri(),
        p.rangeIri(), p.valueMapRef(), p.branch(), p.level(), p.edition(), p.period(), "/nome", "pair", List.of(), relation);
    var configured = new RowModelNegotiation.Source(source.sourceId(), source.profileId(), 1, source.unitRef(),
        source.schemaHash(), source.profileHash(), source.contracts(), List.of(policy), List.of(), List.of());
    var invalid = JSON.<ObjectNode>valueToTree(configured);
    ((ObjectNode) invalid.at("/classifications/0/relation")).put("pairsHash", source.profileHash());
    var badPin = new RowModelNegotiation(true, List.of(JSON.treeToValue(invalid, RowModelNegotiation.Source.class)));
    var divergent = new RowModelRemote(catalog, owner, badPin, store, csv);
    assertThat(divergent.codelist(bytes(request), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThat(proof.at("/coverage/rejected/0/reason").asText()).isEqualTo("PAIR_UNPROVEN");
    // The conformance manifest has only notations. The owner mirror also provides approved labels.
    var mirror = RowModelMirror.synthetic(manifest.path("turtle").asText() + """
        v:blu skos:prefLabel "Blu" .
        v:rosso skos:prefLabel "Rosso" .
        """, generation);
    var labels = new RowModelAssessmentService(mirror, hash(manifest));
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(null, release.view(), bytes(manifest), labels));
    remote = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of(configured)), store, csv);
    var incomplete = pairRequest();
    ((ArrayNode) incomplete.get("values")).remove(1);
    assertThat(remote.codelist(bytes(incomplete), tenant, id -> {}).get("candidate").isNull()).isTrue();
    var candidate = remote.codelist(bytes(request), tenant, id -> {}).at("/candidate/codelist");
    assertThat(candidate.path("descriptionField").asText()).isEqualTo("/nome");
    assertThat(candidate.has("rows")).isFalse();
    leaf.set("codelist", candidate);
    expected.set("binding", JSON.valueToTree(RowModelAssessmentService.binding(basis)));
    assertThat(assess().path("state").asText()).isEqualTo("VERIFICATO_SU_SCHEMA");
    evidence.put("ref", "synthetic:foreign");
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("PAIR_UNPROVEN");
    leaf.putArray("dependsOn");
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("INPUT_DEPENDENCY");
    verify(owner, never()).csvEvidence(any());
    verify(owner, times(1)).attest(any());
  }

  @Test void filePairMustBeOnTheSameRowEvenWhenBothColumnHistogramsMatch() throws Exception {
    prepare("casi-riferimento/csv");
    var file = (ObjectNode) basis.at("/source/observed");
    file.put("fileHash", "sha256:" + SemanticReadService.definitionSha256("sigla;titolo\nM01;B\nM02;R\n"));
    ((ObjectNode) file.at("/columns/titolo")).put("frequenciesHash", hash(JSON.createObjectNode().put("B", 1).put("R", 1)));
    var p = source.classifications().getFirst();
    var policy = new RowModelNegotiation.Classification(p.catalogHash(), generation, "titolo", p.propertyIri(),
        p.rangeIri(), p.valueMapRef(), p.branch(), p.level(), p.edition(), p.period(), "sigla", "file", List.of(), null);
    var profileHash = hash(basis.get("source"));
    var configured = new RowModelNegotiation.Source(source.sourceId(), source.profileId(), 1, source.unitRef(),
        source.schemaHash(), profileHash, source.contracts(), List.of(policy), List.of(), List.of());
    var mirror = RowModelMirror.synthetic(manifest.path("turtle").asText() + """
        v:blu skos:prefLabel "M01" .
        v:rosso skos:prefLabel "M02" .
        """, generation);
    var labels = new RowModelAssessmentService(mirror, hash(manifest));
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(null, release.view(), bytes(manifest), labels));
    remote = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of(configured)), store, csv);
    var request = JSON.createObjectNode().put("sourceId", source.sourceId()).put("profileHash", profileHash)
        .put("generation", generation).put("field", "titolo").put("criterion", "PAIR")
        .put("propertyIri", p.propertyIri()).put("period", p.period());
    for (String key : List.of("analysisId", "catalog")) request.set(key, basis.get(key));
    var values = request.putArray("values");
    values.addObject().put("code", "R").put("description", "M02").put("count", 1);
    values.addObject().put("code", "B").put("description", "M01").put("count", 1);
    var candidate = remote.codelist(bytes(request), tenant, id -> {}).get("candidate");
    assertThat(candidate.at("/codelist/rows/matched").asInt()).isEqualTo(2);
    var leaf = (ObjectNode) basis.at("/plan/leaves/1");
    leaf.put("reader", "VALUE_MAP_V2").put("valueMapRef", p.valueMapRef());
    leaf.set("codelist", candidate.get("codelist"));
    leaf.putArray("dependsOn").add("sigla");
    ((ObjectNode) leaf.get("target")).put("role", "CONCEPT").put("propertyIri", p.propertyIri());
    ((ArrayNode) basis.at("/plan/valueMaps")).add(candidate.get("valueMap"));
    expected.set("binding", JSON.valueToTree(RowModelAssessmentService.binding(basis)));
    var page = JSON.createObjectNode().put("profileHash", profileHash).put("offset", 0).putNull("nextOffset");
    var columns = page.putObject("columns");
    columns.putArray("sigla").add("M01").add("M02");
    columns.putArray("titolo").add("B").add("R");
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThat(assess().path("state").asText()).isEqualTo("PASS");
    columns.putArray("sigla").add("M02").add("M01");
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
    verify(owner, times(1)).attest(any());
  }

  @Test void integrationPairsUseTheClosedTenMembersAndCanonicalDigest() throws Exception {
    prepare("casi-riferimento/prima");
    var request = codes().put("criterion", "PAIR");
    request.putArray("values").addObject().put("code", "02").put("description", "Verde");
    ((ArrayNode) request.get("values")).addObject().put("code", "01").put("description", "Blu");
    assertThat(request.size()).isEqualTo(10);
    assertThat(remote.codelist(bytes(request), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThat(proof.path("valuesHash").asText())
        .isEqualTo("sha256:9c4c6d30c4765857b96a84abf2e4464101bb728748b55cd52d28908d2efdb27d");
    request.put("descriptionField", "/nome");
    assertThatIllegalArgumentException().isThrownBy(() -> remote.codelist(bytes(request), tenant, id -> {}));
    verifyNoInteractions(owner);
  }

  @Test void incompatiblePairsHaveOneDistinctAndBothFrequencies() throws Exception {
    prepare("casi-riferimento/prima");
    var request = pairRequest();
    ((ObjectNode) request.at("/values/0")).put("count", 3);
    ((ObjectNode) request.at("/values/1")).put("code", "B").put("count", 5);
    var result = remote.codelist(bytes(request), tenant, id -> {});
    assertThat(result.get("candidate").isNull()).isTrue();
    assertThat(result.path("unmatched").asLong()).isOne();
    assertThat(result.path("ambiguous").asLong()).isOne();
    assertThat(proof.at("/rows/ambiguous").asLong()).isEqualTo(8);
    assertThat(proof.at("/rows/unmatched").asLong()).isEqualTo(8);
    assertThat(proof.path("distinctHash").asText()).isEqualTo(hash(JSON.createArrayNode().add("B")));
    assertThat(proof.has("values")).isFalse();
    var review = codes();
    review.putArray("values").addObject().put("code", "Z").put("count", 1);
    remote.codelist(bytes(review), tenant, id -> {});
    assertThat(proof.get("distinctHash")).isEqualTo(vector("esempi/esito").findValue("distinctHash"));
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
    verifyNoInteractions(owner);
  }

  @Test void interruptedShortPageResumesAtPersistedOffsetAfterFreshGrant() throws Exception {
    prepare("casi-riferimento/csv");
    var command = command();
    String pin = hash(basis.get("source"));
    var first = JSON.createObjectNode().put("offset", 0).put("profileHash", pin).put("nextOffset", 1);
    var columns = first.putObject("columns");
    columns.putArray("sigla").add("M01");
    columns.putArray("titolo").add("Luce");
    var second = JSON.createObjectNode().put("offset", 1).put("profileHash", pin).putNull("nextOffset");
    columns = second.putObject("columns");
    columns.putArray("sigla").add("M02");
    columns.putArray("titolo").add("Ombra");
    var delay = java.time.Duration.ofHours(5);
    doReturn(bytes(first)).doThrow(new RowModelGateway.Unavailable(delay)).doReturn(bytes(second))
        .when(owner).csvEvidence(any());
    when(csv.pause(any(), eq(delay))).thenReturn(delay);
    assertThatThrownBy(() -> remote.assess(command, tenant, id -> {})).isInstanceOf(RowModelGateway.Unavailable.class);
    verify(csv).append(any(), eq(new RowModelCsvStore.Cursor(0, 0, 0)), eq(1L), eq(bytes(first)));
    verify(owner, never()).attest(any());
    assertThatThrownBy(() -> remote.assess(command, tenant, id -> { throw new SecurityException(); }))
        .isInstanceOf(SecurityException.class);
    verify(csv, never()).load(any(), anyInt());
    var resume = new RowModelCsvStore.Claim("scope", "pin", UUID.randomUUID(), 2, java.time.Instant.MAX,
        new RowModelCsvStore.Cursor(1, 1, bytes(first).length));
    when(csv.open(any(), any())).thenReturn(resume);
    when(csv.load(resume, 0)).thenReturn(bytes(first));
    assertThat(remote.assess(command, tenant, id -> assertThat(id).isEqualTo(source.sourceId()))
        .path("state").asText()).isEqualTo("PASS");
    var requests = org.mockito.ArgumentCaptor.forClass(byte[].class);
    verify(owner, times(3)).csvEvidence(requests.capture());
    assertThat(requests.getAllValues().stream().map(body -> read(body).path("offset").asInt()).toList())
        .containsExactly(0, 1, 1);
    verify(csv).complete(resume);
    verify(owner).attest(any());
  }

  @Test void noOversizeOrTruncatedPrefixCanPass() throws Exception {
    prepare("casi-riferimento/csv");
    doReturn(new byte[RowModelRemote.LIMIT + 1]).when(owner).csvEvidence(any());
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.TooLarge.class);
    verify(owner, never()).attest(any());
    var page = JSON.createObjectNode().put("profileHash", hash(basis.get("source"))).put("offset", 0).putNull("nextOffset");
    var columns = page.putObject("columns");
    columns.putArray("sigla").add("M01");
    columns.putArray("titolo").add("Luce");
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThat(assess().path("state").asText()).isEqualTo("BLOCKED");
    assertThat(sent.at("/model/result/rules").findValuesAsText("code")).contains("VALUE_EVIDENCE_MISSING");
    columns.putArray("excluded").add("extra");
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("CSV_COLUMNS");
    verify(owner, times(1)).attest(any());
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

  @Test void frozenClassificationCannotBeEditedAfterTheProposal() throws Exception {
    prepare("casi-riferimento/prima");
    var request = codes();
    var candidate = remote.codelist(bytes(request), tenant, id -> {}).at("/candidate/codelist");
    var leaf = (ObjectNode) basis.at("/plan/leaves/1");
    assertThat(canonical(candidate)).isEqualTo(canonical(leaf.get("codelist")));
    for (String member : List.of("rangeIri", "codelistRef", "branch", "level", "edition", "sentinels")) {
      var changed = (ObjectNode) candidate.deepCopy();
      if (member.equals("sentinels")) changed.putArray(member).add("R");
      else changed.put(member, "urn:fixture:changed");
      leaf.set("codelist", changed);
      assertThatIllegalArgumentException().as(member).isThrownBy(this::assess).withMessage("CODELIST_PROOF");
    }
    leaf.set("codelist", candidate);
    var otherPeriod = codes().put("period", "unknown");
    assertThat(remote.codelist(bytes(otherPeriod), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThatThrownBy(() -> remote.codelist(bytes(codes().put("propertyIri", "urn:fixture:changed")), tenant, id -> {}))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> remote.codelist(bytes(codes().put("profileHash", source.schemaHash())), tenant, id -> {}))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> remote.codelist(bytes(codes().put("profileHash", hash(JSON.valueToTree(source)))), tenant, id -> {}))
        .isInstanceOf(SecurityException.class);
    verifyNoInteractions(owner);
  }

  @Test void independentEnumsAreNotAnAttestedPair() throws Exception {
    prepare("casi-riferimento/prima");
    var src = (ObjectNode) basis.get("source");
    ((ObjectNode) src.at("/projection/document/properties/nome")).putArray("enum").add("Blu").add("Rosso");
    var schema = JSON.createObjectNode();
    schema.set("schemaVersion", src.get("schemaVersion"));
    schema.set("projection", src.get("projection"));
    src.put("schemaHash", hash(schema));
    var policy = JSON.<ObjectNode>valueToTree(source).put("profileHash", hash(src));
    var current = JSON.treeToValue(policy, RowModelNegotiation.Source.class);
    var rules = new RowModelNegotiation(true, List.of(current));
    assertThat(rules.check(basis)).isEqualTo(current);
    var service = new RowModelRemote(catalog, owner, rules, store, csv);
    assertThat(service.codelist(bytes(pairRequest()), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThat(proof.at("/coverage/rejected/0/reason").asText()).isEqualTo("PAIR_UNPROVEN");
    verifyNoInteractions(owner);
  }

  @Test void downgradeUnknownFieldsAndAmbiguousUnitFailBeforeCallbacks() throws Exception {
    prepare("casi-riferimento/prima");
    var node = JSON.<ObjectNode>valueToTree(source);
    var other = JSON.treeToValue(node.deepCopy().put("sourceId", "other"), RowModelNegotiation.Source.class);
    var ambiguous = new RowModelNegotiation(true, List.of(source, other));
    assertThatThrownBy(() -> ambiguous.check(basis)).isInstanceOf(SecurityException.class);
    for (String last : List.of("ouf.lot-outcome.v2", "ouf.row-model.v1")) {
      node.putArray("contracts").add(V2).add("ouf.mapping-bundle.v1").add(last);
      var mixed = new RowModelNegotiation(true, List.of(JSON.treeToValue(node, RowModelNegotiation.Source.class)));
      assertThatThrownBy(() -> mixed.check(basis)).isInstanceOf(SecurityException.class);
    }
    basis.put("extra", "ignored");
    assertThatIllegalArgumentException().isThrownBy(this::assess);
    basis.remove("extra");
    basis.put("contract", "ouf.row-model.v1");
    assertThatIllegalArgumentException().isThrownBy(this::assess);
    verifyNoInteractions(owner);
  }

  @Test void ownerReconcilesAmbiguousAttestAndRejectsChangedReplay() throws Exception {
    prepare("casi-riferimento/array");
    var request = read(command());
    var ledger = new HashMap<String, String>();
    var attempts = new java.util.concurrent.atomic.AtomicInteger();
    doAnswer(call -> {
      sent = read(call.getArgument(0, byte[].class));
      var id = sent.get("practiceRef").asText() + "/" + sent.get("analysisId").asText() + "/" + sent.get("expectedVersion");
      var prior = ledger.putIfAbsent(id, hash(sent));
      if (prior != null && !prior.equals(hash(sent))) throw new RowModelGateway.Rejected();
      if (attempts.incrementAndGet() == 1) throw new RowModelGateway.Unavailable(java.time.Duration.ofSeconds(5));
      return bytes(ack().put("receiptRef", id));
    }).when(owner).attest(any());
    assertThatThrownBy(() -> remote.assess(bytes(request), tenant, id -> {})).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(ledger).hasSize(1);
    assertThat(attempts.get()).isOne();
    var result = remote.assess(bytes(request), tenant, id -> {});
    assertThat(result.size()).isEqualTo(3);
    assertThat(result.has("next")).isFalse();
    ((ObjectNode) request.at("/basis/plan/leaves/0")).put("reason", "changed");
    assertThatThrownBy(() -> remote.assess(bytes(request), tenant, id -> {})).isInstanceOf(RowModelGateway.Rejected.class);
    assertThat(ledger).hasSize(1);
    verify(owner, never()).csvEvidence(any());
  }

  @Test void intentAndBothLotsUseTheSameBasisAndPublishedMap() throws Exception {
    prepare("casi-riferimento/prima");
    var intent = vector("intento");
    var proposal = intent.get("propose");
    assertThat(proposal.get("basisHash").asText()).isEqualTo(hash(basis));
    assertThat(intent.at("/reconcile/requestHash").asText()).isEqualTo(hash(JSON.createArrayNode().add("PROPOSE").add(proposal)));
    assertThat(vector("casi-riferimento/rettifica").at("/model/plan/change/previousBasisHash")).isEqualTo(proposal.get("basisHash"));
    var list = remote.codelist(bytes(codes()), tenant, id -> {}).get("candidate");
    var map = RowModelValues.codes(list.get("valueMap"));
    for (String lot : List.of("lotto-sintetico", "lotto-duplicato")) {
      var input = vector(lot);
      var expectedRows = input.get("expected");
      assertThat(input.path("records").size()).isEqualTo(expectedRows.size());
      for (int i = 0; i < expectedRows.size(); i++) {
        var value = input.get("records").get(i).get("tono");
        var item = expectedRows.get(i);
        assertThat(value).isEqualTo(item.get("original"));
        var resolved = map.get(RowModelValues.trim(value.asText()));
        assertThat(resolved).isEqualTo(item.path("concept").textValue());
        if (resolved == null) {
          assertThat(item.get("reason").asText()).isEqualTo("UNRESOLVED_CODE");
          assertThat(list.at("/codelist/unmatchedPolicy").asText()).isEqualTo("KEEP_RAW");
        }
      }
    }
    verifyNoInteractions(owner);
  }
}

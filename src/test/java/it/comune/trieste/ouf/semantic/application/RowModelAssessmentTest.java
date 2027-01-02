package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelAssessmentService.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RowModelAssessmentTest {
  @Test void typedRangeIsIndependentOfHistoricalLookup() throws Exception {
    var table = new TableOntology(RowModelMirror.synthetic( """
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        <urn:demo:Record> a owl:Class .
        <urn:demo:amount> a owl:DatatypeProperty ; rdfs:domain <urn:demo:Record> ;
          rdfs:range <http://www.w3.org/2001/XMLSchema#int> .
        """, "a".repeat(64)));
    var id = "urn:demo:Record";
    var amount = "urn:demo:amount";
    var hash = "a".repeat(64);
    var transform = new Transform("INTEGER_V1",1,JSON.createObjectNode().put("proofHash","sha256:"+hash));
    var target = new Target(0,id,List.of(amount),transform);
    var request = new AssessRequest(hash,1L,new CandidateRef(null,null,UUID.randomUUID()),target);
    var profile = new TargetProfile(0,id,DataType.INTEGER,2L,0L,null);
    var context = new AssessContext(new Profile("p",1,"table:0",hash,hash),hash,id,hash,profile,null,null);
    var s = JSON.createObjectNode().put("contract",CsvReaderProofs.PROOFS_V1);
    s.putArray("columns").add(CsvReaderProofs.column(CsvReaderProofs.PROOFS_V1,0,List.of("-2147483648","2147483647"))
        .put("columnHash","sha256:"+hash));
    var proofs = new CsvReaderProofs(s,"sha256:"+hash);
    var result = AssessmentRules.evaluate(table,request,context,table.property(amount),true,proofs);
    assertThat(result.verdict()).isEqualTo(Verdict.FIT);
    assertThat(result.evidence()).extracting(Evidence::code).contains("CSV_READER_PROVEN","ASSERTED_RANGE")
        .doesNotContain("IDENTITY_TRANSFORM");
    assertThatThrownBy(() -> AssessmentRules.evaluate(table,request,context,table.property(amount),true))
        .hasMessage(CsvReaderProofs.CONTEXT);
    assertThat(AssessmentRules.literalType(CsvReaderProofs.XSD+"int")).isEqualTo(DataType.UNKNOWN);
    assertThat(AssessmentRules.version(table,target,table.property(amount))).isEqualTo(CsvReaderProofs.RULES);
  }
  private static final Path ROOT = Path.of("contracts/ouf.row-model.v1");
  @TempDir static Path temp;
  private static byte[] catalog;
  private static String pin, turtle;
  private static OntopiaMirrorProvider mirror;
  private static RowModelAssessmentService service;

  @BeforeAll static void load() throws Exception {
    RowModelParity.inventory();
    catalog = Files.readAllBytes(ROOT.resolve("catalogo.json"));
    pin = hash(read(catalog));
    turtle = read(catalog).get("turtle").asText();
    mirror = RowModelMirror.load(temp.resolve("base"), turtle);
    service = new RowModelAssessmentService(mirror, pin);
  }

  private static ObjectNode example(String name) throws Exception {
    return read(Files.readAllBytes(ROOT.resolve("esempi/" + name + ".json")));
  }

  private static byte[] bytes(JsonNode value) { return value.toString().getBytes(UTF_8); }

  private static ObjectNode draft(String name) throws Exception {
    var model = example(name);
    model.remove("result");
    return model;
  }

  // The contract's three synthetic files are flat, unquoted, and have a single header.
  private static Map<String, List<String>> columns(JsonNode vector) {
    var columns = new LinkedHashMap<String, List<String>>();
    if (!vector.path("input").has("csv")) return columns;
    String separator = java.util.regex.Pattern.quote(vector.at("/model/source/projection/delimiter").asText());
    var lines = vector.at("/input/csv").asText().lines().toList();
    String[] header = lines.getFirst().split(separator, -1);
    for (String name : header) columns.put(name, new ArrayList<>());
    for (String line : lines.subList(1, lines.size())) {
      var cells = line.split(separator, -1);
      for (int i = 0; i < header.length; i++) columns.get(header[i]).add(cells[i].isEmpty() ? null : cells[i]);
    }
    return columns;
  }

  @ParameterizedTest
  @ValueSource(strings = {"csv", "csv-errore", "esclusione", "array", "array-errore", "prima", "rettifica", "attesa"})
  void reproducesPrototypeWithoutConsumingItsVerdict(String name) throws Exception {
    var vector = read(Files.readAllBytes(ROOT.resolve("casi-riferimento/" + name + ".json")));
    var model = (ObjectNode) vector.get("model");
    var expected = vector.get("expected");
    var rows = columns(vector);
    var original = model.remove("result");
    var receipt = service.assess(bytes(model), catalog, rows);
    var result = receipt.result();
    RowModelParity.compare("v1", name, read(Files.readAllBytes(ROOT.resolve("casi-riferimento/" + name + ".json"))),
        JSON.valueToTree(result));
    assertThat(result.status().name()).isEqualTo(expected.get("verification").asText());
    assertThat(JSON.<JsonNode>valueToTree(result.binding())).isEqualTo(original.get("binding"));
    var failures = result.rules().stream().filter(r -> "FAIL".equals(r.status())).toList();
    assertThat(failures).extracting(Rule::counterexample).isEqualTo(strings(expected.get("errors")));
    var reference = new ArrayList<JsonNode>();
    for (var rule : original.get("rules")) if (!rule.path("status").asText().equals("PASS")) reference.add(rule);
    var computed = result.rules().stream().filter(r -> !r.status().equals("PASS"))
        .map(r -> JSON.<JsonNode>valueToTree(r)).toList();
    assertThat(computed).isEqualTo(reference);
    var obligations = new ArrayList<String>();
    expected.get("obligations").forEach(o -> obligations.add(o.get("controllo").asText()));
    assertThat(result.rules().stream().map(Rule::obligation).filter(Objects::nonNull).toList()).isEqualTo(obligations);
    for (var leaf : model.at("/plan/leaves")) {
      String field = leaf.get("field").asText();
      assertThat(result.rules()).anyMatch(rule -> rule.fields().contains(field) && rule.phase().equals("FIELDS"));
    }
    model.set("result", JSON.valueToTree(result));
    service.requireCurrent(receipt, bytes(model), catalog, rows);
    model.set("result", original);
    service.requireCurrent(receipt, bytes(model), catalog, rows);
    if (failures.isEmpty()) {
      var valid = example(name);
      assertThat(valid).isEqualTo(model);
      service.requireCurrent(receipt, bytes(valid), catalog, rows);
    }
  }

  @Test void aFreshEvaluationLeavesTheApprovedBasisAndOriginalRuleProofIntact() throws Exception {
    var model = example("csv");
    var rows = columns(read(Files.readAllBytes(ROOT.resolve("casi-riferimento/csv.json"))));
    var approved = model.at("/result/approval").deepCopy();
    var signed = bytes(model);
    var receipt = service.assess(signed,catalog,rows);
    var restarted = new RowModelAssessmentService(new OntopiaMirrorProvider(RowModelMirror.settings(temp.resolve("base"))),pin);
    restarted.requireCurrent(receipt,signed,catalog,rows);
    assertThat(receipt.result().binding().basisHash()).isEqualTo(approved.get("basisHash").asText());
    assertThat(receipt.result().status()).isEqualTo(Status.PASS);
    var altered = model.deepCopy();
    ((ObjectNode)altered.at("/result/approval")).put("rulesHash",hash(JSON.createArrayNode()));
    assertThatIllegalArgumentException().isThrownBy(() -> restarted.assess(bytes(altered),catalog,rows))
        .withMessage("STALE_RULES");
    var changed = model.deepCopy();
    ((ObjectNode)changed.at("/plan/leaves/0")).put("reason","Nuova decisione");
    assertThatIllegalArgumentException().isThrownBy(() -> restarted.assess(bytes(changed),catalog,rows))
        .withMessage("STALE_BINDING");
    service.requireCurrent(receipt,signed,catalog,rows);
  }

  @Test void v1CsvKeepsHistoricalOffsetDateTimes() throws Exception {
    var model = draft("csv");
    ((ObjectNode) model.at("/plan/leaves/1")).put("reader", "DATETIME_ISO_OFFSET_V1");
    var rows = columns(read(Files.readAllBytes(ROOT.resolve("casi-riferimento/csv.json"))));
    var times = List.of("2026-01-01t18:00Z", "2026-01-01T18:00:00.Z");
    rows.put("titolo", times);
    ((ObjectNode) model.at("/source/observed/columns/titolo")).put("frequenciesHash",
        hash(JSON.valueToTree(Map.of(times.getFirst(), 1, times.getLast(), 1))));
    var dated = RowModelMirror.load(temp.resolve("datetime"), turtle.replace(
        ":titolo a owl:DatatypeProperty ; rdfs:domain :Modulo ; rdfs:range xsd:string",
        ":titolo a owl:DatatypeProperty ; rdfs:domain :Modulo ; rdfs:range xsd:dateTime"));
    var result = new RowModelAssessmentService(dated, pin).assess(bytes(model), catalog, rows).result();
    assertThat(result.status()).as("%s", result.rules()).isEqualTo(Status.PASS);
  }

  @Test void rejectsAllNegativeExamplesForTheirSpecifiedReason() throws Exception {
    var reasons = example("motivi");
    assertThat(reasons.size()).isEqualTo(9);
    for (var item : reasons.properties()) {
      byte[] input = Files.readAllBytes(ROOT.resolve("esempi").resolve(item.getKey()));
      var reason = item.getValue();
      String code = reason.has("code") ? reason.get("code").asText()
          : reason.get("path").asText() + ":" + reason.get("keyword").asText();
      assertThatIllegalArgumentException().as(item.getKey())
          .isThrownBy(() -> service.assess(input, catalog, Map.of())).withMessage(code);
    }
  }

  @Test void disabledByDefaultAndD129StillRequiresObservedValues() throws Exception {
    var runner = new ApplicationContextRunner().withBean(OntopiaMirrorProvider.class, () -> mirror)
        .withUserConfiguration(RowModelAssessmentService.class);
    runner.run(context -> assertThat(context).doesNotHaveBean(RowModelAssessmentService.class));
    runner.withPropertyValues("ouf.semantic.row-model.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(RowModelAssessmentService.class));
    runner.withPropertyValues("ouf.semantic.row-model.enabled=true", "ouf.semantic.row-model.catalog-hash=" + pin)
        .run(context -> assertThat(context).hasSingleBean(RowModelAssessmentService.class));

    var model = draft("csv");
    var ontology = new TableOntology(mirror);
    String row = model.at("/plan/roots/record").asText();
    String iri = model.at("/plan/leaves/0/target/propertyIri").asText();
    var target = new Target(0, "subject", List.of(iri), new Transform("IDENTITY", 1, JSON.createObjectNode()));
    var request = new AssessRequest("analysis", 1L, new CandidateRef(null, null, UUID.randomUUID()), target);
    String digest = "a".repeat(64);
    var profile = new Profile("profile", 1, "table:0", digest, digest);
    for (long count : List.of(0L, 1L)) {
      var values = new TargetProfile(0, "subject", DataType.STRING, count, 0L, null);
      var context = new AssessContext(profile, digest, row, digest, values, null, null);
      var assessment = AssessmentRules.evaluate(ontology, request, context, ontology.property(iri), true);
      assertThat(assessment.verdict()).isEqualTo(count == 0 ? Verdict.INSUFFICIENT_EVIDENCE : Verdict.FIT);
      assertThat(assessment.gaps()).isEqualTo(count == 0 ? List.of("VALUE_EVIDENCE_MISSING") : List.of());
    }
    assertThat(service.assess(bytes(model), catalog, Map.of()).result().rules())
        .anyMatch(rule -> rule.code().equals("VALUE_EVIDENCE_MISSING"));
    assertThatIllegalArgumentException().isThrownBy(() ->
        service.assess(bytes(draft("array")), catalog, Map.of("field", List.of("x")))).withMessage("SCHEMA_INSTANCES");
  }

  @Test void canonicalBytesAndUntrustedJson() {
    var vector = read("{\"è\":\"<&>\",\"z\":[1,true,null]}".getBytes(UTF_8));
    assertThat(hash(vector)).isEqualTo("sha256:cb1027a6388d9102fac977f5c41bae20c0272c273b3b3c48bfb4c271a69e54fd");
    assertThat(canonical(read("{\"ﬀ\":-0,\"😀\":\"\\u001F\"}".getBytes(UTF_8))))
        .isEqualTo("{\"😀\":\"\\u001f\",\"ﬀ\":0}");
    for (String bad : List.of("{\"k\":1,\"k\":1}", "{\"k\":9007199254740992}", "{\"k\":1.0}",
        "{\"k\":\"\\uD800\"}", "{\"\\uDC00\":1}", "{}{}"))
      assertThatIllegalArgumentException().isThrownBy(() -> read(bad.getBytes(UTF_8)));
  }

  @Test void invalidatesReceiptsOnEveryInputAndGeneration() throws Exception {
    var input = draft("prima");
    var receipt = service.assess(bytes(input), catalog, Map.of());
    for (String path : List.of("/plan/leaves/0", "/source", "/catalog")) {
      var edit = input.deepCopy();
      var node = (ObjectNode) edit.at(path);
      node.put(path.equals("/source") ? "sourceId" : path.equals("/catalog") ? "version" : "reason", "changed");
      assertThatIllegalArgumentException().isThrownBy(() -> service.requireCurrent(receipt, bytes(edit), catalog, Map.of()))
          .withMessage(path.equals("/catalog") ? "CATALOG_HASH" : "STALE_BINDING");
    }
    var changed = new RowModelAssessmentService(RowModelMirror.load(temp.resolve("other"), turtle + "\n# new\n"), pin);
    assertThatIllegalArgumentException().isThrownBy(() -> changed.requireCurrent(receipt, bytes(input), catalog, Map.of()))
        .withMessage("STALE_BINDING");
    var fake = read(catalog).put("version", "changed");
    assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(input), bytes(fake), Map.of()))
        .withMessage("CATALOG_HASH");
  }

  @Test void checksEveryHopAndTerminalInTheVerifiedRelease() throws Exception {
    var input = draft("array");
    var path = (ArrayNode) input.at("/plan/nodes/0/path");
    var step = (ObjectNode) path.get(1);
    step.put("direction", "FORWARD");
    fails(input, "DOMAIN_NOT_ESTABLISHED");
    step.put("direction", "INVERSE");
    String row = input.at("/plan/roots/record").asText();
    String child = row + "Derived";
    var extended = new RowModelAssessmentService(RowModelMirror.load(temp.resolve("subclass"), turtle +
        "\n<" + child + "> a owl:Class ; rdfs:subClassOf <" + row + "> .\n" +
        "<" + row + "Link> a owl:ObjectProperty ; rdfs:domain <" + row + "> ; rdfs:range <" + row + "> ."), pin);
    ((ObjectNode) input.at("/plan/roots")).put("record", child);
    ((ObjectNode) input.at("/plan/groups/0")).put("classIri", child);
    path.insert(0, ((ObjectNode) path.get(0)).deepCopy().put("propertyIri", row + "Link").put("classIri", row));
    assertThat(extended.assess(bytes(input), catalog, Map.of()).result().status()).isEqualTo(Status.VERIFICATO_SU_SCHEMA);
    path.add(((ObjectNode) path.get(0)).deepCopy());
    assertThatIllegalArgumentException().isThrownBy(() -> extended.assess(bytes(input), catalog, Map.of()))
        .withMessageContaining("path:items");
    var terminal = draft("array");
    var target = (ObjectNode) terminal.at("/plan/leaves/1/target");
    target.put("node", "record");
    fails(terminal, "DOMAIN_NOT_ESTABLISHED");
    target.put("propertyIri", row + "Unknown");
    fails(terminal, "PROPERTY_UNRESOLVED");
  }

  @Test void checksDeprecationConceptMembershipAndPinnedEdition() throws Exception {
    var model = draft("prima");
    String concept = model.at("/plan/valueMaps/0/definition/entries/0/concept").asText();
    String property = model.at("/plan/leaves/0/target/propertyIri").asText();
    var other = RowModelMirror.load(temp.resolve("deprecated"), turtle + "\n<" + concept +
        "> owl:deprecated true .\n<" + property + "> owl:deprecated true .");
    var receipt = new RowModelAssessmentService(other, pin).assess(bytes(model), catalog, Map.of());
    assertThat(receipt.result().rules()).filteredOn(r -> r.code().equals("IRI_DEPRECATED")).hasSize(2);
    var detached = RowModelMirror.load(temp.resolve("detached"), turtle.replace("skos:inScheme", "rdfs:seeAlso"));
    assertThat(new RowModelAssessmentService(detached, pin).assess(bytes(model), catalog, Map.of()).result().rules())
        .anyMatch(r -> r.code().equals("CONCEPT_SCHEME"));
    ((ObjectNode) model.at("/plan/valueMaps/0")).put("revisionId", UUID.randomUUID().toString());
    assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(model), catalog, Map.of()))
        .withMessage("MAP_PIN");
  }

  @Test void checksParentKeysScopesAndExclusions() throws Exception {
    var model = draft("array");
    var node = (ObjectNode) model.at("/plan/nodes/0");
    node.put("parent", "missing");
    assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(model), catalog, Map.of()))
        .withMessage("UNKNOWN_PARENT");
    node.put("parent", "record");
    String repeated = model.at("/plan/leaves/1/field").asText();
    var deps = (ArrayNode) model.at("/plan/leaves/0/dependsOn");
    deps.add(repeated);
    assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(model), catalog, Map.of()))
        .withMessage("ARRAY_DEPENDENCY");
    deps.removeAll();
    node.put("portion", "");
    ((ArrayNode) node.at("/path/0/key")).add(repeated);
    assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(model), catalog, Map.of()))
        .withMessage("KEY_SCOPE");
    var excluded = draft("esclusione");
    ((ObjectNode) excluded.at("/plan/leaves/2")).put("reason", " ");
    assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(excluded), catalog, Map.of()))
        .withMessageContaining("reason:pattern");
  }

  @Test void composesChildrenDeclaredBeforeParentsAndRequiresAnAttestedIdentity() throws Exception {
    var model = draft("array");
    var nodes = (ArrayNode) model.at("/plan/nodes");
    var child = (ObjectNode) nodes.get(0);
    var parent = child.deepCopy().put("id", "ancestor");
    ((ArrayNode) parent.get("path")).remove(1);
    ((ArrayNode) child.get("path")).remove(0);
    child.put("parent", "ancestor");
    nodes.add(parent);
    var result = service.assess(bytes(model), catalog, Map.of()).result();
    assertThat(result.status()).isEqualTo(Status.VERIFICATO_SU_SCHEMA);
    assertThat(result.rules()).filteredOn(r -> r.phase().equals("MODEL")).hasSize(2);
    var step = (ObjectNode) child.at("/path/0");
    ((ArrayNode) step.get("key")).add(model.at("/plan/leaves/1/field").asText());
    step.put("identityScope", "shared");
    fails(model, "IDENTITY_UNATTESTED");
    ((ArrayNode) model.get("evidence")).addObject().put("id", "decision").put("kind", "ATTESTED")
        .put("ref", "decision:1").put("detail", "Identità stabile");
    ((ArrayNode) child.get("evidenceRefs")).add("decision");
    assertThat(service.assess(bytes(model), catalog, Map.of()).result().status()).isEqualTo(Status.VERIFICATO_SU_SCHEMA);
    parent.put("parent", child.get("id").asText());
    assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(model), catalog, Map.of()))
        .withMessage("NODE_CYCLE");
  }

  @Test void rejectsUncoveredEnumAndIndependentRangeFailures() throws Exception {
    var model = draft("prima");
    var source = (ObjectNode) model.get("source");
    var column = source.at("/projection/document/properties").properties().stream()
        .map(Map.Entry::getValue).filter(value -> value.has("enum")).findFirst().orElseThrow();
    ((ArrayNode) column.get("enum")).add("unmapped");
    var basis = JSON.createObjectNode();
    basis.set("projection", source.get("projection"));
    basis.set("schemaVersion", source.get("schemaVersion"));
    source.put("schemaHash", hash(basis));
    fails(model, "ENUM_COVERAGE");
    var array = draft("array");
    ((ObjectNode) array.at("/plan/nodes/0/path/0")).put("classIri", array.at("/plan/roots/record").asText());
    fails(array, "RANGE_NOT_ESTABLISHED");
    var target = draft("array");
    ((ObjectNode) target.at("/plan/leaves/1/target")).put("direction", "INVERSE");
    fails(target, "INVERSE_LITERAL");
  }

  @Test void cannotDeriveSuccessFromForgedResultsOrEmptyCsvColumns() throws Exception {
    var model = example("csv");
    var observed = (ObjectNode) model.at("/source/observed");
    String key = model.at("/plan/groups/0/key/0").asText();
    var stats = (ObjectNode) observed.get("columns").get(key);
    stats.put("nullCount", observed.get("rowCount").asInt()).put("distinctCount", 0)
        .put("frequenciesHash", hash(JSON.createObjectNode()));
    assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(model), catalog, Map.of()))
        .withMessage("STALE_BINDING");
    model.remove("result");
    List<String> cells = Collections.nCopies(observed.get("rowCount").asInt(), null);
    var result = service.assess(bytes(model), catalog, Map.of(key, cells)).result();
    assertThat(result.status()).isEqualTo(Status.BLOCKED);
    assertThat(result.rules()).anyMatch(r -> r.fields().equals(List.of(key)) && r.code().equals("VALUE_EVIDENCE_MISSING"))
        .noneMatch(r -> r.status().equals("DEFERRED"));
  }

  private static void fails(JsonNode model, String code) {
    var result = service.assess(bytes(model), catalog, Map.of()).result();
    assertThat(result.status()).isEqualTo(Status.DA_RIVEDERE);
    assertThat(result.rules()).anyMatch(rule -> rule.code().equals(code) && rule.status().equals("FAIL"));
  }
}

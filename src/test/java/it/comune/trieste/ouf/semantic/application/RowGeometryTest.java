package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelMirror;
import java.util.*;
import org.junit.jupiter.api.Test;

class RowGeometryTest {
  private static final String RANGE = "http://www.opengis.net/ont/geosparql#geoJSONLiteral";

  @Test void sharedVectors() throws Exception {
    var file = java.nio.file.Path.of("contracts/ouf.row-model.v2/geometry-vectors.json");
    // Data coordinates can be floats. Model and plan hashes still accept only safe integers.
    var vectors = JSON.readTree(file.toFile());
    assertThat(vectors.get("maxCharacters").intValue()).isEqualTo(RowGeometry.MAX_CHARACTERS);
    assertThat(vectors.get("maxVertices").intValue()).isEqualTo(RowGeometry.MAX_VERTICES);
    for (var item : vectors.get("cases")) {
      var id = item.get("id").asText();
      var basis = model();
      var leaf = (ObjectNode) basis.at("/plan/leaves/1");
      leaf.set("transformParams", item.get("transformParams"));
      if ("COLUMN".equals(item.at("/reject/scope").textValue())) {
        assertThatThrownBy(() -> validate(basis)).as(id).isInstanceOf(IllegalArgumentException.class)
            .hasMessage(item.at("/reject/code").asText());
        continue;
      }
      validate(basis);
      var raw = item.get("input").textValue();
      var reading = RowGeometry.read(raw, leaf);
      assertThat(reading.error()).as(id).isEqualTo(item.at("/reject/code").textValue());
      if (item.has("expected")) {
        var actual = RowModelValues.published(raw, leaf);
        assertThat(JSON.readTree(JSON.writeValueAsBytes(actual))).as(id).isEqualTo(item.get("expected"));
      } else {
        assertThat(reading.value()).as(id).isNull();
        assertThatThrownBy(() -> RowModelValues.published(raw, leaf)).as(id)
            .isInstanceOf(IllegalArgumentException.class).hasMessage(reading.error());
      }
    }
  }

  @Test void boundsIncludeWhitespaceAndAllParts() throws Exception {
    var leaf = model().at("/plan/leaves/1");
    var edge = "POINT(1 2)" + " ".repeat(999_990);
    assertThat(RowGeometry.read(edge, leaf).value()).isNotNull();
    assertThat(RowGeometry.read(edge+" ", leaf).error()).isEqualTo("SPATIAL_INVALID_GEOMETRY");
    var line = "MULTILINESTRING((1 2,3 4),(" + "1 2,".repeat(19_997) + "3 4";
    assertThat(RowGeometry.read(line+"))", leaf).value()).isNotNull();
    assertThat(RowGeometry.read(line+",5 6))", leaf).error()).isEqualTo("SPATIAL_INVALID_GEOMETRY");
    assertThat(JSON.writeValueAsString(RowModelValues.published("POINT(-0 5e-324)",leaf)))
        .contains("\"coordinates\":[0,5e-324]");
  }

  private static ObjectNode model() throws Exception {
    var basis = RowModelLocalKeyTest.basis(RowModelV2Test.vector("casi-riferimento/csv"));
    var leaf = (ObjectNode) basis.at("/plan/leaves/1");
    leaf.put("reader", "WKT_V1").putObject("transformParams")
        .put("crs", "EPSG:4326").put("sourceAxisOrder", "XY");
    ((ObjectNode) leaf.get("target")).put("propertyIri", "urn:fixture:prisma:posizione");
    return basis;
  }

  @Test void planAndCompiledIncludeHaveTheSameClosedParameters() throws Exception {
    var basis = model();
    validate(basis);
    var leaf = (ObjectNode) basis.at("/plan/leaves/1");
    for (var suffix : List.of("", ".csv-key-128")) {
      var bundle = RowModelV2Test.vector("ouf.mapping-bundle.v1" + suffix + ".schema");
      var include = bundle.at("/$defs/include");
      assertThat(violation(bundle, leaf, include, "$")).isNull();
      var invalid = leaf.deepCopy();
      invalid.remove("transformParams");
      assertThat(violation(bundle, invalid, include, "$")).isNotNull();
    }
    for (var suffix : List.of("", ".csv-key-128")) {
      var schema = RowModelV2Test.vector("ouf.row-model.v2" + suffix + ".schema");
      var declaration = schema.at("/$defs/leaf/properties/transformParams");
      assertThat(violation(schema, leaf, schema.at("/$defs/leaf"), "$")).isNull();
      var types = read(java.nio.file.Files.readAllBytes(java.nio.file.Path.of("contracts/ouf-value-types-v1.json")));
      assertThat(types.get("revision").intValue()).isEqualTo(3);
      assertThat(types.get("readers")).anyMatch(reader -> "WKT_V1".equals(reader.path("id").textValue())
          && declaration.equals(reader.at("/rowModelV2/transformParams")));
    }
    var local = RowModelLocalKeyTest.basis(RowModelLocalKeyTest.vector("V1").get("revision1"));
    var property = (ObjectNode) local.at("/plan/leaves/1");
    property.put("reader", "WKT_V1").set("transformParams", leaf.get("transformParams"));
    validate(local, true);
    var before = RowModelAssessmentService.binding(basis);
    ((ObjectNode) leaf.get("transformParams")).put("sourceAxisOrder", "YX");
    validate(basis);
    assertThat(RowModelAssessmentService.binding(basis).planHash()).isNotEqualTo(before.planHash());
    leaf.put("reader", "IDENTITY");
    assertThatThrownBy(() -> validate(basis)).isInstanceOf(IllegalArgumentException.class);
    leaf.put("reader", "WKT_V1");
    ((ObjectNode) leaf.get("target")).put("role", "IDENTITY");
    assertThatThrownBy(() -> validate(basis)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void onlyTheBadRowIsHeldAndNoCoordinatesEscape() throws Exception {
    var basis = model();
    var catalog = RowModelV2Test.vector("catalogo");
    var mirror = RowModelMirror.synthetic(catalog.get("turtle").asText()
        + "\n:posizione a owl:DatatypeProperty ; rdfs:domain :Modulo ; rdfs:range <" + RANGE + "> .",
        RowModelV2Test.vector("esempi/bundle-attesa").get("generation").asText());
    var index = new RowModelAssessmentService(mirror, hash(catalog)).second();
    var cells = new ArrayList<>(Collections.nCopies(155, "POINT(13 45)"));
    cells.set(17, null);
    cells.set(18, "POINT(13 123456)");
    ((ObjectNode) basis.at("/source/observed")).put("rowCount", cells.size());
    var profile = new RowModelProfile(basis, Map.of());
    var keys = new ArrayList<>(java.util.stream.IntStream.range(0, cells.size()).mapToObj(i -> "M" + i).toList());
    keys.set(18, keys.get(19));
    profile.values.put("sigla", keys);
    profile.values.put("titolo", cells);
    var rules = new RowModelRules(index, profile, catalog);
    var result = rules.evaluate(RowModelAssessmentService.binding(basis));
    assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(rules.heldPositions()).containsExactly(18);
    assertThat(result.rules()).anyMatch(r -> r.severity().equals("WARNING") && r.code().equals("POINT_COORDINATE"));
    assertThat(result.toString()).contains("[19]").doesNotContain("123456", "POINT(");
    basis.set("result", JSON.valueToTree(result));
    validate(basis);
    keys.set(18, "M18");
    Collections.fill(cells, " ");
    var empty = new RowModelRules(index, profile, catalog);
    assertThat(empty.evaluate(RowModelAssessmentService.binding(basis)).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(empty.heldPositions()).isEmpty();
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("propertyIri", "urn:fixture:prisma:titolo");
    assertThat(new RowModelRules(index, profile, catalog).evaluate(RowModelAssessmentService.binding(basis)).rules())
        .extracting(RowModelAssessmentService.Rule::code).contains("RANGE_TYPE_INCOMPATIBLE");
  }

  @Test void all155MetricPointsKeepTheSeparateDecimalAndPassTheCsvChecks() throws Exception {
    var basis = RowModelLocalKeyTest.basis(RowModelV2Test.vector("casi-riferimento/decimali"));
    var leaf = (ObjectNode) basis.at("/plan/leaves/2");
    leaf.remove("transformations");
    leaf.put("reader", "WKT_V1").putObject("transformParams")
        .put("crs", "EPSG:32633").put("sourceAxisOrder", "XY");
    ((ObjectNode) leaf.get("target")).put("propertyIri", "urn:fixture:prisma:posizione");
    var catalog = RowModelV2Test.vector("catalogo");
    catalog.put("turtle", catalog.get("turtle").asText()
        + "\n:posizione a owl:DatatypeProperty ; rdfs:domain :Modulo ; rdfs:range <" + RANGE + "> .");
    ((ObjectNode) basis.get("catalog")).put("hash",hash(catalog));
    var mirror = RowModelMirror.synthetic(catalog.get("turtle").asText(),
        RowModelV2Test.vector("esempi/bundle-attesa").get("generation").asText());
    var index = new RowModelAssessmentService(mirror, hash(catalog)).second();
    var csv = new StringBuilder("sigla;peso;titolo\n");
    for (int i = 0; i < 155; i++)
      csv.append("M").append(i).append(";12.40;POINT (").append(410000 + i).append(" 5050000)\n");
    var file = "sha256:" + SemanticReadService.definitionSha256(csv.toString());
    var observed = ((ObjectNode) basis.at("/source/observed")).put("rowCount",155).put("fileHash", file);
    ((ObjectNode) basis.at("/evidence/0")).put("detail",file);
    var rows = RowModelV2Test.evidenceRows(csv.toString(), basis.get("source"));
    var columns = new LinkedHashMap<String,List<String>>();
    for (String field : strings(basis.at("/source/projection/header"))) {
      var values = rows.stream().map(row -> row.get(field)).toList();
      columns.put(field, values);
      var counts = new TreeMap<String,Integer>();
      values.forEach(value -> counts.merge(value,1,Integer::sum));
      ((ObjectNode) observed.get("columns").get(field)).put("distinctCount",counts.size())
          .put("frequenciesHash",hash(JSON.valueToTree(counts)));
    }
    validate(basis);
    var rules = new RowModelRules(index,new RowModelProfile(basis,columns),catalog);
    assertThat(rules.evaluate(RowModelAssessmentService.binding(basis)).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(rules.heldPositions()).isEmpty();
    assertThat(RowModelValues.published(columns.get("peso").getLast(), basis.at("/plan/leaves/1")))
        .isEqualTo(new java.math.BigDecimal("12.4"));
    assertThat(JSON.writeValueAsString(RowModelValues.published(columns.get("titolo").getLast(), leaf)))
        .contains("[410154,5050000]");
  }

  @Test void declaredGeometryIsNeverAnIdentifier() throws Exception {
    var basis = model();
    ((ObjectNode) basis.at("/plan/groups/0")).putArray("key").add("titolo");
    assertThatThrownBy(() -> new RowModelProfile(basis, Map.of())).isInstanceOf(IllegalArgumentException.class);
  }
}

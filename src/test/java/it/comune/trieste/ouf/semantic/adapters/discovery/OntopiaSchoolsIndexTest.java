package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class OntopiaSchoolsIndexTest {
  private static final String CLV = OntopiaSnapshot.ONTO + "CLV/";
  private static final String SCHOOL = OntopiaSnapshot.ONTO + "School/";
  private static final String SM = OntopiaSnapshot.ONTO + "SM/";
  private static final String CV = OntopiaSnapshot.CV + "fixture/coordinate-method/";
  @TempDir static Path temp;
  private static OntopiaMirrorProvider mirror;
  private static OntopiaSnapshot.Verified snapshot;

  @BeforeAll static void loadRelease() throws IOException {
    byte[] turtle = resource("schools-index-v1.ttl");
    String path = "Ontologie/School/v1.0.0/schools-index-v1.ttl";
    var build = OntopiaSnapshotBuilder.build(Map.of(path, OntopiaSnapshotBuilder.gitBlob(turtle)),
        ignored -> turtle, "c".repeat(40), "2026-12-08T00:00:00Z");
    var directory = temp.resolve("release");
    OntopiaSnapshotBuilder.write(build, directory);
    String pin = OntopiaMirrorProviderTest.manifestPin(directory);
    snapshot = OntopiaSnapshot.read(directory, pin);
    mirror = OntopiaMirrorProviderTest.provider(directory, pin, OntopiaSnapshot.ONTO, OntopiaSnapshot.CV);
  }

  private static byte[] resource(String name) throws IOException {
    try (var in = OntopiaSchoolsIndexTest.class.getResourceAsStream("/discovery/ontopia/" + name)) {
      return Objects.requireNonNull(in).readAllBytes();
    }
  }

  record Column(String header, String description, List<String> samples, String expected) {
    @Override public String toString() { return header; }
  }

  static Stream<Column> columns() throws IOException {
    var rows = new String(resource("schools-columns-v1.tsv"), UTF_8).lines().skip(1).map(line -> {
      var cells = line.split("\t");
      return new Column(cells[0], cells[1], List.of(cells[2].split("\\|")), cells[3]);
    }).toList();
    assertThat(rows).hasSize(32).extracting(Column::header).doesNotHaveDuplicates();
    return rows.stream();
  }

  @ParameterizedTest(name = "{index} {0}")
  @MethodSource("columns")
  void ranksTheSchoolColumnsOrAbstains(Column column) {
    var result = mirror.searchWithExclusions(query(column.header(), null, column.description(), column.samples()));
    var candidates = result.candidates();
    if (candidates.isEmpty()) {
      System.out.printf("%s\t-\t-\t%s%n", column.header(), result.diagnostics().code());
    } else {
      var top = candidates.getFirst();
      System.out.printf(Locale.ROOT, "%s\t%s\t%.5f\t%s%n", column.header(), top.canonicalUri(),
          top.score(), String.join(" ", top.reasons()));
    }
    assertThat(candidates).allSatisfy(candidate -> {
      assertThat(candidate.score()).isBetween(.59, 1.0);
      assertThat(candidate.reasons()).anyMatch(reason -> reason.startsWith("TOKEN_MATCH:"));
    });
    if ("-".equals(column.expected())) {
      assertThat(candidates).isEmpty();
      assertThat(result.diagnostics().code()).isEqualTo("NO_CREDIBLE_CANDIDATE");
    } else {
      assertThat(candidates).isNotEmpty();
      assertThat(ItalianDiscoveryText.localName(candidates.getFirst().canonicalUri())).isEqualTo(column.expected());
    }
    if ("pec".equals(column.header())) {
      assertThat(candidates).extracting(Candidate::canonicalUri).doesNotContain(CLV + "peculiarity");
    }
  }

  @Test void exposesStructuralEvidenceAndKeepsCodelistValues() {
    var index = new OntopiaIndex(snapshot);
    assertThat(index.sha256).isEqualTo(new OntopiaIndex(snapshot).sha256).matches("[a-f0-9]{64}");
    assertThat(index.subclasses(OntopiaSnapshot.ONTO + "COV/Organization")).containsExactly(SCHOOL + "IstituzioneScolastica");
    assertThat(index.corpus("PROPERTY").terms()).filteredOn(term -> term.uri().equals(CLV + "lat"))
        .singleElement().satisfies(term -> {
          assertThat(term.localName()).isEqualTo("lat");
          assertThat(term.definition().ontology()).isEqualTo(CLV);
          assertThat(term.versions()).containsExactly("1.0.0");
          assertThat(term.domains()).containsExactly(CLV + "Geometry");
          assertThat(term.term().ranges()).containsExactly("http://www.w3.org/2001/XMLSchema#decimal");
        });
    assertThat(index.corpus("CONCEPT").terms()).filteredOn(term -> term.uri().equals(CV + "survey"))
        .singleElement().satisfies(term -> {
          assertThat(term.schemes()).containsExactly(CV);
          assertThat(term.values()).contains("rilievo", "ril");
        });
    assertThat(mirror.search(query("metodo_coordinate", null, null, List.of("RIL","Geocodifica"))).getFirst().reasons())
        .anyMatch(reason -> reason.contains("SAMPLE_COMPATIBLE"));
  }

  @Test void ranksByPropertyDomainsAndAbstainsWithoutEvidence() {
    var ontology = new TableOntology(mirror);
    var profile = new Profile(UUID.randomUUID().toString(), 1, "table:0", "a".repeat(64), "b".repeat(64));
    var columns = List.of(
        new it.comune.trieste.ouf.semantic.application.TableDiscovery.Column(0, "Latitude", DataType.DECIMAL, 2L),
        new it.comune.trieste.ouf.semantic.application.TableDiscovery.Column(1, "Longitude", DataType.DECIMAL, 2L));
    var request = new RowClassesRequest("a".repeat(64), profile, "c".repeat(64),
        new ProfileSummary(2L, columns), List.of());
    var result = ontology.rowClasses(request);
    assertThat(result).isEqualTo(ontology.rowClasses(request));
    assertThat(result.recommendedRef()).isEqualTo(CLV + "Geometry");
    assertThat(result.candidates().getFirst().evidence()).extracting(Evidence::ordinal).contains(0, 1);
    assertThat(result.candidates().getFirst().publicationRef()).isNull();
    var unknown = new it.comune.trieste.ouf.semantic.application.TableDiscovery.Column(0, "unknown", DataType.UNKNOWN, 0L);
    var abstain = ontology.rowClasses(new RowClassesRequest(request.analysisId(), profile, request.catalogHash(),
        new ProfileSummary(2L, List.of(unknown)), List.of()));
    assertThat(abstain.recommendedRef()).isNull();
    assertThat(abstain.candidates()).isEmpty();
  }

  @Test void restrictsPropertiesToTheClassItsParentsAndOneRangeStep() {
    String row = SCHOOL + "IstituzioneScolastica";
    assertThat(mirror.search(query("denominazione", row, null, List.of()))).singleElement()
        .satisfies(term -> assertThat(term.reasons()).anyMatch(reason -> reason.contains("INHERITED_DOMAIN")));
    assertThat(mirror.search(query("latitudine", "Istituzione scolastica", null, List.of("45.123"))))
        .singleElement().satisfies(term -> assertThat(term.reasons()).anyMatch(reason -> reason.contains("ONE_RANGE_STEP")));
    assertThat(mirror.search(query("pec", row, null, List.of()))).singleElement()
        .satisfies(term -> assertThat(term.canonicalUri()).isEqualTo(SM + "hasCertifiedEmail"));
    assertThat(mirror.search(query("email", row, null, List.of()))).isEmpty();
    assertThat(mirror.search(query("latitudine", SCHOOL + "Sede", null, List.of()))).isNotEmpty();
    assertThat(mirror.search(query("latitudine", SCHOOL + "Unresolved", null, List.of()))).isEmpty();
    assertThat(mirror.search(query("indirizzo", row, null, List.of())).getFirst().canonicalUri()).isEqualTo(CLV + "fullAddress");
  }

  @Test void oneRangeStepRequiresAllDomainsToHoldForTheSameLink() throws IOException {
    byte[] turtle = """
        @prefix : <https://w3id.org/italia/onto/School/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :Separate a owl:Class .
        :Joined a owl:Class .
        :A a owl:Class .
        :B a owl:Class .
        :Both a owl:Class ; rdfs:subClassOf :A, :B .
        :linkA a owl:ObjectProperty ; rdfs:domain :Separate ; rdfs:range :A .
        :linkB a owl:ObjectProperty ; rdfs:domain :Separate ; rdfs:range :B .
        :linkBoth a owl:ObjectProperty ; rdfs:domain :Joined ; rdfs:range :Both .
        :registryCode a owl:DatatypeProperty ; rdfs:domain :A, :B ; rdfs:label "Codice registro"@it .
        """.getBytes(UTF_8);
    String path = "Ontologie/School/latest/range-links.ttl";
    var build = OntopiaSnapshotBuilder.build(Map.of(path, OntopiaSnapshotBuilder.gitBlob(turtle)),
        ignored -> turtle, "a".repeat(40), "2026-12-08T00:00:00Z");
    var directory = temp.resolve("range-links");
    OntopiaSnapshotBuilder.write(build, directory);
    var source = OntopiaMirrorProviderTest.provider(directory, OntopiaMirrorProviderTest.manifestPin(directory), SCHOOL);
    var split = source.searchWithExclusions(query("codice registro", SCHOOL + "Separate", null, List.of()));
    assertThat(split.candidates()).isEmpty();
    assertThat(split.diagnostics().code()).isEqualTo("NO_CREDIBLE_CANDIDATE");
    assertThat(source.search(query("codice registro", SCHOOL + "Joined", null, List.of()))).singleElement()
        .satisfies(candidate -> {
          assertThat(candidate.canonicalUri()).isEqualTo(SCHOOL + "registryCode");
          assertThat(candidate.reasons()).anyMatch(reason -> reason.contains("ONE_RANGE_STEP"));
        });
  }

  @Test void reportsMissingDomainAndUsesDatatypeCompatibility() {
    assertThat(mirror.search(query("provincia", null, null, List.of()))).singleElement()
        .satisfies(term -> assertThat(term.gaps()).containsExactly("DOMAIN_EVIDENCE_MISSING"));
    var scoped = mirror.searchWithExclusions(query("provincia", SCHOOL + "Sede", null, List.of()));
    assertThat(scoped.candidates()).isEmpty();
    assertThat(scoped.diagnostics().explanation()).contains("dominio assente");
    var withDate = mirror.search(query("data", null, null, List.of("2026-09-01"))).getFirst();
    var withEmail = mirror.search(query("data", null, null, List.of("info@example.test"))).getFirst();
    assertThat(withDate.score()).isGreaterThan(withEmail.score());
    assertThat(withEmail.reasons()).anyMatch(reason -> reason.contains("SAMPLE_TYPE_CONFLICT"));
    assertThat(mirror.search(query("latitudine", null, "latitudine geografica", List.of("45.12"))).getFirst().score())
        .isGreaterThan(mirror.search(query("latitudine", null, null, List.of())).getFirst().score());
  }

  private static Query query(String header, String rowClass, String description, List<String> samples) {
    return new Query("PROPERTY", header, List.of("it", "en"), Instant.now().plusSeconds(30),
        new Context(rowClass, samples, description));
  }
  @Test void disabledV2KeepsHistoricalRankingAndEvidence() {
    var ontology = new TableOntology(mirror);
    var profile = new Profile(UUID.randomUUID().toString(), 1, "table:0", "a".repeat(64), "b".repeat(64));
    var columns = List.of(
        new it.comune.trieste.ouf.semantic.application.TableDiscovery.Column(0, "Codice istituto riferimento", DataType.STRING, 2L),
        new it.comune.trieste.ouf.semantic.application.TableDiscovery.Column(1, "Sede centrale", DataType.BOOLEAN, 2L));
    var request = new RowClassesRequest("a".repeat(64), profile, "c".repeat(64),
        new ProfileSummary(2L, columns), List.of());
    var service = new it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService(null, null,
        new it.comune.trieste.ouf.semantic.application.ReviewBatchProperties(true, 10, java.time.Duration.ofHours(1), 1024),
        ontology, null);
    var legacy = service.rowClasses(request);
    assertThat(legacy.candidates()).extracting(RowClass::classRef)
        .containsExactly(SCHOOL + "Sede", SCHOOL + "IstituzioneScolastica");
    assertThat(legacy.recommendedRef()).isEqualTo(SCHOOL + "Sede");
    assertThat(legacy.candidates().getFirst().evidence()).extracting(Evidence::code)
        .containsExactly("REFERENCE_INSTITUTION_CODE", "SITE_FLAG");
    var institution = legacy.candidates().getLast();
    assertThat(institution.evidence()).isEqualTo(legacy.candidates().getFirst().evidence());
    assertThat(institution.gaps()).containsExactly("ROW_IDENTITY_DISTINCT_FROM_REFERENCE_INSTITUTION_UNRESOLVED");

    // A reference code names a related entity. Neither heading names its class
    // or a property with that domain, so CSV must not inherit the legacy heuristic.
    var csv = ontology.rowClasses(request);
    assertThat(csv.recommendedRef()).isNull();
    assertThat(csv.candidates()).extracting(RowClass::classRef).containsExactly(SCHOOL + "Sede");
    assertThat(csv.candidates().getFirst().evidence()).extracting(Evidence::code, Evidence::ordinal)
        .containsExactly(tuple("COLUMN_CLASS_LABEL_CONTAINED", 1));

    // The mirror declares IstituzioneScolastica as the domain of "Ha sede".
    var link = new it.comune.trieste.ouf.semantic.application.TableDiscovery.Column(0, "Ha sede", DataType.IRI, 2L);
    var linked = ontology.rowClasses(new RowClassesRequest(request.analysisId(), profile, request.catalogHash(),
        new ProfileSummary(2L, List.of(link, columns.get(1))), List.of()));
    assertThat(linked.candidates()).extracting(RowClass::classRef)
        .containsExactly(SCHOOL + "Sede", SCHOOL + "IstituzioneScolastica");
    assertThat(linked.candidates().getLast().definition()).isEqualTo(institution.definition());
    assertThat(linked.candidates().getLast().evidence()).containsExactly(new Evidence("DOMAIN_COMPATIBLE", 0,
        Map.of("propertyIri", SCHOOL + "haSede", "domain", institution.classRef(), "dataType", DataType.IRI, "nonNullCount", 2L)));
  }
}

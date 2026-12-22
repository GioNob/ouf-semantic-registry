package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class OntopiaMirrorProviderTest {
  private static final String COMMIT = "696a5b505bb03ae7518e5586350ba0f5713359a8";
  private static final String DATE = "2026-10-21T16:58:07+02:00";
  private static final String CLV = OntopiaSnapshot.ONTO + "CLV/";
  private static final String COV = OntopiaSnapshot.ONTO + "COV/";
  @TempDir Path temp;

  @Test void verifiedHistoricalLabelChangesSearchAndCheckpointWithoutChangingCatalogGeneration() throws Exception {
    String primary = """
        @prefix : <https://w3id.org/italia/onto/CLV/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        <https://w3id.org/italia/onto/CLV> a owl:Ontology .
        :Archive a owl:Class .
        :Other a owl:Class ; rdfs:comment "Archivio"@it .
        """;
    String historical = "Ontologie/CLV/v0.1/CLV.ttl";
    var directory = temp.resolve("labels-mirror");
    var with = RowModelMirror.load(directory, Map.of("Ontologie/CLV/latest/CLV.ttl", primary, historical,
        primary.replace(":Archive a owl:Class .", ":Archive a owl:Class ; rdfs:label \"Archivio\"@it .")));
    var query = new Query("CLASS", "Archivio", List.of("it"));
    assertThat(with.search(query)).extracting(c -> c.canonicalUri()).startsWith(CLV+"Archive");
    var table = new TableOntology(with);
    var input = RowClassRecallTest.request("Descrizione");
    var rowRequest = new it.comune.trieste.ouf.semantic.application.TableDiscovery.RowClassesRequest(
        input.analysisId(),input.profile(),input.catalogHash(),input.profileSummary(),List.of("Archivio"));
    assertThat(table.rowClasses(rowRequest).candidates().getFirst().classRef()).isEqualTo(CLV+"Archive");
    var auxiliary = directory.resolve("label-sources").resolve(historical);
    byte[] original = Files.readAllBytes(auxiliary);
    Files.delete(auxiliary);
    var without = provider(directory,manifestPin(directory),OntopiaSnapshot.ONTO,OntopiaSnapshot.CV);
    assertThat(without.search(query)).extracting(c -> c.canonicalUri()).doesNotContain(CLV+"Archive");
    assertThat(with.checkpointIdentity()).isNotEqualTo(without.checkpointIdentity());
    assertThat(table.generation()).isEqualTo(new TableOntology(without).generation());
    Files.writeString(auxiliary,"invalid");
    var rejected = provider(directory,manifestPin(directory),OntopiaSnapshot.ONTO,OntopiaSnapshot.CV);
    assertThat(rejected.checkpointIdentity()).isEqualTo(without.checkpointIdentity());
    Files.write(auxiliary,original);
  }

  static OntopiaSnapshotBuilder.Build fixture() throws IOException {
    var blobs = new LinkedHashMap<String, String>();
    var sources = new LinkedHashMap<String, byte[]>();
    for (String ontology : List.of("COV", "CLV")) {
      try (var input = OntopiaMirrorProviderTest.class.getResourceAsStream("/ontopia-mirror/" + ontology + "-extract.ttl")) {
        var path = "Ontologie/" + ontology + "/latest/" + ontology + "-fixture.ttl";
        byte[] bytes = input.readAllBytes();
        sources.put(path, bytes);
        blobs.put(path, OntopiaSnapshotBuilder.gitBlob(bytes));
      }
    }
    return OntopiaSnapshotBuilder.build(blobs, sources::get, COMMIT, DATE);
  }

  static OntopiaMirrorProvider provider(Path directory, String pin, String... namespaces) {
    return new OntopiaMirrorProvider(new OntopiaMirrorProperties(true, directory, pin, null, List.of(namespaces), 10));
  }

  static String manifestPin(Path directory) throws IOException {
    return OntopiaSnapshot.sha256(Files.readAllBytes(directory.resolve(OntopiaSnapshot.MANIFEST)));
  }

  @Test void buildsIdenticalArtifactAndManifestAndPreservesAnonymousRestriction() throws IOException {
    var first = fixture();
    var second = fixture();
    var directory = temp.resolve("snap");
    var other = temp.resolve("same-commit");
    OntopiaSnapshotBuilder.write(first, directory);
    OntopiaSnapshotBuilder.write(second, other);
    assertThat(Files.mismatch(directory.resolve(OntopiaSnapshot.MANIFEST), other.resolve(OntopiaSnapshot.MANIFEST))).isEqualTo(-1);
    assertThat(Files.mismatch(directory.resolve(OntopiaSnapshot.ARTIFACT), other.resolve(OntopiaSnapshot.ARTIFACT))).isEqualTo(-1);
    var result = OntopiaSnapshot.read(directory, manifestPin(directory));
    assertThat(result.manifest().counts()).containsEntry(OntopiaSnapshot.Kind.CLASS, 1)
        .containsEntry(OntopiaSnapshot.Kind.PROPERTY, 2).containsEntry(OntopiaSnapshot.Kind.RELATIONSHIP, 1);
    assertThat(result.definitions()).filteredOn(e -> e.uri().equals(CLV + "City")).singleElement()
        .satisfies(e -> {
          assertThat(e.rdf()).contains("owl#Restriction", "owl#onProperty");
          var model = new SafeRdfParser().model(e.rdf().getBytes(UTF_8), "application/n-triples");
          try { assertThat(model.size()).isGreaterThan(5); }
          finally { model.close(); }
        });
  }

  @Test void localCheckPublishesOnlyTheRepairedPinnedIndex() throws IOException {
    var directory = temp.resolve("repair");
    OntopiaSnapshotBuilder.write(fixture(), directory);
    String pin = manifestPin(directory);
    var artifact = directory.resolve(OntopiaSnapshot.ARTIFACT);
    var valid = Files.readAllBytes(artifact);
    Files.writeString(artifact, "invalid");
    var mirror = provider(directory, pin, CLV);
    var identity = mirror.configurationIdentity();
    assertThat(mirror.verifyDiscoverySnapshot()).isFalse();
    assertThat(mirror.checkpointIdentity()).isNull();
    Files.write(artifact, valid);
    assertThat(mirror.verifyDiscoverySnapshot()).isTrue();
    assertThat(mirror.configurationIdentity()).isEqualTo(identity);
    assertThat(mirror.checkpointIdentity()).isEqualTo(provider(directory, pin, CLV).checkpointIdentity());
    assertThat(mirror.search(new Query("CLASS", "comune", List.of("it")))).hasSize(1);
    Files.writeString(artifact, "invalid again");
    assertThat(mirror.verifyDiscoverySnapshot()).isFalse();
  }

  @Test void rejectsAlteredArtifactAndManifestPin() throws IOException {
    var directory = temp.resolve("snap");
    OntopiaSnapshotBuilder.write(fixture(), directory);
    String pin = manifestPin(directory);
    var query = new Query("CLASS", "comune", List.of("it"));
    assertThat(provider(directory, pin, CLV).search(query)).hasSize(1);
    assertThatThrownBy(() -> provider(directory, "0".repeat(64), CLV).search(query))
        .hasMessage("ONTOPIA_SNAPSHOT_REJECTED");
    Files.writeString(directory.resolve(OntopiaSnapshot.ARTIFACT), " ", java.nio.file.StandardOpenOption.APPEND);
    assertThatThrownBy(() -> provider(directory, pin, CLV).search(query)).hasMessage("ONTOPIA_SNAPSHOT_REJECTED");
    var file = directory.resolve(OntopiaSnapshot.MANIFEST);
    var manifest = (ObjectNode) OntopiaSnapshot.JSON.readTree(Files.readAllBytes(file));
    manifest.put("artifactSha256", OntopiaSnapshot.sha256(Files.readAllBytes(directory.resolve(OntopiaSnapshot.ARTIFACT))));
    Files.write(file, OntopiaSnapshot.JSON.writeValueAsBytes(manifest));
    assertThatThrownBy(() -> provider(directory, pin, CLV).search(query)).hasMessage("ONTOPIA_SNAPSHOT_REJECTED");
  }

  @Test void preservesTopConceptMembershipAndRejectsLegacyArtifactsThatLostIt() throws IOException {
    String scheme = OntopiaSnapshot.CV + "fixture/method";
    String path = "VocabolariControllati/fixture/scheme.ttl";
    String concepts = "VocabolariControllati/fixture/concepts.ttl";
    String skos = "@prefix skos: <http://www.w3.org/2004/02/skos/core#> .\n";
    var sources = Map.of(
        path, (skos + "<%1$s> a skos:ConceptScheme ; skos:hasTopConcept <%1$s/RIL> .\n".formatted(scheme)).getBytes(UTF_8),
        concepts, (skos + "<%s/RIL> a skos:Concept ; skos:prefLabel \"Rilievo\"@it ; skos:notation \"RIL\" .\n"
            .formatted(scheme)).getBytes(UTF_8));
    var build = OntopiaSnapshotBuilder.build(Map.of(path, OntopiaSnapshotBuilder.gitBlob(sources.get(path)),
        concepts, OntopiaSnapshotBuilder.gitBlob(sources.get(concepts))), sources::get, COMMIT, DATE);
    var directory = temp.resolve("codelist");
    OntopiaSnapshotBuilder.write(build, directory);
    var pin = manifestPin(directory);
    var index = new OntopiaIndex(OntopiaSnapshot.read(directory, pin));
    assertThat(index.corpus("CONCEPT").terms()).singleElement().satisfies(entry -> {
      assertThat(entry.schemes()).containsExactly(scheme);
      assertThat(entry.values()).contains("rilievo", "ril");
    });

    // Reproduce the old builder's lossy artifact with both hashes still valid.
    var artifact = directory.resolve(OntopiaSnapshot.ARTIFACT);
    var definitions = OntopiaSnapshot.JSON.readTree(Files.readAllBytes(artifact));
    for (var definition : definitions) {
      if (definition.path("type").asText().equals("CONCEPT")) {
        var object = (ObjectNode) definition;
        object.put("rdf", String.join("\n", object.path("rdf").asText().lines()
            .filter(line -> !line.contains("<http://www.w3.org/2004/02/skos/core#topConceptOf>")).toList()) + "\n");
      }
    }
    byte[] legacy = OntopiaSnapshot.JSON.writeValueAsBytes(definitions);
    Files.write(artifact, legacy);
    var manifestPath = directory.resolve(OntopiaSnapshot.MANIFEST);
    var manifest = (ObjectNode) OntopiaSnapshot.JSON.readTree(Files.readAllBytes(manifestPath));
    manifest.remove("topConceptLinksPreserved");
    manifest.put("artifactSha256", OntopiaSnapshot.sha256(legacy));
    Files.write(manifestPath, OntopiaSnapshot.JSON.writeValueAsBytes(manifest));
    String legacyPin = manifestPin(directory);
    assertThatThrownBy(() -> OntopiaSnapshot.read(directory, legacyPin))
        .isInstanceOf(OntopiaSnapshot.TopConceptRebuildRequired.class).hasMessage(OntopiaSnapshot.REBUILD_REQUIRED);
    assertThatThrownBy(() -> provider(directory, legacyPin, OntopiaSnapshot.CV)
        .search(new Query("CONCEPT", "rilievo", List.of("it"))))
        .isInstanceOf(BoundedGatewayClient.ProviderFailure.class).hasMessage(OntopiaSnapshot.REBUILD_REQUIRED);
  }

  @Test void resolvesTopConceptLinksFromASeparateTurtleAndUsesTheNotationAsRangeEvidence() throws IOException {
    String scheme = OntopiaSnapshot.CV + "fixture/method";
    String property = CLV + "hasSurveyMethod";
    String skos = "@prefix skos: <http://www.w3.org/2004/02/skos/core#> .\n";
    var sources = Map.of(
        "VocabolariControllati/fixture/00-links.ttl",
        (skos + "<%1$s> skos:hasTopConcept <%1$s/RIL> .\n".formatted(scheme)).getBytes(UTF_8),
        "VocabolariControllati/fixture/scheme.ttl",
        (skos + "<%s> a skos:ConceptScheme .\n".formatted(scheme)).getBytes(UTF_8),
        "VocabolariControllati/fixture/concept.ttl",
        (skos + "<%s/RIL> a skos:Concept ; skos:notation \"RIL\" .\n".formatted(scheme)).getBytes(UTF_8),
        "Ontologie/CLV/latest/fixture.ttl",
        ("<%s> a <http://www.w3.org/2002/07/owl#ObjectProperty> ; "
            + "<http://www.w3.org/2000/01/rdf-schema#range> <%s> .\n").formatted(property, scheme).getBytes(UTF_8));
    var blobs = new LinkedHashMap<String, String>();
    sources.forEach((path, bytes) -> blobs.put(path, OntopiaSnapshotBuilder.gitBlob(bytes)));
    var directory = temp.resolve("split-codelist");
    OntopiaSnapshotBuilder.write(OntopiaSnapshotBuilder.build(blobs, sources::get, COMMIT, DATE), directory);

    var snapshot = OntopiaSnapshot.read(directory, manifestPin(directory));
    assertThat(snapshot.manifest().topConceptLinksPreserved()).isTrue();
    var index = new OntopiaIndex(snapshot);
    assertThat(index.corpus("CONCEPT").terms()).singleElement()
        .satisfies(entry -> assertThat(entry.schemes()).containsExactly(scheme));
    assertThat(index.corpus("PROPERTY").terms()).singleElement()
        .satisfies(entry -> assertThat(index.sampleCoverage(entry, List.of("RIL", "other"))).isEqualTo(0.5));
  }

  @Test void ignoresTopConceptMembershipRemovedFromLatest() throws IOException {
    String scheme = OntopiaSnapshot.CV + "fixture/method";
    String latest = "VocabolariControllati/fixture/latest/method.ttl";
    String skos = "@prefix skos: <http://www.w3.org/2004/02/skos/core#> .\n";
    String concept = "<%s/RIL> a skos:Concept ; skos:notation \"RIL\" .\n".formatted(scheme);
    var sources = Map.of(
        "VocabolariControllati/fixture/v1.0/method.ttl",
        (skos + "<%1$s> a skos:ConceptScheme ; skos:hasTopConcept <%1$s/RIL> .\n".formatted(scheme) + concept).getBytes(UTF_8),
        latest, (skos + "<%s> a skos:ConceptScheme .\n".formatted(scheme) + concept).getBytes(UTF_8));
    var blobs = new LinkedHashMap<String, String>();
    sources.forEach((path, bytes) -> blobs.put(path, OntopiaSnapshotBuilder.gitBlob(bytes)));
    var directory = temp.resolve("current-codelist");
    OntopiaSnapshotBuilder.write(OntopiaSnapshotBuilder.build(blobs, sources::get, COMMIT, DATE), directory);

    var snapshot = OntopiaSnapshot.read(directory, manifestPin(directory));
    assertThat(snapshot.definitions()).filteredOn(definition -> definition.type() == OntopiaSnapshot.Kind.CONCEPT)
        .singleElement().satisfies(definition -> assertThat(definition.sourceFile()).isEqualTo(latest));
    assertThat(new OntopiaIndex(snapshot).corpus("CONCEPT").terms()).singleElement().satisfies(entry -> {
      assertThat(entry.values()).contains("ril");
      assertThat(entry.schemes()).isEmpty();
    });
  }

  @Test void abstainsOnMixedIntentsAndReturnsExactRdfWithFileLineage() throws IOException {
    var build = fixture();
    var directory = temp.resolve("snap");
    OntopiaSnapshotBuilder.write(build, directory);
    String pin = manifestPin(directory);
    var manifest = OntopiaSnapshot.read(directory, pin).manifest();
    var mirror = provider(directory, pin, CLV, COV);
    var single = mirror.search(new Query("PROPERTY", "indirizzo", List.of("it")));
    var phrase = mirror.search(new Query("PROPERTY", "INDIRÌZZI della sede fiscale", List.of("it")));
    assertThat(single).hasSize(1);
    assertThat(phrase).isEmpty();
    assertThat(mirror.search(new Query("RELATIONSHIP", "current addresses", List.of("en"))))
        .singleElement().satisfies(candidate -> assertThat(candidate.canonicalUri()).isEqualTo(CLV + "hasAddress"));
    assertThat(mirror.search(new Query("CLASS", "Comune", List.of("it"))))
        .singleElement().satisfies(candidate -> assertThat(candidate.canonicalUri()).isEqualTo(CLV + "City"));
    assertThat(mirror.search(new Query("PROPERTY", "tax code", List.of("en"))))
        .first().satisfies(candidate -> {
          assertThat(candidate.canonicalUri()).isEqualTo(COV + "taxCode");
          assertThat(candidate.labels()).containsEntry("it", "codice fiscale organizzazione");
          assertThat(candidate.mediaType()).isEqualTo("application/n-triples");
          assertThat(new String(candidate.content(), UTF_8)).contains(COV + "taxCode", "owl#DatatypeProperty");
          assertThat(candidate.sourceLocation()).isEqualTo(
              "urn:ouf:ontopia:checkout:" + COMMIT + "/Ontologie/COV/latest/COV-fixture.ttl");
          assertThat(new String(candidate.ontologyProvenance(), UTF_8))
              .contains(OntopiaMirrorProvider.ID, COMMIT,
                  manifest.files().get("Ontologie/COV/latest/COV-fixture.ttl"), manifest.artifactSha256());
        });
    var clvOnly = provider(directory, pin, CLV).searchWithNamespaceFilter(new Query("PROPERTY", "codice fiscale organizzazione", List.of("it")));
    assertThat(clvOnly.fetched().candidates()).isEmpty();
    assertThat(clvOnly.namespaceExcluded()).isOne();
  }

  @Test void usesTheConfiguredSourcePrefixForTheCheckoutCommit() throws IOException {
    var directory = temp.resolve("snap");
    OntopiaSnapshotBuilder.write(fixture(), directory);
    var mirror = new OntopiaMirrorProvider(new OntopiaMirrorProperties(true, directory, manifestPin(directory),
        "https://mirror.example/commits", List.of(CLV), 5));
    assertThat(mirror.search(new Query("CLASS", "comune", List.of("it"))))
        .extracting(candidate -> candidate.sourceLocation())
        .containsExactly("https://mirror.example/commits/" + COMMIT + "/Ontologie/CLV/latest/CLV-fixture.ttl");
  }

  @Test void ignoresRequestMetalanguageIncludingMixedCaseOntopia() throws IOException {
    assertThat(ItalianDiscoveryText.concepts(SchemaGovProviderTest.THEATRE_INTENT))
        .contains("teatr","comune","indirizzo").doesNotContain("classe","ontopia","rappresentar");
    var directory = temp.resolve("snap");
    OntopiaSnapshotBuilder.write(fixture(), directory);
    var mirror = provider(directory, manifestPin(directory), CLV);
    assertThat(mirror.search(new Query("CLASS", "Classe OntoPiA per rappresentare", List.of("it")))).isEmpty();
    assertThat(mirror.search(new Query("CLASS", "Classe OntoPiA per rappresentare un comune", List.of("it"))))
        .extracting(candidate -> candidate.canonicalUri()).containsExactly(CLV + "City");
  }

  @Test void springRejectsAnEnabledMirrorWithoutAManifestPin() {
    new ApplicationContextRunner().withUserConfiguration(OntopiaMirrorProvider.class)
        .withPropertyValues("ouf.semantic.providers.ontopia-mirror.enabled=true")
        .run(context -> assertThat(context.getStartupFailure())
            .hasRootCauseMessage("ontopia-mirror.manifest-sha256 is required and must be a SHA-256 digest"));
  }

  @Test void ranksRareTermsAndExactItalianLabelsAboveCommonTermsAndComments() throws IOException {
    var path = "Ontologie/CLV/latest/Ranking-fixture.ttl";
    byte[] turtle = """
        @prefix : <https://w3id.org/italia/onto/CLV/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :A a owl:Class ; rdfs:label "Colore"@it ; rdfs:comment "Procedimento"@it .
        :B a owl:Class ; rdfs:label "Tipo"@it .
        :C a owl:Class ; rdfs:label "Altro tipo"@it .
        :D a owl:Class ; rdfs:label "Procedimento"@en .
        :E a owl:Class ; rdfs:label "Tipo generico"@it .
        :F a owl:Class ; rdfs:label "Tipo specifico"@it .
        :Z a owl:Class ; rdfs:label "Procedimento"@it .
        """.getBytes(UTF_8);
    var build = OntopiaSnapshotBuilder.build(Map.of(path, OntopiaSnapshotBuilder.gitBlob(turtle)),
        ignored -> turtle, COMMIT, DATE);
    var directory = temp.resolve("ranking");
    OntopiaSnapshotBuilder.write(build, directory);
    var mirror = provider(directory, manifestPin(directory), CLV);
    var relaxed = new OntopiaMirrorProvider(new OntopiaMirrorProperties(true, directory, manifestPin(directory), null,
        List.of(CLV), 10, new DiscoveryLexicalRanking.Settings(.2,.90,.81,.04,.045,.05,.06)));
    assertThat(relaxed.search(new Query("CLASS", "tipo di procedimento", List.of("it"))))
        .extracting(candidate -> candidate.canonicalUri()).startsWith(CLV + "Z", CLV + "D");
    assertThat(mirror.search(new Query("CLASS", "Procedimento", List.of("it"))))
        .extracting(candidate -> candidate.canonicalUri()).containsExactly(CLV + "Z", CLV + "D", CLV + "A");
  }

  @Test void springDefaultsToDisabledEvenWhenTheSnapshotDoesNotExist() {
    new ApplicationContextRunner().withUserConfiguration(OntopiaMirrorProvider.class)
        .withPropertyValues("ouf.semantic.providers.ontopia-mirror.snapshot-directory=" + temp.resolve("missing"))
        .run(context -> {
          assertThat(context).hasSingleBean(OntopiaMirrorProvider.class);
          var mirror = context.getBean(OntopiaMirrorProvider.class);
          assertThat(mirror.enabled()).isFalse();
          assertThat(mirror.search(new Query("CLASS", "comune", List.of("it")))).isEmpty();
        });
  }
}

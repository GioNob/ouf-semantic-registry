package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class OntopiaMirrorProviderTest {
  private static final String COMMIT = "696a5b505bb03ae7518e5586350ba0f5713359a8";
  private static final String DATE = "2026-10-21T16:58:07+02:00";
  private static final String CLV = OntopiaSnapshot.ONTO + "CLV/";
  private static final String COV = OntopiaSnapshot.ONTO + "COV/";
  @TempDir Path temp;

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
    return new OntopiaMirrorProvider(new OntopiaMirrorProperties(true, directory, pin, List.of(namespaces), 10));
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
    var result = OntopiaSnapshot.read(directory, null);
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

  @Test void rejectsAlteredArtifactAndManifestPin() throws IOException {
    var directory = temp.resolve("snap");
    OntopiaSnapshotBuilder.write(fixture(), directory);
    String pin = OntopiaSnapshot.sha256(Files.readAllBytes(directory.resolve(OntopiaSnapshot.MANIFEST)));
    var query = new Query("CLASS", "comune", List.of("it"));
    assertThat(provider(directory, pin, CLV).search(query)).hasSize(1);
    assertThatThrownBy(() -> provider(directory, "0".repeat(64), CLV).search(query))
        .hasMessage("ONTOPIA_SNAPSHOT_REJECTED");
    Files.writeString(directory.resolve(OntopiaSnapshot.ARTIFACT), " ", java.nio.file.StandardOpenOption.APPEND);
    assertThatThrownBy(() -> provider(directory, pin, CLV).search(query)).hasMessage("ONTOPIA_SNAPSHOT_REJECTED");
  }

  @Test void matchesEachKeywordAndReturnsExactRdfWithFileLineage() throws IOException {
    var build = fixture();
    var directory = temp.resolve("snap");
    OntopiaSnapshotBuilder.write(build, directory);
    var manifest = OntopiaSnapshot.read(directory, null).manifest();
    var mirror = provider(directory, null, CLV, COV);
    var single = mirror.search(new Query("PROPERTY", "indirizzo", List.of("it")));
    var phrase = mirror.search(new Query("PROPERTY", "INDIRÌZZI della sede fiscale", List.of("it")));
    assertThat(single).hasSize(1);
    assertThat(phrase).extracting(c -> c.canonicalUri()).containsExactlyInAnyOrder(CLV + "hasAddress", COV + "taxCode");
    assertThat(mirror.search(new Query("RELATIONSHIP", "current addresses", List.of("en"))))
        .singleElement().satisfies(candidate -> assertThat(candidate.canonicalUri()).isEqualTo(CLV + "hasAddress"));
    assertThat(mirror.search(new Query("CLASS", "Comune", List.of("it"))))
        .singleElement().satisfies(candidate -> assertThat(candidate.canonicalUri()).isEqualTo(CLV + "City"));
    assertThat(mirror.search(new Query("PROPERTY", "the tax code of the organization", List.of("en"))))
        .first().satisfies(candidate -> {
          assertThat(candidate.canonicalUri()).isEqualTo(COV + "taxCode");
          assertThat(candidate.labels()).containsEntry("it", "codice fiscale organizzazione");
          assertThat(candidate.mediaType()).isEqualTo("application/n-triples");
          assertThat(new String(candidate.content(), UTF_8)).contains(COV + "taxCode", "owl#DatatypeProperty");
          assertThat(candidate.sourceLocation()).contains(COMMIT, "/Ontologie/COV/latest/COV-fixture.ttl");
          assertThat(new String(candidate.ontologyProvenance(), UTF_8))
              .contains(OntopiaMirrorProvider.ID, COMMIT,
                  manifest.files().get("Ontologie/COV/latest/COV-fixture.ttl"), manifest.artifactSha256());
        });
    var clvOnly = provider(directory, null, CLV).searchWithNamespaceFilter(new Query("PROPERTY", "fiscale", List.of("it")));
    assertThat(clvOnly.fetched().candidates()).isEmpty();
    assertThat(clvOnly.namespaceExcluded()).isOne();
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

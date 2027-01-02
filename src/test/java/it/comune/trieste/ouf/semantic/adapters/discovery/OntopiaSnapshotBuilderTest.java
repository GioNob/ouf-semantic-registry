package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OntopiaSnapshotBuilderTest {
  private static final String FILE = "Ontologie/fixture/model.ttl";
  private static final String OPTION = "--max-turtle-bytes=";
  @TempDir Path temp;

  @Test void restoresAnItalianLabelOnlyFromAnOwnerReleaseOfTheSameTerm() throws IOException {
    String prefix = """
        @prefix : <https://w3id.org/italia/onto/l0/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        """;
    String owner = "<https://w3id.org/italia/onto/l0> a owl:Ontology .\n";
    var sources = Map.of(
        "Ontologie/l0/latest/l0.ttl", prefix + owner + """
            :name a owl:DatatypeProperty ; rdfs:range rdfs:Literal .
            :unlabelled a owl:DatatypeProperty .
            :Archive a owl:Class .
            """,
        "Ontologie/l0/v0.6/l0.ttl", prefix + owner + """
            :name a owl:DatatypeProperty ; rdfs:label "nome"@it ; rdfs:range rdfs:Resource .
            :Archive a owl:Class ; rdfs:label "Archivio"@it .
            """,
        "Ontologie/other/latest/model.ttl", prefix + """
            :name a owl:DatatypeProperty ; rdfs:label "falso nome"@it .
            :unlabelled a owl:DatatypeProperty ; rdfs:label "estranea"@it .
            """);
    var bytes = new java.util.HashMap<String, byte[]>();
    var blobs = new java.util.HashMap<String, String>();
    sources.forEach((path, turtle) -> {
      byte[] content = turtle.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      bytes.put(path, content);
      blobs.put(path, OntopiaSnapshotBuilder.gitBlob(content));
    });
    var build = OntopiaSnapshotBuilder.build(blobs, bytes::get, "a".repeat(40), "2026-10-21T16:58:07+02:00");
    var terms = build.definitions();
    var name = terms.stream().filter(d -> d.uri().endsWith("/name")).findFirst().orElseThrow();
    assertEquals("Ontologie/l0/latest/l0.ttl", name.sourceFile());
    assertFalse(name.labels().containsKey("it"));
    assertFalse(name.rdf().contains("\"nome\"@it"));
    assertFalse(name.rdf().contains("falso nome"));
    assertTrue(name.rdf().contains("#Literal>"));
    assertFalse(name.rdf().contains("#Resource>"));
    var unlabelled = terms.stream().filter(d -> d.uri().endsWith("/unlabelled")).findFirst().orElseThrow();
    assertFalse(unlabelled.labels().containsKey("it"));

    var directory = temp.resolve("mirror");
    OntopiaSnapshotBuilder.write(build, directory);
    var withoutSources = temp.resolve("admitted");
    Files.createDirectory(withoutSources);
    for (String file : List.of(OntopiaSnapshot.MANIFEST, OntopiaSnapshot.ARTIFACT, OntopiaClosure.FILE))
      Files.copy(directory.resolve(file), withoutSources.resolve(file));
    var original = new OntopiaMirrorProvider(RowModelMirror.settings(withoutSources));
    var mirror = new OntopiaMirrorProvider(RowModelMirror.settings(directory));
    var pin = RowModelMirror.settings(directory).manifestSha256();
    var snapshot = OntopiaSnapshot.read(directory, pin);
    assertEquals(OntopiaSnapshot.sha256(("ontopia-index-v2\n" + snapshot.manifest().artifactSha256())
        .getBytes(java.nio.charset.StandardCharsets.UTF_8)), mirror.tableIndex().sha256);
    assertEquals(original.catalogIdentity(), mirror.catalogIdentity());
    assertNotEquals(original.checkpointIdentity(), mirror.checkpointIdentity());
    var table = new TableOntology(mirror);
    var candidate = table.csvCandidate(name.uri(), "PROPERTY");
    var previous = new TableOntology(original).csvCandidate(name.uri(), "PROPERTY");
    assertArrayEquals(previous.content(), candidate.content());
    assertArrayEquals(previous.ontologyProvenance(), candidate.ontologyProvenance());
    assertEquals("nome", candidate.labels().get("it"));
    assertFalse(table.csvCandidate(unlabelled.uri(), "PROPERTY").labels().containsKey("it"));

    var input = RowClassRecallTest.request("codice");
    var archive = table.rowClasses(new it.comune.trieste.ouf.semantic.application.TableDiscovery.RowClassesRequest(
        input.analysisId(), input.profile(), input.catalogHash(), input.profileSummary(),
        List.of("Archive"))).candidates().getFirst().definition();
    String historic = "Ontologie/l0/v0.6/l0.ttl";
    assertEquals("Archivio", archive.text());
    assertTrue(archive.sourceRef().endsWith(historic));
    assertEquals(OntopiaSnapshot.sha256(bytes.get(historic)), archive.fileSha256());

    Files.writeString(directory.resolve("label-sources").resolve(historic), "# altered");
    var tampered = new OntopiaMirrorProvider(RowModelMirror.settings(directory));
    assertEquals(mirror.catalogIdentity(), tampered.catalogIdentity());
    assertEquals(original.checkpointIdentity(), tampered.checkpointIdentity());
    assertFalse(new TableOntology(tampered).csvCandidate(name.uri(), "PROPERTY").labels().containsKey("it"));
  }

  @Test void rejectsOversizeWithActualSizeAndLimitBeforeReadingTheWholeFile() throws IOException {
    var checkout = temp.toRealPath();
    Files.createDirectories(checkout.resolve(FILE).getParent());
    Files.write(checkout.resolve(FILE), new byte[1234]);
    int limit = OntopiaSnapshotBuilder.maxTurtleBytes(new String[]{"input", "output", OPTION + 100});
    var error = assertThrows(IOException.class, () -> OntopiaSnapshotBuilder.checkoutBytes(checkout, FILE, limit));
    assertEquals("Turtle size limit exceeded: " + FILE + " (1234 bytes, limit 100 bytes)", error.getMessage());
  }

  @Test void acceptsInclusiveBoundsAndKeepsTwoArgumentDefault() {
    assertEquals(128 * 1024 * 1024, OntopiaSnapshotBuilder.maxTurtleBytes(new String[]{"input", "output"}));
    for (int limit : List.of(1, 256 * 1024 * 1024)) {
      assertEquals(limit, OntopiaSnapshotBuilder.maxTurtleBytes(new String[]{"input", "output", OPTION + limit}));
    }
  }

  @Test void rejectsInvalidLimitsBeforeOpeningCheckout() {
    for (String value : List.of("", "0", "-1", "1.5", "128MiB", "268435457", "99999999999999999999")) {
      var error = assertThrows(IllegalArgumentException.class, () ->
          OntopiaSnapshotBuilder.main(new String[]{"missing", "output", OPTION + value}));
      assertTrue(error.getMessage().contains("--max-turtle-bytes"));
      assertTrue(error.getMessage().contains("268435456"));
    }
    assertThrows(IllegalArgumentException.class, () ->
        OntopiaSnapshotBuilder.main(new String[]{"missing", "output", "--unknown=1"}));
  }

  @Test void exactCheckoutByteLimitPreservesBothSnapshotFiles() throws IOException {
    var checkout = temp.toRealPath();
    var file = checkout.resolve(FILE);
    Files.createDirectories(file.getParent());
    String ttl = "<" + OntopiaSnapshot.ONTO + "Test/Place> a <http://www.w3.org/2002/07/owl#Class> .\n";
    Files.writeString(file, ttl.replace("\n", "\r\n"));
    var blobs = Map.of(FILE, OntopiaSnapshotBuilder.gitBlob(ttl.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    var baseline = temp.resolve("default");
    var exact = temp.resolve("exact");
    for (var output : List.of(baseline, exact)) {
      String[] args = output.equals(baseline) ? new String[]{"in", "out"}
          : new String[]{"in", "out", OPTION + Files.size(file)};
      int limit = OntopiaSnapshotBuilder.maxTurtleBytes(args);
      var build = OntopiaSnapshotBuilder.build(blobs, path -> OntopiaSnapshotBuilder.checkoutBytes(checkout, path, limit),
          "a".repeat(40), "2026-10-21T16:58:07+02:00");
      OntopiaSnapshotBuilder.write(build, output);
    }
    for (String name : List.of(OntopiaSnapshot.MANIFEST, OntopiaSnapshot.ARTIFACT)) {
      assertEquals(-1L, Files.mismatch(baseline.resolve(name), exact.resolve(name)));
    }
  }
}

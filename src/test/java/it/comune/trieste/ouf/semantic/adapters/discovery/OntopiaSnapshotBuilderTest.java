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

  @Test void mergesLabelsAcrossDeclarationsIncludingUntypedAnnotations() throws IOException {
    String term = "<" + OntopiaSnapshot.ONTO + "Test/title> ";
    String type = "a <http://www.w3.org/2002/07/owl#DatatypeProperty> .";
    String label = "<http://www.w3.org/2000/01/rdf-schema#label> ";
    String latest = "Ontologie/Test/latest/model.ttl";
    var files = Map.of(latest, term + type,
        FILE, term + type + "\n" + term + label + "\"Titolo\"@it .",
        "Ontologie/Test/notes.ttl", term + label + "\"Title\"@en, \"Titolo\"@it, \"Nome\"@it .");
    var blobs = new java.util.HashMap<String, String>();
    files.forEach((path, ttl) -> blobs.put(path, OntopiaSnapshotBuilder.gitBlob(
        ttl.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
    var build = OntopiaSnapshotBuilder.build(blobs,
        path -> files.get(path).getBytes(java.nio.charset.StandardCharsets.UTF_8),
        "a".repeat(40), "2026-10-21T16:58:07+02:00");
    assertEquals(1, build.definitions().size());
    var definition = build.definitions().getFirst();
    assertEquals(latest, definition.sourceFile());
    assertEquals(Map.of("it", List.of("Nome", "Titolo"), "en", List.of("Title")), definition.labels());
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

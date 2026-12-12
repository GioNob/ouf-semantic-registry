package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

/** Exercise the production snapshot builder and manifest verification even for synthetic releases. */
public final class RowModelMirror {
  private RowModelMirror() {}

  public static OntopiaMirrorProperties settings(Path directory) throws IOException {
    return new OntopiaMirrorProperties(true, directory, OntopiaMirrorProviderTest.manifestPin(directory),
        null, java.util.List.of(OntopiaSnapshot.ONTO, OntopiaSnapshot.CV), 10);
  }

  public static OntopiaMirrorProvider load(Path directory, String turtle) throws IOException {
    byte[] bytes = turtle.getBytes(StandardCharsets.UTF_8);
    var build = OntopiaSnapshotBuilder.build(
        Map.of("Ontologie/Fixture/v1.0/model.ttl", OntopiaSnapshotBuilder.gitBlob(bytes)),
        ignored -> bytes, "a".repeat(40), "2026-12-12T00:00:00Z");
    OntopiaSnapshotBuilder.write(build, directory);
    return OntopiaMirrorProviderTest.provider(directory, OntopiaMirrorProviderTest.manifestPin(directory),
        OntopiaSnapshot.ONTO, OntopiaSnapshot.CV);
  }
}

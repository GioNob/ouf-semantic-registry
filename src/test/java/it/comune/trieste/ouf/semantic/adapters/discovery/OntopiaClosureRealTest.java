package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.junit.jupiter.api.Assertions.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaClosure.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

class OntopiaClosureRealTest {
  // A verified local source bundle is sufficient even without Git metadata.
  private static void buildBundle(Path output, Path checkout, Path manifestPath) throws Exception {
    byte[] bytes = Files.readAllBytes(manifestPath);
    assertEquals("0ff580fdb787d5bebc1876df2c4ee313fdfe82e23f173b3b708b399e8b71a624", OntopiaSnapshot.sha256(bytes));
    var manifest = OntopiaSnapshot.JSON.readValue(bytes, OntopiaSnapshot.Manifest.class);
    OntopiaSnapshotBuilder.ReadSource source = path -> {
      byte[] raw;
      try (var in = Files.newInputStream(checkout.resolve(path))) {
        raw = in.readNBytes(134217729);
      }
      assertTrue(raw.length <= 134217728);
      var expected = manifest.files().get(path);
      if (!expected.equals(OntopiaSnapshot.sha256(raw))) {
        var utf8 = java.nio.charset.StandardCharsets.UTF_8;
        raw = new String(raw, utf8).replace("\r\n", "\n").getBytes(utf8);
      }
      assertEquals(expected, OntopiaSnapshot.sha256(raw));
      return raw;
    };
    var blobs = new TreeMap<String,String>();
    for (String path : manifest.files().keySet()) blobs.put(path, OntopiaSnapshotBuilder.gitBlob(source.read(path)));
    OntopiaSnapshotBuilder.write(OntopiaSnapshotBuilder.build(blobs, source, manifest.commit(), manifest.date()), output);
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "ONTOPIA_CHECKOUT", matches = ".+")
  void pinnedCheckout(@TempDir Path temp) throws Exception {
    var dir = temp.resolve("release");
    long start = System.nanoTime();
    String checkout = System.getenv("ONTOPIA_CHECKOUT");
    String manifest = System.getenv("ONTOPIA_BASELINE_MANIFEST");
    if (manifest == null) OntopiaSnapshotBuilder.main(new String[]{checkout, dir.toString()});
    else buildBundle(dir, Path.of(checkout), Path.of(manifest));
    long built = System.nanoTime();
    var snapshot = OntopiaSnapshot.read(dir, OntopiaMirrorProviderTest.manifestPin(dir));
    long loaded = System.nanoTime();
    var ids = new HashSet<String>();
    var intervals = new HashSet<String>();
    var values = new HashSet<String>();
    var types = new HashSet<String>();
    var dates = new HashSet<String>();
    OntopiaClosure.forEach(dir, snapshot, n -> {
      var subject = n.content().id().subject();
      for (var f : n.content().facts()) {
        switch (f.role()) {
          case IDENTIFIER -> ids.add(f.target());
          case INTERVAL -> intervals.add(f.target());
          case VALUE -> values.add(subject);
          case DECLARATION -> types.add(subject);
          case START, END -> dates.add(subject);
          default -> {}
        }
      }
    });
    var runtime = Runtime.getRuntime();
    System.out.printf("buildMs=%d readMs=%d resourcesBytes=%d closureBytes=%d heapUsedBytes=%d ids=%d values=%d types=%d intervals=%d dates=%d artifact=%s%n",
        (built-start)/1000000, (loaded-built)/1000000, Files.size(dir.resolve("resources.json")),
        Files.size(dir.resolve(FILE)), runtime.totalMemory()-runtime.freeMemory(), ids.size(), values.size(),
        types.size(), intervals.size(), dates.size(), snapshot.manifest().artifactSha256());
    assertEquals("696a5b505bb03ae7518e5586350ba0f5713359a8", snapshot.manifest().commit());
    assertEquals(39024, ids.size());
    assertEquals(6870, intervals.size());
    assertTrue(values.containsAll(ids));
    assertTrue(types.containsAll(ids));
    assertTrue(dates.containsAll(intervals));
    assertEquals("898c2775a84b79ebbb0503fa72c8a2260e734efd25d5546e9e41379fa3bc17ad", snapshot.manifest().artifactSha256());
  }
}

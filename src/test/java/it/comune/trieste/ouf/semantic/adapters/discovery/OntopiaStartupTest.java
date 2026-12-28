package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.junit.jupiter.api.Assertions.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshot.*;

import java.io.*;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

/** Run in a fresh JVM with -Dontopia.directory=... -Dontopia.pin=... and optionally -Dontopia.expected=... */
class OntopiaStartupTest {
  @Test
  @EnabledIfSystemProperty(named = "ontopia.stress", matches = "true")
  void repeatedMetadata(@TempDir Path dir) throws Exception {
    var definitions = new ArrayList<Definition>();
    String file = "Ontologie/test.ttl", digest = "a".repeat(64), owner = ONTO + "test";
    String metadata = "<" + owner + "> <http://www.w3.org/2002/07/owl#versionInfo> \"1\" .\n";
    for (int i = 0; i < 40000; i++) {
      String uri = owner + "/Item" + i;
      var kind = i % 20 == 0 ? Kind.CLASS : i % 20 == 1 ? Kind.PROPERTY : Kind.CONCEPT;
      String label = "Elemento " + i;
      String rdf = "<" + uri + "> <http://www.w3.org/2000/01/rdf-schema#label> \"" + label + "\"@it .\n"
          + "<" + uri + "> <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <" + owner + "/Type> .\n";
      definitions.add(new Definition(uri, kind, Map.of("it", List.of(label)), Map.of(), owner, file, digest,
          rdf, metadata));
    }
    byte[] bytes = JSON.writeValueAsBytes(definitions);
    Files.write(dir.resolve(ARTIFACT), bytes);
    var manifest = new Manifest(1, "b".repeat(40), "2026-10-21T16:58:07+02:00", sha256(bytes),
        Map.of(file, digest), counts(definitions), Map.of(), true);
    JSON.writeValue(dir.resolve(MANIFEST).toFile(), manifest);
    measure(dir, OntopiaMirrorProviderTest.manifestPin(dir),
        "d39616665e525ba0926b85fd0432998b965e1f60f36a620304281aae1c48ab8d");
  }

  @Test
  void repositoryIndex(@TempDir Path temp) throws Exception {
    var dir = temp.resolve("snapshot");
    repositorySnapshot(dir);
    // Recorded with the serial implementation on these LF-normalized sources.
    measure(dir, OntopiaMirrorProviderTest.manifestPin(dir),
        "9bdb967d398e41e4bb2f65a407b3033f5c4c22184d90e2d75c6c4d20ef2d9340");
  }

  private static void repositorySnapshot(Path dir) throws Exception {
    var files = new TreeMap<String, byte[]>();
    var blobs = new TreeMap<String, String>();
    for (String root : List.of("discovery/ontopia", "ontopia-mirror")) {
      try (var paths = Files.list(Path.of("src/test/resources", root))) {
        for (var file : paths.filter(p -> p.toString().endsWith(".ttl")).toList()) {
          String name = "Ontologie/fixture/latest/" + file.getFileName();
          byte[] bytes = Files.readString(file).replace("\r\n", "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
          files.put(name, bytes);
          blobs.put(name, OntopiaSnapshotBuilder.gitBlob(bytes));
        }
      }
    }
    var build = OntopiaSnapshotBuilder.build(blobs, files::get, "a".repeat(40), "2026-10-21T16:58:07+02:00");
    OntopiaSnapshotBuilder.write(build, dir);
  }

  @Test
  @EnabledIfSystemProperty(named = "ontopia.directory", matches = ".+")
  void pinnedIndex() throws Exception {
    var dir = Path.of(System.getProperty("ontopia.directory"));
    var pin = System.getProperty("ontopia.pin");
    measure(dir, pin, System.getProperty("ontopia.expected"));
  }

  private static void measure(Path dir, String pin, String expected) throws Exception {
    var memory = ManagementFactory.getMemoryMXBean();
    long start = System.nanoTime();
    var snapshot = OntopiaSnapshot.read(dir, pin);
    long verified = System.nanoTime();
    var sources = OntopiaHistoricalLabels.read(dir, snapshot);
    long labels = System.nanoTime();
    var index = new OntopiaIndex(snapshot, sources.labels());
    long end = System.nanoTime();
    if (Boolean.getBoolean("ontopia.measureHeap")) System.gc();
    System.out.printf("definitions=%d verifyMs=%d labelsMs=%d indexMs=%d totalMs=%d usedHeap=%d%n",
        snapshot.definitions().size(), (verified-start)/1000000, (labels-verified)/1000000,
        (end-labels)/1000000, (end-start)/1000000, memory.getHeapMemoryUsage().getUsed());
    String actual = fingerprint(index);
    System.out.println("fullIndexSha256=" + actual);
    if (expected != null) assertEquals(expected, actual);
  }

  // Hash all fields, preserving list order. Encode entries once and use their identity in postings.
  static String fingerprint(OntopiaIndex index) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest));
    for (var kind : OntopiaSnapshot.Kind.values()) {
      var corpus = index.corpus(kind.name());
      if (corpus != null) for (var entry : corpus.terms()) {
        for (var field : entry.getClass().getRecordComponents()) write(out, field.getAccessor().invoke(entry));
      }
    }
    for (String name : List.of("corpora", "subclasses", "classes", "valuesByRange", "iris", "sha256")) {
      var field = OntopiaIndex.class.getDeclaredField(name);
      field.setAccessible(true);
      write(out, field.get(index));
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void write(DataOutputStream out, Object value) throws Exception {
    if (value instanceof OntopiaIndex.Entry e) {
      write(out, e.uri());
      write(out, e.definition().type());
    } else if (value instanceof Map<?,?> map) {
      out.writeInt(map.size());
      for (var pair : new TreeMap<>(map).entrySet()) {
        write(out, pair.getKey());
        write(out, pair.getValue());
      }
    } else if (value instanceof Set<?> set) {
      var items = new ArrayList<byte[]>();
      for (var item : set) {
        var buffer = new ByteArrayOutputStream();
        write(new DataOutputStream(buffer), item);
        items.add(buffer.toByteArray());
      }
      items.sort(Arrays::compareUnsigned);
      out.writeInt(items.size());
      for (byte[] bytes : items) out.write(bytes);
    } else if (value instanceof List<?> list) {
      out.writeInt(list.size());
      for (var item : list) write(out, item);
    } else if (value instanceof Record record) {
      for (var field : record.getClass().getRecordComponents()) write(out, field.getAccessor().invoke(record));
    } else {
      byte[] bytes = OntopiaSnapshot.JSON.writeValueAsBytes(value);
      out.writeInt(bytes.length);
      out.write(bytes);
    }
  }
}

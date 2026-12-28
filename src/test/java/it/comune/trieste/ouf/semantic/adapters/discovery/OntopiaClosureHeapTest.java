package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaClosure.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OntopiaClosureHeapTest {
  @Test void readsMoreThanFourHeaps(@TempDir Path dir) throws Exception {
    var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-Xmx32m", "-cp", System.getProperty("java.class.path"), getClass().getName(), dir.toString())
        .redirectErrorStream(true).redirectOutput(dir.resolve("heap.log").toFile()).start();
    try {
      assertTrue(child.waitFor(120, TimeUnit.SECONDS));
      var log = Files.readString(dir.resolve("heap.log"));
      System.out.print(log);
      assertEquals(0, child.exitValue(), log);
    } finally {
      child.destroyForcibly();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Path.of(args[0]);
    var path = "VocabolariControllati/latest/test.ttl";
    var sources = Map.of(path, "a".repeat(64));
    var fact = new Fact(path, ONTO + "l0/identifier", Role.VALUE, null, "x".repeat(60000), null, null);
    var empty = new Extractor().finish(List.of());
    var hash = sha256Digest();
    try (var out = new DigestOutputStream(Files.newOutputStream(dir.resolve(FILE)), hash);
         var json = JSON.createGenerator(out)) {
      json.writeStartObject();
      json.writeNumberField("profileVersion", empty.profileVersion());
      json.writeStringField("profileSha256", empty.profileSha256());
      json.writeArrayFieldStart("nodes");
      for (int i = 1000; i < 3500; i++) {
        var content = new Content(new Id("latest", CV + i), sources, List.of(fact), List.of());
        json.writeObject(new Node(content, sha256(JSON.writeValueAsBytes(content))));
      }
      json.writeEndArray();
      json.writeEndObject();
    }
    long bytes = Files.size(dir.resolve(FILE));
    System.out.printf("closureBytes=%d maxHeap=%d%n", bytes, Runtime.getRuntime().maxMemory());
    assertTrue(bytes > 4 * Runtime.getRuntime().maxMemory());
    var artifact = Files.writeString(dir.resolve(ARTIFACT), "[]");
    var manifest = new Manifest(2, "b".repeat(40), "2026-01-01T00:00:00Z", sha256(Files.readAllBytes(artifact)),
        sources, counts(List.of()), Map.of(), true, HexFormat.of().formatHex(hash.digest()));
    byte[] encoded = JSON.writeValueAsBytes(manifest);
    Files.write(dir.resolve(MANIFEST), encoded);
    var verified = OntopiaSnapshot.read(dir, sha256(encoded));
    assertEquals(2500, verified.closure().nodeCount());
    assertEquals(2500, verified.closure().factCount());
    assertEquals(0, verified.closure().issueCount());
    var delivered = new java.util.concurrent.atomic.AtomicInteger();
    OntopiaClosure.stage(dir,verified,ignored -> delivered.incrementAndGet());
    assertEquals(verified.closure().nodeCount(),delivered.get());
    var matches = new ArrayList<Id>();
    var last = new Id("latest", CV + 3499);
    OntopiaClosure.forEach(dir, verified, Set.of(last), node -> matches.add(node.content().id()));
    assertEquals(List.of(last), matches);
  }
}

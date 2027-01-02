package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaClosure.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OntopiaValuesV2HeapTest {
  private static final int MEMBERS = 35_700;

  @Test void linkedMunicipalFactsFitInBoundedHeap(@TempDir Path dir) throws Exception {
    var child = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
        "-Xmx256m","-cp",System.getProperty("java.class.path"),getClass().getName(),dir.toString())
        .redirectErrorStream(true).redirectOutput(dir.resolve("heap.log").toFile()).start();
    try {
      assertTrue(child.waitFor(180,TimeUnit.SECONDS));
      assertEquals(0,child.exitValue(),() -> {
        try { return Files.readString(dir.resolve("heap.log")); }
        catch (java.io.IOException unavailable) { return "HEAP_TEST_FAILED"; }
      });
    } finally { child.destroyForcibly(); }
  }

  public static void main(String[] args) throws Exception {
    assertTrue(Runtime.getRuntime().maxMemory() <= 256L<<20);
    Path dir = Path.of(args[0]);
    String file = "VocabolariControllati/latest/test.ttl";
    var sources = Map.of(file,"a".repeat(64));
    var profile = new Extractor().finish(List.of());
    var digest = sha256Digest();
    try (var out = new DigestOutputStream(Files.newOutputStream(dir.resolve(FILE)),digest);
         var json = JSON.createGenerator(out)) {
      json.writeStartObject();
      json.writeNumberField("profileVersion",profile.profileVersion());
      json.writeStringField("profileSha256",profile.profileSha256());
      json.writeArrayFieldStart("nodes");
      for (int i=100000;i<100000+MEMBERS;i++) {
        String iri = CV+"municipality/"+i;
        for (String part : List.of("","/id","/period")) {
          var facts = switch (part) {
            case "/id" -> List.of(
                new Fact(file,ONTO+"CLV/identifierType",Role.DECLARATION,null,"code",null,null),
                new Fact(file,ONTO+"l0/identifier",Role.VALUE,null,String.valueOf(i),null,null));
            case "/period" -> List.of(
                new Fact(file,ONTO+"TI/startTime",Role.START,null,"2000-01-01",null,null),
                new Fact(file,ONTO+"TI/endTime",Role.END,null,"2020-01-01",null,null));
            default -> List.of(
                new Fact(file,ONTO+"CLV/hasIdentifier",Role.IDENTIFIER,iri+"/id",null,null,null),
                new Fact(file,ONTO+"CLV/hasSOValidity",Role.INTERVAL,iri+"/period",null,null,null));
          };
          var content = new Content(new Id("latest",iri+part),sources,facts,List.of());
          json.writeObject(new Node(content,sha256(JSON.writeValueAsBytes(content))));
        }
      }
      json.writeEndArray();
      json.writeEndObject();
    }
    var artifact = Files.writeString(dir.resolve(ARTIFACT),"[]");
    var manifest = new Manifest(2,"b".repeat(40),"2026-01-01T00:00:00Z",sha256(Files.readAllBytes(artifact)),
        sources,counts(List.of()),Map.of(),true,HexFormat.of().formatHex(digest.digest()));
    byte[] encoded = JSON.writeValueAsBytes(manifest);
    Files.write(dir.resolve(MANIFEST),encoded);
    var mirror = new OntopiaMirrorProvider(new OntopiaMirrorProperties(true,dir,sha256(encoded),null,List.of(ONTO,CV),10));
    assertEquals(6L*MEMBERS,mirror.snapshot().closure().factCount());
    var checkpoint = new AtomicInteger();
    OntopiaValuesV2.read(mirror,null).checkpoint(bytes -> {
      try { Files.write(dir.resolve("chunk"+checkpoint.getAndIncrement()),bytes); }
      catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    });
    Iterable<byte[]> chunks = () -> java.util.stream.IntStream.range(0,checkpoint.get()).mapToObj(i -> {
      try { return Files.readAllBytes(dir.resolve("chunk"+i)); }
      catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }).iterator();
    var rows = new AtomicInteger();
    OntopiaValuesV2.restore(mirror,null,chunks).checkpoint(bytes -> {
      try { rows.addAndGet(JSON.readTree(bytes).size()); }
      catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    });
    assertEquals(3*MEMBERS,rows.get());
  }
}

package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.junit.jupiter.api.Assertions.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaClosure.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshot.*;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OntopiaClosureTest {
  @TempDir Path temp;
  static final String TTL = """
      @prefix s: <http://www.w3.org/2004/02/skos/core#> .
      @prefix a: <https://w3id.org/italia/onto/CLV/> .
      @prefix l: <https://w3id.org/italia/onto/l0/> .
      @prefix ti: <https://w3id.org/italia/onto/TI/> .
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      @prefix cv: <https://w3id.org/italia/controlled-vocabulary/test/> .
      a: a owl:Ontology .
      a:Alpha a owl:Class ; rdfs:label "Prova"@it .
      a:beta a owl:DatatypeProperty ; rdfs:domain a:Alpha ; rdfs:range rdfs:Literal ; rdfs:label "Prova"@it .
      cv:c a s:Concept ; a:hasIdentifier cv:i .
      cv:i l:identifier "0017" ; a:identifierType "tipo"@it .
      cv:c a:hasSOValidity cv:time ; owl:sameAs <https://example.invalid/ref> ; s:altLabel "Mot"@fr .
      cv:time ti:startTime "2020-02-29"^^<http://www.w3.org/2001/XMLSchema#date> .
      """;

  @Test void preservesLinkedValues() throws Exception {
    var dir = temp.resolve("new");
    RowModelMirror.load(dir, TTL);
    assertTrue(Files.exists(dir.resolve("closure.json")));
    assertTrue(Files.readString(dir.resolve("closure.json")).contains("0017"));
    var snapshot = read(dir, OntopiaMirrorProviderTest.manifestPin(dir));
    var closure = snapshot.closure();
    // Frozen v1 extraction profile. Existing pinned copies are verified before
    // any generated index can be rebuilt, including after a JAR replacement.
    assertEquals("295ba926b14374d8e73bbb8c4e466d2fb01efed78567bf98f45ce87cdb9ad545",closure.profileSha256());
    assertTrue(closure.linkedDefinitionsPreserved());
    assertEquals(3, closure.nodeCount());
    assertEquals(snapshot.manifest().closureSha256(), closure.closureSha256());
    var nodes = new ArrayList<Node>();
    OntopiaClosure.forEach(dir, snapshot, nodes::add);
    assertEquals(closure.nodeCount(), nodes.size());
    var facts = nodes.stream().flatMap(n -> n.content().facts().stream()).toList();
    assertTrue(facts.stream().anyMatch(f -> f.role() == Role.VALUE && "0017".equals(f.lexical())));
    assertTrue(facts.stream().anyMatch(f -> f.role() == Role.DECLARATION && f.language().equals("it")));
    assertTrue(facts.stream().anyMatch(f -> f.role() == Role.START && f.datatype().endsWith("#date")));
    assertTrue(facts.stream().anyMatch(f -> f.role() == Role.LABEL && f.language().equals("fr")));
    assertTrue(facts.stream().anyMatch(f -> f.role() == Role.REFERENCE && f.target().endsWith("/ref")));
    for (var node : nodes) {
      var c = node.content();
      assertEquals(sha256(JSON.writeValueAsBytes(c)), node.sha256());
      assertFalse(c.sources().isEmpty());
      c.sources().forEach((path, hash) -> assertEquals(snapshot.manifest().files().get(path), hash));
    }
    var wanted = nodes.getFirst().content().id();
    var filtered = new ArrayList<Node>();
    OntopiaClosure.forEach(dir, snapshot, Set.of(wanted), filtered::add);
    assertEquals(List.of(nodes.getFirst()), filtered);
    filtered.clear();
    OntopiaClosure.forEach(dir, snapshot, Set.of(new Id("other", wanted.subject())), filtered::add);
    assertTrue(filtered.isEmpty());
    var second = temp.resolve("second");
    RowModelMirror.load(second, TTL);
    assertEquals(-1, Files.mismatch(dir.resolve(FILE), second.resolve(FILE)));
    Files.writeString(dir.resolve(FILE), " ", StandardOpenOption.APPEND);
    assertThrows(java.io.IOException.class, () -> OntopiaClosure.forEach(dir, snapshot, Set.of(wanted), filtered::add));
    assertTrue(filtered.isEmpty());
    assertThrows(java.io.IOException.class, () -> verifyFiles(dir, snapshot));
    assertThrows(java.io.IOException.class, () -> read(dir, snapshot.manifestSha256()));
  }

  @Test void rejectsModifiedNodeEvenWhenOuterHashesAreRecomputed() throws Exception {
    var dir = temp.resolve("tampered");
    RowModelMirror.load(dir, TTL);
    var file = dir.resolve(FILE);
    Files.writeString(file, Files.readString(file).replace("0017", "0018"));
    var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(Files.readAllBytes(dir.resolve(MANIFEST)));
    manifest.put("closureSha256", sha256(Files.readAllBytes(file)));
    Files.write(dir.resolve(MANIFEST), JSON.writeValueAsBytes(manifest));
    var pin = OntopiaMirrorProviderTest.manifestPin(dir);
    assertEquals("Invalid closure node", assertThrows(java.io.IOException.class, () -> read(dir, pin)).getMessage());
  }

  @Test void boundedAndLocalAcrossFiles() throws Exception {
    var dir = temp.resolve("split");
    RowModelMirror.load(dir, Map.of(
        "VocabolariControllati/latest/root.ttl", TTL + """
            cv:c a:hasIdentifier cv:gone, cv:split, cv:huge, cv:wide, cv:n1, [ l:identifier "blank" ] .
            cv:i a:hasIdentifier cv:c .
            cv:time ti:endTime "2021-02-29" .
            cv:n1 a:hasIdentifier cv:n2 . cv:n2 a:hasIdentifier cv:n3 .
            cv:n3 a:hasIdentifier cv:n4 . cv:n4 a:hasIdentifier cv:n5 .
            cv:n5 l:identifier "too deep" .
            """ + "cv:huge l:identifier \"" + "a".repeat(65536) + "\" .\n"
            + java.util.stream.IntStream.range(0,129).mapToObj(i -> "cv:wide l:identifier \"" + i + "\" .\n")
                .collect(java.util.stream.Collectors.joining()),
        "VocabolariControllati/latest/other.ttl",
        "<" + CV + "test/split> <" + ONTO + "l0/identifier> \"ok\" .",
        "VocabolariControllati/v1/old.ttl",
        "<" + CV + "test/gone> <" + ONTO + "l0/identifier> \"old\" ."));
    var nodes = new ArrayList<Node>();
    OntopiaClosure.forEach(dir, read(dir, OntopiaMirrorProviderTest.manifestPin(dir)), nodes::add);
    var causes = nodes.stream().flatMap(n -> n.content().issues().stream()).map(Issue::cause).toList();
    assertTrue(causes.containsAll(List.of(Cause.UNDEFINED, Cause.CYCLE, Cause.MALFORMED, Cause.MISSING_TYPE,
        Cause.FACT_LIMIT, Cause.DEPTH_LIMIT, Cause.BYTE_LIMIT)), causes.toString());
    var facts = nodes.stream().flatMap(n -> n.content().facts().stream()).toList();
    assertTrue(facts.stream().anyMatch(f -> "ok".equals(f.lexical()) && f.sourceFile().endsWith("other.ttl")));
    assertTrue(facts.stream().anyMatch(f -> "blank".equals(f.lexical())));
    assertFalse(facts.stream().anyMatch(f -> "old".equals(f.lexical()) || "too deep".equals(f.lexical())));
  }

  @Test void previousSnapshotGivesSameSearchAndPublication() throws Exception {
    var dir = temp.resolve("current");
    var current = RowModelMirror.load(dir, TTL);
    var old = Files.createDirectory(temp.resolve("previous"));
    Files.copy(dir.resolve(ARTIFACT), old.resolve(ARTIFACT));
    var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(Files.readAllBytes(dir.resolve(MANIFEST)));
    manifest.put("formatVersion", 1).remove("closureSha256");
    Files.write(old.resolve(MANIFEST), JSON.writeValueAsBytes(manifest));
    var pin = OntopiaMirrorProviderTest.manifestPin(old);
    assertFalse(read(old, pin).closure().linkedDefinitionsPreserved());
    var previous = OntopiaMirrorProviderTest.provider(old, pin, ONTO, CV);
    // The provenance must bind the actual manifest. Compare every other byte.
    var currentPin = OntopiaMirrorProviderTest.manifestPin(dir);
    var comparison = new org.assertj.core.api.recursive.comparison.RecursiveComparisonConfiguration();
    comparison.registerEqualsForType((byte[] now, byte[] before) ->
        new String(now, java.nio.charset.StandardCharsets.UTF_8).replace(currentPin, pin)
            .equals(new String(before, java.nio.charset.StandardCharsets.UTF_8)), byte[].class);
    for (String kind : List.of("CLASS", "PROPERTY")) {
      var query = new Query(kind, "Prova", List.of("it"));
      assertFalse(previous.search(query).isEmpty());
      org.assertj.core.api.Assertions.assertThat(current.search(query)).usingRecursiveComparison(comparison).isEqualTo(previous.search(query));
    }
    var plan = OntopiaRelease.prepare(current);
    assertEquals(2, plan.size());
    org.assertj.core.api.Assertions.assertThat(plan).usingRecursiveComparison(comparison).isEqualTo(OntopiaRelease.prepare(previous));
  }
}

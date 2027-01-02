package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class ItalianMirrorTest {
  @TempDir static Path temp;
  private static OntopiaMirrorProvider mirror;

  @BeforeAll static void load() throws Exception {
    byte[] turtle = """
        @prefix : <https://w3id.org/italia/onto/Fixture/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :Boat a owl:Class ; rdfs:label "Barca"@it .
        :Book a owl:Class ; rdfs:label "Libro"@it .
        :a a owl:DatatypeProperty ; rdfs:domain :Boat ; rdfs:label "Peso"@it .
        :b a owl:DatatypeProperty ; rdfs:domain :Book ; rdfs:label "Peso"@it .
        :c a owl:DatatypeProperty ; rdfs:label "CAP"@it .
        :d a owl:DatatypeProperty ; rdfs:label "LFT"@it ; rdfs:comment "Lunghezza fuori tutto"@it .
        :e a owl:DatatypeProperty ; rdfs:label "ISBN"@it ; rdfs:comment "Codice internazionale del libro"@it .
        :Shelf a owl:Class ; rdfs:label "Scaffale"@it .
        :holds a owl:ObjectProperty ; rdfs:domain :Shelf ; rdfs:range :Book .
        :f a owl:DatatypeProperty ; rdfs:label "T"@it ; rdfs:comment 'Prima edizione, anche detta "tiratura iniziale".'@it .
        :annoStampa a owl:DatatypeProperty .
        """.getBytes(UTF_8);
    var build = OntopiaSnapshotBuilder.build(Map.of("Ontologie/Fixture/latest/test.ttl",
        OntopiaSnapshotBuilder.gitBlob(turtle)), ignored -> turtle, "a".repeat(40), "2026-12-08T00:00:00Z");
    var dir = temp.resolve("release");
    OntopiaSnapshotBuilder.write(build, dir);
    mirror = provider(dir);
  }

  private static OntopiaMirrorProvider provider(Path dir) throws Exception {
    return OntopiaMirrorProviderTest.provider(dir, OntopiaMirrorProviderTest.manifestPin(dir),
        OntopiaSnapshot.ONTO, OntopiaSnapshot.CV);
  }

  private static Query query(String intent) {
    return new Query("PROPERTY", intent, List.of("it", "en"));
  }

  @Test void separatesKnownSubjectsAndUsesTheirDomains() {
    for (var pair : Map.of("peso della barca", "/a", "peso libro", "/b").entrySet()) {
      var hit = mirror.search(query(pair.getKey())).getFirst();
      assertThat(hit.canonicalUri()).endsWith(pair.getValue());
      assertThat(hit.reasons()).anyMatch(reason -> reason.contains("SUBJECT"));
    }
    assertThat(mirror.search(query("peso fantascientifico"))).isEmpty();
  }

  @Test void followsOnlyProvenLinksFromTheRow() {
    var context = new it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context("Scaffale", List.of());
    var deadline = java.time.Instant.now().plusSeconds(30);
    var hits = mirror.search(new Query("PROPERTY", "peso libro", List.of("it"), deadline, context));
    assertThat(hits).singleElement().satisfies(hit -> {
      assertThat(hit.canonicalUri()).endsWith("/b");
      assertThat(hit.reasons()).anyMatch(reason -> reason.contains("ONE_RANGE_STEP") && reason.contains("/Book"));
    });
    assertThat(mirror.search(new Query("PROPERTY", "peso barca", List.of("it"), deadline, context))).isEmpty();
  }

  @Test void equivalentForms() {
    assertThat(mirror.search(query("codice postale")).getFirst().canonicalUri()).endsWith("/c");
    assertThat(mirror.search(query("anno stampa")).getFirst().canonicalUri()).endsWith("/annoStampa");
  }

  @Test void descriptiveComments() {
    assertThat(mirror.search(query("lunghezza fuori tutto")).getFirst().canonicalUri()).endsWith("/d");
    assertThat(mirror.search(query("codice internazionale libro")).getFirst().canonicalUri()).endsWith("/e");
    assertThat(mirror.search(query("tiratura iniziale")).getFirst().canonicalUri()).endsWith("/f");
    assertThat(mirror.search(query("internazionale"))).isEmpty();
  }

  @Test void distinguishesAbstentions() {
    var absent = mirror.searchWithExclusions(query("xilofono")).diagnostics();
    var weak = mirror.searchWithExclusions(query("peso fantascientifico")).diagnostics();
    assertThat(weak.explanation()).contains("sotto soglia").isNotEqualTo(absent.explanation());
  }

  @Test @EnabledIfSystemProperty(named = "mirror.dir", matches = ".+")
  void measureItalianLabels() throws Exception {
    var source = provider(Path.of(System.getProperty("mirror.dir")));
    var intents = new TreeSet<>(List.of("codice postale", "nome città"));
    for (var entry : source.tableIndex().corpus("PROPERTY").terms())
      intents.addAll(entry.definition().labels().getOrDefault("it", List.of()));
    var rows = new ArrayList<String>();
    for (var intent : intents) {
      var hits = source.search(query(intent)).stream().limit(3).map(hit -> hit.canonicalUri()).toList();
      rows.add(intent.replaceAll("\\s+", " ") + "\t" + String.join("\t", hits));
    }
    Files.write(Path.of("target", "top3.tsv"), rows, UTF_8);
    if (System.getProperty("mirror.baseline") != null) {
      var before = Files.readAllLines(Path.of(System.getProperty("mirror.baseline")), UTF_8);
      assertThat(rows).hasSameSizeAs(before);
      for (int i = 0; i < rows.size(); i++)
        assertThat(rows.get(i).split("\t")).startsWith(before.get(i).split("\t"));
    }
  }
}

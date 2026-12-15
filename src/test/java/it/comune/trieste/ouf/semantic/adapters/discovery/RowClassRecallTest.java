package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class RowClassRecallTest {
  private static RowClassesRequest request(String... names) {
    var columns = new ArrayList<Column>();
    for (String name : names) columns.add(new Column(columns.size(), name, DataType.STRING, 2L));
    return new RowClassesRequest("a".repeat(64), new Profile(UUID.randomUUID().toString(), 1, "table:0",
        "b".repeat(64), "c".repeat(64)), "d".repeat(64), new ProfileSummary(2L, columns), List.of());
  }

  @Test void contiguousLabelsInAnyLanguageAreWeakerThanEquality(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), """
        @prefix : <https://w3id.org/italia/onto/Fixture/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :A a owl:Class ; rdfs:label "Modulo"@it, "Blue box"@en, "Boîte" .
        :B a owl:Class ; rdfs:label "Other"@en .
        """));
    for (String name : List.of("id_moduli", "idBlueBoxes", "id_boîte", "modulo_flag")) {
      var input = request(name, "Other");
      var result = table.rowClasses(input);
      assertThat(result.candidates()).extracting(RowClass::classRef)
          .containsExactly(OntopiaSnapshot.ONTO + "Fixture/B", OntopiaSnapshot.ONTO + "Fixture/A");
      assertThat(result.candidates().getLast().evidence()).extracting(Evidence::code)
          .containsExactly("COLUMN_CLASS_LABEL_CONTAINED");
      assertThat(result.recommendedRef()).isNull();
      assertThat(table.historicalRowClasses(input).candidates()).hasSize(1);
    }
    assertThat(table.rowClasses(request("id_modulometro", "blue_middle_box_suffix")).candidates()).isEmpty();
    assertThat(table.rowClasses(request("elenco_moduli")).candidates().getFirst().evidence())
        .extracting(Evidence::code).containsExactly("COLUMN_CLASS_LABEL_CONTAINED");
    assertThat(table.rowClasses(request("Modulo")).candidates().getFirst().evidence())
        .extracting(Evidence::code).containsExactly("COLUMN_CLASS_LABEL");
  }

  @Test void sharedAttributesCannotElectTheirMostFrequentDomain(@TempDir Path temp) throws Exception {
    var ttl = new StringBuilder("""
        @prefix : <https://w3id.org/italia/onto/Fixture/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :Target a owl:Class ; rdfs:label "Modulo"@it .
        """);
    for (int i = 0; i < 7; i++) {
      ttl.append(":D%d a owl:Class .\n".formatted(i));
      for (int j = 0; j < 4; j++) {
        if (i > 0 && j == i % 4) continue;
        ttl.append(":p%d_%d a owl:DatatypeProperty ; rdfs:domain :D%d ; rdfs:label \"attr%d\" .\n"
            .formatted(i, j, i, j));
      }
    }
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), ttl.toString()));
    var attributes = table.rowClasses(request("attr0", "attr1", "attr2", "attr3"));
    assertThat(attributes.candidates().getFirst().classRef()).isEqualTo(OntopiaSnapshot.ONTO + "Fixture/D0");
    assertThat(attributes.recommendedRef()).isNull();
    var result = table.rowClasses(request("attr0", "attr1", "attr2", "attr3", "id_modulo"));
    assertThat(result.recommendedRef()).isNull();
    assertThat(result.candidates()).extracting(RowClass::classRef).contains(OntopiaSnapshot.ONTO + "Fixture/Target");
  }

  /** Reproducible sample from an external verified release. One class per ontology, no curated IRIs. */
  @Test @EnabledIfSystemProperty(named = "recall.mirror", matches = ".+")
  void measureMirror() throws Exception {
    var mirror = new OntopiaMirrorProvider(RowModelMirror.settings(Path.of(System.getProperty("recall.mirror"))));
    var table = new TableOntology(mirror);
    var index = mirror.tableIndex();
    var breadth = new TreeMap<String, Set<String>>();
    for (var entry : index.corpus("PROPERTY").terms()) {
      if (!mirror.admits(entry.uri()) || entry.domains().size() != 1 || entry.unsupportedDomain()) continue;
      for (var label : entry.term().labels()) if (!label.tokens().isEmpty())
        breadth.computeIfAbsent(label.text(), ignored -> new HashSet<>()).addAll(entry.domains());
    }
    var noise = breadth.keySet().stream().sorted(Comparator.<String>comparingInt(s -> breadth.get(s).size())
        .reversed().thenComparing(Comparator.naturalOrder())).limit(5).toList();
    var sample = new TreeMap<String, OntopiaIndex.Entry>();
    for (var entry : index.corpus("CLASS").terms().stream().sorted(Comparator.comparing(OntopiaIndex.Entry::uri)).toList())
      if (mirror.admits(entry.uri()) && entry.definition().ontology() != null && label(entry).isPresent())
        sample.putIfAbsent(entry.definition().ontology(), entry);
    int found = 0, right = 0, wrong = 0;
    for (var target : sample.values()) {
      var names = new ArrayList<>(noise);
      names.addFirst("id_" + label(target).orElseThrow());
      var result = table.rowClasses(request(names.toArray(String[]::new)));
      if (result.candidates().stream().anyMatch(c -> c.classRef().equals(target.uri()))) found++;
      if (target.uri().equals(result.recommendedRef())) right++;
      else if (result.recommendedRef() != null) wrong++;
    }
    System.out.printf("mirror=%s noise=%s total=%d found=%d right=%d wrong=%d%n",
        mirror.tableRelease(), noise, sample.size(), found, right, wrong);
    assertThat(sample.size()).isGreaterThanOrEqualTo(20);
    assertThat(found).isEqualTo(sample.size());
  }

  private static Optional<String> label(OntopiaIndex.Entry entry) {
    return entry.term().labels().stream().map(DiscoveryLexicalRanking.Label::text)
        .filter(s -> s.length() >= 4 && s.length() <= 80 && !ItalianDiscoveryText.tokens(s).isEmpty()).sorted().findFirst();
  }
}

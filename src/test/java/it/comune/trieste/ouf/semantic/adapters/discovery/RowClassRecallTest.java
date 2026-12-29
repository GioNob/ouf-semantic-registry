package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

class RowClassRecallTest {
  private static final String PREFIX = """
      @prefix : <https://w3id.org/italia/onto/Fixture/> .
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      """;
  private static final String BASE = OntopiaSnapshot.ONTO + "Fixture/";

  private static RowClassesRequest withHint(String hint, String... columns) {
    var input = request(columns);
    return new RowClassesRequest(input.analysisId(), input.profile(), input.catalogHash(),
        input.profileSummary(), List.of(hint));
  }

  @Test void aDefinitionMatchHasRoomAheadOfAFullShortlistFromHeadings(@TempDir Path temp) throws Exception {
    var mirror = RowModelMirror.load(temp.resolve("mirror"), PREFIX + """
        :A a owl:Class ; rdfs:label "Punto di interesse"@it ;
            rdfs:comment "Luogo destinato alla rivendita di giornali e periodici."@it .
        :B a owl:Class ; rdfs:label "Indirizzo"@it .
        :C a owl:Class ; rdfs:label "Provincia"@it .
        :D a owl:Class ; rdfs:label "Comune"@it .
        :E a owl:Class ; rdfs:label "Geometria"@it .
        :F a owl:Class ; rdfs:label "Identificatore"@it .
        """);
    var table = new TableOntology(mirror);
    String[] headings = {"indirizzo", "provincia", "comune", "geometria", "identificatore"};
    for (String hint : List.of("rivendita di giornali", "rivendita di giornali, punto di interesse")) {
      var request = withHint(hint, headings);
      var reduced = new RowClassesRequest(request.analysisId(),request.profile(),request.catalogHash(),
          new ProfileSummary(null,request.profileSummary().columns().stream()
              .map(c -> new Column(c.ordinal(),c.name(),c.dataType(),null)).toList()),request.hints());
      var projected = table.rowClasses(reduced);
      assertThat(projected.candidates()).extracting(RowClass::classRef)
          .containsExactlyElementsOf(table.rowClasses(request).candidates().stream().map(RowClass::classRef).toList());
      assertThat(projected.toString()).doesNotContain("nonNullCount");
      for (var result : List.of(table.rowClasses(request), table.historicalRowClasses(request))) {
        assertThat(result.candidates()).hasSize(5);
        assertThat(result.candidates().getFirst().classRef()).isEqualTo(BASE + "A");
        assertThat(result.candidates().getFirst().evidence()).extracting(Evidence::code)
            .contains("HINT_CLASS_DEFINITION");
        assertThat(result.recommendedRef()).isNull();
      }
    }
    assertThat(table.rowClasses(request(headings)).candidates()).extracting(RowClass::classRef)
        .doesNotContain(BASE + "A");
    var hits = mirror.searchWithNamespaceFilter(new it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query(
        "CLASS", "rivendita di giornali", List.of("it"))).fetched().candidates();
    assertThat(hits).extracting(it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate::canonicalUri)
        .containsExactly(BASE + "A");
  }

  @Test void exactLabelWinsAtTheThresholdInMirrorAndHistoricalSearch(@TempDir Path temp) throws Exception {
    var directory = temp.resolve("mirror");
    RowModelMirror.load(directory, PREFIX + """
        :A a owl:Class ; rdfs:comment "Rivendita di giornali"@it .
        :B a owl:Class ; rdfs:label "Rivendita di giornali"@it .
        """);
    var mirror = new OntopiaMirrorProvider(new OntopiaMirrorProperties(true, directory,
        RowModelMirror.settings(directory).manifestSha256(), null, List.of(BASE), 1,
        new DiscoveryLexicalRanking.Settings(.90, .90, .10, 0, 0, 0, 0)));
    var hits = mirror.search(new it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query(
        "CLASS", "rivendita di giornali", List.of("it")));
    assertThat(hits).extracting(it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate::canonicalUri)
        .containsExactly(BASE + "B");
    var table = new TableOntology(mirror);
    assertThat(table.historicalRowClasses(withHint("rivendita di giornali", "altro"))
        .candidates().getFirst().classRef()).isEqualTo(BASE + "B");
  }

  @Test void aliasesHintsAndPropertiesCannotPromoteInflections(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), PREFIX + """
        :A a owl:Class ; rdfs:label "City"@en .
        :B a owl:Class ; rdfs:label "Comune"@it .
        :C a owl:Class ; rdfs:label "Coordinata"@it .
        :D a owl:Class ; rdfs:label "Archivio"@it .
        :p a owl:DatatypeProperty ; rdfs:domain :D ; rdfs:label "Coordinata"@it .
        :E a owl:Class ; rdfs:label "Scuola"@it .
        :F a owl:Class ; rdfs:label "Indirizzo completo"@it .
        :G a owl:Class ; rdfs:label "Biblioteca"@it .
        :q a owl:DatatypeProperty ; rdfs:domain :G ; rdfs:label "Libro"@it .
        :r a owl:DatatypeProperty ; rdfs:domain :G ; rdfs:label "Scaffale"@it .
        """));
    var soft = new org.assertj.core.api.SoftAssertions();
    for (var input : List.of(request("city", "cities"), withHint("coordinate", "coordinata"),
        request("archivio", "coordinate")))
      soft.assertThat(table.rowClasses(input).recommendedRef()).as(input.toString()).isNull();
    for (var pair : Map.of("schools", "E", "indirizzi", "F", "libro scaffale", "G", "libri scaffali", "G").entrySet()) {
      var original=request(pair.getKey().split(" "));
      var result = table.rowClasses(original);
      var projected = new ProfileSummary(null,original.profileSummary().columns().stream()
          .map(c->new Column(c.ordinal(),c.name(),c.dataType(),null)).toList());
      var reduced=table.rowClasses(new RowClassesRequest(original.analysisId(),original.profile(),original.catalogHash(),
          projected,original.hints()));
      soft.assertThat(reduced.candidates()).as(pair.getKey()).extracting(RowClass::classRef)
          .containsExactlyElementsOf(result.candidates().stream().map(RowClass::classRef).toList());
      soft.assertThat(reduced.recommendedRef()).isEqualTo(result.recommendedRef());
      soft.assertThat(result.candidates()).as(pair.getKey()).extracting(RowClass::classRef)
          .containsExactly(BASE + pair.getValue());
      soft.assertThat(result.recommendedRef()).isNull();
    }
    soft.assertAll();
  }

  @Test void onlyExactPropertiesAffectSpecificityAndTies(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), PREFIX + """
        :A a owl:Class .
        :B a owl:Class ; rdfs:label "Comune"@it .
        :p a owl:DatatypeProperty ; rdfs:domain :A ; rdfs:label "Libri"@it .
        :q a owl:DatatypeProperty ; rdfs:domain :B ; rdfs:label "Libro"@it .
        :r a owl:DatatypeProperty ; rdfs:domain :A ; rdfs:label "Peso"@it, "Colore"@it, "Dimensione"@it .
        :s a owl:DatatypeProperty ; rdfs:domain :B ; rdfs:label "Peso"@it, "Colore"@it, "Dimensione"@it .
        :t a owl:DatatypeProperty ; rdfs:domain :A ; rdfs:label "Scaffale"@it .
        :u a owl:DatatypeProperty ; rdfs:domain :A ; rdfs:label "Prezzo"@it ;
            rdfs:range <http://www.w3.org/2001/XMLSchema#decimal> .
        """));
    for (String name : List.of("prezzo", "prezzi")) {
      var incompatible = table.rowClasses(request(name));
      assertThat(incompatible.candidates()).extracting(RowClass::classRef).containsExactly(BASE + "A");
      assertThat(incompatible.recommendedRef()).isNull();
    }
    // Only A has an exact owner for libri. Counting the weak owner would erase its specificity.
    assertThat(table.rowClasses(request("peso", "colore", "libri")).recommendedRef()).isEqualTo(BASE + "A");
    for (String extra : List.of("scaffali", "cities")) {
      var result = table.rowClasses(request("peso", "colore", "dimensione", extra));
      assertThat(result.recommendedRef()).as(extra).isNull();
    }
  }

  @Test void aliasOnTheMirrorSideAlsoCarriesItsStrength(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), PREFIX + """
        :A a owl:Class ; rdfs:label "Cities"@en, "Ancora"@it .
        :B a owl:Class ; rdfs:label "Scaffale di archivio"@it .
        """));
    assertThat(table.rowClasses(request("ancora", "cities")).recommendedRef()).isEqualTo(BASE + "A");
    for (var input : List.of(request("ancora", "comune"), withHint("comune", "ancora")))
      assertThat(table.rowClasses(input).recommendedRef()).isNull();
    for (String header : List.of("archivio_scaffale", "archivio_scaffali", "scaffale_colonna_archivio")) {
      var input = request(header);
      assertThat(table.historicalRowClasses(input).candidates()).extracting(RowClass::classRef).contains(BASE + "B");
      assertThat(table.rowClasses(input).candidates()).as(header).extracting(RowClass::classRef).contains(BASE + "B");
    }
  }

  private enum Route { LABEL, LOCAL, HINT, PROPERTY, PROPERTY_LOCAL }

  @Test void onlyOriginalTokensCanRecommend(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), PREFIX + """
        :X a owl:Class ; rdfs:label "Provincia di residenza"@it .
        :Invio a owl:Class ; rdfs:label "Spedizione"@it .
        :Y a owl:Class ; rdfs:label "Invio"@it .
        :Z a owl:Class ; rdfs:label "IT"@en .
        """));
    var soft = new org.assertj.core.api.SoftAssertions();
    for (String weak : List.of("province_di_residenza", "provincia_residenza", "residenza_provincia")) {
      var result = table.rowClasses(request("estraneo", weak, "id_" + weak));
      soft.assertThat(result.candidates()).extracting(RowClass::classRef).containsExactly(BASE + "X");
      soft.assertThat(result.recommendedRef()).as(weak).isNull();
    }
    for (var input : List.of(request("invii"), withHint("invii", "estraneo")))
      soft.assertThat(table.rowClasses(input).candidates()).extracting(RowClass::classRef)
          .containsExactlyInAnyOrder(BASE + "Invio", BASE + "Y");
    soft.assertThat(table.rowClasses(request("id_it")).candidates()).extracting(RowClass::classRef)
        .containsExactly(BASE + "Z");
    soft.assertThat(table.rowClasses(request("IT", "id_it")).recommendedRef()).isEqualTo(BASE + "Z");
    soft.assertThat(table.rowClasses(request("PROVÍNCIA-di-residenza", "id_provincia_di_residenza"))
        .recommendedRef()).isEqualTo(BASE + "X");
    soft.assertAll();
  }

  @Test void newAliasesCannotDisplaceModulo(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), PREFIX + """
        :Z a owl:Class ; rdfs:label "Modulo"@it .
        :A a owl:Class ; rdfs:label "Comune"@it .
        :B a owl:Class ; rdfs:label "Scuola"@it .
        :C a owl:Class ; rdfs:label "Indirizzo completo"@it .
        :D a owl:Class ; rdfs:label "Nome"@it .
        :E a owl:Class ; rdfs:label "Anno"@it .
        """));
    var input = request("moduli", "id_city", "id_school", "id_address", "id_name", "id_year");
    assertThat(table.historicalRowClasses(input).candidates()).extracting(RowClass::classRef)
        .containsExactly(BASE + "Z");
    assertThat(table.rowClasses(input).candidates()).hasSize(5).extracting(RowClass::classRef).contains(BASE + "Z");
  }

  @Test void historicalShortlistSurvivesMoreThanFiveCompetitors(@TempDir Path temp) throws Exception {
    for (int count = 1; count <= 8; count++) {
      var ttl = new StringBuilder(PREFIX);
      for (int i = 0; i < count; i++) ttl.append(":Z%d a owl:Class ; rdfs:label \"Modulo\"@it .\n".formatted(i));
      var columns = new ArrayList<>(List.of("moduli", "id_nuovo0", "altro_nuovo0", "nuovo0_flag"));
      for (int i = 0; i < 7; i++) {
        ttl.append(":A%d a owl:Class ; rdfs:label \"Nuovo%d\"@it .\n".formatted(i, i));
        columns.add("campo_nuovo" + i + "_esterno");
      }
      var table = new TableOntology(RowModelMirror.load(temp.resolve("m" + count), ttl.toString()));
      for (var order : List.of(columns, columns.reversed())) {
        var input = request(order.toArray(String[]::new));
        var previous = table.historicalRowClasses(input).candidates().stream().map(RowClass::classRef).toList();
        assertThat(previous).hasSize(Math.min(count, 5));
        var result = table.rowClasses(input);
        assertThat(result.candidates()).hasSize(5).extracting(RowClass::classRef)
            .doesNotHaveDuplicates().containsAll(previous);
        assertThat(result.recommendedRef()).isEqualTo(count < 5 ? BASE + "A0" : null);
      }
    }
  }

  // Headings often name attributes of a place, which also have classes. They can
  // fill the list, so the class that the person names needs a place of its own.
  @Test void namedClassAlwaysHasAPlace(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), PREFIX + """
        :Address a owl:Class ; rdfs:label "Indirizzo"@it .
        :AddressNumber a owl:Class ; rdfs:label "Numero civico"@it .
        :City a owl:Class ; rdfs:label "Comune"@it .
        :PostCode a owl:Class ; rdfs:label "CAP"@it .
        :Latitude a owl:Class ; rdfs:label "Latitudine"@it .
        :Longitude a owl:Class ; rdfs:label "Longitudine"@it .
        :PointOfInterest a owl:Class ; rdfs:label "Punto di Interesse"@it, "Point of Interest"@en .
        :SchoolBuilding a owl:Class ; rdfs:label "Edificio scolastico"@it .
        :MonumentalTree a owl:Class ; rdfs:label "Albero monumentale"@it .
        :Pharmacy a owl:Class ; rdfs:label "Farmacia"@it .
        :DrugStore a owl:Class ; rdfs:label "Farmacia"@it .
        """));
    var place = List.of("indirizzo", "numero_civico", "cap", "comune", "latitudine", "longitudine");
    var tables = Map.of(
        "PointOfInterest", List.of("codice_punto", "nome_ufficiale", "nome_alternativo", "descrizione", "altitudine",
            "data_apertura", "sito_web", "note", "rilievo_a", "rilievo_b", "sigla_interna", "operatore_rilievo"),
        "SchoolBuilding", List.of("codice_meccanografico", "denominazione", "alunni"),
        "MonumentalTree", List.of("specie", "altezza", "circonferenza"),
        "Pharmacy", List.of("titolare", "turno"));
    var names = Map.of("PointOfInterest", List.of("Punto di Interesse", "point of interest", "PointOfInterest"),
        "SchoolBuilding", List.of("edificio scolastico", "SchoolBuilding"),
        "MonumentalTree", List.of("ALBERO MONUMENTALE", "MonumentalTree"), "Pharmacy", List.of("Farmacia", "Pharmacy"));
    var soft = new org.assertj.core.api.SoftAssertions();
    tables.forEach((local, own) -> {
      var columns = new ArrayList<>(own);
      columns.addAll(place);
      var headings = columns.toArray(String[]::new);
      var plain = table.rowClasses(request(headings));
      soft.assertThat(plain.candidates()).as(local).hasSize(5).extracting(RowClass::classRef).doesNotContain(BASE + local);
      var hints = new ArrayList<>(names.get(local));
      hints.addAll(List.of(BASE + local, " <" + BASE + local + "> ", "La classe è " + BASE + local + "."));
      for (String hint : hints) {
        var result = table.rowClasses(withHint(hint, headings));
        // MCP offers the first three.
        soft.assertThat(result.candidates()).as(hint).hasSize(5);
        soft.assertThat(result.candidates().subList(0, 3)).as(hint).extracting(RowClass::classRef).contains(BASE + local);
        soft.assertThat(result.recommendedRef()).as(hint).isNotEqualTo(BASE + local);
      }
    });
    var columns = place.toArray(String[]::new);
    soft.assertThat(table.rowClasses(withHint("Farmacia", columns)).candidates().subList(0, 2)).extracting(RowClass::classRef)
        .containsExactlyInAnyOrder(BASE + "Pharmacy", BASE + "DrugStore");
    soft.assertThat(table.rowClasses(withHint(BASE + "DrugStore", columns)).candidates()).extracting(RowClass::classRef)
        .contains(BASE + "DrugStore").doesNotContain(BASE + "Pharmacy");
    // Words that only contain a name, or an unknown IRI, change nothing.
    for (String hint : List.of("una farmacia del centro", BASE + "Unknown"))
      soft.assertThat(table.rowClasses(withHint(hint, columns)).candidates()).as(hint).extracting(RowClass::classRef)
          .containsExactlyElementsOf(table.rowClasses(request(columns)).candidates().stream().map(RowClass::classRef).toList());
    soft.assertAll();
  }

  // Each route has a literal control, weak variants and an independent competitor.
  @Test void generatedRecallAndRemovalLaw(@TempDir Path temp) throws Exception {
    record Form(String label, String alternative, String inflected) {}
    var forms = List.of(new Form("Biblioteca", "biblioteca", "biblioteche"),
        new Form("Comune", "city", "cities"), new Form("Scuola", "school", "schools"),
        new Form("Indirizzo completo", "indirizzo", "indirizzi"),
        new Form("Coordinata", "coordinata", "coordinate"),
        new Form("Provincia di residenza", "provincia_residenza", "province_di_residenza"));
    int fixture = 0;
    for (var form : forms) for (var route : Route.values()) for (boolean compound : List.of(false, true)) {
      String label = form.label() + (compound ? " di Zona" : "");
      String local = label.replace(" ", "_");
      String target = route == Route.LOCAL ? local : "Target";
      String term = switch (route) {
        case LABEL, HINT -> ":%s rdfs:label \"%s\"@it .".formatted(target, label);
        case LOCAL -> "";
        case PROPERTY -> ":p a owl:DatatypeProperty ; rdfs:domain :Target ; rdfs:label \"%s\"@it .".formatted(label);
        case PROPERTY_LOCAL -> ":%s a owl:DatatypeProperty ; rdfs:domain :Target .".formatted(local);
      };
      var table = new TableOntology(RowModelMirror.load(temp.resolve("m" + fixture++), PREFIX
          + ":Other a owl:Class ; rdfs:label \"Rivale\"@it .\n"
          + ":%s a owl:Class ; rdfs:label \"Ancora\"@it .\n".formatted(target) + term));
      for (String tail : compound ? List.of("_di_zona", "_zona") : List.of(""))
        for (String pattern : List.of("%s", "id_%s_esterno")) {
          String exact = pattern.formatted(local.toLowerCase(Locale.ROOT));
          var variants = new LinkedHashSet<>(List.of(exact, pattern.formatted(form.alternative() + tail),
              pattern.formatted(form.inflected() + tail)));
          for (String name : variants) {
            var input = route == Route.HINT ? withHint(name, "estraneo") : request(name);
            var result = table.rowClasses(input);
            assertThat(result.candidates()).as("%s %s", route, name).extracting(RowClass::classRef)
                .containsAll(table.historicalRowClasses(input).candidates().stream().map(RowClass::classRef).toList())
                .containsExactly(BASE + target);
            assertThat(result.recommendedRef()).isNull();
          }
          var control = route == Route.HINT ? withHint(exact, "ancora") : request("ancora", exact);
          assertThat(table.rowClasses(control).recommendedRef()).as("exact %s %s", route, exact)
              .isEqualTo(BASE + target);
          variants.remove(exact);
          var contexts = List.of(List.of("estraneo"), List.of("ancora"), List.of("ancora", "id_ancora"),
              List.of("rivale", "id_rivale"), List.of("ancora", "rivale"));
          for (String weak : variants) for (var retained : contexts) {
            var columns = new ArrayList<>(retained);
            var without = table.rowClasses(request(columns.toArray(String[]::new)));
            columns.add(weak);
            columns.add("altro_" + weak);
            columns.add(weak + "_finale");
            var replaced = route == Route.HINT ? withHint(weak, retained.toArray(String[]::new))
                : request(columns.toArray(String[]::new));
            assertThat(table.rowClasses(replaced).recommendedRef()).as("%s %s %s", route, weak, retained)
                .isEqualTo(without.recommendedRef());
          }
        }
    }
  }

  static RowClassesRequest request(String... names) {
    return request(2L, names);
  }

  private static RowClassesRequest request(long firstCount, String... names) {
    var columns = new ArrayList<Column>();
    for (String name : names)
      columns.add(new Column(columns.size(), name, DataType.STRING, columns.isEmpty() ? firstCount : 2L));
    return new RowClassesRequest("a".repeat(64), new Profile(UUID.randomUUID().toString(), 1, "table:0",
        "b".repeat(64), "c".repeat(64)), "d".repeat(64), new ProfileSummary(2L, columns), List.of());
  }

  @Test void emptyColumnsStillNameClassesButContributeNoPropertySignal(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), """
        @prefix : <https://w3id.org/italia/onto/Fixture/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :A a owl:Class ; rdfs:label "Modulo"@it .
        :B a owl:Class .
        :p a owl:DatatypeProperty ; rdfs:domain :B ; rdfs:label "id_modulo"@it .
        """));
    var input = request(0, "id_modulo", "unrelated");
    assertThat(table.historicalRowClasses(input).candidates()).isEmpty();
    assertThat(table.rowClasses(request(1, "id_modulo", "unrelated")).candidates()).hasSize(2);
    assertThat(table.rowClasses(input).candidates()).singleElement().satisfies(c -> {
      assertThat(c.classRef()).endsWith("/A");
      assertThat(c.evidence()).extracting(Evidence::code).containsExactly("COLUMN_CLASS_LABEL_CONTAINED");
    });
  }

  @Test void italianNumberIsBidirectionalAndLanguageSpecific(@TempDir Path temp) throws Exception {
    record Pair(String singular, String plural, String invalid) {}
    var cases = List.of(
        new Pair("biblioteca", "biblioteche", "bibliotece"), new Pair("diga", "dighe", "dige"),
        new Pair("parco", "parchi", "parche"), new Pair("medico", "medici", "medice"),
        new Pair("lago", "laghi", "laghe"), new Pair("biologo", "biologi", "biologe"),
        new Pair("ufficio", "uffici", "ufficii"), new Pair("viaggio", "viaggi", "viaggii"),
        new Pair("orario", "orari", "orarii"), new Pair("porto", "porti", "porte"),
        new Pair("valvola", "valvole", "valvoli"), new Pair("motore", "motori", "motorii"),
        new Pair("città", "città", "citte"), new Pair("caffè", "caffè", "caffi"),
        new Pair("sport", "sport", "sports"), new Pair("codice", "codici", "codica"));
    var ttl = new StringBuilder("""
        @prefix : <https://w3id.org/italia/onto/Fixture/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :Other a owl:Class ; rdfs:label "biblioteca"@en .
        """);
    int i = 0;
    for (var pair : cases) {
      ttl.append(":S%d a owl:Class ; rdfs:label \"%s\"@it .\n".formatted(i, pair.singular()));
      ttl.append(":P%d a owl:Class ; rdfs:label \"%s\"@it .\n".formatted(i, pair.plural()));
      i++;
    }
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), ttl.toString()));
    var soft = new org.assertj.core.api.SoftAssertions();
    String base = OntopiaSnapshot.ONTO + "Fixture/";
    assertThat(table.rowClasses(request("id_biblioteca")).candidates()).extracting(RowClass::classRef)
        .contains(base + "Other");
    soft.assertThat(table.rowClasses(request("biblioteche")).candidates()).extracting(RowClass::classRef)
        .doesNotContain(base + "Other");
    i = 0;
    for (var pair : cases) {
      for (String word : List.of(pair.singular(), pair.plural())) {
        var matches = table.rowClasses(request("id_" + word)).candidates().stream().map(RowClass::classRef).toList();
        soft.assertThat(matches).as(word).contains(base + "S" + i, base + "P" + i);
        if (word.equals("biblioteche")) soft.assertThat(matches).doesNotContain(base + "Other");
      }
      // Some misspellings share a historical stem. Only those may retain the singular.
      for (String invalid : List.of("id_" + pair.invalid(), pair.invalid(), "elenco_" + pair.invalid())) {
        var input = request(invalid);
        String singular = base + "S" + i;
        var result = table.rowClasses(input);
        soft.assertThat(result.candidates().stream().anyMatch(c -> c.classRef().equals(singular))).as(invalid)
            .isEqualTo(table.historicalRowClasses(input).candidates().stream().anyMatch(c -> c.classRef().equals(singular)));
        soft.assertThat(result.recommendedRef()).as(invalid).isNull();
      }
      i++;
    }
    soft.assertAll();
  }

  @Test void grammaticalOmissionsPreserveTheContentWords(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), """
        @prefix : <https://w3id.org/italia/onto/Fixture/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :A a owl:Class ; rdfs:label "Tipo di misura"@it .
        :B a owl:Class ; rdfs:label "Frequenza di aggiornamento"@it .
        :C a owl:Class ; rdfs:label "Ruolo nel tempo"@it .
        :D a owl:Class ; rdfs:label "Giorno della settimana"@it .
        :E a owl:Class ; rdfs:label "Biblioteca del comune"@it .
        """));
    var soft = new org.assertj.core.api.SoftAssertions();
    Map.of("tipo_misura", "A", "frequenza_aggiornamento", "B", "ruolo_tempo", "C",
        "giorno_settimana", "D", "biblioteca_comune", "E").forEach((name, id) -> {
      var result = table.rowClasses(request(name));
      soft.assertThat(result.candidates()).as(name).extracting(RowClass::classRef)
          .containsExactly(OntopiaSnapshot.ONTO + "Fixture/" + id);
    });
    var input = request("bibliotece_comune");
    soft.assertThat(table.historicalRowClasses(input).candidates()).extracting(RowClass::classRef).containsExactly(BASE + "E");
    soft.assertThat(table.rowClasses(input).candidates()).extracting(RowClass::classRef).containsExactly(BASE + "E");
    soft.assertThat(table.rowClasses(request("bibliotece_comune", "biblioteca_comune")).recommendedRef()).isNull();
    soft.assertThat(table.rowClasses(request("id_bibliotece_comune")).candidates()).isEmpty();
    soft.assertAll();
  }

  @Test void inflectionsOnlyProposeEvenWhenRepeatedOrMixedWithLiteralEvidence(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), """
        @prefix : <https://w3id.org/italia/onto/Fixture/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :A a owl:Class ; rdfs:label "Radio"@it .
        :B a owl:Class ; rdfs:label "Blue box"@en .
        :C a owl:Class ; rdfs:label "Moduli"@it .
        :D a owl:Class ; rdfs:label "Tipo di misura"@it .
        :E a owl:Class ; rdfs:label "Serie"@it .
        :F a owl:Class ; rdfs:label "Specie"@it .
        """));
    var soft = new org.assertj.core.api.SoftAssertions();
    for (var names : List.of(List.of("campioni_radi", "eventi_radi", "segnali_radi"),
        List.of("radi"), List.of("blue_boxes", "id_blue_boxes"), List.of("modulo", "id_modulo"),
        List.of("tipi_di_misura", "id_tipi_di_misura"), List.of("tipi_misura"),
        List.of("serii", "id_serii"), List.of("specii", "id_specii"))) {
      var result = table.rowClasses(request(names.toArray(String[]::new)));
      soft.assertThat(result.recommendedRef()).as(names.toString()).isNull();
      soft.assertThat(result.candidates()).as(names.toString()).singleElement().satisfies(c ->
          assertThat(c.evidence()).extracting(Evidence::code)
              .containsExactlyElementsOf(Collections.nCopies(names.size(), "COLUMN_CLASS_LABEL_CONTAINED")));
    }
    soft.assertThat(table.rowClasses(request("radio", "id_radi")).recommendedRef()).isNull();
    var input = request("moduli");
    var hinted = new RowClassesRequest(input.analysisId(), input.profile(), input.catalogHash(),
        input.profileSummary(), List.of("modulo"));
    soft.assertThat(table.rowClasses(hinted).recommendedRef()).as("inflected hint").isNull();
    soft.assertThat(table.rowClasses(request("radio", "id_radio", "id_modulo")).recommendedRef())
        .isEqualTo(OntopiaSnapshot.ONTO + "Fixture/A");
    soft.assertAll();
  }

  @Test void matchingByStemCannotRestoreARecommendation(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), """
        @prefix : <https://w3id.org/italia/onto/Fixture/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        :Modulo a owl:Class ; rdfs:label "Scheda"@it .
        :p a owl:DatatypeProperty ; rdfs:domain :Modulo ; rdfs:label "Archivio"@it .
        :q a owl:DatatypeProperty ; rdfs:domain :Modulo ; rdfs:label "Registro"@it .
        """));
    var soft = new org.assertj.core.api.SoftAssertions();
    for (String word : List.of("moduli", "registri"))
      soft.assertThat(table.rowClasses(request("scheda", word)).recommendedRef()).as(word).isNull();
    for (String word : List.of("modulo", "registro"))
      soft.assertThat(table.rowClasses(request("scheda", word)).recommendedRef()).as(word)
          .isEqualTo(OntopiaSnapshot.ONTO + "Fixture/Modulo");
    soft.assertAll();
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
    System.out.println("mirror=" + mirror.tableRelease());
    measure(table, sample.values(), noise, "original", e -> "id_" + label(e).orElseThrow());
    measure(table, sample.values(), noise, "plural", e -> "id_" + originalPlural(e));
    measure(table, sample.values(), noise, "plural-it", e -> "id_" + italianPlural(e.term().labels().stream()
        .filter(l -> l.language().equals("it")).map(DiscoveryLexicalRanking.Label::text).sorted().findFirst().orElseThrow()));
    measure(table, sample.values(), noise, "embedded", e -> "codice " + label(e).orElseThrow() + " di riferimento");
    measure(table, sample.values(), noise, "embedded-iri", e ->
        "codice " + ItalianDiscoveryText.localName(e.uri()) + " di riferimento");
    assertThat(sample.size()).isGreaterThanOrEqualTo(20);
  }

  private static void measure(TableOntology table, Collection<OntopiaIndex.Entry> sample, List<String> noise,
                              String variant, java.util.function.Function<OntopiaIndex.Entry, String> heading) {
    int found = 0, right = 0, wrong = 0;
    for (var target : sample) {
      var names = new ArrayList<>(noise);
      names.addFirst(heading.apply(target));
      var result = table.rowClasses(request(names.toArray(String[]::new)));
      boolean hit = result.candidates().stream().anyMatch(c -> c.classRef().equals(target.uri()));
      System.out.printf("%s %s [%s] hit=%b recommended=%s%n", variant, target.uri(), names.getFirst(), hit, result.recommendedRef());
      if (hit) found++;
      if (target.uri().equals(result.recommendedRef())) right++;
      else if (result.recommendedRef() != null) wrong++;
    }
    System.out.printf("%s noise=%s total=%d found=%d right=%d wrong=%d%n",
        variant, noise, sample.size(), found, right, wrong);
    assertThat(found).isEqualTo(sample.size());
  }

  // Keep the original label, including its language. Prefer Italian if tagged both ways.
  private static String originalPlural(OntopiaIndex.Entry entry) {
    String label = label(entry).orElseThrow();
    var languages = entry.term().labels().stream().filter(l -> l.text().equals(label))
        .map(DiscoveryLexicalRanking.Label::language).toList();
    if (languages.contains("it")) return italianPlural(label);
    assertThat(languages).contains("en");
    String[] words = label.toLowerCase(Locale.ENGLISH).split("\\s+");
    int head = words.length - 1;
    for (int i = 1; i < words.length; i++) {
      if (words[i].matches("of|for|in")) { head = i - 1; break; }
    }
    String word = words[head];
    words[head] = word.matches(".*[^aeiou]y") ? word.replaceFirst("y$", "ies")
        : word + (word.matches(".*(s|x|z|ch|sh)") ? "es" : "s");
    return String.join(" ", words);
  }

  // Independent of the matcher. Inflect the initial nominal group, preserving complements.
  private static String italianPlural(String label) {
    String[] words = label.toLowerCase(Locale.ITALIAN).split("\\s+");
    for (int i = 0; i < words.length; i++) {
      String word = words[i];
      if (word.matches("di|d'.*|del.*|in|nel.*|a|al.*|da|per|con|su|.*i")) break;
      if (word.endsWith("ca") || word.endsWith("ga")) words[i] = word.replaceFirst("a$", "he");
      else if (word.endsWith("io")) words[i] = word.substring(0, word.length() - 1);
      else if (word.endsWith("a")) words[i] = word.replaceFirst("a$", "e");
      else words[i] = word.replaceFirst("[oe]$", "i");
    }
    return String.join(" ", words);
  }

  private static Optional<String> label(OntopiaIndex.Entry entry) {
    return entry.term().labels().stream().map(DiscoveryLexicalRanking.Label::text)
        .filter(s -> s.length() >= 4 && s.length() <= 80 && !ItalianDiscoveryText.tokens(s).isEmpty()).sorted().findFirst();
  }

  @Test void namespaceAloneIsNotEvidenceForABooleanColumn(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), PREFIX + """
        @prefix s: <https://w3id.org/italia/onto/School/> .
        s:Plesso a owl:Class ; rdfs:label "Plesso"@it .
        :Plesso a owl:Class ; rdfs:label "Plesso"@it .
        """));
    var input = request("sede_legale");
    var summary = new ProfileSummary(2L, List.of(new Column(0, "sede_legale", DataType.BOOLEAN, 2L)));
    var query = new RowClassesRequest(input.analysisId(), input.profile(), input.catalogHash(), summary, List.of());
    assertThat(table.rowClasses(query).candidates()).isEmpty();
    assertThat(table.rowClasses(request("Plesso")).candidates()).hasSize(2);
  }
}

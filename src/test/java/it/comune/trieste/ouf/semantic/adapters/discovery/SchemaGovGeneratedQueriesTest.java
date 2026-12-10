package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProviderTest.THEATRE_INTENT;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class SchemaGovGeneratedQueriesTest {
  private static final Path FIXTURES = Path.of("src/test/resources/discovery/generated-queries");
  private static final String NS = "https://w3id.org/italia/onto/";
  private static final String SCHOOL = NS + "School/IstituzioneScolastica";
  private static final String CIS = "http://dati.beniculturali.it/cis/";
  private static final URI TEST_GRAPH = URI.create("https://example.test/graphs/test-ontopia");
  private static final URI GATEWAY = URI.create("https://gateway.invalid");
  private static final SchemaGovProperties.HLazy DEFAULTS = SchemaGovProperties.HLazy.DEFAULT;
  private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");
  private static final Duration TIMEOUT = Duration.ofSeconds(1);
  private static final BoundedGatewayClient.Response EMPTY_RESULTS = new BoundedGatewayClient.Response(
      "{\"results\":{\"bindings\":[]}}".getBytes(UTF_8), "application/sparql-results+json");
  private static final Pattern TERMS_AND_EXISTS = Pattern.compile(
      "\"(?:\\\\.|[^\"\\\\])*\"|<[^<>\\s]*>|#[^\\r\\n]*|(?<exists>(?i:\\bEXISTS)(?=(?:\\s|#[^\\r\\n]*)*\\{))",
      Pattern.DOTALL);

  @Test
  void fixturesMatchTheQueriesSentByTheProvider() throws IOException {
    var queries = generatedQueries();
    assertEquals(17, queries.size());
    try (var files = Files.list(FIXTURES)) {
      assertEquals(queries.keySet(), files.map(path -> path.getFileName().toString())
          .filter(name -> name.endsWith(".rq")).collect(Collectors.toSet()));
    }
    for (var entry : queries.entrySet()) {
      assertArrayEquals(Files.readAllBytes(FIXTURES.resolve(entry.getKey())), entry.getValue().getBytes(UTF_8),
          entry.getKey());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSchoolsIndexTest#columns")
  void schoolQueriesMatchTheRelayReference(OntopiaSchoolsIndexTest.Column column)
      throws IOException, NoSuchAlgorithmException {
    // Frozen from the #79 query forms and the school inputs. NUL separates consecutive UTF-8 statements.
    var reference = Files.readAllLines(FIXTURES.resolveSibling("schools-relay-sha256.tsv"), UTF_8).stream()
        .skip(1).map(row -> row.split("\t"))
        .collect(Collectors.toMap(cells -> cells[0], cells -> List.of(cells[1], cells[2])));
    assertEquals(32, reference.size());
    var query = query("PROPERTY", column.header(), List.of("it"),
        new Context(SCHOOL, column.samples(), column.description()));
    assertEquals(reference.get(column.header()), List.of(
        digest(capture(TEST_GRAPH, List.of(NS), false, query)),
        digest(capture(TEST_GRAPH, List.of(NS), true, query))), column.header());
  }

  private static String digest(List<String> queries) throws NoSuchAlgorithmException {
    byte[] bytes = String.join("\0", queries).getBytes(UTF_8);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  @Test
  void livePairwiseAddressKeepsThePredecessorQueryShape() throws IOException {
    var address = query("CLASS", "Address", List.of("en", "it"), Context.EMPTY);
    var queries = capture(DEFAULTS.graph(), List.of(NS), true, address);
    assertEquals(2, queries.size());
    for (int i = 0; i < queries.size(); i++) {
      String dialect = i == 0 ? "native" : "portable";
      String expected = Files.readString(FIXTURES.resolve("standalone-address-" + dialect + ".rq"), UTF_8)
          .replace(TEST_GRAPH.toString(), DEFAULTS.graph().toString())
          .replace("=\"en\",5,0)", "=\"en\",5,IF(LCASE(COALESCE(LANG(?label),\"\"))=\"it\",4,0))");
      assertEquals(expected, queries.get(i), dialect);
    }
    var withDescription = query("CLASS", "Address", List.of("en", "it"),
        new Context(null, List.of(), "Postal address"));
    assertEquals(queries, capture(DEFAULTS.graph(), List.of(NS), true, withDescription));
  }

  @Test
  void alsoChecksTheStandaloneQueryWithoutFullText() {
    for (var type : List.of("CLASS", "PROPERTY", "RELATIONSHIP", "CONCEPT", "VOCABULARY", "ONTOLOGY")) {
      for (var intent : List.of("of the", "Address", "the code of", THEATRE_INTENT, "EXISTS {")) {
        assertNoExists(SchemaGovProvider.query(query(type, intent, List.of("en"), Context.EMPTY)));
      }
    }
  }

  static void assertNoExists(String query) {
    // None of these templates needs an EXISTS graph pattern. Skip literals, IRIs and comments.
    var tokens = TERMS_AND_EXISTS.matcher(query);
    while (tokens.find()) {
      assertFalse(tokens.group("exists") != null, () -> "Unexpected EXISTS graph pattern in SPARQL:\n" + query);
    }
  }

  private static Map<String, String> generatedQueries() {
    var queries = new LinkedHashMap<String, String>();
    var address = capture(TEST_GRAPH, List.of(NS), true, query("CLASS", "Address", List.of("en"), Context.EMPTY));
    queries.put("standalone-address-native.rq", address.getFirst());
    queries.put("standalone-address-portable.rq", address.getLast());
    queries.put("standalone-denomination-native.rq", capture(TEST_GRAPH, List.of(NS), false,
        query("PROPERTY", "denominazione", List.of("it"), Context.EMPTY)).getFirst());
    queries.put("standalone-quoted-identifier.rq", capture(DEFAULTS.graph(), List.of(NS), false,
        query("CLASS", "\"x\\\")}", List.of(), Context.EMPTY)).getFirst());
    queries.put("standalone-stop-word.rq", capture(TEST_GRAPH, List.of(NS), false,
        query("CLASS", "di", List.of(), Context.EMPTY)).getFirst());
    queries.put("standalone-theatre-eight-words.rq", capture(DEFAULTS.graph(), List.of(NS), true,
        query("CLASS", THEATRE_INTENT, List.of("it"), Context.EMPTY)).getLast());

    var school = capture(TEST_GRAPH, List.of(NS), true, column("gestione", List.of("statale", "paritaria")));
    queries.put("profile-properties-school.rq", school.get(0));
    queries.put("profile-classes-school.rq", school.get(1));
    queries.put("text-property-portable.rq", school.getLast());
    var culture = capture(TEST_GRAPH, List.of(NS, CIS), false,
        query("CLASS", "teatro", List.of("it"), new Context(CIS + "Theatre", List.of())));
    queries.put("profile-properties-culture.rq", culture.get(0));
    queries.put("profile-classes-culture.rq", culture.get(1));
    queries.put("text-theatre-native.rq", culture.getLast());
    queries.put("text-class-resolution-native.rq", capture(TEST_GRAPH, List.of(NS), false,
        query("CLASS", "scuola / istituto scolastico (riga dell’anagrafe)", List.of("it"),
            new Context("Istituzione Scolastica", List.of()))).getFirst());
    queries.put("text-pec-portable.rq", capture(TEST_GRAPH, List.of(NS), true,
        column("pec", List.of())).getLast());

    queries.put("values-native.rq", capture(TEST_GRAPH, List.of(NS), false,
        column("ordine_scuola", List.of("primaria", "secondaria_primo_grado"))).get(2));
    queries.put("values-notation.rq", capture(TEST_GRAPH, List.of(NS), false,
        column("codice_istat_comune", List.of("032006"))).get(2));
    queries.put("values-portable.rq", capture(TEST_GRAPH, List.of(NS), true,
        column("ordine_scuola", List.of("Città", "secondaria_primo_grado", "città",
            "Testo \"citato\" con \\ slash"))).get(3));
    return queries;
  }

  private static Query query(String type, String intent, List<String> languages, Context context) {
    return new Query(type, intent, languages, NOW.plusSeconds(120), context);
  }

  private static Query column(String intent, List<String> values) {
    return query("PROPERTY", intent, List.of("it"), new Context(SCHOOL, values));
  }

  private static List<String> capture(URI graph, List<String> allowlist, boolean rejectNative, Query query) {
    var queries = new ArrayList<String>();
    var gateway = new BoundedGatewayClient(TIMEOUT) {
      @Override
      Response postForm(URI base, URI endpoint, String form, Duration timeout, int maxBytes,
                        Set<String> mediaTypes, DiscoveryTraffic traffic) {
        String sparql = URLDecoder.decode(form.substring("query=".length(), form.indexOf('&')), UTF_8);
        assertNoExists(sparql);
        queries.add(sparql);
        if (rejectNative && sparql.contains(" bif:contains ")) {
          throw new ProviderFailure("PROVIDER_HTTP_400");
        }
        return EMPTY_RESULTS;
      }

      @Override
      Response get(URI base, URI endpoint, Duration timeout, int maxBytes, Set<String> mediaTypes,
                   DiscoveryTraffic traffic, String resource) {
        throw new AssertionError("Empty SPARQL results must not cause RDF fetches");
      }
    };
    var settings = new SchemaGovProperties.HLazy(graph, DEFAULTS.profileTtl(), DEFAULTS.maxQueries(),
        DEFAULTS.metadataPrefixes(), DEFAULTS.acceptThreshold(), DEFAULTS.localThreshold(), DEFAULTS.scoring());
    var config = new SchemaGovProperties(true, GATEWAY, "/sparql", "/fetch", TIMEOUT, TIMEOUT,
        1024 * 1024, 10, 2, TIMEOUT, 3, Duration.ofSeconds(30), allowlist,
        SchemaGovProperties.DEFAULT_MAX_SEARCH_WORDS, SchemaGovProperties.DEFAULT_MIN_MATCHED_WORDS, settings);
    var provider = new SchemaGovProvider(config, gateway, new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC));
    provider.search(query);
    return queries;
  }
}

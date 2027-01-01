package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class LiveCatalogGeneratedQueriesTest {
  private static final Path FIXTURES = Path.of("src/test/resources/discovery/generated-queries");
  private static final String NS = "https://w3id.org/italia/onto/";
  private static final URI TEST_GRAPH = URI.create("https://example.test/graphs/test-ontopia");
  private static final URI GATEWAY = URI.create("https://gateway.invalid");
  private static final LiveCatalogProperties.HLazy DEFAULTS = CatalogFixture.DEFAULT;
  private static final Instant NOW = Instant.parse("2026-12-07T00:00:00Z");
  private static final Duration TIMEOUT = Duration.ofSeconds(1);
  private static final BoundedGatewayClient.Response EMPTY_RESULTS = new BoundedGatewayClient.Response(
      "{\"results\":{\"bindings\":[]}}".getBytes(UTF_8), "application/sparql-results+json");
  private static final Pattern TERMS_AND_EXISTS = Pattern.compile(
      "\"(?:\\\\.|[^\"\\\\])*\"|<[^<>\\s]*>|#[^\\r\\n]*|(?<exists>(?i:\\bEXISTS)(?=(?:\\s|#[^\\r\\n]*)*\\{))",
      Pattern.DOTALL);

  @Test
  void onlyAttestedNonRowTermsWithinTheCombinedBudgetReachTheWire(){
    var upper=List.of("a".repeat(24),"b".repeat(24));
    var tooLong=List.of("internazionalizzazione","responsabilizzazione","organizzazione");
    for(var context:List.of(
        new Context(null,List.of(),null,List.of("Müller"),List.of()),
        new Context(null,List.of("X MU\u0308LLER Y"),null,List.of("Muller"),List.of(),true),
        new Context(null,List.of("Müller"),null,List.of("Mu\u0308ller"),List.of(),true),
        new Context(null,List.of("müller"),null,List.of("nome"),List.of("Muller"),true),
        new Context(null,List.of("address"),null,List.of("indirizzo"),List.of(),true),
        new Context(null,List.of(),null,tooLong,List.of(),true),
        new Context(null,List.of(),null,List.of("a".repeat(24),"b".repeat(25)),List.of(),true),
        new Context(null,List.of(),null,List.of("nome"),upper,true),
        new Context(null,List.of(),null,List.of("nome"),tooLong,true))){
      assertEquals(List.of(),capture(TEST_GRAPH,List.of(NS),false,query("PROPERTY","test",List.of(),context)));
    }
    assertFalse(capture(TEST_GRAPH,List.of(NS),false,query("CLASS","test",List.of(),
        new Context(null,List.of(),null,upper,List.of(),true))).isEmpty());
  }

  @Test
  void noConstantIsEverASortKey(){ // Virtuoso 7 refuses it with SQ200.
    for(String term:List.of("latitudine","di")){
      var local=new Context(null,List.of(),null,List.of(term),List.of(),true);
      var forms=capture(TEST_GRAPH,List.of(NS),true,query("PROPERTY",term,List.of(),local));
      org.assertj.core.api.Assertions.assertThat(forms).isNotEmpty();
      for(String form:forms){
        String order=form.substring(form.lastIndexOf("ORDER BY"));
        var constants=Pattern.compile("BIND\\([0-9]+ AS (\\?\\w+)\\)").matcher(form);
        while(constants.find())org.assertj.core.api.Assertions.assertThat(order).doesNotContain(constants.group(1));
      }
    }
  }

  @Test
  void onlyDedicatedTermsReachEitherDialect() throws IOException {
    var local=new Context("internal-column-123",List.of("Rossi","032006"),"Testo privato",
        List.of("indirizzo","completo"),List.of(),true);
    var query=query("PROPERTY","anche questo resta locale",List.of("it"),local);
    var forms=capture(TEST_GRAPH,List.of(NS),true,query);
    assertEquals(2,forms.size());
    for(String form:forms){
      org.assertj.core.api.Assertions.assertThat(form).contains("indirizzo","completo","FROM <"+TEST_GRAPH+">")
          .doesNotContain("rossi","Rossi","032006","privato","intern","resta locale");
    }
    for(var context:List.of(Context.EMPTY,new Context(null,List.of("Rossi"),null,List.of("rossi"),List.of()),
        new Context(null,List.of(),"cognome",List.of("cognome"),List.of()))){
      assertEquals(List.of(),capture(TEST_GRAPH,List.of(NS),false,query("CLASS","Rossi",List.of(),context)));
    }
  }

  @Test
  void addressUsesScopedNativeAndPortableShapes() throws IOException {
    var address = query("CLASS", "Address", List.of("en", "it"), CatalogFixture.terms("Address"));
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
        new Context(null,List.of(),"Postal address",List.of("Address"),List.of(),true));
    assertEquals(queries, capture(DEFAULTS.graph(), List.of(NS), true, withDescription));
  }

  static void recordForm(String form){
    if(!Boolean.getBoolean("catalog.forms"))return;
    try{
      Files.writeString(Path.of("target","live-"+Integer.toHexString(form.hashCode())+".form"),form);
    }catch(IOException e){throw new AssertionError(e);}
  }

  static String scoped(String type,String text) {
    return capture(TEST_GRAPH,List.of(NS),true,CatalogFixture.query(type,text,List.of("it"))).getLast();
  }

  @Test void refusesIdentifiersAndFreeTextBeforeGeneration(){
    for(var text:List.of("abcd:123","interna-345","nome;id","una descrizione molto lunga","x","a".repeat(33)))
      org.assertj.core.api.Assertions.assertThatThrownBy(()->CatalogFixture.query("PROPERTY",text,List.of()))
          .isInstanceOf(IllegalArgumentException.class);
  }

  static void assertNoExists(String query) {
    // None of these templates needs an EXISTS graph pattern. Skip literals, IRIs and comments.
    var tokens = TERMS_AND_EXISTS.matcher(query);
    while (tokens.find()) {
      assertFalse(tokens.group("exists") != null, () -> "Unexpected EXISTS graph pattern in SPARQL:\n" + query);
    }
  }

  private static Query query(String type, String intent, List<String> languages, Context context) {
    return new Query(type, intent, languages, NOW.plusSeconds(120), context);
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
        recordForm(form);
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
    var settings = new LiveCatalogProperties.HLazy(graph, DEFAULTS.profileTtl(), DEFAULTS.maxQueries(),
        DEFAULTS.metadataPrefixes(), DEFAULTS.acceptThreshold(), DEFAULTS.localThreshold(), DEFAULTS.scoring());
    var config = CatalogFixture.config( GATEWAY, "/sparql", "/fetch", TIMEOUT, TIMEOUT,
        1024 * 1024, 10, allowlist, settings);
    var provider = new LiveCatalogProvider(config, gateway, new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC));
    provider.search(query);
    return queries;
  }
}

package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.Mockito.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogFetchFixture.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic.Route;
import java.net.URI;
import java.time.*;
import java.util.List;
import java.util.Map;
import org.apache.jena.query.QueryFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LiveCatalogProviderTest {
  @Test void residualProjectionDiscardsTheSignedOrigin() throws Exception {
    var json=new ObjectMapper();
    var fixture=json.readTree(getClass().getResourceAsStream("/discovery/external-v2.json"));
    var origin=json.treeToValue(((ObjectNode)fixture.get("receipt")).put("tenantId","tenant-a"),
        it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.MeaningOrigin.class);
    var context=new it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context(
        null,List.of(),null,List.of("colore"),List.of("oggetto"),true,origin);
    var external=MeaningTerms.external(new Query("PROPERTY","colore",List.of("it"),Instant.MAX,context),3);
    assertThat(external.context().origin()).isNull();
    assertThat(external.context().description()).isNull();
    assertThat(external.context().sampleValues()).isEmpty();
    assertThat(json.<com.fasterxml.jackson.databind.JsonNode>valueToTree(Map.of(
        "meaningTerms",List.of(external.intent()),"classTerms",List.of(external.context().rowClass()),
        "preferredLanguages",external.preferredLanguages()))).isEqualTo(fixture.get("projection"));
  }

  @Test void oversizedFormRejectsOnlyThisSearchBeforeDispatch(){
    var cfg=spy(CatalogFixture.config(URI.create("https://gateway.invalid"),"/search","/fetch",
        Duration.ofSeconds(1),Duration.ofSeconds(2),8192,1,List.of(TEST_NAMESPACE)));
    doReturn(10).when(cfg).maxRequestBytes();
    var gateway=mock(BoundedGatewayClient.class);
    var provider=new LiveCatalogProvider(cfg,gateway,new ObjectMapper(),Clock.systemUTC());
    assertThatThrownBy(()->provider.searchWithNamespaceFilter(property))
        .hasMessage("INTENT_INVALID");
    verify(gateway).expectCatalog(cfg.id(),cfg.authority());
    verifyNoMoreInteractions(gateway);
  }

  @Test void incidentRequiresTheFailedRouteOrAllConfiguredProbeRoutes(){
    var provider=new LiveCatalogFetchFixture(1).provider;
    assertThat(provider.requiredRoutes(Route.search)).containsExactly(Route.search);
    assertThat(provider.requiredRoutes(Route.fetch)).containsExactly(Route.fetch);
    assertThat(provider.requiredRoutes(null)).containsExactlyInAnyOrder(Route.search,Route.fetch);
    var cfg=CatalogFixture.config(URI.create("https://gateway.invalid"),"/search","/fetch",
        Duration.ofSeconds(1),Duration.ofSeconds(2),8192,1,
        List.of(TEST_NAMESPACE));
    var restricted=new LiveCatalogProvider(cfg,mock(BoundedGatewayClient.class),new ObjectMapper(),Clock.systemUTC());
    assertThat(restricted.requiredRoutes(null)).containsExactlyInAnyOrder(Route.search,Route.fetch);
  }

  @Test void onlySuccessfulOperationsCountEvenWhenTheLastGetIsDenied(){
    var completed=java.util.EnumSet.noneOf(Route.class);
    var traffic=new it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic(){
      public void succeeded(Route route){completed.add(route);}
    };
    new LiveCatalogFetchFixture(1).provider.searchWithNamespaceFilter(property,traffic);
    assertThat(completed).containsExactly(Route.search);
    completed.clear();
    var denied=new LiveCatalogFetchFixture(1,REMOTE_DENIAL);
    denied.reject(REMOTE_DENIAL,"PROVIDER_HTTP_404");
    denied.provider.searchWithNamespaceFilter(property,traffic);
    assertThat(completed).containsExactly(Route.search);
    var healthy=new LiveCatalogFetchFixture(1,VALID);
    healthy.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    healthy.provider.searchWithNamespaceFilter(property,traffic);
    assertThat(completed).containsExactly(Route.search,Route.fetch);
  }
  @Test void knownRouteProbesUseOneExchangeEach(){
    var rows=new ObjectMapper().createArrayNode();
    rows.addObject().putObject("resource").put("value",VALID);
    var gateway=new LiveCatalogFetchFixture(1,rows);
    gateway.describe(VALID,"<"+VALID+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    gateway.provider.probe(Instant.now().plusSeconds(5),Route.fetch);
    gateway.verifySearches(0);
    gateway.verifyFetches(VALID,1);
    gateway.provider.probe(Instant.now().plusSeconds(5),Route.search);
    gateway.verifySearches(1);
    gateway.verifyFetches(VALID,1);
  }

  @Test void legacyProbeCannotClearAnOutageWithOnlySparqlHealthy(){
    var rows=new ObjectMapper().createArrayNode();
    rows.addObject().putObject("resource").put("value",VALID);
    var gateway=new LiveCatalogFetchFixture(1,rows);
    gateway.reject(VALID,"PROVIDER_HTTP_503");
    assertThatThrownBy(()->gateway.provider.probe(Instant.now().plusSeconds(5)))
        .hasMessage("PROVIDER_HTTP_503");
    gateway.verifySearches(1);
    gateway.verifyFetches(VALID,1);
  }

  static final String THEATRE_INTENT = "Classe OntoPiA per rappresentare un teatro o luogo di spettacolo pubblico "
      + "del Comune (sede culturale con indirizzo e capienza).";
  private final Query property=CatalogFixture.query("PROPERTY","latitudine",List.of("it"));

  private static ObjectNode label(ArrayNode rows,String uri,String text,String language){
    var row=rows.addObject();
    row.putObject("resource").put("type","uri").put("value",uri);
    row.putObject("label").put("value",text).put("xml:lang",language);
    return row;
  }

  @Test void reportsFullRecallWindowBeforeCollapsingLabels() {
    for(int count:List.of(49,50,51)){
      var rows=new ObjectMapper().createArrayNode();
      for(int i=0;i<count;i++)label(rows,VALID,"latitudine "+i,"it");
      var gateway=new LiveCatalogFetchFixture(2,rows);
      gateway.describe(VALID,"<"+VALID+"> <http://www.w3.org/2000/01/rdf-schema#label> \"latitudine\"@it .");
      var result=gateway.provider.searchWithExclusions(property);
      assertThat(result.candidates()).hasSize(1);
      gateway.verifyFetches(VALID,1);
      if(count<50)assertThat(result.diagnostics()).isNull();
      else assertThat(result.diagnostics()).isNotNull().extracting(d->d.code()).isEqualTo("RDF_SELECTION_TRUNCATED");
    }
  }

  @Test void filtersDistinctUrisBeforeFetchAndPreservesScoresOrderAndProvenance(){
    var rows=new ObjectMapper().createArrayNode();
    String other=TEST_NAMESPACE+"other";
    String ontology=TEST_NAMESPACE+"ontology";
    String external="https://external.example.test/ontology";
    label(rows,DENIED,"latitudine","it");
    label(rows,DENIED,"latitudine","en");
    label(rows,other,"latitudine","en");
    label(rows,VALID,"latitudine","it");
    var gateway=new LiveCatalogFetchFixture(2,rows);
    for(String uri:List.of(VALID,other))
      gateway.describe(uri,"<"+uri+"> <http://www.w3.org/2000/01/rdf-schema#isDefinedBy> <"+external+">,<"+ontology+"> .");
    gateway.describe(ontology,"<"+ontology+"> <http://purl.org/dc/terms/license> <urn:license> .");

    var result=gateway.provider.searchWithNamespaceFilter(property);
    assertThat(result.namespaceExcluded()).isEqualTo(2); // One description and one shared ontology.
    assertThat(result.excludedNamespaces()).containsExactlyEntriesOf(Map.of(
        "https://w3id.org/italia/env/onto/place/",1));
    assertThat(result.fetched().fetchDenied()).isZero();
    var candidates=result.fetched().candidates();
    assertThat(candidates).extracting(Candidate::canonicalUri).containsExactly(VALID,other);
    assertThat(candidates).extracting(Candidate::score).isSortedAccordingTo(java.util.Comparator.reverseOrder());
    assertThat(candidates).allSatisfy(c->{
      assertThat(c.gaps()).containsExactly("ONTOLOGY_PROVENANCE_UNAVAILABLE");
      assertThat(new String(c.ontologyProvenance(),UTF_8)).contains("<urn:license>");
    });
    gateway.verifyFetches(DENIED,0);
    gateway.verifyFetches(external,0);
    for(String uri:List.of(VALID,other,ontology))gateway.verifyFetches(uri,1);
  }

  @Test void localExclusionsDoNotConsumeTheRequiredFetchAttemptBudget(){
    var rows=new ObjectMapper().createArrayNode();
    for(int i=0;i<4;i++)label(rows,DENIED+i,"latitudine","it");
    label(rows,VALID,"latitudine","it");
    var gateway=new LiveCatalogFetchFixture(1,rows);
    gateway.describe(VALID,"<"+VALID+"> <urn:p> <urn:o> .");
    var result=gateway.provider.searchWithNamespaceFilter(property);
    assertThat(result.namespaceExcluded()).isEqualTo(4);
    assertThat(result.fetched().candidates()).extracting(Candidate::canonicalUri).containsExactly(VALID);
    for(int i=0;i<4;i++)gateway.verifyFetches(DENIED+i,0);
  }

  @Test void countsUniqueDeniedCandidatesAcrossTenNamespacesWithoutRecordingPrivateUriParts(){
    var rows=new ObjectMapper().createArrayNode();
    String root="https://outside.example.test/";
    for(int i=10;i<22;i++)label(rows,root+i+"#term","latitudine","it");
    label(rows,root+"10#other","latitudine","it");
    label(rows,root+"10#term","latitudine","en");
    label(rows,"https://gateway.invalid/discovery/private/term","latitudine","it");
    label(rows,"https://person@outside.example.test/private/term","latitudine","it");
    label(rows,"https://outside.example.test/private/term?query=private","latitudine","it");
    label(rows,VALID,"latitudine","it");
    var gateway=new LiveCatalogFetchFixture(1,rows);
    gateway.describe(VALID,"<"+VALID+"> <urn:p> <urn:o> .");

    var result=gateway.provider.searchWithNamespaceFilter(property);
    assertThat(result.fetched().candidates()).extracting(Candidate::canonicalUri).containsExactly(VALID);
    assertThat(result.namespaceExcluded()).isEqualTo(16);
    assertThat(result.excludedNamespaces()).hasSize(10).containsEntry(root+"10#",2).containsEntry(root+"19#",1)
        .doesNotContainKeys(root+"20#",root+"21#","https://gateway.invalid/discovery/private/",root+"private/");
  }

  @Test void exactIdentifierBeyondTheUriCutoffIsFetchedOnceUsingItsBestLabel(){
    var rows=new ObjectMapper().createArrayNode();
    String ns="https://w3id.org/italia/onto/";
    var earlier=List.of("CLV","COV","CPSV","HER","IoT","L2","MU","PARK","POI","RO","SM");
    for(String name:earlier)label(rows,ns+name+"/id","identificativo locale","it");
    String identifier=ns+"l0/identifier";
    label(rows,identifier,"codice identificativo","it");
    label(rows,identifier,"  IDENTIFICATIVO  ","IT");
    var gateway=new LiveCatalogFetchFixture(10,rows);
    for(String name:earlier)gateway.describe(ns+name+"/id","<"+ns+name+"/id> <urn:b> <urn:c> .");
    gateway.describe(identifier,"<"+identifier+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .");
    var candidates=gateway.provider.search(CatalogFixture.query("PROPERTY","identificativo",List.of("it")));
    assertThat(candidates).hasSize(10);
    assertThat(candidates.getFirst().canonicalUri()).isEqualTo(identifier);
    assertThat(candidates.getFirst().score()).isGreaterThan(.9);
    assertThat(candidates.getFirst().reasons()).anyMatch(reason->reason.startsWith("TOKEN_MATCH:"));
    gateway.verifyFetches(identifier,1);
    gateway.verifyFetches(ns+"RO/id",0);
    gateway.verifyFetches(ns+"SM/id",0);
  }

  @Test void wholeTokensAndPreferredLanguagesPrecedePartialCoverage(){
    var rows=new ObjectMapper().createArrayNode();
    label(rows,TEST_NAMESPACE+"z","id campo","it");
    label(rows,TEST_NAMESPACE+"x","codice-id-valido","it");
    label(rows,TEST_NAMESPACE+"b","id","en");
    label(rows,TEST_NAMESPACE+"a","id","en");
    label(rows,TEST_NAMESPACE+"d","id","it");
    label(rows,TEST_NAMESPACE+"c","valido","it");
    label(rows,TEST_NAMESPACE+"w","identità","it");
    var gateway=new LiveCatalogFetchFixture(6,rows);
    for(String name:List.of("a","b","c","d","x","z"))
      gateway.describe(TEST_NAMESPACE+name,"<"+TEST_NAMESPACE+name+"> <urn:b> <urn:c> .");
    var matches=gateway.provider.search(CatalogFixture.query("PROPERTY","id",List.of("it","en")));
    assertThat(matches).extracting(Candidate::canonicalUri).containsExactly(TEST_NAMESPACE+"d",TEST_NAMESPACE+"z",TEST_NAMESPACE+"a",TEST_NAMESPACE+"b");
    assertThat(matches).extracting(Candidate::score).isSortedAccordingTo(java.util.Comparator.reverseOrder());
    gateway.verifyFetches(TEST_NAMESPACE+"w",0);
  }

  @Test void invalidRdfAndDeniedFetchLeaveRoomForAValidDescription(){
    var gateway=new LiveCatalogFetchFixture(1,TEST_NAMESPACE+"a",TEST_NAMESPACE+"b",TEST_NAMESPACE+"c");
    gateway.describe(TEST_NAMESPACE+"a","broken");
    gateway.reject(TEST_NAMESPACE+"b","PROVIDER_HTTP_404");
    gateway.describe(TEST_NAMESPACE+"c","<"+TEST_NAMESPACE+"c> <urn:p> <urn:o> .");
    var result=gateway.provider.searchWithExclusions(property);
    assertThat(result.candidates()).extracting(Candidate::canonicalUri).containsExactly(TEST_NAMESPACE+"c");
    assertThat(result.fetchDenied()).isOne();
    assertThat(result.rdfInvalid()).isOne();
  }

  @ParameterizedTest @ValueSource(ints={400,404,406,409,410,414,422,451})
  void individualDenialCountsOnceAndDoesNotConsumeACandidateSlot(int status){
    var gateway=new LiveCatalogFetchFixture(1,REMOTE_DENIAL,REMOTE_DENIAL,VALID);
    gateway.reject(REMOTE_DENIAL,"PROVIDER_HTTP_"+status);
    gateway.describe(VALID,"<"+VALID+"> <http://www.w3.org/2000/01/rdf-schema#label> \"valid\" .");
    var result=gateway.provider.searchWithExclusions(property);
    assertThat(result.candidates()).hasSize(1);
    assertThat(result.fetchDenied()).isOne();
    gateway.verifyFetches(REMOTE_DENIAL,1);
    gateway.verifyFetches(VALID,1);
  }

  @Test void remoteDenialsNeverBlockTheProviderAndAttemptsStayBounded(){
    var three=new LiveCatalogFetchFixture(3,TEST_NAMESPACE+"a",TEST_NAMESPACE+"a",TEST_NAMESPACE+"b",TEST_NAMESPACE+"c");
    for(String uri:List.of(TEST_NAMESPACE+"a",TEST_NAMESPACE+"b",TEST_NAMESPACE+"c"))three.reject(uri,"PROVIDER_HTTP_400");
    var all=three.provider.searchWithExclusions(property);
    assertThat(all.candidates()).isEmpty();
    assertThat(all.fetchDenied()).isEqualTo(3);
    three.verifyFetches(TEST_NAMESPACE+"a",1);
    var bounded=new LiveCatalogFetchFixture(1,TEST_NAMESPACE+"a",TEST_NAMESPACE+"b",TEST_NAMESPACE+"c",TEST_NAMESPACE+"d");
    for(String uri:List.of(TEST_NAMESPACE+"a",TEST_NAMESPACE+"b",TEST_NAMESPACE+"c",TEST_NAMESPACE+"d"))bounded.reject(uri,"PROVIDER_HTTP_400");
    var limited=bounded.provider.searchWithExclusions(property);
    assertThat(limited.fetchDenied()).isEqualTo(3);
    assertThat(limited.diagnostics().explanation()).contains("troncata");
    bounded.verifyFetches(TEST_NAMESPACE+"d",0);
  }

  @Test void laterSuccessPreventsEscalationAndUnavailableOntologyOnlyAddsAGap(){
    var gateway=new LiveCatalogFetchFixture(4,TEST_NAMESPACE+"a",TEST_NAMESPACE+"b",TEST_NAMESPACE+"c",VALID);
    for(String uri:List.of(TEST_NAMESPACE+"a",TEST_NAMESPACE+"b",TEST_NAMESPACE+"c"))gateway.reject(uri,"PROVIDER_HTTP_404");
    String ontology="https://w3id.org/italia/onto/CLV/";
    gateway.describe(VALID,"<"+VALID+"> <http://www.w3.org/2000/01/rdf-schema#isDefinedBy> <"+ontology+"> .");
    gateway.reject(ontology,"PROVIDER_HTTP_400");
    var result=gateway.provider.searchWithExclusions(property);
    assertThat(result.fetchDenied()).isEqualTo(3);
    assertThat(result.candidates()).singleElement().satisfies(c->{
      assertThat(c.canonicalUri()).isEqualTo(VALID);
      assertThat(c.ontologyProvenance()).isNull();
      assertThat(c.gaps()).containsExactly("ONTOLOGY_PROVENANCE_UNAVAILABLE");
    });
  }

  @Test void invalidIntentIsNotADialectProbeOrACatalogFailure(){
    var gateway=new LiveCatalogFetchFixture(1);
    gateway.rejectSearch("INTENT_INVALID");
    assertThatThrownBy(()->gateway.provider.search(property)).hasMessage("INTENT_INVALID");
    gateway.verifySearches(1);
    assertThat(BoundedGatewayClient.invalidIntent("{\"error\":\"INTENT_INVALID\"}".getBytes(UTF_8))).isTrue();
    assertThat(BoundedGatewayClient.invalidIntent("{\"message\":\"INTENT_INVALID\"}".getBytes(UTF_8))).isFalse();
    assertThat(BoundedGatewayClient.invalidIntent("bad".getBytes(UTF_8))).isFalse();
  }

  @Test void slashIsRetainedWhenReadingThePublisher(){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    String ontology=VALID.substring(0,VALID.lastIndexOf('/')+1);
    gateway.describe(VALID,"<"+VALID+"> <http://www.w3.org/2000/01/rdf-schema#isDefinedBy> <"+ontology+"> .");
    gateway.describe(ontology,"<"+ontology+"> <http://purl.org/dc/terms/publisher> <urn:publisher> .");
    var result=gateway.provider.search(property).getFirst();
    assertThat(new String(result.ontologyProvenance(),UTF_8)).contains("<"+ontology+">","urn:publisher");
    gateway.verifyFetches(ontology,1);
  }

  @Test void searchDenialRemainsAProviderFailure(){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.rejectSearch("PROVIDER_HTTP_400");
    assertThatThrownBy(()->gateway.provider.searchWithExclusions(property))
        .isInstanceOf(BoundedGatewayClient.ProviderFailure.class).hasMessage("PROVIDER_HTTP_400");
    gateway.verifyFetches(VALID,0);
  }

  @ParameterizedTest @ValueSource(strings={"PROVIDER_HTTP_401","PROVIDER_HTTP_403","PROVIDER_HTTP_405","PROVIDER_HTTP_408",
      "PROVIDER_HTTP_429","PROVIDER_HTTP_503","PROVIDER_TIMEOUT","GATEWAY_TOKEN_REJECTED",
      "PROVIDER_MEDIA_TYPE_REJECTED","PROVIDER_RESPONSE_TOO_LARGE"})
  void requiredFetchPreservesChannelFailures(String code){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.reject(VALID,code);
    assertThatThrownBy(()->gateway.provider.searchWithExclusions(property))
        .isInstanceOf(BoundedGatewayClient.ProviderFailure.class).hasMessage(code);
  }
  private static BoundedGatewayClient.Response turtle(String content){
    return new BoundedGatewayClient.Response(content.getBytes(UTF_8),"text/turtle");
  }
  @Test void followsOnlyTwoDistinctDefinitionsOfTheCandidateAndPreservesTermsDeterministically(){
    var description=turtle("""
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        <urn:poi> rdfs:isDefinedBy <urn:c>,<urn:b>,<urn:a>,[] .
        <urn:other> rdfs:isDefinedBy <urn:unrelated> .
        """);
    var calls=new java.util.ArrayList<String>();
    var reader=new OntologyProvenance(4096,uri->true);
    var poi=reader.inspect("urn:poi",description);
    var evidence=reader.read(poi,id->{
      calls.add(id);
      return turtle("""
          @prefix dct: <http://purl.org/dc/terms/> .
          <%s> dct:publisher <urn:agid> ; dct:license <urn:license> ; dct:title "omit" .
          <urn:other> dct:publisher <urn:unrelated> .
          """.formatted(id));
    });
    assertThat(calls).containsExactly("urn:a","urn:b");
    String triples=new String(evidence.triples(),UTF_8);
    assertThat(triples.lines().toList()).hasSize(4).isSorted();
    assertThat(triples).contains("<urn:license>","<urn:agid>").doesNotContain("omit","unrelated","urn:c");
    assertThat(evidence.gaps()).containsExactly("ONTOLOGY_PROVENANCE_UNAVAILABLE");
    var reversed=new OntologyProvenance(4096,uri->true).read(poi,id->turtle(
        "<"+id+"> <http://purl.org/dc/terms/license> <urn:license> ; <http://purl.org/dc/terms/publisher> <urn:agid> ."));
    assertThat(reversed.triples()).isEqualTo(evidence.triples());
  }
  @Test void discardsMalformedOrOversizedProjectionAndPropagatesCancellation(){
    var description=turtle("<urn:poi> <http://www.w3.org/2000/01/rdf-schema#isDefinedBy> <urn:ontology> .");
    var poi=new OntologyProvenance(4096,uri->true).inspect("urn:poi",description);
    for(var response:List.of(turtle("broken"),turtle("<urn:ontology> <http://purl.org/dc/terms/publisher> <urn:agid> ."),
        new BoundedGatewayClient.Response("{\"@context\":\"https://context.invalid/\"}".getBytes(UTF_8),"application/ld+json"))){
      var metadata=new OntologyProvenance(16,uri->true).read(poi,id->response);
      assertThat(metadata.triples()).isNull();
      assertThat(metadata.gaps()).containsExactly("ONTOLOGY_PROVENANCE_UNAVAILABLE");
    }
    assertThatThrownBy(()->new OntologyProvenance(4096,uri->true).read(poi,id->{
      throw new BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
    })).hasMessage("PROVIDER_INTERRUPTED");
  }
  @Test void ontologyRequestUsesOnlyRemainingLeaseTimeAndSkipsAnExpiredOptionalFetch(){
    var base=URI.create("https://gateway.invalid");
    var clock=Clock.fixed(Instant.parse("2026-11-21T12:00:00Z"),ZoneOffset.UTC);
    var transport=mock(BoundedGatewayClient.class);
    var cfg=CatalogFixture.config(base,"/search","/fetch",Duration.ofSeconds(1),Duration.ofSeconds(5),
        4096,1,List.of(TEST_NAMESPACE));
    String rows="{\"results\":{\"bindings\":[{\"resource\":{\"value\":\"https://terms.example.test/poi\"}}]}}";
    when(transport.postForm(eq(base),eq(base.resolve("/search")),anyString(),any(Duration.class),eq(4096),anySet(),any()))
        .thenReturn(new BoundedGatewayClient.Response(rows.getBytes(UTF_8),"application/json"));
    var poi=base.resolve("/fetch?uri=https%3A%2F%2Fterms.example.test%2Fpoi");
    var ontology=base.resolve("/fetch?uri=https%3A%2F%2Fterms.example.test%2Fontology");
    when(transport.get(eq(base),eq(poi),any(Duration.class),eq(4096),anySet(),any(),anyString()))
        .thenReturn(turtle("<https://terms.example.test/poi> <http://www.w3.org/2000/01/rdf-schema#isDefinedBy> <https://terms.example.test/ontology> ."));
    when(transport.get(eq(base),eq(ontology),eq(Duration.ofMillis(500)),eq(4096),anySet(),any(),anyString()))
        .thenReturn(turtle("<https://terms.example.test/ontology> <http://purl.org/dc/terms/publisher> <urn:agid> ."));
    var provider=new LiveCatalogProvider(cfg,transport,new ObjectMapper(),clock);
    var allowed=provider.search(CatalogFixture.query("CLASS","poi",List.of(),clock.instant().plusMillis(1500)));
    assertThat(allowed.getFirst().ontologyProvenance()).isNotEmpty();
    var skipped=provider.search(CatalogFixture.query("CLASS","poi",List.of(),clock.instant().plusMillis(800)));
    assertThat(skipped.getFirst().ontologyProvenance()).isNull();
    verify(transport,times(1)).get(eq(base),eq(ontology),any(Duration.class),eq(4096),anySet(),any(),anyString());
  }
  @Test void unrelatedSubjectNeverBecomesACandidate(){
    var gateway=new LiveCatalogFetchFixture(1,VALID);
    gateway.describe(VALID,"<urn:other> <urn:p> <urn:o> .");
    var result=gateway.provider.searchWithExclusions(property);
    assertThat(result.rdfInvalid()).isOne();
    assertThat(result.candidates()).isEmpty();
  }

  @Test void queryIsBoundedAndSelectsOfficialSemanticKinds(){
    for(var type:List.of("CLASS","PROPERTY","RELATIONSHIP","CONCEPT","VOCABULARY","ONTOLOGY")){
      assertThat(LiveCatalogGeneratedQueriesTest.scoped(type,"luogo"))
          .contains("SELECT DISTINCT ?resource ?label").endsWith("LIMIT 50");
    }
  }
  @Test void propertyIncludesObjectAndDatatypeProperties(){
    assertThat(LiveCatalogGeneratedQueriesTest.scoped("PROPERTY","nome"))
        .contains("owl:ObjectProperty owl:DatatypeProperty");
  }
  @Test void appliesTheConfiguredLimitToDistinctSignificantWords(){
    assertThat(LiveCatalogProvider.searchTerms("L'INDIRIZZO completo, completo della scuola and school ID civico").terms())
        .containsExactly("indirizzo","completo","scuola");
    var overridden=LiveCatalogProvider.searchTerms(THEATRE_INTENT,3,3);
    assertThat(overridden.terms()).containsExactly("teatro","luogo","spettacolo");
    assertThat(overridden.minMatchedWords()).isEqualTo(3);
    assertThat(LiveCatalogProvider.searchTerms("the code of").terms()).containsExactly("code");
    assertThat(LiveCatalogProvider.searchTerms("of the").terms()).isEmpty();
    assertThat(LiveCatalogProvider.searchTerms("ID").terms()).containsExactly("ID");
    assertThat(LiveCatalogProvider.searchTerms("di").terms()).containsExactly("di");
    assertThat(LiveCatalogProvider.searchTerms("Classe").terms()).isEmpty();
    assertThat(LiveCatalogProvider.searchTerms("classi proprietà property concept ontology vocabulary represent model schema").terms()).isEmpty();
  }

  @Test void theatreIntentQueriesOnlyDomainWordsWithWeightedDescriptionAndThresholdBeforeLimit(){
    var search=LiveCatalogProvider.searchTerms(THEATRE_INTENT);
    assertThat(search.terms()).containsExactly("teatro","luogo","spettacolo");
    var query=LiveCatalogGeneratedQueriesTest.scoped("CLASS","teatro luogo spettacolo");
    assertThat(query).contains("?resource a owl:Class","rdfs:comment|skos:definition",
        "CONTAINS(?searchLabel,\"teatro\")","CONTAINS(?searchLabel,\"spettacolo\")","BIND(?matchCount >= 2 AS ?legacyMatch)",
        "ORDER BY DESC(?score) DESC(?matchCount) DESC(?labelMatchCount)","STRLEN(?searchLabel) ?resource")
        .doesNotContain("classe","rappresentare","capienza").endsWith("LIMIT 50");
    assertThat(QueryFactory.create(query).getLimit()).isEqualTo(50);
  }

  @Test void ranksTokenMatchesAndNeverFetchesCommentOnlyOrUnsupportedHits(){
    var rows=new ObjectMapper().createArrayNode();
    String first=TEST_NAMESPACE+"a",second=TEST_NAMESPACE+"b",weak=TEST_NAMESPACE+"weak";
    label(rows,second,"teatro spettacolo","it");
    label(rows,first,"teatro spettacolo","it");
    label(rows,weak,"luogo","it").putObject("matchedComment").put("value","Teatro di spettacolo");
    var gateway=new LiveCatalogFetchFixture(4,rows);
    for(String uri:List.of(first,second))gateway.describe(uri,"<"+uri+"> <urn:p> <urn:o> .");
    var query=CatalogFixture.query("CLASS","teatro spettacolo",List.of("it"));

    var candidates=gateway.provider.search(query);
    assertThat(candidates).extracting(Candidate::canonicalUri).containsExactly(first,second);
    assertThat(candidates).allSatisfy(candidate->assertThat(candidate.score()).isBetween(0.5,1.0));
    gateway.verifyFetches(weak,0);
    var emptyGateway=new LiveCatalogFetchFixture(4,new ObjectMapper().createArrayNode());
    assertThat(emptyGateway.provider.searchWithExclusions(query).diagnostics().code()).isEqualTo("NO_CREDIBLE_CANDIDATE");
  }

  @Test void sixCatalogsReturnOneCandidateAlongside256Denials(){
    int denied=0;
    var candidates=new java.util.ArrayList<Candidate>();
    for(int i=1;i<=6;i++){
      var terms=new java.util.ArrayList<String>();
      for(int n=0;n<(i==6?16:48);n++)terms.add(TEST_NAMESPACE+"a"+n);
      if(i==6)terms.add(VALID);
      var f=new LiveCatalogFetchFixture("catalog"+i,i,"HIGH",16,terms.toArray(String[]::new));
      for(String term:terms){
        if(term.equals(VALID))f.describe(term,"<"+term+"> a <urn:property> .");
        else f.reject(term,"PROVIDER_HTTP_404");
      }
      var result=f.provider.searchWithExclusions(property);
      denied+=result.fetchDenied();
      candidates.addAll(result.candidates());
      f.verifySearches(1);
    }
    assertThat(denied).isEqualTo(256);
    assertThat(candidates).extracting(Candidate::canonicalUri).containsExactly(VALID);
  }


  @Test void globalTextKeepsClassAndPropertyWithTheSameUri(){
    var cfg=CatalogFixture.config(URI.create("https://gateway.invalid"),"/search","/fetch",
        Duration.ofSeconds(1),Duration.ofSeconds(2),8192,2,List.of(TEST_NAMESPACE));
    var ranking=new LiveCatalogHLazy(cfg,new LiveCatalogSparql(cfg),Clock.systemUTC());
    var calls=mock(LiveCatalogHLazy.Queries.class);
    var rows=new ObjectMapper().createArrayNode();
    for(var type:List.of("Class","DatatypeProperty")){
      var row=rows.addObject();
      row.putObject("resource").put("value",TEST_NAMESPACE+"latitudine");
      row.putObject("t").put("value",LiveCatalogSparql.OWL+type);
      row.putObject("p").put("value",LiveCatalogSparql.RDFS+"label");
      row.putObject("label").put("value","latitudine");
    }
    when(calls.fullText(any())).thenReturn(rows);
    assertThat(ranking.search(property,calls).matches()).extracting(LiveCatalogRanking.Match::artifactType)
        .containsExactlyInAnyOrder("CLASS","PROPERTY");
  }


  @Test void badBindingsAreCountedIndividuallyBeforeRankingAndFetch(){
    var rows=new ObjectMapper().createArrayNode();
    for(var field:List.of("resource","label","matchedComment","xml:lang","valid")){
      var row=rows.addObject();
      row.putObject("resource").put("value",VALID);
      row.putObject("label").put("value","latitudine").put("xml:lang","it");
      if(!field.equals("valid"))row.withObject("/"+("xml:lang".equals(field)?"label":field))
          .put("xml:lang".equals(field)?field:"value","latitudine\0");
    }
    var catalog=new LiveCatalogFetchFixture(1,rows);
    catalog.describe(VALID,"<"+VALID+"> a <urn:test:Property> .");
    var result=catalog.provider.searchWithExclusions(property);
    assertThat(result.rdfInvalid()).isEqualTo(4);
    assertThat(result.candidates()).hasSize(1);
    catalog.verifyFetches(VALID,1);
  }
  @Test void overlongPropertyIsSkippedBeforeFetchingWithoutHidingOtherHits(){
    String longIri=TEST_NAMESPACE+"x".repeat(2049-TEST_NAMESPACE.length());
    var f=new LiveCatalogFetchFixture(1,longIri,VALID);
    f.describe(VALID,"<"+VALID+"> a <urn:property> .");
    var result=f.provider.searchWithNamespaceFilter(property);
    f.verifyFetches(longIri,0);
    assertThat(result.fetched().candidates()).extracting(Candidate::canonicalUri).containsExactly(VALID);
    assertThat(result.fetched().diagnostics().code()).isEqualTo("IRI_TOO_LONG");
    assertThat(result.namespaceExcluded()).isZero();
  }
  @Test void propertyAtTheByteLimitReachesFetchAndEvidence(){
    String iri=TEST_NAMESPACE+"x".repeat(2048-TEST_NAMESPACE.length());
    var f=new LiveCatalogFetchFixture(1,iri);
    f.describe(iri,"<"+iri+"> a <urn:property> .");
    var result=f.provider.searchWithNamespaceFilter(property);
    assertThat(result.fetched().candidates()).extracting(Candidate::canonicalUri).containsExactly(iri);
    assertThat(f.provider.admitsEvidence(f.provider.displayName(),"HIGH",iri)).isTrue();
    assertThat(f.provider.admitsEvidence(f.provider.displayName(),"HIGH",iri+"x")).isFalse();
  }
}

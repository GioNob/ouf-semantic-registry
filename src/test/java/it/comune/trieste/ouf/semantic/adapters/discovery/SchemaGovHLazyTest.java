
package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.*;
import java.io.ByteArrayOutputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpTimeoutException;
import java.time.*;
import java.util.*;
import java.util.stream.Stream;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.DatasetFactory;
import org.apache.jena.query.QueryExecutionFactory;
import org.apache.jena.query.ResultSetFormatter;
import org.apache.jena.riot.RDFDataMgr;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;

class SchemaGovHLazyTest {
  private static final String NS="https://w3id.org/italia/onto/";
  private static final String SCHOOL=NS+"School/IstituzioneScolastica";
  private static final URI GATEWAY=URI.create("https://gateway.invalid");
  private static final URI GRAPH=URI.create("https://example.test/graphs/test-ontopia");
  private final List<String> queries=new ArrayList<>();
  private final List<String> fetched=new ArrayList<>();
  private final BoundedGatewayClient client=mock(BoundedGatewayClient.class);
  private final MutableClock clock=new MutableClock();
  private Dataset dataset;
  private SchemaGovProvider provider;
  private boolean classProfileUnavailable;

  @BeforeEach void fixture(){
    dataset=DatasetFactory.create();
    var graph=dataset.getNamedModel(GRAPH.toString());
    RDFDataMgr.read(graph,getClass().getResource("/ontopia-mirror/CLV-extract.ttl").toExternalForm());
    RDFDataMgr.read(graph,getClass().getResource("/ontopia-mirror/COV-extract.ttl").toExternalForm());
    RDFDataMgr.read(graph,getClass().getResource("/discovery/ontopia/school-h-lazy.ttl").toExternalForm());
    var owlClass=graph.createResource(SchemaGovSparql.OWL+"Class");
    var rdfType=org.apache.jena.vocabulary.RDF.type;
    var label=org.apache.jena.vocabulary.RDFS.label;
    graph.createResource("http://dati.beniculturali.it/cis/Theatre").addProperty(rdfType,owlClass)
        .addProperty(label,"Teatro","it");
    dataset.getDefaultModel().createResource(NS+"Outside/DefaultGraph").addProperty(rdfType,owlClass)
        .addProperty(label,"Teatro","it");
    dataset.getNamedModel("https://example.test/graphs/noise").createResource(NS+"Outside/OtherGraph")
        .addProperty(rdfType,owlClass).addProperty(label,"Address","en");
    when(client.postForm(eq(GATEWAY),eq(GATEWAY.resolve("/sparql")),anyString(),any(),anyInt(),anySet(),any()))
        .thenAnswer(invocation->{
          String form=invocation.getArgument(2);
          String query=URLDecoder.decode(form.substring("query=".length(),form.indexOf('&')),UTF_8);
          SchemaGovGeneratedQueriesTest.assertNoExists(query);
          queries.add(query);
          if(query.contains(" bif:contains "))throw new BoundedGatewayClient.ProviderFailure("PROVIDER_HTTP_400");
          if(classProfileUnavailable && query.contains("SELECT ?k "))
            throw new BoundedGatewayClient.ProviderFailure(ProviderFailurePolicy.http(503,"7200",clock));
          try(var execution=QueryExecutionFactory.create(query,dataset)){
            var response=new ByteArrayOutputStream();
            ResultSetFormatter.outputAsJSON(response,execution.execSelect());
            return new BoundedGatewayClient.Response(response.toByteArray(),"application/sparql-results+json");
          }
        });
    when(client.get(eq(GATEWAY),any(),any(),anyInt(),anySet(),any(),anyString())).thenAnswer(invocation->{
      String uri=invocation.getArgument(6);
      fetched.add(uri);
      var model=dataset.getNamedModel(GRAPH.toString());
      var statements=model.listStatements(model.getResource(uri),null,(org.apache.jena.rdf.model.RDFNode)null);
      var description=org.apache.jena.rdf.model.ModelFactory.createDefaultModel();
      try{
        var response=new ByteArrayOutputStream();
        description.add(statements);
        description.write(response,"TURTLE");
        return new BoundedGatewayClient.Response(response.toByteArray(),"text/turtle");
      }finally{
        statements.close();
        description.close();
      }
    });
    provider=provider(6,List.of(NS));
  }

  @AfterEach void close(){dataset.close();}

  static java.util.stream.Stream<Arguments> gold(){
    return java.util.stream.Stream.of(
        Arguments.of("denominazione",List.of(),"COV/legalName","PROPERTY"),
        Arguments.of("indirizzo",List.of(),"CLV/fullAddress","PROPERTY"),
        Arguments.of("cap",List.of(),"CLV/postCode","PROPERTY"),
        Arguments.of("comune",List.of("Trieste"),"CLV/hasCity","PROPERTY"),
        Arguments.of("email",List.of(),"SM/hasEmail","PROPERTY"),
        Arguments.of("pec",List.of(),"SM/hasCertifiedEmail","PROPERTY"),
        Arguments.of("sito_web",List.of(),"SM/hasWebSite","PROPERTY"),
        Arguments.of("ordine_scuola",List.of("primaria","secondaria_primo_grado"),"School/ScuolaPrimaria","CLASS"),
        Arguments.of("gestione",List.of("statale","paritaria"),"School/ScuolaParitaria","CLASS"));
  }

  @ParameterizedTest @MethodSource("gold")
  void schoolColumnsMatchSpikeGold(String column,List<String> values,String expected,String type){
    var result=provider.searchWithExclusions(column(column,values));
    assertThat(result.candidates()).isNotEmpty();
    var winner=result.candidates().getFirst();
    assertThat(winner.canonicalUri()).isEqualTo(NS+expected);
    assertThat(winner.artifactType()).isEqualTo(type);
    assertThat(winner.score()).isBetween(0.0,1.0);
    assertThat(winner.reasons()).hasSize(2);
    if("denominazione".equals(column))assertThat(winner.reasons().getFirst()).startsWith("label: ");
    assertThat(winner.reasons().getLast()).contains("copertura label","evidenza valori");
    assertThat(fetched).noneMatch(uri->uri.startsWith(NS+"ADMS/"));
    if(values.isEmpty())assertThat(queries).hasSize(2).noneMatch(q->q.contains("skos:notation"));
    if("gestione".equals(column)){
      assertThat(winner.score()).isGreaterThanOrEqualTo(.5);
      assertThat(queries).anyMatch(q->q.contains("SELECT ?resource ?t ?p ?label"));
    }
  }

  @Test void schoolClassAndTextualRowClassResolution(){
    var query=new Query("CLASS","scuola / istituto scolastico (riga dell’anagrafe)",List.of("it"),
        clock.instant().plusSeconds(120),new Context("Istituzione Scolastica",List.of()));
    var result=provider.searchWithExclusions(query);
    assertThat(result.candidates()).isNotEmpty();
    assertThat(result.candidates().getFirst().canonicalUri()).isEqualTo(SCHOOL);
    assertThat(queries).hasSize(4);
    assertThat(queries.get(2)).contains("<"+SCHOOL+"> rdfs:subClassOf*");
  }

  @ParameterizedTest @ValueSource(strings={"codice_meccanografico","fonte_coordinate_url","codice_fonte_coordinate"})
  void abstainsAndKeepsWeakCandidatesOutOfTheFetchPath(String column){
    var result=provider.searchWithExclusions(column(column,List.of()));
    assertThat(result.candidates()).isEmpty();
    assertThat(fetched).isEmpty();
    assertThat(result.diagnostics().code()).isEqualTo("NO_CREDIBLE_CANDIDATE");
    assertThat(result.diagnostics().explanation()).contains("soglia");
    assertThat(result.diagnostics().lowConfidence()).isNotEmpty()
        .allSatisfy(item->assertThat(item.confidence()).isEqualTo("low_confidence"));
  }

  @Test void usesAllowlistBeforeLimitAndSwitchesToContainsOnlyAfterRejection(){
    var result=provider.search(new Query("CLASS","Address",List.of("en")));
    assertThat(result).extracting(Candidate::canonicalUri).containsExactly(NS+"CLV/Address");
    assertThat(queries).hasSize(2);
    assertThat(queries.getFirst()).contains("FROM <"+GRAPH+">","bif:contains","OPTION (score",
        "STRSTARTS(STR(?resource), \""+NS+"\")","ORDER BY DESC(?score)","LIMIT 50");
    assertThat(queries.getLast()).contains("CONTAINS","ORDER BY DESC(?score)").doesNotContain("bif:contains");
    assertThat(provider.search(new Query("CLASS","teatro",List.of("it")))).isEmpty();
    assertThat(queries).hasSize(3);

    var cultural=provider(6,List.of(NS,"http://dati.beniculturali.it/cis/"));
    assertThat(cultural.search(new Query("CLASS","teatro",List.of("it")))).extracting(Candidate::canonicalUri)
        .containsExactly("http://dati.beniculturali.it/cis/Theatre");
  }

  @Test void standaloneSearchUsesItalianSynonymsWithoutRequiringContext(){
    assertThat(provider.search(new Query("PROPERTY","denominazione",List.of("it"))))
        .extracting(Candidate::canonicalUri).contains(NS+"COV/legalName");
  }

  @Test void cachesBothProfileQueriesUntilTheConfiguredTtl(){
    provider.search(column("denominazione",List.of()));
    provider.search(column("cap",List.of()));
    assertThat(queries).hasSize(2);
    clock.advance(Duration.ofHours(24));
    provider.search(column("cap",List.of()));
    assertThat(queries).hasSize(4);
  }

  @Test void searchesGloballyWhenTheBestProfilePropertyLacksTheHeadAndValueEvidence(){
    var graph=dataset.getNamedModel(GRAPH.toString());
    var datatype=graph.createResource(SchemaGovSparql.OWL+"DatatypeProperty");
    String profileUri=NS+"School/distanzaSuperficiePerimetroDiametro";
    String globalUri=NS+"Measurements/altitudineDistanzaSuperficiePerimetroDiametro";
    String secondary="distanza superficie perimetro diametro";
    graph.createResource(profileUri).addProperty(org.apache.jena.vocabulary.RDF.type,datatype)
        .addProperty(org.apache.jena.vocabulary.RDFS.domain,graph.createResource(SCHOOL))
        .addProperty(org.apache.jena.vocabulary.RDFS.label,secondary,"it")
        .addProperty(org.apache.jena.vocabulary.RDFS.comment,secondary,"it");
    graph.createResource(globalUri).addProperty(org.apache.jena.vocabulary.RDF.type,datatype)
        .addProperty(org.apache.jena.vocabulary.RDFS.label,"altitudine "+secondary,"it");

    var query=new Query("PROPERTY","altitudine "+secondary,List.of("it"),clock.instant().plusSeconds(120),
        new Context(SCHOOL,List.of(),secondary));
    var result=provider.searchWithExclusions(query);

    assertThat(result.candidates()).extracting(Candidate::canonicalUri).containsExactly(globalUri);
    assertThat(fetched).containsExactly(globalUri);
    assertThat(queries).anyMatch(q->q.contains("SELECT ?resource ?t ?p ?label"));
    var defaults=SchemaGovProperties.HLazy.DEFAULT;
    double localThreshold=defaults.localThreshold()/(defaults.localThreshold()+defaults.acceptThreshold());
    assertThat(result.diagnostics().lowConfidence()).singleElement().satisfies(item->{
      assertThat(item.uri()).isEqualTo(profileUri);
      assertThat(item.score()).isGreaterThanOrEqualTo(localThreshold);
    });
  }

  @Test void notationEvidenceSurvivesWithoutFullTextWordsAndBooleanExamplesSkipTheLookup(){
    var result=provider.search(column("codice_istat_comune",List.of("032006")));
    assertThat(result).isNotEmpty();
    assertThat(result.getFirst().canonicalUri()).isEqualTo(NS+"CLV/hasCity");
    assertThat(queries).anyMatch(q->q.contains("skos:notation") && q.contains("\"032006\""));
    int sent=queries.size();
    provider.search(column("cap",List.of("SI","NO")));
    assertThat(queries).hasSize(sent);
  }

  @Test void limitsQueriesIncludingDialectProbeAndReportsIncompleteWork(){
    provider=provider(2,List.of(NS));
    var result=provider.searchWithExclusions(column("codice_meccanografico",List.of()));
    assertThat(queries).hasSize(2);
    assertThat(result.candidates()).isEmpty();
    assertThat(result.diagnostics().sparqlQueries()).isEqualTo(2);
    assertThat(result.diagnostics().code()).isEqualTo("SPARQL_QUERY_BUDGET_EXHAUSTED");
  }

  static Stream<ProviderFailurePolicy.Decision> failuresWithoutDialectFallback(){
    var clock=Clock.systemUTC();
    return Stream.of(
        ProviderFailurePolicy.exception(new ConnectException()),
        ProviderFailurePolicy.exception(new HttpTimeoutException("fixture timeout")),
        ProviderFailurePolicy.http(500,null,clock),
        ProviderFailurePolicy.http(501,null,clock),
        ProviderFailurePolicy.http(502,null,clock),
        ProviderFailurePolicy.http(503,"60",clock),
        ProviderFailurePolicy.http(504,null,clock),
        ProviderFailurePolicy.http(429,"900",clock));
  }

  @ParameterizedTest @MethodSource("failuresWithoutDialectFallback")
  void transportFailureNeverSwitchesDialectOrRunsMoreQueries(ProviderFailurePolicy.Decision decision){
    var failure=new BoundedGatewayClient.ProviderFailure(decision);
    doThrow(failure).when(client).postForm(any(),any(),anyString(),any(),anyInt(),anySet(),any());
    assertThatThrownBy(()->provider.search(new Query("CLASS","Address",List.of("en")))).isSameAs(failure);
    verify(client).postForm(any(),any(),anyString(),any(),anyInt(),anySet(),any());
    verifyNoMoreInteractions(client);
  }

  @Test void aTwoHourProfileOutageLeavesNoPartialCacheOrFetch(){
    classProfileUnavailable=true;
    assertThatThrownBy(()->provider.search(column("denominazione",List.of())))
        .isInstanceOfSatisfying(BoundedGatewayClient.ProviderFailure.class,failure->
            assertThat(failure.decision().retryAfter()).isEqualTo(Duration.ofHours(2)));
    assertThat(queries).hasSize(2);
    assertThat(fetched).isEmpty();
    clock.advance(Duration.ofHours(2));
    classProfileUnavailable=false;
    assertThat(provider.search(column("denominazione",List.of()))).isNotEmpty();
    assertThat(queries).hasSize(4);
    assertThat(queries.get(2)).isEqualTo(queries.getFirst());
  }

  private Query column(String column,List<String> values){
    return new Query("PROPERTY",column,List.of("it"),clock.instant().plusSeconds(120),new Context(SCHOOL,values));
  }

  private SchemaGovProvider provider(int maxQueries,List<String> allow){
    var defaults=SchemaGovProperties.HLazy.DEFAULT;
    var settings=new SchemaGovProperties.HLazy(GRAPH,defaults.profileTtl(),maxQueries,defaults.metadataPrefixes(),
        defaults.acceptThreshold(),defaults.localThreshold(),defaults.scoring());
    var config=new SchemaGovProperties(true,GATEWAY,"/sparql","/fetch",Duration.ofSeconds(1),
        Duration.ofSeconds(5),1024*1024,10,2,Duration.ofSeconds(1),3,Duration.ofSeconds(30),allow,8,2,settings);
    return new SchemaGovProvider(config,client,new ObjectMapper(),clock);
  }

  private static final class MutableClock extends Clock {
    private Instant now=Instant.now();
    void advance(Duration duration){now=now.plus(duration);}
    @Override public Instant instant(){return now;}
    @Override public ZoneId getZone(){return ZoneOffset.UTC;}
    @Override public Clock withZone(ZoneId zone){return Clock.fixed(now,zone);}
  }

}

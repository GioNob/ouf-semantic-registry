package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static it.comune.trieste.ouf.semantic.adapters.discovery.JenaSparqlFixture.reply;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.jena.query.DatasetFactory;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.OWL;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.junit.jupiter.api.*;

class LiveCatalogProviderIntegrationTest {
  HttpServer gateway; URI base; AtomicInteger fetches;
  @BeforeEach void start() throws Exception {
    gateway=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);fetches=new AtomicInteger();
    base=URI.create("http://127.0.0.1:"+gateway.getAddress().getPort());gateway.start();
  }
  private void route(String path,com.sun.net.httpserver.HttpHandler handler){
    gateway.createContext(path,x->{
      var headers=x.getResponseHeaders();
      headers.add("X-OUF-Catalog","first");
      headers.add("X-OUF-Authority","HIGH");
      if("/fetch".equals(path))headers.add("X-OUF-RDF-Scope","OUTGOING_ASSERTED_SUBJECT_TRIPLES");
      handler.handle(x);
    });
  }
  @AfterEach void stop(){gateway.stop(0);}

  @Test void probeReservesAndReleasesEachExchange(){
    route("/search",x->{
      try(x){reply(x,200,"application/json","{\"results\":{\"bindings\":[{\"resource\":{\"value\":\"https://w3id.org/italia/onto/CLV/lat\"}}]}}".getBytes(UTF_8));}
    });
    route("/fetch",x->{
      try(x){reply(x,200,"text/turtle","<https://w3id.org/italia/onto/CLV/lat> a <urn:fixture> .".getBytes(UTF_8));}
    });
    var cfg=CatalogFixture.config(base,"/search","/fetch",Duration.ofSeconds(2),Duration.ofSeconds(3),
        8192,1,List.of("https://w3id.org/italia/onto/"));
    var events=new CopyOnWriteArrayList<String>();
    var traffic=new DiscoveryTraffic(){
      public Reservation acquire(){
        events.add("reserved");
        return new Reservation(){
          public void finish(Outcome outcome,Duration delay){events.add(outcome.name());}
        };
      }
      public void sent(Route route,String resource){events.add(route.name());}
    };
    new LiveCatalogProvider(cfg,new ObjectMapper()).probe(java.time.Instant.now().plusSeconds(10),null,traffic);
    assertThat(events).containsExactly("reserved","search","SUCCESS","reserved","fetch","SUCCESS");
  }

  @Test void scopedSearchFallsBackToPortableRecallAfterVirtuosoSparqlError400(){
    var queries=new CopyOnWriteArrayList<String>();
    route("/sparql",exchange->{
      try(exchange){
        String query=JenaSparqlFixture.readQuery(exchange);
        queries.add(query);
        if(queries.size()==1){
          reply(exchange,400,"text/plain; charset=UTF-8",
              "Virtuoso 37000 Error SP030: SPARQL compiler, line 1: syntax error".getBytes(UTF_8));
          return;
        }
        reply(exchange,200,"application/sparql-results+json","{\"results\":{\"bindings\":[]}}".getBytes(UTF_8));
      }
    });
    var provider=new LiveCatalogProvider(config(1,2),new ObjectMapper());

    assertThat(provider.search(CatalogFixture.query("CLASS","Address",List.of("en"),java.time.Instant.now().plusSeconds(120),
        new it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context("Address",List.of())))).isEmpty();
    assertThat(queries).hasSize(3);
    assertThat(queries.getFirst()).contains("bif:contains","OPTION (score");
    assertThat(queries.getLast()).contains("CONTAINS(?normalizedText,").doesNotContain("bif:contains");
  }

  @Test void searchesThroughGatewayDeduplicatesBoundsAndFetchesRdf() {
    route("/sparql",x->{byte[] b=("{\"results\":{\"bindings\":["+
      "{\"resource\":{\"value\":\"https://w3id.org/italia/onto/CLV/City\"},\"label\":{\"value\":\"Città\",\"xml:lang\":\"it\"}},"+
      "{\"resource\":{\"value\":\"https://w3id.org/italia/onto/CLV/City\"}}]}}").getBytes(StandardCharsets.UTF_8);
      x.getResponseHeaders().add("Content-Type","application/sparql-results+json");x.sendResponseHeaders(200,b.length);x.getResponseBody().write(b);x.close();});
    route("/fetch",x->{fetches.incrementAndGet();byte[] b="@prefix owl: <http://www.w3.org/2002/07/owl#> . <https://w3id.org/italia/onto/CLV/City> a owl:Class .".getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().add("Content-Type","text/turtle");x.sendResponseHeaders(200,b.length);x.getResponseBody().write(b);x.close();});
    var provider=new LiveCatalogProvider(config(1,2),new ObjectMapper());
    var result=provider.search(CatalogFixture.query("CLASS","città",List.of("it")));
    assertThat(result).hasSize(1);assertThat(fetches).hasValue(1);
    assertThat(result.getFirst().reasons()).contains("label: Città [it]").anyMatch(reason->reason.startsWith("TOKEN_MATCH:"));
  }

  @Test void searchesRdfLabelsByWordAndRanksByCoverageLanguageAndScore(){
    String ns="https://w3id.org/italia/onto/CLV/";
    Model model=ModelFactory.createDefaultModel();
    try {
      RDFParser.fromString("""
          @prefix : <https://w3id.org/italia/onto/CLV/> .
          @prefix owl: <http://www.w3.org/2002/07/owl#> .
          @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
          @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
          :fullAddress a owl:DatatypeProperty ; rdfs:label "Indirizzo completo"@it .
          :aPartialCode a owl:DatatypeProperty ; rdfs:label "Code"@en .
          :bExactItalian a owl:DatatypeProperty ; rdfs:label "School code"@it .
          :cReorderedEnglish a owl:DatatypeProperty ; skos:prefLabel "Official code for school"@en .
          :dExactEnglish a owl:ObjectProperty ; rdfs:label "School code"@en .
          :zUnrelated a owl:DatatypeProperty ; rdfs:label "Nome"@it .
          """).lang(Lang.TURTLE).parse(model);
      // The full match must make the cutoff even if 50 partial matches have earlier URIs.
      for(int i=0;i<50;i++){
        model.createResource(ns+"address"+i).addProperty(RDFS.label,"Indirizzo postale","it")
            .addProperty(RDF.type,OWL.DatatypeProperty);
      }
      serveRdfSearch(model);
      var provider=new LiveCatalogProvider(config(1,2,4),new ObjectMapper());

      var italian=provider.search(CatalogFixture.query("PROPERTY","indirizzo completo",List.of("it")));
      assertThat(italian).isNotEmpty();
      assertThat(italian.getFirst().canonicalUri()).isEqualTo(ns+"fullAddress");
      assertThat(italian.getFirst().reasons()).contains("label: Indirizzo completo [it]");
      assertThat(italian.stream().skip(1)).allMatch(candidate->candidate.score()<italian.getFirst().score());

      var english=provider.search(CatalogFixture.query("PROPERTY","school code",List.of("en")));
      assertThat(english).extracting(Candidate::canonicalUri).containsExactly(
          ns+"dExactEnglish",ns+"bExactItalian",ns+"cReorderedEnglish");
      assertThat(english.getFirst().reasons()).contains("label: School code [en]");
      assertThat(english.getLast().reasons()).contains("label: Official code for school [en]");
      assertThat(english).extracting(Candidate::score).isSortedAccordingTo(Comparator.reverseOrder());
    } finally {
      model.close();
    }
  }

  @Test void appliesLanguageAndLabelQualityBeforeTheSparqlLimit(){
    String ns="https://w3id.org/italia/onto/CLV/";
    Model model=ModelFactory.createDefaultModel();
    try {
      for(int i=0;i<50;i++){
        model.createResource(ns+"aExact"+i).addProperty(RDFS.label,"School code","it")
            .addProperty(RDF.type,OWL.DatatypeProperty);
        model.createResource(ns+"bPreferred"+i).addProperty(RDFS.label,"Official school code","en")
            .addProperty(RDF.type,OWL.DatatypeProperty);
      }
      model.createResource(ns+"zBest").addProperty(RDFS.label,"School code","en")
          .addProperty(RDF.type,OWL.DatatypeProperty);
      serveRdfSearch(model);
      var provider=new LiveCatalogProvider(config(1,2),new ObjectMapper());

      assertThat(provider.search(CatalogFixture.query("PROPERTY","school code",List.of("en"))))
          .extracting(Candidate::canonicalUri).containsExactly(ns+"zBest");
    } finally {
      model.close();
    }
  }

  @Test void shorterLabelsBreakSemanticTiesBeforeUriAndLimit(){
    String ns="https://w3id.org/italia/onto/CLV/";
    Model model=ModelFactory.createDefaultModel();
    try {
      for(int i=0;i<50;i++){
        model.createResource(ns+"aLong"+i).addProperty(RDFS.label,"Official school code used in reports","en")
            .addProperty(RDF.type,OWL.DatatypeProperty);
      }
      model.createResource(ns+"zShort").addProperty(RDFS.label,"School code","en")
          .addProperty(RDF.type,OWL.DatatypeProperty);
      serveRdfSearch(model);
      var provider=new LiveCatalogProvider(config(1,2),new ObjectMapper());

      assertThat(provider.search(CatalogFixture.query("PROPERTY","school code",List.of("en"))))
          .extracting(Candidate::canonicalUri).containsExactly(ns+"zShort");
    } finally {
      model.close();
    }
  }

  @Test void abstainsOnWeakCommentAndPartialEvidence() {
    Model model=ModelFactory.createDefaultModel();
    try {
      String ns="https://w3id.org/italia/onto/CLV/";
      model.createResource(ns+"theatre").addProperty(RDF.type,OWL.Class).addProperty(RDFS.label,"Teatro","it");
      model.createResource(ns+"comment").addProperty(RDF.type,OWL.Class).addProperty(RDFS.comment,"Teatro","it");
      serveRdfSearch(model);
      var provider=new LiveCatalogProvider(config(1,2),new ObjectMapper());
      var result=provider.searchWithExclusions(CatalogFixture.query("CLASS","teatro luogo spettacolo",List.of("it")));
      assertThat(result.candidates()).isEmpty();
      assertThat(result.diagnostics().code()).isEqualTo("NO_CREDIBLE_CANDIDATE");
    } finally { model.close(); }
  }

  @Test void rejectsAcronymSubstringsReturnedByPortableRecall(){
    String ns="https://w3id.org/italia/onto/CLV/";
    Model model=ModelFactory.createDefaultModel();
    try {
      model.createResource(ns+"peculiarity").addProperty(RDFS.label,"peculiarity","en")
          .addProperty(RDF.type,OWL.DatatypeProperty);
      model.createResource(ns+"zWholeWord").addProperty(RDFS.label,"Posta elettronica certificata","en")
          .addProperty(RDF.type,OWL.DatatypeProperty);
      serveRdfSearch(model);
      var provider=new LiveCatalogProvider(config(1,2),new ObjectMapper());

      assertThat(provider.search(CatalogFixture.query("PROPERTY","PEC",List.of("it"))))
          .extracting(Candidate::canonicalUri).containsExactly(ns+"zWholeWord");
    } finally {
      model.close();
    }
  }

  @Test void keepsLabelSearchWhenAWordSearchRetainsOnlyOneTerm(){
    String ns="https://w3id.org/italia/onto/CLV/";
    Model model=ModelFactory.createDefaultModel();
    try {
      model.createResource(ns+"codeOnlyInUri").addProperty(RDF.type,OWL.DatatypeProperty);
      model.createResource(ns+"referenceId").addProperty(RDFS.label,"Code","en")
          .addProperty(RDF.type,OWL.DatatypeProperty);
      serveRdfSearch(model);
      var provider=new LiveCatalogProvider(config(1,2,2),new ObjectMapper());

      assertThat(provider.search(CatalogFixture.query("PROPERTY","the code of",List.of("en"))))
          .extracting(Candidate::canonicalUri).containsExactly(ns+"referenceId");
      assertThat(provider.search(CatalogFixture.query("PROPERTY","code",List.of("en"))))
          .extracting(Candidate::canonicalUri).containsExactly(ns+"referenceId");
    } finally {
      model.close();
    }
  }

  @Test void singleTermKeepsExactLabelAheadOfUriAndAbstainsOnCommentOnly(){
    var model=ModelFactory.createDefaultModel();
    try {
      String ns="https://w3id.org/italia/onto/CLV/";
      RDFParser.fromString("""
          @prefix : <https://w3id.org/italia/onto/CLV/> .
          @prefix owl: <http://www.w3.org/2002/07/owl#> .
          @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
          @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
          :Address a owl:Class ; rdfs:label "Address"@en, "Indirizzo"@it .
          :fullAddress a owl:Class .
          :Contact a owl:Class ; rdfs:label "Contact"@en ;
              rdfs:comment "Contact address"@en ; skos:definition "Postal address"@en .
          :Unrelated a owl:Class ; rdfs:label "Unrelated"@en .
          """).lang(Lang.TURTLE).parse(model);
      serveRdfSearch(model);
      var provider=new LiveCatalogProvider(config(1,2,4),new ObjectMapper());

      var candidates=provider.search(CatalogFixture.query("CLASS","Address",List.of("en","it")));
      assertThat(candidates).extracting(Candidate::canonicalUri)
          .containsExactly(ns+"Address",ns+"fullAddress");
      assertThat(candidates.getFirst().reasons()).contains("label: Address [en]");
      assertThat(candidates.getLast().reasons().getLast()).contains("[LOCAL_NAME]");
    } finally {
      model.close();
    }
  }

  private void serveRdfSearch(Model model){
    var dataset=DatasetFactory.create();
    dataset.addNamedModel(CatalogFixture.DEFAULT.graph().toString(),model);
    route("/sparql",x->JenaSparqlFixture.select(x,dataset));
    route("/fetch",x->{
      try(x){
        String uri=URLDecoder.decode(x.getRequestURI().getRawQuery().substring("uri=".length()),UTF_8);
        reply(x,200,"text/turtle",("<"+uri+"> a <http://www.w3.org/2002/07/owl#DatatypeProperty> .").getBytes(UTF_8));
      }
    });
  }

  @Test void transportDoesNotMultiplyOwnerRetries() {
    AtomicInteger calls=new AtomicInteger();route("/sparql",x->{int n=calls.incrementAndGet();if(n==1){x.sendResponseHeaders(503,-1);x.close();return;}byte[] b="{\"results\":{\"bindings\":[]}}".getBytes();x.getResponseHeaders().add("Content-Type","application/sparql-results+json");x.sendResponseHeaders(200,b.length);x.getResponseBody().write(b);x.close();});
    var provider=new LiveCatalogProvider(config(2,2),new ObjectMapper());
    assertThatThrownBy(()->provider.search(CatalogFixture.query("CLASS","luogo",List.of()))).isInstanceOf(BoundedGatewayClient.ProviderFailure.class);
    assertThat(calls).hasValue(1);
    assertThat(provider.search(CatalogFixture.query("CLASS","luogo",List.of()))).isEmpty();assertThat(calls).hasValue(2);
  }
  private LiveCatalogProperties config(int attempts,int threshold){return config(attempts,threshold,1);}
  private LiveCatalogProperties config(int attempts,int threshold,int maxCandidates){return CatalogFixture.config(base,"/sparql","/fetch",Duration.ofSeconds(1),Duration.ofSeconds(2),1024*1024,maxCandidates,List.of("https://w3id.org/italia/onto/"));}
}

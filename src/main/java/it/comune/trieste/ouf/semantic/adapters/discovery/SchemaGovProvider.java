package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.application.NamespaceFilteredDiscoveryProvider;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.out.NodeFmtLib;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties({SchemaGovProperties.class,GatewayOAuthProperties.class})
public class SchemaGovProvider implements NamespaceFilteredDiscoveryProvider {
  private static final Set<String> JSON=Set.of("application/json","application/sparql-results+json");
  private static final Set<String> RDF=Set.of("text/turtle","application/ld+json","application/rdf+xml");
  // During a required GET these statuses can describe the supplied resource or URI.
  private static final Set<String> RESOURCE_DENIALS=Set.of("PROVIDER_HTTP_400","PROVIDER_HTTP_404",
      "PROVIDER_HTTP_406","PROVIDER_HTTP_409","PROVIDER_HTTP_410","PROVIDER_HTTP_414","PROVIDER_HTTP_422","PROVIDER_HTTP_451");
  // A denied URI does not use a candidate slot; total fetch attempts stay bounded.
  private static final int MAX_ATTEMPT_FACTOR=3;
  private static final Pattern WORD=Pattern.compile("[\\p{L}\\p{Nd}][\\p{L}\\p{M}\\p{Nd}_]*");
  private static final Set<String> STOP_WORDS=Set.of(
      "a","ad","ai","agli","al","all","alla","alle","allo","anche","che","con","d","da","dai","dagli",
      "dal","dall","dalla","dalle","dallo","dei","degli","del","dell","della","delle","dello","di",
      "e","ed","fra","gli","i","il","l","la","le","lo","nei","negli","nel","nell","nella","nelle","nello",
      "o","od","per","su","sul","sull","sulla","sulle","sullo","tra","un","una","uno",
      "an","and","are","as","at","be","by","for","from","in","is","it","of","on","or","s",
      "that","the","this","to","was","were","with");
  private final SchemaGovProperties cfg;private final BoundedGatewayClient client;private final ObjectMapper json;private final Clock clock;
  public SchemaGovProvider(SchemaGovProperties cfg,ObjectMapper json,GatewayOAuthProperties auth){
    this(cfg,json,auth,Optional.empty());
  }
  @Autowired
  public SchemaGovProvider(SchemaGovProperties cfg,ObjectMapper json,GatewayOAuthProperties auth,
      Optional<RateLimitOriginVerifier> verifier){
    this(cfg,new BoundedGatewayClient(cfg.connectTimeout(),new ClientCredentialsTokenSource(auth,json),
        verifier.orElse(RateLimitOriginVerifier.UNATTESTED)),json,Clock.systemUTC());
  }
  // Existing package-local HTTP fixtures cannot become a production anonymous provider.
  SchemaGovProvider(SchemaGovProperties cfg,ObjectMapper json){this(cfg,fixtureClient(cfg),json,Clock.systemUTC());}
  private static BoundedGatewayClient fixtureClient(SchemaGovProperties cfg){
    URI base=cfg.gatewayBaseUrl();
    if(base==null || !Set.of("127.0.0.1","localhost").contains(base.getHost()))throw new BoundedGatewayClient.ProviderFailure("GATEWAY_AUTH_REQUIRED");
    return new BoundedGatewayClient(cfg.connectTimeout());
  }
  SchemaGovProvider(SchemaGovProperties cfg,BoundedGatewayClient client,ObjectMapper json,Clock clock){this.cfg=cfg;this.client=client;this.json=json;this.clock=clock;}
  public String providerId(){return "SCHEMA_GOV_IT";}
  @Override public boolean enabled(){return cfg.enabled();}
  @Override public FilteredResult searchWithNamespaceFilter(Query q){
    return searchWithNamespaceFilter(q,DiscoveryTraffic.NONE);
  }
  @Override public FilteredResult searchWithNamespaceFilter(Query q,DiscoveryTraffic traffic){
    if(!cfg.enabled())return new FilteredResult(new SearchResult(List.of(),0),0);
    var search=searchTerms(q.intent());
    if(search.terms().isEmpty())return new FilteredResult(new SearchResult(List.of(),0),0);
    URI endpoint=underGateway(cfg.searchPath());
    String form="query="+enc(query(q,search))+"&format="+enc("application/sparql-results+json");
    var response=client.postForm(cfg.gatewayBaseUrl(),endpoint,form,timeout(q.deadline()),cfg.maxResponseBytes(),JSON,traffic);
    JsonNode root;
    try {root=json.readTree(response.body());}
    catch(java.io.IOException e){throw new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID",e);}
    if(root==null || !root.path("results").path("bindings").isArray())
      throw new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID");
    JsonNode rows=root.path("results").path("bindings");
    // Fetch required descriptions first so optional metadata cannot starve a later candidate.
    record Fetched(SchemaGovRanking.Match match,BoundedGatewayClient.Response body,OntologyProvenance.Description description){}
    var descriptions=new ArrayList<Fetched>();
    var evidence=new OntologyProvenance(Math.min(cfg.maxResponseBytes(),65536),cfg::admits,traffic);
    var seen=new HashSet<String>();
    int attempted=0,namespaceExcluded=0,denied=0,invalid=0,bound=0;
    for(var match:SchemaGovRanking.rank(rows,q,search)){
      if(descriptions.size()>=cfg.maxCandidates() || attempted>=cfg.maxCandidates()*MAX_ATTEMPT_FACTOR)break;
      String uri=match.uri();
      if(!seen.add(uri))continue;
      if(!cfg.admits(uri)){
        namespaceExcluded++;
        traffic.excluded();
        continue;
      }
      attempted++;
      try {
        var body=fetch(uri,q.deadline(),traffic);
        descriptions.add(new Fetched(match,body,evidence.inspect(uri,body)));
        traffic.useful(uri);
      } catch(SafeRdfParser.UnsafeRdf rejected){
        if("RDF_SIZE_LIMIT".equals(rejected.getMessage()))bound++;
        else invalid++;
      } catch(BoundedGatewayClient.ProviderFailure failure){
        // Installation namespace policy and absent resources describe this URI only.
        if(!RESOURCE_DENIALS.contains(failure.decision().code()))throw failure;
        denied++;
      }
    }
    var candidates=new ArrayList<Candidate>();
    // Reserve time for local parsing and the final publication fence.
    var cutoff=q.deadline().minusSeconds(1);
    for(var entry:descriptions){
      var match=entry.match();
      var body=entry.body();
      if(Thread.currentThread().isInterrupted())throw new BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
      var metadata=clock.instant().isBefore(cutoff)?evidence.read(entry.description(),link->fetch(link,cutoff,traffic)):
          new OntologyProvenance.Evidence(null,entry.description().labels(),List.of("ONTOLOGY_PROVENANCE_UNAVAILABLE"));
      candidates.add(new Candidate(match.uri(),match.uri(),q.artifactType(),"HIGH",match.score(),match.reasons(),metadata.gaps(),
          body.body(),body.mediaType(),metadata.triples(),metadata.labels()));
    }
    return new FilteredResult(new SearchResult(candidates,denied,invalid,bound),namespaceExcluded+evidence.namespaceExcluded());
  }
  private BoundedGatewayClient.Response fetch(String resource,Instant deadline,DiscoveryTraffic traffic){
    return client.get(cfg.gatewayBaseUrl(),underGateway(cfg.fetchPath()+"?uri="+enc(resource)),
        timeout(deadline),cfg.maxResponseBytes(),RDF,traffic,resource);
  }
  private Duration timeout(Instant deadline){
    if(Thread.currentThread().isInterrupted())throw new BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
    var remaining=Duration.between(clock.instant(),deadline);
    if(remaining.toMillis()<1)throw new BoundedGatewayClient.ProviderFailure("PROVIDER_TIMEOUT");
    return remaining.compareTo(cfg.requestTimeout())<0?remaining:cfg.requestTimeout();
  }
  record SearchTerms(List<String> terms,boolean byWords){}

  static SearchTerms searchTerms(String intent){
    var words=WORD.matcher(intent).results().map(MatchResult::group).toList();
    // Preserve the literal for single-word lookups, including punctuation and short identifiers.
    if(words.size()<=1)return new SearchTerms(List.of(intent.replace('\n',' ').replace('\r',' ')),false);
    var terms=words.stream().map(word->word.toLowerCase(Locale.ROOT))
        .filter(word->!STOP_WORDS.contains(word)).distinct().limit(5).toList();
    return new SearchTerms(terms,true);
  }

  static String query(Query q){
    return query(q,searchTerms(q.intent()));
  }

  static String query(Query q,SearchTerms search){
    var terms=search.terms();
    String pattern=switch(q.artifactType()){
      case "CLASS"->"?resource a owl:Class .";
      case "PROPERTY"->"VALUES ?kind { owl:ObjectProperty owl:DatatypeProperty } ?resource a ?kind .";
      case "RELATIONSHIP"->"?resource a owl:ObjectProperty .";
      case "CONCEPT"->"?resource a skos:Concept .";
      case "VOCABULARY"->"?resource a skos:ConceptScheme .";
      case "ONTOLOGY"->"?resource a owl:Ontology .";
      default->throw new IllegalArgumentException("unsupported artifact type");
    };
    String prefix="PREFIX owl: <http://www.w3.org/2002/07/owl#>\n"
        +"PREFIX skos: <http://www.w3.org/2004/02/skos/core#>\n"
        +"PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n"
        +"SELECT DISTINCT ?resource ?label WHERE { "+pattern;
    if(terms.isEmpty())return prefix+" FILTER(false) } ORDER BY ?resource LIMIT 50";
    if(!search.byWords()){
      return prefix+" OPTIONAL { ?resource rdfs:label|skos:prefLabel ?label }"
          +" FILTER(CONTAINS(LCASE(STR(COALESCE(?label,?resource))),LCASE("+sparqlLiteral(terms.getFirst())+")))"
          +" } ORDER BY ?resource LIMIT 50";
    }
    String count=terms.stream().map(term->"IF(CONTAINS(?searchLabel,"+sparqlLiteral(term)+"),1,0)")
        .collect(Collectors.joining(" + "));
    return prefix+" ?resource rdfs:label|skos:prefLabel ?label ."
        +" BIND(LCASE(STR(?label)) AS ?searchLabel)"
        +" BIND("+count+" AS ?matchCount) FILTER(?matchCount > 0)"
        +SchemaGovRanking.sparqlOrder(q,terms);
  }

  static String sparqlLiteral(String term){
    return NodeFmtLib.strNT(NodeFactory.createLiteralString(term));
  }
  private URI underGateway(String path){URI u=cfg.gatewayBaseUrl().resolve(path);BoundedGatewayClient.requireSameOrigin(cfg.gatewayBaseUrl(),u);return u;}
  private static String enc(String v){return URLEncoder.encode(v,StandardCharsets.UTF_8);}
}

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
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties({SchemaGovProperties.class,GatewayOAuthProperties.class})
public class SchemaGovProvider implements NamespaceFilteredDiscoveryProvider {
  public static final String ID="SCHEMA_GOV_IT";
  public static final String FETCH_DENIED="CANDIDATE_FETCH_DENIED";
  private static final Logger LOG=LoggerFactory.getLogger(SchemaGovProvider.class);
  private static final Set<String> JSON=Set.of("application/json","application/sparql-results+json");
  private static final Set<String> RDF=Set.of("text/turtle","application/ld+json","application/rdf+xml");
  // During a required GET these statuses can describe the supplied resource or URI.
  private static final Set<String> RESOURCE_DENIALS=Set.of("PROVIDER_HTTP_400","PROVIDER_HTTP_404",
      "PROVIDER_HTTP_406","PROVIDER_HTTP_409","PROVIDER_HTTP_410","PROVIDER_HTTP_414","PROVIDER_HTTP_422","PROVIDER_HTTP_451");
  // A denied URI does not use a candidate slot; total fetch attempts stay bounded.
  private static final int MAX_ATTEMPT_FACTOR=3;
  private final SchemaGovProperties cfg;private final BoundedGatewayClient client;private final ObjectMapper json;private final Clock clock;
  private final SchemaGovSparql sparql;
  private final SchemaGovHLazy hLazy;
  private volatile boolean portableFullText;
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
  SchemaGovProvider(SchemaGovProperties cfg,BoundedGatewayClient client,ObjectMapper json,Clock clock){
    this.cfg=cfg;this.client=client;this.json=json;this.clock=clock;
    this.sparql=new SchemaGovSparql(cfg);
    this.hLazy=new SchemaGovHLazy(cfg,sparql,clock);
  }
  public String providerId(){return ID;}
  @Override public boolean enabled(){return cfg.enabled();}
  @Override public FilteredResult searchWithNamespaceFilter(Query q){
    return searchWithNamespaceFilter(q,DiscoveryTraffic.NONE);
  }
  @Override public FilteredResult searchWithNamespaceFilter(Query q,DiscoveryTraffic traffic){
    if(!cfg.enabled())return new FilteredResult(new SearchResult(List.of(),0),0);
    var calls=new QueryCalls(q.deadline(),traffic);
    List<SchemaGovRanking.Match> matches;
    SearchDiagnostics diagnostics=null;
    if(q.context().rowClass()!=null || !q.context().sampleValues().isEmpty()){
      var result=hLazy.search(q,calls);
      matches=result.matches();
      diagnostics=result.diagnostics();
    }else{
      var terms=searchTerms(q.intent(),cfg.maxSearchWords(),cfg.minMatchedWords());
      matches=terms.terms().isEmpty()?List.of():SchemaGovRanking.rank(calls.select(standaloneQuery(q,terms,sparql)),
          q,cfg.maxSearchWords(),terms.minMatchedWords(),cfg.hLazy());
      if(matches.isEmpty())diagnostics=new SearchDiagnostics(DiscoveryLexicalRanking.NO_CANDIDATE,
          "Nessun termine nazionale supera la soglia di pertinenza.",calls.sent(),List.of());
    }
    // Fetch required descriptions first so optional metadata cannot starve a later candidate.
    record Fetched(SchemaGovRanking.Match match,BoundedGatewayClient.Response body,OntologyProvenance.Description description){}
    var descriptions=new ArrayList<Fetched>();
    boolean dataColumn=SchemaGovHLazy.dataColumn(q);
    var evidence=new OntologyProvenance(Math.min(cfg.maxResponseBytes(),65536),cfg::admits,traffic);
    var seen=new HashSet<String>();
    var excludedNamespaces=new LinkedHashMap<String,Integer>();
    int attempted=0,namespaceExcluded=0,denied=0,invalid=0,bound=0;
    for(var match:matches){
      String uri=match.uri();
      if(!seen.add(uri))continue;
      if(!hLazy.admits(uri,dataColumn)){
        namespaceExcluded++;
        String namespace=diagnosticNamespace(uri);
        if(namespace!=null)NamespaceFilteredDiscoveryProvider.countNamespace(excludedNamespaces,namespace,1);
        traffic.excluded();
        continue;
      }
      if(descriptions.size()>=cfg.maxCandidates() || attempted>=cfg.maxCandidates()*MAX_ATTEMPT_FACTOR)continue;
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
      String artifactType=match.artifactType()==null?q.artifactType():match.artifactType();
      candidates.add(new Candidate(match.uri(),match.uri(),artifactType,"HIGH",match.score(),match.reasons(),metadata.gaps(),
          body.body(),body.mediaType(),metadata.triples(),metadata.labels()));
    }
    if(candidates.isEmpty() && denied>0){
      diagnostics=new SearchDiagnostics(FETCH_DENIED,
          "Il recupero RDF è stato negato per uno o più termini nazionali pertinenti.",calls.sent(),
          diagnostics==null?List.of():diagnostics.lowConfidence());
    }
    return new FilteredResult(new SearchResult(candidates,denied,invalid,bound,diagnostics),
        namespaceExcluded+evidence.namespaceExcluded(),excludedNamespaces);
  }

  private final class QueryCalls implements SchemaGovHLazy.Queries {
    private final Instant deadline;
    private final DiscoveryTraffic traffic;
    private int sent;

    QueryCalls(Instant deadline,DiscoveryTraffic traffic){this.deadline=deadline;this.traffic=traffic;}

    @Override public int remaining(){return cfg.hLazy().maxQueries()-sent;}
    @Override public int sent(){return sent;}

    @Override public JsonNode fullText(Function<Boolean,String> query){
      if(portableFullText)return select(query.apply(false));
      String nativeQuery=query.apply(true);
      try{
        return select(nativeQuery);
      }catch(BoundedGatewayClient.ProviderFailure failure){
        // A syntax/feature rejection can select the portable dialect. The transport
        // still owns 429, Retry-After, timeouts, admission and every physical send.
        if(!nativeQuery.contains(" bif:contains ") || !Set.of("PROVIDER_HTTP_400","PROVIDER_HTTP_422")
            .contains(failure.decision().code()))throw failure;
        var result=select(query.apply(false));
        portableFullText=true;
        return result;
      }
    }

    @Override public JsonNode select(String query){
      if(remaining()==0)throw new SchemaGovHLazy.QueryLimit();
      sent++;
      URI endpoint=underGateway(cfg.searchPath());
      String form="query="+enc(query)+"&format="+enc("application/sparql-results+json");
      var response=client.postForm(cfg.gatewayBaseUrl(),endpoint,form,timeout(deadline),cfg.maxResponseBytes(),JSON,traffic);
      try {
        JsonNode root=json.readTree(response.body());
        if(root!=null && root.path("results").path("bindings").isArray())return root.path("results").path("bindings");
      }catch(java.io.IOException invalid){
        throw new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID",invalid);
      }
      throw new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID");
    }
  }

  private String diagnosticNamespace(String resource){
    if(resource.length()>2048)return null;
    URI uri;
    try {uri=URI.create(resource);}
    catch(IllegalArgumentException invalid){return null;}
    String host=uri.getHost();
    if(!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
        || host==null || uri.getRawUserInfo()!=null || uri.getRawQuery()!=null || uri.getPort()!=-1
        || host.equalsIgnoreCase(cfg.gatewayBaseUrl().getHost()))return null;
    // Keep dotted DNS vocabulary names and omit local and literal network addresses.
    String domain=host.toLowerCase(Locale.ROOT);
    if(!domain.matches("(?:[a-z0-9-]+\\.)+[a-z]{2,}") || domain.endsWith(".localhost")
        || domain.endsWith(".local") || domain.endsWith(".internal"))return null;
    int fragment=resource.indexOf('#');
    if(fragment>=0 && resource.lastIndexOf('/')>fragment)return null;
    int delimiter=fragment>=0?fragment:resource.lastIndexOf('/');
    if(fragment<0 && uri.getRawPath().isEmpty())return null;
    String namespace=resource.substring(0,delimiter+1);
    // The local term, including anything after a fragment delimiter, is never recorded.
    return namespace.indexOf('@')<0 && namespace.indexOf('%')<0
        && namespace.codePoints().noneMatch(Character::isISOControl) ? namespace : null;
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
  record SearchTerms(List<String> terms,int minMatchedWords){}

  static SearchTerms searchTerms(String intent){
    return searchTerms(intent,SchemaGovProperties.DEFAULT_MAX_SEARCH_WORDS,SchemaGovProperties.DEFAULT_MIN_MATCHED_WORDS);
  }

  static SearchTerms searchTerms(String intent,int wordLimit,int configuredMinimum){
    var concepts=List.copyOf(ItalianDiscoveryText.concepts(intent,wordLimit));
    return new SearchTerms(concepts,concepts.size()<3?1:Math.min(concepts.size(),configuredMinimum));
  }

  static String query(Query q){return standaloneQuery(q,searchTerms(q.intent()),null);}

  private static String standaloneQuery(Query q,SearchTerms search,SchemaGovSparql sparql){
    var concepts=new LinkedHashSet<>(search.terms());
    String graph=sparql==null?"":" FROM "+sparql.graph();
    String scope=sparql==null?"":" "+sparql.scope("?resource",SchemaGovHLazy.dataColumn(q));
    String header=SchemaGovSparql.PREFIXES+"SELECT DISTINCT ?resource ?label ?comment ?range ?coverage ?labelHits ?exactPhrase ?languageOrder"
        +graph+" WHERE { "+artifactPattern(q.artifactType())+" FILTER(isIRI(?resource))"+scope;
    if(concepts.isEmpty())return header+" FILTER(false) } LIMIT 50";
    String label=SchemaGovSparql.normalizedText("COALESCE(?label,\"\")");
    String comment=SchemaGovSparql.normalizedText("COALESCE(?comment,\"\")");
    String local=SchemaGovSparql.normalizedText("REPLACE(STR(?resource),\"^.*[/#]\",\"\")");
    var labelHits=new ArrayList<String>();
    var hits=new ArrayList<String>();
    for(var concept:concepts){
      var alternatives=ItalianDiscoveryText.conceptAlternatives(Set.of(concept));
      String labelMatch=SchemaGovSparql.tokenMatch("?labelText",alternatives);
      String commentMatch=SchemaGovSparql.tokenMatch("?commentText",alternatives);
      String localMatch=SchemaGovSparql.tokenMatch("?localText",alternatives);
      labelHits.add("IF("+labelMatch+",1,0)");
      hits.add("IF("+labelMatch+" || "+localMatch+" || "+commentMatch+",1,0)");
    }
    String language="0";
    for(int i=q.preferredLanguages().size()-1;i>=0;i--){
      language="IF(LCASE(LANG(COALESCE(?label,\"\")))="+sparqlLiteral(q.preferredLanguages().get(i))+","
          +(q.preferredLanguages().size()-i)+","+language+")";
    }
    var phrase=ItalianDiscoveryText.tokens(q.intent());
    // Keep stop words in the exact label comparison, while excluding them from token coverage.
    String exact=phrase.size()<=4
        ?"IF(?labelText="+sparqlLiteral(String.join(" ",phrase))+",1,0)":"0";
    return header+" OPTIONAL { ?resource rdfs:label|skos:prefLabel|skos:altLabel ?label . FILTER(isLiteral(?label)) }"
        +" OPTIONAL { ?resource rdfs:comment|skos:definition ?comment . FILTER(isLiteral(?comment)) }"
        +" OPTIONAL { ?resource rdfs:range ?range . FILTER(isIRI(?range)) }"
        +" BIND("+label+" AS ?labelText) BIND("+comment+" AS ?commentText) BIND("+local+" AS ?localText)"
        +" BIND("+String.join(" + ",labelHits)+" AS ?labelHits)"
        +" BIND("+String.join(" + ",hits)+" AS ?coverage) FILTER(?coverage >= "+search.minMatchedWords()+")"
        +" BIND("+exact+" AS ?exactPhrase) BIND("+language+" AS ?languageOrder)"
        +" } ORDER BY DESC(?coverage) DESC(?labelHits) DESC(?exactPhrase) STRLEN(?labelText) DESC(?languageOrder)"
        +" ?resource ?label ?comment ?range LIMIT 50";
  }

  private static String artifactPattern(String type){
    return switch(type){
      case "CLASS"->"?resource a owl:Class .";
      case "PROPERTY"->"VALUES ?kind { owl:ObjectProperty owl:DatatypeProperty } ?resource a ?kind .";
      case "RELATIONSHIP"->"?resource a owl:ObjectProperty .";
      case "CONCEPT"->"?resource a skos:Concept .";
      case "VOCABULARY"->"?resource a skos:ConceptScheme .";
      case "ONTOLOGY"->"?resource a owl:Ontology .";
      default->throw new IllegalArgumentException("unsupported artifact type");
    };
  }

  static String sparqlLiteral(String term){
    return org.apache.jena.riot.out.NodeFmtLib.strNT(org.apache.jena.graph.NodeFactory.createLiteralString(term));
  }
  private URI underGateway(String path){URI u=cfg.gatewayBaseUrl().resolve(path);BoundedGatewayClient.requireSameOrigin(cfg.gatewayBaseUrl(),u);return u;}
  private static String enc(String v){return URLEncoder.encode(v,StandardCharsets.UTF_8);}
}

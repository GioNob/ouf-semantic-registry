package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.domain.DiscoveryText;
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
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.out.NodeFmtLib;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class LiveCatalogProvider implements NamespaceFilteredDiscoveryProvider,
    it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.GatewayCatalog {
  @Override public void probe(Instant deadline){probe(deadline,null);}

  public Set<DiscoveryTraffic.Route> requiredRoutes(DiscoveryTraffic.Route route){
    return route==null?java.util.EnumSet.allOf(DiscoveryTraffic.Route.class):Set.of(route);
  }

  @Override public void probe(Instant deadline,DiscoveryTraffic.Route route){
    probe(deadline,route,DiscoveryTraffic.NONE);
  }

  @Override public void probe(Instant deadline,DiscoveryTraffic.Route route,DiscoveryTraffic traffic){
    deadline=boundedDeadline(deadline);
    var required=requiredRoutes(route);
    if(required.contains(DiscoveryTraffic.Route.search))probeSearch(deadline,traffic);
    if(required.contains(DiscoveryTraffic.Route.fetch)){
      var rdf=fetch(cfg.probeResource(),deadline,traffic);
      var model=new SafeRdfParser().model(rdf.body(),rdf.mediaType());
      try{
        if(!model.contains(model.getResource(cfg.probeResource()),null))
          throw new BoundedGatewayClient.ProviderFailure("PROVIDER_REQUEST_REJECTED");
      }finally{model.close();}
    }
  }

  private void probeSearch(Instant deadline,DiscoveryTraffic traffic){
    var q=new Query("PROPERTY",cfg.probeTerm(),List.of(),deadline);
    var terms=searchTerms(q.intent(),cfg.maxSearchWords(),cfg.minMatchedWords());
    var groups=ItalianDiscoveryText.groups(q.intent(),cfg.maxSearchWords());
    var rows=new QueryCalls(deadline,traffic).fullText(bif->standaloneQuery(q,terms,groups,bif));
    if(rows.size()<=50)for(var row:rows)
      if(cfg.probeResource().equals(row.path("resource").path("value").textValue()))return;
    throw new BoundedGatewayClient.ProviderFailure("LIVE_CATALOG_SPARQL_RESULT_INVALID");
  }

  public static final String FETCH_DENIED="CANDIDATE_FETCH_DENIED";
  private static final Logger LOG=LoggerFactory.getLogger(LiveCatalogProvider.class);
  private static final Set<String> JSON=Set.of("application/json","application/sparql-results+json");
  private static final Set<String> RDF=Set.of("text/turtle");
  // During a required GET these statuses can describe the supplied resource or URI.
  private static final Set<String> RESOURCE_DENIALS=Set.of("PROVIDER_HTTP_400","PROVIDER_HTTP_404",
      "PROVIDER_HTTP_406","PROVIDER_HTTP_409","PROVIDER_HTTP_410","PROVIDER_HTTP_414","PROVIDER_HTTP_422","PROVIDER_HTTP_451");
  // A denied URI does not use a candidate slot; total fetch attempts stay bounded.
  private static final int MAX_ATTEMPT_FACTOR=3;
  private static final Pattern WORD=Pattern.compile("[\\p{L}\\p{Nd}][\\p{L}\\p{M}\\p{Nd}_]*");
  private final LiveCatalogProperties cfg;private final BoundedGatewayClient client;private final ObjectMapper json;private final Clock clock;
  private final String configurationIdentity;
  private final LiveCatalogSparql sparql;
  private final LiveCatalogHLazy hLazy;
  private volatile boolean portableFullText;
  public LiveCatalogProvider(LiveCatalogProperties cfg,ObjectMapper json,GatewayOAuthProperties auth){
    this(cfg,json,auth,Optional.empty());
  }
  public LiveCatalogProvider(LiveCatalogProperties cfg,ObjectMapper json,GatewayOAuthProperties auth,
      Optional<RateLimitOriginVerifier> verifier){
    this(cfg,new BoundedGatewayClient(cfg.connectTimeout(),new ClientCredentialsTokenSource(auth,json),
        verifier.orElse(RateLimitOriginVerifier.UNATTESTED)),json,Clock.systemUTC(),
        gatewayIdentity(auth,verifier.orElse(RateLimitOriginVerifier.UNATTESTED)));
  }

  void configureTls(org.springframework.boot.ssl.SslBundles bundles) {
    client.configureTls(bundles);
  }

  void validateLocalCredentials() {
    client.validateLocalCredentials();
  }

  private static String gatewayIdentity(GatewayOAuthProperties auth,RateLimitOriginVerifier verifier){
    // Hash only configuration references. Never open the credential or acquire a token here.
    var fields=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode()
        .add(auth.enabled()).add(Objects.toString(auth.tokenEndpoint(),null)).add(auth.clientId())
        .add(Objects.toString(auth.clientSecretFile(),null)).add(auth.scope())
        .add(Objects.toString(auth.requestTimeout(),null)).add(Objects.toString(auth.refreshSkew(),null))
        .add(auth.maxResponseBytes()).add(verifier.configurationIdentity());
    try{
      return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
          .digest(fields.toString().getBytes(StandardCharsets.UTF_8)));
    }catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
  }
  // Existing package-local HTTP fixtures cannot become a production anonymous provider.
  LiveCatalogProvider(LiveCatalogProperties cfg,ObjectMapper json){this(cfg,fixtureClient(cfg),json,Clock.systemUTC());}
  private static BoundedGatewayClient fixtureClient(LiveCatalogProperties cfg){
    URI base=cfg.gatewayBaseUrl();
    if(base==null || !Set.of("127.0.0.1","localhost").contains(base.getHost()))throw new BoundedGatewayClient.ProviderFailure("GATEWAY_AUTH_REQUIRED");
    return new BoundedGatewayClient(cfg.connectTimeout());
  }
  LiveCatalogProvider(LiveCatalogProperties cfg,BoundedGatewayClient client,ObjectMapper json,Clock clock){
    this(cfg,client,json,clock,"fixture");
  }
  private LiveCatalogProvider(LiveCatalogProperties cfg,BoundedGatewayClient client,ObjectMapper json,Clock clock,String gateway){
    this.configurationIdentity=cfg+"|"+gateway;
    client.expectCatalog(cfg.id(),cfg.authority());
    this.cfg=cfg;this.client=client;this.json=json;this.clock=clock;
    this.sparql=new LiveCatalogSparql(cfg);
    this.hLazy=new LiveCatalogHLazy(cfg,sparql,clock);
  }
  public String providerId(){return cfg.id();}
  public boolean admitsEvidence(String name,String trust,String iri){
    return cfg.name().equals(name) && cfg.authority().equals(trust) && hLazy.admits(iri,true);
  }
  @Override public String displayName(){return cfg.name();}
  @Override public boolean eligible(Context context){return MeaningTerms.eligible(context,cfg.maxSearchWords());}
  @Override public int order(){return cfg.order();}
  @Override public int concurrency(){return cfg.concurrency();}
  @Override public String configurationIdentity(){return configurationIdentity;}
  @Override public FilteredResult searchWithNamespaceFilter(Query q){
    return searchWithNamespaceFilter(q,DiscoveryTraffic.NONE);
  }
  @Override public FilteredResult searchWithNamespaceFilter(Query local,DiscoveryTraffic traffic){
    Query q=MeaningTerms.external(local,cfg.maxSearchWords());
    if(q==null)return new FilteredResult(new SearchResult(List.of(),0,0,0,new SearchDiagnostics(
        "MEANING_TERMS_REQUIRED","Per la ricerca dal vivo servono da una a tre parole di significato.",0,List.of())),0);
    var deadline=boundedDeadline(q.deadline());
    var calls=new QueryCalls(deadline,traffic);
    List<LiveCatalogRanking.Match> matches;
    SearchDiagnostics diagnostics=null;
    if(q.context().rowClass()!=null){
      var result=hLazy.search(q,calls);
      matches=result.matches();
      diagnostics=result.diagnostics();
    }else{
      var search=searchTerms(q.intent(),cfg.maxSearchWords(),cfg.minMatchedWords());
      if(search.terms().isEmpty()){
        LOG.debug("LIVE_CATALOG_NO_SEARCH_WORDS");
        return new FilteredResult(new SearchResult(List.of(),0,0,0,noCandidate(calls.sent())),0);
      }
      try{
        var groups=ItalianDiscoveryText.groups(q.intent(),cfg.maxSearchWords());
        matches=LiveCatalogRanking.rank(calls.fullText(bif->standaloneQuery(q,search,groups,bif)),q,
            cfg.maxSearchWords(),cfg.minMatchedWords(),cfg.hLazy());
      }catch(LiveCatalogHLazy.QueryLimit exhausted){
        return new FilteredResult(new SearchResult(List.of(),0,calls.invalidBindings,0,new SearchDiagnostics(
            LiveCatalogHLazy.LIMIT_CODE,LiveCatalogHLazy.LIMIT_MESSAGE,calls.sent(),List.of())),0);
      }
      if(matches.isEmpty()){
        LOG.debug("LIVE_CATALOG_NO_MATCH queryWords={} minMatchedWords={}",search.terms().size(),search.minMatchedWords());
        diagnostics=noCandidate(calls.sent());
      }
    }
    // Fetch required descriptions first so optional metadata cannot starve a later candidate.
    record Fetched(LiveCatalogRanking.Match match,BoundedGatewayClient.Response body,OntologyProvenance.Description description){}
    var descriptions=new ArrayList<Fetched>();
    boolean dataColumn=LiveCatalogHLazy.dataColumn(q);
    var evidence=new OntologyProvenance(Math.min(cfg.maxResponseBytes(),65536),cfg::admitsOntology,traffic);
    record Identity(String uri,String type){}
    var seen=new HashSet<Identity>();
    var excludedNamespaces=new LinkedHashMap<String,Integer>();
    int attempted=0,namespaceExcluded=0,denied=0,invalid=0,bound=0;
    boolean truncated=q.context().rowClass()==null && calls.bindingCount==50;
    for(var match:matches){
      String uri=match.uri();
      if(!seen.add(new Identity(uri,match.artifactType()==null?q.artifactType():match.artifactType())))continue;
      if(!hLazy.admits(uri,dataColumn)){
        namespaceExcluded++;
        String namespace=diagnosticNamespace(uri);
        if(namespace!=null)NamespaceFilteredDiscoveryProvider.countNamespace(excludedNamespaces,namespace,1);
        traffic.excluded();
        continue;
      }
      if(descriptions.size()>=cfg.maxCandidates() || attempted>=cfg.maxCandidates()*MAX_ATTEMPT_FACTOR){
        truncated=true;
        continue;
      }
      attempted++;
      try {
        var body=fetch(uri,deadline,traffic);
        descriptions.add(new Fetched(match,body,evidence.inspectOutgoing(uri,body)));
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
    var cutoff=deadline.minusSeconds(1);
    for(var entry:descriptions){
      var match=entry.match();
      var body=entry.body();
      if(Thread.currentThread().isInterrupted())throw new BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
      var metadata=clock.instant().isBefore(cutoff)?evidence.read(entry.description(),link->fetch(link,cutoff,traffic)):
          new OntologyProvenance.Evidence(null,entry.description().labels(),List.of("ONTOLOGY_PROVENANCE_UNAVAILABLE"));
      String artifactType=match.artifactType()==null?q.artifactType():match.artifactType();
      candidates.add(new Candidate(match.uri(),match.uri(),artifactType,cfg.authority(),match.score(),match.reasons(cfg.name()),metadata.gaps(),
          body.body(),body.mediaType(),metadata.triples(),metadata.labels(),providerId(),displayName()));
    }
    boolean partial=diagnostics!=null && LiveCatalogHLazy.LIMIT_CODE.equals(diagnostics.code());
    if(candidates.isEmpty() && denied>0 && !partial){
      diagnostics=new SearchDiagnostics(FETCH_DENIED,
          "Il recupero RDF è stato negato per uno o più termini pertinenti.",calls.sent(),
          diagnostics==null?List.of():diagnostics.lowConfidence());
    }
    if(truncated){
      String note="Ricerca troncata al limite dei candidati o dei recuperi RDF.";
      diagnostics=local.context().origin()!=null || diagnostics==null || diagnostics.code()==null
          ?new SearchDiagnostics("RDF_SELECTION_TRUNCATED",note,calls.sent(),
              diagnostics==null?List.of():diagnostics.lowConfidence())
          :new SearchDiagnostics(diagnostics.code(),diagnostics.explanation()+" "+note,calls.sent(),diagnostics.lowConfidence());
    }
    if(calls.oversizedIris>0){
      String note="IRI_TOO_LONG: "+calls.oversizedIris+" risultati oltre 2048 byte UTF-8.";
      diagnostics=diagnostics==null || diagnostics.code()==null || DiscoveryLexicalRanking.NO_CANDIDATE.equals(diagnostics.code())
          ?new SearchDiagnostics("IRI_TOO_LONG",note,calls.sent(),diagnostics==null?List.of():diagnostics.lowConfidence())
          :new SearchDiagnostics(diagnostics.code(),diagnostics.explanation()+" "+note,calls.sent(),diagnostics.lowConfidence());
    }
    return new FilteredResult(new SearchResult(candidates,denied,invalid+calls.invalidBindings+evidence.invalidText(),bound,diagnostics),
        namespaceExcluded+evidence.namespaceExcluded(),excludedNamespaces);
  }

  private static SearchDiagnostics noCandidate(int queries){
    return new SearchDiagnostics(DiscoveryLexicalRanking.NO_CANDIDATE,
        "Nessun termine supera la soglia di pertinenza.",queries,List.of());
  }

  private final class QueryCalls implements LiveCatalogHLazy.Queries {
    private final Instant deadline;
    private final DiscoveryTraffic traffic;
    private int sent, invalidBindings, oversizedIris, bindingCount;

    QueryCalls(Instant deadline,DiscoveryTraffic traffic){this.deadline=deadline;this.traffic=traffic;}

    @Override public boolean globalOnly(){return traffic.globalSearchOnly();}
    @Override public int remaining(){return cfg.hLazy().maxQueries()-sent;}
    @Override public int sent(){return sent;}

    @Override public JsonNode fullText(Function<Boolean,String> query){
      if(portableFullText || globalOnly())return select(query.apply(false));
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
      if(remaining()==0)throw new LiveCatalogHLazy.QueryLimit();
      sent++;
      URI endpoint=underGateway(cfg.searchPath());
      String form="query="+enc(query)+"&format="+enc("application/sparql-results+json");
      if(form.length()>cfg.maxRequestBytes())throw new BoundedGatewayClient.ProviderFailure("INTENT_INVALID");
      traffic.operation(DiscoveryTraffic.Route.search);
      var response=client.postForm(cfg.gatewayBaseUrl(),endpoint,form,timeout(deadline),cfg.maxResponseBytes(),JSON,traffic);
      try {
        JsonNode root=json.readTree(response.body());
        if(root!=null && root.path("results").path("bindings").isArray()){
          traffic.succeeded(DiscoveryTraffic.Route.search);
          // Validate the entire binding before ranking, namespace accounting or another GET.
          bindingCount=root.path("results").path("bindings").size();
          var accepted=json.createArrayNode();
          for(var row:root.path("results").path("bindings")){
            if(!DiscoveryText.valid(row)){invalidBindings++;continue;}
            String key=row.has("resource")?"resource":row.has("k")?"k":"p";
            if(!LiveCatalogProperties.fitsIri(row.path(key).path("value").asText(""))){
              oversizedIris++;
              continue;
            }
            accepted.add(row);
          }
          return accepted;
        }
      }catch(java.io.IOException invalid){
        throw new BoundedGatewayClient.ProviderFailure("LIVE_CATALOG_SPARQL_RESULT_INVALID",invalid);
      }
      throw new BoundedGatewayClient.ProviderFailure("LIVE_CATALOG_SPARQL_RESULT_INVALID");
    }
  }

  private String standaloneQuery(Query q,SearchTerms search,List<ItalianDiscoveryText.Group> groups,boolean bif){
    String scope=sparql.scope("?resource",LiveCatalogHLazy.dataColumn(q));
    String body=standaloneBody(q,search,scope);
    String relevance="";
    if(!groups.isEmpty()){
      relevance=" OPTIONAL { SELECT ?resource (MAX(?fullTextScore) AS ?providerScore)"
          +" (GROUP_CONCAT(DISTINCT IF(?p IN (rdfs:comment,skos:definition),STR(?searchLiteral),\"\");separator=\" \" )"
          +" AS ?matchedComment) WHERE { "+artifactPattern(q.artifactType())+" "
          +"?resource ?p ?searchLiteral . FILTER(isLiteral(?searchLiteral))"
          +" FILTER(?p IN (rdfs:label, rdfs:comment, skos:prefLabel, skos:definition)) "
          +scope+" "
          +LiveCatalogSparql.fullText("?searchLiteral",ItalianDiscoveryText.searchAlternatives(groups),bif,"?fullTextScore",true)
          +" } GROUP BY ?resource }";
    }
    String rankEvidence=relevance+(groups.isEmpty()?" BIND(0 AS ?score) FILTER(?legacyMatch)":
        " BIND(IF(?legacyMatch,1,0) + COALESCE(?providerScore/(1+?providerScore),0) AS ?score)"
            +" FILTER(?legacyMatch || BOUND(?providerScore))");
    return body+LiveCatalogSparqlOrder.sparqlOrder(q,search,rankEvidence,groups.isEmpty()?"":"DESC(?score) ");
  }

  private String diagnosticNamespace(String resource){
    if(!LiveCatalogProperties.fitsIri(resource))return null;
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
    if(!cfg.admitsOntology(resource) || enc(resource).length()+4>cfg.maxRequestBytes())
      throw new BoundedGatewayClient.ProviderFailure("PROVIDER_REQUEST_REJECTED");
    traffic.operation(DiscoveryTraffic.Route.fetch);
    var response=client.get(cfg.gatewayBaseUrl(),underGateway(cfg.fetchPath()+"?uri="+enc(resource)),
        timeout(deadline),cfg.maxResponseBytes(),RDF,traffic,resource);
    traffic.succeeded(DiscoveryTraffic.Route.fetch);
    return response;
  }
  // All queries and RDF reads for one catalog share its allowance.
  private Instant boundedDeadline(Instant lease){
    var limit=clock.instant().plus(cfg.requestTimeout());
    return limit.isBefore(lease)?limit:lease;
  }
  private Duration timeout(Instant deadline){
    if(Thread.currentThread().isInterrupted())throw new BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
    var remaining=Duration.between(clock.instant(),deadline);
    if(remaining.toMillis()<1)throw new BoundedGatewayClient.ProviderFailure("PROVIDER_TIMEOUT");
    return remaining.compareTo(cfg.requestTimeout())<0?remaining:cfg.requestTimeout();
  }
  record SearchTerms(List<String> terms,boolean byWords,int minMatchedWords){
    SearchTerms(List<String> terms,boolean byWords){
      this(terms,byWords,minimum(terms.size(),LiveCatalogProperties.DEFAULT_MIN_MATCHED_WORDS));
    }

    private static int minimum(int wordCount,int configuredMinimum){
      return wordCount<3?1:Math.min(wordCount,configuredMinimum);
    }
  }

  static SearchTerms searchTerms(String intent){
    return searchTerms(intent,LiveCatalogProperties.DEFAULT_MAX_SEARCH_WORDS,LiveCatalogProperties.DEFAULT_MIN_MATCHED_WORDS);
  }

  static SearchTerms searchTerms(String intent,int wordLimit,int configuredMinimum){
    var words=WORD.matcher(intent).results().map(MatchResult::group).map(word->word.toLowerCase(Locale.ROOT)).toList();
    if(words.size()<=1){
      if((!words.isEmpty() && DiscoveryStopWords.metalinguistic(words.getFirst())) || intent.isBlank()){
        return new SearchTerms(List.of(),false);
      }
      return new SearchTerms(List.of(intent),false);
    }
    var terms=words.stream().filter(word->!DiscoveryStopWords.ignored(word)).distinct().limit(wordLimit).toList();
    return new SearchTerms(terms,true,SearchTerms.minimum(terms.size(),configuredMinimum));
  }

  private String standaloneBody(Query q,SearchTerms search,String scope){
    var terms=search.terms();
    String pattern=artifactPattern(q.artifactType());
    String prefix="PREFIX owl: <http://www.w3.org/2002/07/owl#>\n"
        +"PREFIX skos: <http://www.w3.org/2004/02/skos/core#>\n"
        +"PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>\n"
        +"SELECT DISTINCT ?resource ?label ?descriptionMatchCount ?legacyMatch ?matchedComment ?score FROM "+sparql.graph()+" WHERE { "+pattern+scope
        +" FILTER(isIRI(?resource))";
    if(terms.isEmpty())throw new IllegalArgumentException("Empty catalog search");
    prefix+=" OPTIONAL { ?resource rdfs:label|skos:prefLabel ?label }"
        +" BIND(LCASE(STR(COALESCE(?label,\"\"))) AS ?searchLabel)";
    if(!search.byWords()){
      String term="LCASE("+sparqlLiteral(terms.getFirst())+")";
      // Join only matching descriptions and keep the coverage calculation scalar.
      return prefix+" BIND(IF(CONTAINS(LCASE(STR(COALESCE(?label,?resource))),"+term+"),1,0) AS ?labelMatchCount)"
          +" OPTIONAL { ?resource rdfs:comment|skos:definition ?description ."
          +" FILTER(isLiteral(?description) && CONTAINS(LCASE(STR(?description)),"+term+")) }"
          +" BIND(IF(?labelMatchCount=0 && BOUND(?description),1,0) AS ?descriptionMatchCount)"
          +" BIND(?labelMatchCount + ?descriptionMatchCount >= 1 AS ?legacyMatch)";
    }
    var literals=terms.stream().map(LiveCatalogProvider::sparqlLiteral).toList();
    String labelCount=literals.stream()
        .map(term->"IF(CONTAINS(?searchLabel,"+term+"),1,0)")
        .collect(Collectors.joining(" + "));
    // Virtuoso rejects EXISTS inside BIND. Aggregate once per resource, then score each label separately.
    String descriptionHits=IntStream.range(0,literals.size())
        .mapToObj(i->"(MAX(IF(CONTAINS(?searchDescription,"+literals.get(i)+"),1,0)) AS ?descriptionHit"+i+")")
        .collect(Collectors.joining(" "));
    String descriptionCount=IntStream.range(0,literals.size())
        .mapToObj(i->"IF(CONTAINS(?searchLabel,"+literals.get(i)+"),0,COALESCE(?descriptionHit"+i+",0))")
        .collect(Collectors.joining(" + "));
    return prefix+" BIND("+labelCount+" AS ?labelMatchCount)"
        +" OPTIONAL { SELECT ?resource "+descriptionHits+" WHERE { "+pattern+scope
        +" ?resource rdfs:comment|skos:definition ?description . FILTER(isLiteral(?description))"
        +" BIND(LCASE(STR(?description)) AS ?searchDescription) } GROUP BY ?resource }"
        +" BIND("+descriptionCount+" AS ?descriptionMatchCount)"
        +" BIND(?labelMatchCount + ?descriptionMatchCount AS ?matchCount)"
        +" BIND(?matchCount >= "+search.minMatchedWords()+" AS ?legacyMatch)";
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
    return NodeFmtLib.strNT(NodeFactory.createLiteralString(term));
  }
  private URI underGateway(String path){URI u=cfg.gatewayBaseUrl().resolve(path);BoundedGatewayClient.requireSameOrigin(cfg.gatewayBaseUrl(),u);return u;}
  private static String enc(String v){return URLEncoder.encode(v,StandardCharsets.UTF_8);}
}

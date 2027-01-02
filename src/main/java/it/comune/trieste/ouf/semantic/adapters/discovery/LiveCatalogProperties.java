package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.net.URI;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import org.springframework.boot.context.properties.bind.DefaultValue;

public record LiveCatalogProperties(
    String id, String name, String authority, int order, String profile,
    URI gatewayBaseUrl, String searchPath, String fetchPath,
    String probeTerm, String probeResource,
    List<String> namespacePrefixes, HLazy hLazy,
    @DefaultValue("2s") Duration connectTimeout, @DefaultValue("5s") Duration requestTimeout,
    @DefaultValue("65536") int maxRequestBytes, @DefaultValue("8388608") int maxResponseBytes,
    @DefaultValue("10") int maxCandidates, @DefaultValue("3") int maxSearchWords,
    @DefaultValue("2") int minMatchedWords, @DefaultValue("1") int concurrency) {
  static final int DEFAULT_MAX_SEARCH_WORDS = 3;
  static final int DEFAULT_MIN_MATCHED_WORDS = 2;

  public LiveCatalogProperties {
    if (id==null || !id.matches("[a-z][a-z0-9-]{0,31}") || name==null || name.isBlank()
        || name.length()>100 || name.codePoints().anyMatch(Character::isISOControl)
        || authority==null || !List.of("HIGH","MEDIUM","LOW").contains(authority)
        || order<1 || order>65535 || !"sparql-v1".equals(profile) || hLazy==null
        || gatewayBaseUrl==null || gatewayBaseUrl.getHost()==null || gatewayBaseUrl.getRawUserInfo()!=null
        || gatewayBaseUrl.getPort()==0 || gatewayBaseUrl.getPort()>65535 || gatewayBaseUrl.getRawAuthority().endsWith(":")
        || gatewayBaseUrl.getRawQuery()!=null || gatewayBaseUrl.getRawFragment()!=null
        || !List.of("","/").contains(gatewayBaseUrl.getPath())
        || !route(searchPath) || !route(fetchPath) || searchPath.equals(fetchPath)
        || !timeout(connectTimeout) || !timeout(requestTimeout)
        || maxRequestBytes<1 || maxRequestBytes>65536 || maxResponseBytes<1 || maxResponseBytes>8388608
        || maxCandidates<1 || maxCandidates>LiveCatalogRegistry.MAX_RESULTS || concurrency<1 || concurrency>16)
      throw new IllegalArgumentException("Invalid live catalog configuration");
    if (namespacePrefixes == null || namespacePrefixes.isEmpty() || namespacePrefixes.size() > 32
        || new HashSet<>(namespacePrefixes).size() != namespacePrefixes.size()
        || namespacePrefixes.stream().anyMatch(prefix -> !validPrefix(prefix))) {
      throw new IllegalArgumentException("Invalid live namespace-prefixes");
    }
    namespacePrefixes = List.copyOf(namespacePrefixes);
    if (!MeaningTerms.word(probeTerm) || DiscoveryStopWords.metalinguistic(probeTerm.toLowerCase(java.util.Locale.ROOT)) || probeResource==null || !identifier(namespacePrefixes,probeResource))
      throw new IllegalArgumentException("Invalid live catalog probe");
    if (maxSearchWords < 1 || maxSearchWords > 3 || minMatchedWords < 1 || minMatchedWords > 3) {
      throw new IllegalArgumentException("Invalid live search word limits (expected 1 to 3)");
    }
  }

  private static boolean route(String path){
    return path!=null && path.matches("(?:/[A-Za-z0-9_~-]+)+");
  }

  private static boolean timeout(Duration value){
    return value!=null && value.toMillis()>0 && value.compareTo(Duration.ofSeconds(30))<=0;
  }

  private static boolean validPrefix(String prefix) {
    if (prefix == null || !(prefix.endsWith("/") || prefix.endsWith("#"))
        || !fitsIri(prefix)
        || prefix.codePoints().anyMatch(c -> Character.isISOControl(c)
            || (c >= 0xD800 && c <= 0xDFFF))) return false;
    try {
      // URI also rejects spaces, forbidden IRI delimiters and malformed percent escapes.
      URI iri = URI.create(prefix);
      return web(iri);
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  private static boolean web(URI iri){
    return iri.getHost()!=null && iri.getRawUserInfo()==null && iri.getRawQuery()==null
        && ("https".equals(iri.getScheme()) || "http".equals(iri.getScheme()));
  }

  static boolean fitsIri(String uri){
    return uri.length()<=2048 && uri.getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=2048;
  }

  boolean admits(String uri) { return identifier(namespacePrefixes,uri); }

  boolean admitsOntology(String uri){
    if(!uri.endsWith("/"))return admits(uri);
    return namespacePrefixes.stream().anyMatch(prefix->uri.startsWith(prefix)
        && fitsIri(uri) && identifier(List.of(prefix),uri.substring(0,uri.length()-1)));
  }

  private static boolean identifier(List<String> prefixes,String uri){
    if(!fitsIri(uri))return false;
    for(String prefix:prefixes)if(uri.startsWith(prefix)){
      String local=uri.substring(prefix.length());
      if(local.matches("[\\p{L}\\p{N}_-]+(?:[/#.-][\\p{L}\\p{N}_-]+){0,7}"))return true;
    }
    return false;
  }

  public record HLazy(
      URI graph,
      @DefaultValue("24h") Duration profileTtl,
      @DefaultValue("6") int maxQueries,
      List<String> metadataPrefixes,
      @DefaultValue("4.5") double acceptThreshold,
      @DefaultValue("5.0") double localThreshold,
      @DefaultValue Scoring scoring) {
    public HLazy {
      if(metadataPrefixes==null)metadataPrefixes=List.of();
      if(graph==null || !web(graph) || graph.toString().length()>2048 || graph.getRawUserInfo()!=null
          || !bounded(profileTtl,Duration.ofDays(7)) || maxQueries<1 || maxQueries>6
          || metadataPrefixes.size()>32 || new HashSet<>(metadataPrefixes).size()!=metadataPrefixes.size()
          || metadataPrefixes.stream().anyMatch(prefix->!validPrefix(prefix))
          || !Double.isFinite(acceptThreshold) || acceptThreshold<=0 || acceptThreshold>100
          || !Double.isFinite(localThreshold) || localThreshold<acceptThreshold || localThreshold>100 || scoring==null)
        throw new IllegalArgumentException("Invalid live h-lazy settings");
      metadataPrefixes=List.copyOf(metadataPrefixes);
    }

    private static boolean bounded(Duration value,Duration maximum){
      return value!=null && !value.isNegative() && value.compareTo(maximum)<=0;
    }
  }

  public record Scoring(@DefaultValue("3.0") double labelCoverage,@DefaultValue("1.5") double labelPrecision,
      @DefaultValue("1.5") double localName,@DefaultValue("1.0") double comment,
      @DefaultValue("0.5") double missingHeadFactor,@DefaultValue("0.8") double datatypeBonus,
      @DefaultValue("0.3") double objectWithoutValuesPenalty,
      @DefaultValue("1.5") double inversePenalty,@DefaultValue("1.0") double directDomainBonus,
      @DefaultValue("0.8") double relatedDomainBonus,@DefaultValue("0.6") double thingDomainBonus,
      @DefaultValue("0.8") double outsideProfilePenalty,
      @DefaultValue("0.08") double descriptionFactor,@DefaultValue("0.25") double sampleTypeWeight) {
    static final Scoring DEFAULT=new Scoring(3,1.5,1.5,1,.5,.8,.3,1.5,1,.8,.6,.8,.08,.25);

    public Scoring {
      for(double weight:new double[]{labelCoverage,labelPrecision,localName,comment,missingHeadFactor,datatypeBonus,
          objectWithoutValuesPenalty,inversePenalty,directDomainBonus,relatedDomainBonus,
          thingDomainBonus,outsideProfilePenalty,sampleTypeWeight}){
        if(!Double.isFinite(weight) || weight<0 || weight>100)throw new IllegalArgumentException("Invalid live scoring weight");
      }
      if(missingHeadFactor>1 || !Double.isFinite(descriptionFactor) || descriptionFactor<0 || descriptionFactor>1)
        throw new IllegalArgumentException("Invalid live scoring factor");
    }
  }
}

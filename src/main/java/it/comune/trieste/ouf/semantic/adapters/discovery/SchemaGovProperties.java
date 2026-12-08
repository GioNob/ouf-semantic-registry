package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.net.URI;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("ouf.semantic.providers.schema-gov")
public record SchemaGovProperties(boolean enabled, URI gatewayBaseUrl, String searchPath,
                                  String fetchPath, Duration connectTimeout,
                                  Duration requestTimeout, int maxResponseBytes,
                                  int maxCandidates, int maxAttempts,
                                  Duration retryBackoff, int circuitFailureThreshold,
                                  Duration circuitOpenDuration, List<String> namespacePrefixes,
                                  @DefaultValue("8") int maxSearchWords,
                                  @DefaultValue("2") int minMatchedWords,
                                  @DefaultValue HLazy hLazy) {
  static final int DEFAULT_MAX_SEARCH_WORDS = 8;
  static final int DEFAULT_MIN_MATCHED_WORDS = 2;

  public SchemaGovProperties(boolean enabled, URI gatewayBaseUrl, String searchPath, String fetchPath,
      Duration connectTimeout, Duration requestTimeout, int maxResponseBytes, int maxCandidates,
      int maxAttempts, Duration retryBackoff, int circuitFailureThreshold, Duration circuitOpenDuration,
      List<String> namespacePrefixes) {
    this(enabled, gatewayBaseUrl, searchPath, fetchPath, connectTimeout, requestTimeout, maxResponseBytes,
        maxCandidates, maxAttempts, retryBackoff, circuitFailureThreshold, circuitOpenDuration,
        namespacePrefixes, DEFAULT_MAX_SEARCH_WORDS, DEFAULT_MIN_MATCHED_WORDS);
  }

  public SchemaGovProperties(boolean enabled, URI gatewayBaseUrl, String searchPath, String fetchPath,
      Duration connectTimeout, Duration requestTimeout, int maxResponseBytes, int maxCandidates,
      int maxAttempts, Duration retryBackoff, int circuitFailureThreshold, Duration circuitOpenDuration,
      List<String> namespacePrefixes,int maxSearchWords,int minMatchedWords) {
    this(enabled,gatewayBaseUrl,searchPath,fetchPath,connectTimeout,requestTimeout,maxResponseBytes,
        maxCandidates,maxAttempts,retryBackoff,circuitFailureThreshold,circuitOpenDuration,namespacePrefixes,
        maxSearchWords,minMatchedWords,HLazy.DEFAULT);
  }

  @ConstructorBinding
  public SchemaGovProperties {
    if (namespacePrefixes == null || namespacePrefixes.isEmpty() || namespacePrefixes.size() > 32
        || new HashSet<>(namespacePrefixes).size() != namespacePrefixes.size()
        || namespacePrefixes.stream().anyMatch(prefix -> !validPrefix(prefix))) {
      throw new IllegalArgumentException("Invalid schema-gov namespace-prefixes");
    }
    namespacePrefixes = List.copyOf(namespacePrefixes);
    if (maxSearchWords < 1 || maxSearchWords > 16 || minMatchedWords < 1 || minMatchedWords > 16) {
      throw new IllegalArgumentException("Invalid schema-gov search word limits (expected 1 to 16)");
    }
  }

  private static boolean validPrefix(String prefix) {
    if (prefix == null || !(prefix.endsWith("/") || prefix.endsWith("#"))
        || prefix.codePointCount(0, prefix.length()) > 2048
        || prefix.codePoints().anyMatch(c -> Character.isISOControl(c)
            || (c >= 0xD800 && c <= 0xDFFF))) return false;
    try {
      // URI also rejects spaces, forbidden IRI delimiters and malformed percent escapes.
      URI iri = URI.create(prefix);
      return iri.isAbsolute();
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  boolean admits(String uri) {
    return namespacePrefixes.stream().anyMatch(prefix -> uri.startsWith(prefix) && uri.length() > prefix.length());
  }

  public record HLazy(
      @DefaultValue("https://github.com/italia/daf-ontologie-vocabolari-controllati") URI graph,
      @DefaultValue("24h") Duration profileTtl,
      @DefaultValue("6") int maxQueries,
      @DefaultValue({"https://w3id.org/italia/onto/ADMS/","https://w3id.org/italia/onto/NDC/",
          "https://w3id.org/italia/onto/dcatapit/","http://dati.gov.it/onto/dcatapit#"}) List<String> metadataPrefixes,
      @DefaultValue("4.5") double acceptThreshold,
      @DefaultValue("5.0") double localThreshold,
      @DefaultValue Scoring scoring) {
    static final HLazy DEFAULT=new HLazy(URI.create("https://github.com/italia/daf-ontologie-vocabolari-controllati"),
        Duration.ofHours(24),6,List.of("https://w3id.org/italia/onto/ADMS/","https://w3id.org/italia/onto/NDC/",
            "https://w3id.org/italia/onto/dcatapit/","http://dati.gov.it/onto/dcatapit#"),4.5,5,Scoring.DEFAULT);

    public HLazy {
      if(graph==null || !graph.isAbsolute() || graph.toString().length()>2048 || graph.getRawUserInfo()!=null
          || !bounded(profileTtl,Duration.ofDays(7)) || maxQueries<1 || maxQueries>6
          || metadataPrefixes==null || metadataPrefixes.size()>32
          || metadataPrefixes.stream().anyMatch(prefix->!validPrefix(prefix))
          || !Double.isFinite(acceptThreshold) || acceptThreshold<=0 || acceptThreshold>100
          || !Double.isFinite(localThreshold) || localThreshold<acceptThreshold || localThreshold>100 || scoring==null)
        throw new IllegalArgumentException("Invalid schema-gov h-lazy settings");
      metadataPrefixes=List.copyOf(metadataPrefixes);
    }

    private static boolean bounded(Duration value,Duration maximum){
      return value!=null && !value.isNegative() && value.compareTo(maximum)<=0;
    }
  }

  public record Scoring(@DefaultValue("3.0") double labelCoverage,@DefaultValue("1.5") double labelPrecision,
      @DefaultValue("1.5") double localName,@DefaultValue("1.0") double comment,
      @DefaultValue("0.5") double missingHeadFactor,@DefaultValue("0.8") double datatypeBonus,
      @DefaultValue("0.2") double objectWithValuesBonus,@DefaultValue("0.3") double objectWithoutValuesPenalty,
      @DefaultValue("1.5") double inversePenalty,@DefaultValue("1.0") double directDomainBonus,
      @DefaultValue("0.8") double relatedDomainBonus,@DefaultValue("0.6") double thingDomainBonus,
      @DefaultValue("0.8") double outsideProfilePenalty,@DefaultValue("4.5") double rangeEvidence,
      @DefaultValue("1.0") double conceptTypeEvidence,@DefaultValue("6.0") double classValueCoverage,
      @DefaultValue("1.5") double profileClassValueBonus,@DefaultValue("0.5") double globalClassValueBonus,
      @DefaultValue("0.08") double descriptionFactor,@DefaultValue("0.25") double sampleTypeWeight) {
    static final Scoring DEFAULT=new Scoring(3,1.5,1.5,1,.5,.8,.2,.3,1.5,1,.8,.6,.8,4.5,1,6,1.5,.5,.08,.25);

    public Scoring {
      for(double weight:new double[]{labelCoverage,labelPrecision,localName,comment,missingHeadFactor,datatypeBonus,
          objectWithValuesBonus,objectWithoutValuesPenalty,inversePenalty,directDomainBonus,relatedDomainBonus,
          thingDomainBonus,outsideProfilePenalty,rangeEvidence,conceptTypeEvidence,classValueCoverage,
          profileClassValueBonus,globalClassValueBonus,sampleTypeWeight}){
        if(!Double.isFinite(weight) || weight<0 || weight>100)throw new IllegalArgumentException("Invalid schema-gov scoring weight");
      }
      if(missingHeadFactor>1 || !Double.isFinite(descriptionFactor) || descriptionFactor<0 || descriptionFactor>1)
        throw new IllegalArgumentException("Invalid schema-gov scoring factor");
    }
  }
}

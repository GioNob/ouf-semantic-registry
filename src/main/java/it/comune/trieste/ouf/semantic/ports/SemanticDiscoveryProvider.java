package it.comune.trieste.ouf.semantic.ports;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public interface SemanticDiscoveryProvider {
  /** Read-only, without user input or publication. A missing route requires full coverage. */
  interface HealthProbe {
    void probe(Instant deadline);
    default void probe(Instant deadline,DiscoveryTraffic.Route route){probe(deadline);}
    default void probe(Instant deadline,DiscoveryTraffic.Route route,DiscoveryTraffic traffic){probe(deadline,route);}
  }
  interface GatewayCatalog extends HealthProbe {
    java.util.Set<DiscoveryTraffic.Route> requiredRoutes(DiscoveryTraffic.Route route);
    int concurrency();
  }
  String providerId();
  default String displayName(){return providerId();}
  default int order(){return 0;}
  /** Stable, non-secret effective parameters used only as frame digest input. */
  default String configurationIdentity(){return providerId();}
  /** Configured adapters can be disabled without pretending an external search ran. */
  default boolean enabled(){return true;}
  default boolean eligible(Context context){return true;}
  List<Candidate> search(Query query);
  default SearchResult searchWithExclusions(Query query){
    return new SearchResult(search(query),0);
  }
  record SearchResult(List<Candidate> candidates,int fetchDenied,int rdfInvalid,int rdfBound,SearchDiagnostics diagnostics){
    public SearchResult(List<Candidate> candidates,int fetchDenied,int rdfInvalid,int rdfBound){
      this(candidates,fetchDenied,rdfInvalid,rdfBound,null);
    }
    public SearchResult(List<Candidate> candidates,int fetchDenied){this(candidates,fetchDenied,0,0);}
    public SearchResult {
      candidates=List.copyOf(candidates);
      if(fetchDenied<0 || rdfInvalid<0 || rdfBound<0)throw new IllegalArgumentException("negative exclusion count");
    }
  }
  record SearchDiagnostics(String code,String explanation,int sparqlQueries,List<LowConfidence> lowConfidence){
    public SearchDiagnostics { lowConfidence=List.copyOf(lowConfidence); }
  }
  record LowConfidence(String uri,double score,String confidence){}

  record MeaningOrigin(String termsOrigin,java.util.UUID operationId,long classificationGeneration,
                       String searchPolicy,String evidenceHash,String tenantId) {
    public MeaningOrigin {
      if(!"MCP_ONBOARDING_METADATA_V2".equals(termsOrigin) || operationId==null || operationId.equals(new java.util.UUID(0,0))
          || tenantId==null || tenantId.isBlank() || tenantId.length()>256 || tenantId.chars().anyMatch(Character::isISOControl)
          || classificationGeneration<1 || classificationGeneration>9007199254740991L
          || !"CSV_D235_RESIDUAL_V1".equals(searchPolicy) || evidenceHash==null
          || !evidenceHash.matches("sha256:[0-9a-f]{64}"))throw new IllegalArgumentException("MEANING_ORIGIN_DENIED");
    }
  }

  record Context(String rowClass,List<String> sampleValues,
                 @JsonInclude(JsonInclude.Include.NON_NULL) String description,
                 @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> meaningTerms,
                 @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> classTerms,
                 @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean verifiedTerms,
                 @JsonInclude(JsonInclude.Include.NON_NULL) MeaningOrigin origin){
    public Context(String rowClass,List<String> sampleValues,String description,List<String> meaningTerms,
        List<String> classTerms,boolean verifiedTerms){
      this(rowClass,sampleValues,description,meaningTerms,classTerms,verifiedTerms,null);
    }
    public Context(String rowClass,List<String> sampleValues,String description,List<String> meaningTerms,List<String> classTerms){
      this(rowClass,sampleValues,description,meaningTerms,classTerms,false);
    }
    public Context(String rowClass,List<String> sampleValues,String description){
      this(rowClass,sampleValues,description,List.of(),List.of());
    }
    public static final Context EMPTY=new Context(null,List.of());
    public Context(String rowClass,List<String> sampleValues){this(rowClass,sampleValues,null);}
    public Context {
      if(origin!=null && (!verifiedTerms || rowClass!=null || description!=null || sampleValues==null
          || !sampleValues.isEmpty() || meaningTerms==null || meaningTerms.isEmpty()))throw invalid();
      meaningTerms=checked(meaningTerms);
      classTerms=checked(classTerms);
      if(rowClass!=null && (rowClass.isBlank() || rowClass.length()>512
          || rowClass.codePoints().anyMatch(Character::isISOControl)))throw invalid();
      if(sampleValues!=null && (sampleValues.size()>8 || sampleValues.stream().anyMatch(value->
          value==null || value.length()>128 || value.codePoints().anyMatch(Character::isISOControl))))throw invalid();
      rowClass=rowClass==null?null:rowClass.strip();
      sampleValues=sampleValues==null?List.of():sampleValues.stream().map(String::strip)
          .filter(value->!value.isEmpty()).distinct().toList();
      if(description!=null && (description.codePointCount(0,description.length())>500
          || description.codePoints().anyMatch(c->Character.isISOControl(c) && c!='\n' && c!='\r' && c!='\t')))
        throw invalid();
      description=description==null || description.isBlank()?null:description.strip();
      if(rowClass!=null && rowClass.matches("(?s)^[A-Za-z][A-Za-z0-9+.-]*:.*") && rowClassUri(rowClass)==null)
        throw invalid();
    }
    private static List<String> checked(List<String> terms){
      if(terms==null)return List.of();
      if(terms.size()>3 || terms.stream().anyMatch(t->t==null || t.length()>128))throw invalid();
      terms=terms.stream().map(t->java.text.Normalizer.normalize(t,java.text.Normalizer.Form.NFC)).toList();
      if(terms.stream().anyMatch(t->t.length()<2 || t.length()>32
          || !t.matches("\\p{L}+(?:_\\p{L}+)*")))throw invalid();
      return List.copyOf(terms);
    }
    public boolean present(){return !meaningTerms.isEmpty() || !classTerms.isEmpty() || rowClass!=null || !sampleValues.isEmpty() || description!=null;}
    public URI rowClassUri(){return rowClassUri(rowClass);}
    private static URI rowClassUri(String value){
      if(value==null)return null;
      try{
        var uri=URI.create(value);
        if(("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
            && uri.getHost()!=null && uri.getRawUserInfo()==null && uri.getRawQuery()==null)return uri;
      }catch(IllegalArgumentException ignored){}
      return null;
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("SEM_DISCOVERY_CONTEXT_INVALID");}
  }
  record Query(String artifactType,String intent,List<String> preferredLanguages,Instant deadline,Context context){
    public Query {context=Objects.requireNonNullElse(context,Context.EMPTY);}
    public Query(String artifactType,String intent,List<String> preferredLanguages,Instant deadline){
      this(artifactType,intent,preferredLanguages,deadline,Context.EMPTY);
    }
    public Query(String type,String intent,List<String> languages){
      this(type,intent,languages,Instant.now().plusSeconds(120));
    }
  }
  record Candidate(String canonicalUri,String sourceLocation,String artifactType,String trust,double score,
                   List<String> reasons,List<String> gaps,byte[] content,String mediaType,
                   byte[] ontologyProvenance,Map<String,String> labels,String providerId,String providerName){
    public Candidate(String uri,String source,String type,String trust,double score,List<String> reasons,
                     List<String> gaps,byte[] content,String mediaType,byte[] ontology,Map<String,String> labels){
      this(uri,source,type,trust,score,reasons,gaps,content,mediaType,ontology,labels,null,null);
    }
    public Candidate(String uri,String source,String type,String trust,double score,List<String> reasons,
                     List<String> gaps,byte[] content,String mediaType){
      this(uri,source,type,trust,score,reasons,gaps,content,mediaType,null,Map.of());
    }
  }
}


package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogSparql.*;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.*;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;

/** Catalog-local profile cache and ranking. */
final class LiveCatalogHLazy {
  private static final String CLASS=OWL+"Class", OBJECT=OWL+"ObjectProperty", DATATYPE=OWL+"DatatypeProperty";
  private static final int MAX_PROFILE_ROWS=2000, MAX_CACHED_PROFILES=32;
  private static final Comparator<Scored> ORDER=Comparator.comparingDouble(Scored::raw).reversed()
      .thenComparing(item->item.term().uri()).thenComparing(item->item.term().type());
  private final LiveCatalogProperties config;
  private final LiveCatalogProperties.HLazy settings;
  private final LiveCatalogProperties.Scoring weights;
  private final LiveCatalogSparql sparql;
  private final Clock clock;
  private final Map<ProfileKey,CachedProfile> profiles=new LinkedHashMap<>(16,.75f,true);

  LiveCatalogHLazy(LiveCatalogProperties config,LiveCatalogSparql sparql,Clock clock){
    this.config=config;
    this.settings=config.hLazy();
    this.weights=settings.scoring();
    this.sparql=sparql;
    this.clock=clock;
  }

  interface Queries {
    JsonNode fullText(Function<Boolean,String> query);
    JsonNode select(String query);
    default boolean globalOnly(){return false;}
    int remaining();
    int sent();
  }
  static final String LIMIT_CODE="SPARQL_QUERY_BUDGET_EXHAUSTED";
  static final String LIMIT_MESSAGE="Raggiunto il limite di interrogazioni SPARQL. La ricerca è parziale.";
  static final class QueryLimit extends RuntimeException {}
  record Result(List<LiveCatalogRanking.Match> matches,SearchDiagnostics diagnostics){}
  private record Key(String uri,String type){}
  private record Term(String uri,String type,List<String> labels,String comment,int hop,String range){
    Key key(){return new Key(uri,type);}
  }
  private record Profile(Map<String,Term> properties,Map<String,Term> classes){
    static final Profile EMPTY=new Profile(Map.of(),Map.of());
  }
  private record ProfileKey(String rowClass,boolean dataColumn){}
  private record CachedProfile(Profile profile,Instant expiresAt){}
  private record Scored(Term term,double raw,ItalianDiscoveryText.Score text,double adjustments){}
  boolean admits(String uri,boolean dataColumn){
    return config.admits(uri) && (!dataColumn || settings.metadataPrefixes().stream().noneMatch(uri::startsWith));
  }

  Result search(Query query,Queries calls){
    var groups=ItalianDiscoveryText.rankingGroups(query.intent(),config.maxSearchWords());
    var queryGroups=ItalianDiscoveryText.groups(query.intent(),config.maxSearchWords());
    boolean dataColumn=dataColumn(query);
    var context=query.context();
    var pool=new HashMap<Key,Term>();
    boolean profileKnown=false;
    boolean limited=false;
    boolean classUnresolved=false;
    try{
      String rowClass=calls.globalOnly()?null:resolveClass(context,dataColumn,calls);
      classUnresolved=context.rowClass()!=null && rowClass==null;
      var profile=rowClass==null?Profile.EMPTY:profile(rowClass,dataColumn,calls);
      // A cache miss needs two calls. Spend a lone remaining call on global search.
      limited=profile==null;
      profileKnown=rowClass!=null && !limited;
      if(limited)profile=Profile.EMPTY;
      profile.properties().values().stream().filter(term->supports(query,term.type())).forEach(term->pool.put(term.key(),term));
      profile.classes().values().stream().filter(term->supports(query,term.type())).forEach(term->pool.put(term.key(),term));
      var local=rank(query,groups,pool,profileKnown);
      if(!queryGroups.isEmpty() && (local.isEmpty() || !adequate(local.getFirst())
          || local.getFirst().raw()<settings.localThreshold())){
        var global=readText(calls.fullText(bif->sparql.text(queryGroups,types(query),dataColumn,bif)),dataColumn);
        global.forEach(pool::putIfAbsent);
      }
    }catch(QueryLimit exhausted){
      limited=true;
    }
    var ranked=rank(query,groups,pool,profileKnown);
    var matches=ranked.stream().filter(this::adequate).map(item->match(query,item)).toList();
    String code=null, explanation=null;
    if(limited){
      code=LIMIT_CODE;
      explanation=LIMIT_MESSAGE;
    }else if(matches.isEmpty()){
      code=DiscoveryLexicalRanking.NO_CANDIDATE;
      explanation="Nessun termine raggiunge la soglia di accettazione.";
    }else if(classUnresolved){
      code="ROW_CLASS_UNRESOLVED";
      explanation="La classe della riga non è stata risolta. I risultati provengono dalla ricerca globale.";
    }
    var low=ranked.stream().filter(item->!adequate(item) && diagnosticUri(item.term().uri())).limit(3)
        .map(item->new LowConfidence(item.term().uri(),normalize(item.raw()),"low_confidence")).toList();
    return new Result(matches,new SearchDiagnostics(code,explanation,calls.sent(),low));
  }

  private boolean adequate(Scored item){
    return item.raw()>=settings.acceptThreshold() && item.text().head();
  }

  private static boolean diagnosticUri(String value){
    if(!LiveCatalogProperties.fitsIri(value))return false;
    try{
      var uri=URI.create(value);
      return uri.getHost()!=null && uri.getRawQuery()==null && uri.getRawUserInfo()==null
          && Set.of("http","https").contains(uri.getScheme());
    }catch(IllegalArgumentException invalid){
      return false;
    }
  }

  static boolean dataColumn(Query query){
    return switch(query.artifactType()){
      case "PROPERTY","RELATIONSHIP"->true;
      default->false;
    };
  }

  private static String types(Query query){
    return switch(query.artifactType()){
      case "CLASS"->"owl:Class";
      case "PROPERTY"->"owl:ObjectProperty owl:DatatypeProperty owl:Class";
      case "RELATIONSHIP"->"owl:ObjectProperty";
      case "CONCEPT"->"skos:Concept";
      case "VOCABULARY"->"skos:ConceptScheme";
      case "ONTOLOGY"->"owl:Ontology";
      default->throw new IllegalArgumentException("unsupported artifact type");
    };
  }

  private static boolean supports(Query query,String type){
    return switch(query.artifactType()){
      case "CLASS"->CLASS.equals(type);
      case "PROPERTY"->Set.of(CLASS,OBJECT,DATATYPE).contains(type);
      case "RELATIONSHIP"->OBJECT.equals(type);
      default->false;
    };
  }

  private String resolveClass(Context context,boolean dataColumn,Queries calls){
    if(context.rowClass()==null)return null;
    var queryGroups=ItalianDiscoveryText.groups(context.rowClass(),config.maxSearchWords());
    if(queryGroups.isEmpty())return null;
    var groups=ItalianDiscoveryText.rankingGroups(context.rowClass(),config.maxSearchWords());
    return readText(calls.fullText(bif->sparql.text(queryGroups,"owl:Class",dataColumn,bif)),dataColumn).values()
        .stream().filter(term->CLASS.equals(term.type()))
        .map(term->Map.entry(term,ItalianDiscoveryText.score(groups,term.labels(),term.comment(),term.uri(),weights).raw()))
        .filter(item->item.getValue()>=settings.acceptThreshold())
        .sorted(Map.Entry.<Term,Double>comparingByValue().reversed()
            .thenComparingInt(item->item.getKey().labels().stream().mapToInt(String::length).min().orElse(99))
            .thenComparing(item->item.getKey().uri()))
        .map(item->item.getKey().uri()).findFirst().orElse(null);
  }

  private Profile profile(String rowClass,boolean dataColumn,Queries calls){
    var key=new ProfileKey(rowClass,dataColumn);
    synchronized(profiles){
      var cached=profiles.get(key);
      if(cached!=null && clock.instant().isBefore(cached.expiresAt()))return cached.profile();
      profiles.remove(key);
    }
    if(calls.remaining()<2)return null;
    // Do not publish half a profile or hold the cache lock during remote work.
    int separator=Math.max(rowClass.lastIndexOf('/'),rowClass.lastIndexOf('#'));
    String namespace=rowClass.substring(0,separator+1);
    var properties=readProfile(calls.select(sparql.properties(rowClass,namespace,dataColumn)),false,dataColumn);
    var classes=readProfile(calls.select(sparql.classes(namespace,dataColumn)),true,dataColumn);
    var profile=new Profile(Map.copyOf(properties),Map.copyOf(classes));
    if(!settings.profileTtl().isZero()){
      synchronized(profiles){
        profiles.put(key,new CachedProfile(profile,clock.instant().plus(settings.profileTtl())));
        if(profiles.size()>MAX_CACHED_PROFILES)profiles.remove(profiles.keySet().iterator().next());
      }
    }
    return profile;
  }

  private Map<String,Term> readProfile(JsonNode rows,boolean classes,boolean dataColumn){
    if(rows.size()>MAX_PROFILE_ROWS)throw invalid();
    var result=new LinkedHashMap<String,Term>();
    for(var row:rows){
      String uri=required(row,classes?"k":"p");
      if(!admits(uri,dataColumn))continue;
      int hop=classes?1:row.path("h").path("value").asInt(-1);
      if(hop<1 || hop>3)throw invalid();
      String type=classes?CLASS:required(row,"t");
      if(!classes && !Set.of(OBJECT,DATATYPE).contains(type))throw invalid();
      var labels=Arrays.stream(value(row,"labels").split(" \\|\\| ")).filter(s->!s.isBlank()).sorted().toList();
      var term=new Term(uri,type,labels,value(row,"comment"),hop,value(row,"rng"));
      result.merge(uri,term,(previous,next)->previous.hop()<=next.hop()?previous:next);
    }
    return result;
  }

  private Map<Key,Term> readText(JsonNode rows,boolean dataColumn){
    if(rows.size()>400)throw invalid();
    class TextTerm {
      final Set<String> labels=new TreeSet<>(),comments=new TreeSet<>(),ranges=new TreeSet<>();
    }
    var terms=new LinkedHashMap<Key,TextTerm>();
    for(var row:rows){
      String uri=required(row,"resource");
      if(!admits(uri,dataColumn))continue;
      String type=required(row,"t"), predicate=required(row,"p"), literal=required(row,"label");
      var term=terms.computeIfAbsent(new Key(uri,type),key->new TextTerm());
      if((RDFS+"label").equals(predicate) || (SKOS+"prefLabel").equals(predicate))term.labels.add(literal);
      else if((RDFS+"comment").equals(predicate) || (SKOS+"definition").equals(predicate))term.comments.add(literal);
      else throw invalid();
      String range=value(row,"rng");
      if(!range.isEmpty())term.ranges.add(range);
    }
    var result=new LinkedHashMap<Key,Term>();
    terms.forEach((key,term)->result.put(key,new Term(key.uri(),key.type(),List.copyOf(term.labels),String.join(" ",term.comments),0,
        term.ranges.contains(OWL+"Thing")?OWL+"Thing":term.ranges.isEmpty()?"":term.ranges.iterator().next())));
    return result;
  }

  private List<Scored> rank(Query query,List<ItalianDiscoveryText.Group> groups,Map<Key,Term> pool,
      boolean profileKnown){
    var result=new ArrayList<Scored>();
    for(var term:pool.values()){
      var text=ItalianDiscoveryText.score(groups,term.labels(),term.comment(),term.uri(),weights);
      if(text.raw()<=0)continue;
      double adjusted=text.raw();
      if(DATATYPE.equals(term.type()))adjusted+=weights.datatypeBonus();
      if(OBJECT.equals(term.type())){
        adjusted-=weights.objectWithoutValuesPenalty();
        if((OWL+"Thing").equals(term.range()))adjusted-=weights.inversePenalty();
      }
      if(term.hop()==0 && profileKnown)adjusted-=weights.outsideProfilePenalty();
      else if(adjusted>.5){
        adjusted+=switch(term.hop()){
          case 1->weights.directDomainBonus();case 2->weights.relatedDomainBonus();case 3->weights.thingDomainBonus();
          default->0;
        };
      }
      double raw=adjusted;
      result.add(new Scored(term,raw,text,adjusted-text.raw()));
    }
    return result.stream().sorted(ORDER).toList();
  }

  private LiveCatalogRanking.Match match(Query query,Scored item){
    var term=item.term();
    String type=CLASS.equals(term.type())?"CLASS":query.artifactType();
    var score=item.text();
    String reason=String.format(Locale.ITALIAN,
        "H_lazy %.3f, copertura label %.2f, precisione label %.2f, nome locale %.2f, commento %.2f, "
            +"testa %s, correzioni tipo/profilo %+.2f",
        item.raw(),score.labelCoverage(),score.labelPrecision(),score.localName(),score.comment(),
        score.head()?"presente":"assente",item.adjustments());
    return new LiveCatalogRanking.Match(term.uri(),normalize(item.raw()),term.labels().stream().findFirst().orElse(""),"",reason,type);
  }

  private double normalize(double raw){
    double positive=Math.max(0,raw);
    return positive/(positive+settings.acceptThreshold());
  }

  private static String value(JsonNode row,String key){return row.path(key).path("value").asText("");}
  private static String required(JsonNode row,String key){
    String value=row.path(key).path("value").textValue();
    if(value==null)throw invalid();
    return value;
  }
  private static BoundedGatewayClient.ProviderFailure invalid(){
    return new BoundedGatewayClient.ProviderFailure("LIVE_CATALOG_SPARQL_RESULT_INVALID");
  }
}

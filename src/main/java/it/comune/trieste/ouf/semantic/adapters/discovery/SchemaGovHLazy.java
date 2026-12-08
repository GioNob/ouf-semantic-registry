
package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovSparql.*;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.*;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;

/** Profile, value evidence and score_column from combined.py in the discovery spike. */
final class SchemaGovHLazy {
  private static final String CLASS=OWL+"Class", OBJECT=OWL+"ObjectProperty", DATATYPE=OWL+"DatatypeProperty";
  private static final int MAX_PROFILE_ROWS=2000, MAX_CACHED_PROFILES=32;
  private static final Comparator<Scored> ORDER=Comparator.comparingDouble(Scored::raw).reversed()
      .thenComparing(item->item.term().uri());
  private final SchemaGovProperties config;
  private final SchemaGovProperties.HLazy settings;
  private final SchemaGovProperties.Scoring weights;
  private final SchemaGovSparql sparql;
  private final Clock clock;
  private final Map<ProfileKey,CachedProfile> profiles=new LinkedHashMap<>(16,.75f,true);

  SchemaGovHLazy(SchemaGovProperties config,SchemaGovSparql sparql,Clock clock){
    this.config=config;
    this.settings=config.hLazy();
    this.weights=settings.scoring();
    this.sparql=sparql;
    this.clock=clock;
  }

  interface Queries {
    JsonNode fullText(Function<Boolean,String> query);
    JsonNode select(String query);
    int remaining();
    int sent();
  }
  static final class QueryLimit extends RuntimeException {}
  record Result(List<SchemaGovRanking.Match> matches,SearchDiagnostics diagnostics){}
  private record Term(String uri,String type,List<String> labels,String comment,int hop,String range){}
  private record Profile(Map<String,Term> properties,Map<String,Term> classes){
    static final Profile EMPTY=new Profile(Map.of(),Map.of());
  }
  private record ProfileKey(String rowClass,boolean dataColumn){}
  private record CachedProfile(Profile profile,Instant expiresAt){}
  private record Scored(Term term,double raw,ItalianDiscoveryText.Score text,double evidence,double adjustments){}
  private record ValueEvidence(Map<String,Double> scores,Map<String,Term> classes,Set<String> rangeMatches){
    static final ValueEvidence EMPTY=new ValueEvidence(Map.of(),Map.of(),Set.of());
  }
  private record ValueClass(String uri,String label,int words,boolean local){}

  boolean admits(String uri,boolean dataColumn){
    return config.admits(uri) && (!dataColumn || settings.metadataPrefixes().stream().noneMatch(uri::startsWith));
  }

  Result search(Query query,Queries calls){
    var groups=ItalianDiscoveryText.rankingGroups(query.intent(),config.maxSearchWords());
    var queryGroups=ItalianDiscoveryText.groups(query.intent(),config.maxSearchWords());
    boolean dataColumn=dataColumn(query);
    var context=query.context();
    var pool=new HashMap<String,Term>();
    var evidence=ValueEvidence.EMPTY;
    boolean profileKnown=false;
    boolean limited=false;
    boolean classUnresolved=false;
    try{
      String rowClass=resolveClass(context,dataColumn,calls);
      classUnresolved=context.rowClass()!=null && rowClass==null;
      var profile=rowClass==null?Profile.EMPTY:profile(rowClass,dataColumn,calls);
      profileKnown=rowClass!=null;
      profile.properties().values().stream().filter(term->supports(query,term.type())).forEach(term->pool.put(term.uri(),term));
      profile.classes().values().stream().filter(term->supports(query,term.type())).forEach(term->pool.put(term.uri(),term));
      if(dataColumn && ItalianDiscoveryText.textSamples(context.sampleValues())){
        evidence=valueEvidence(context.sampleValues(),profile,calls);
        if(!profileKnown)evidence.classes().forEach(pool::putIfAbsent);
      }
      var local=rank(query,groups,pool,evidence,profileKnown);
      if(!queryGroups.isEmpty() && (local.isEmpty() || !adequate(local.getFirst())
          || local.getFirst().raw()<settings.localThreshold())){
        var global=readText(calls.fullText(bif->sparql.text(queryGroups,types(query),dataColumn,bif)),dataColumn);
        global.forEach(pool::putIfAbsent);
      }
    }catch(QueryLimit exhausted){
      limited=true;
    }
    var ranked=rank(query,groups,pool,evidence,profileKnown);
    var matches=ranked.stream().filter(this::adequate).map(item->match(query,item)).toList();
    String code=null, explanation=null;
    if(limited){
      code="SPARQL_QUERY_BUDGET_EXHAUSTED";
      explanation="Raggiunto il limite di interrogazioni SPARQL. La ricerca è parziale.";
    }else if(matches.isEmpty()){
      code=DiscoveryLexicalRanking.NO_CANDIDATE;
      explanation="Nessun termine OntoPiA raggiunge la soglia di accettazione o ha riscontri nei valori di esempio.";
    }else if(classUnresolved){
      code="ROW_CLASS_UNRESOLVED";
      explanation="La classe della riga non è stata risolta. I risultati provengono dalla ricerca globale o dai valori.";
    }
    var low=ranked.stream().filter(item->!adequate(item) && diagnosticUri(item.term().uri())).limit(3)
        .map(item->new LowConfidence(item.term().uri(),normalize(item.raw()),"low_confidence")).toList();
    return new Result(matches,new SearchDiagnostics(code,explanation,calls.sent(),low));
  }

  private boolean adequate(Scored item){
    return item.raw()>=settings.acceptThreshold() && (item.text().head() || item.evidence()>0);
  }

  private static boolean diagnosticUri(String value){
    if(value.length()>512)return false;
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
    if(context.rowClassUri()!=null)return admits(context.rowClass(),dataColumn)?context.rowClass():null;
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
    if(calls.remaining()<2)throw new QueryLimit();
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

  private Map<String,Term> readText(JsonNode rows,boolean dataColumn){
    if(rows.size()>400)throw invalid();
    class TextTerm {
      final String type;
      final Set<String> labels=new TreeSet<>(),comments=new TreeSet<>(),ranges=new TreeSet<>();
      TextTerm(String type){this.type=type;}
    }
    var terms=new LinkedHashMap<String,TextTerm>();
    for(var row:rows){
      String uri=required(row,"resource");
      if(!admits(uri,dataColumn))continue;
      String type=required(row,"t"), predicate=required(row,"p"), literal=required(row,"label");
      var term=terms.computeIfAbsent(uri,key->new TextTerm(type));
      if((RDFS+"label").equals(predicate) || (SKOS+"prefLabel").equals(predicate))term.labels.add(literal);
      else if((RDFS+"comment").equals(predicate) || (SKOS+"definition").equals(predicate))term.comments.add(literal);
      else throw invalid();
      String range=value(row,"rng");
      if(!range.isEmpty())term.ranges.add(range);
    }
    var result=new LinkedHashMap<String,Term>();
    terms.forEach((uri,term)->result.put(uri,new Term(uri,term.type,List.copyOf(term.labels),String.join(" ",term.comments),0,
        term.ranges.contains(OWL+"Thing")?OWL+"Thing":term.ranges.isEmpty()?"":term.ranges.iterator().next())));
    return result;
  }

  private ValueEvidence valueEvidence(List<String> values,Profile profile,Queries calls){
    var rows=calls.fullText(bif->sparql.values(values,bif));
    if(rows.size()>200)throw invalid();
    var scores=new HashMap<String,Double>();
    var rangeMatches=new HashSet<String>();
    var classes=new HashMap<String,Term>();
    var ranges=new HashMap<String,List<String>>();
    var rangeSamples=new HashMap<String,Set<String>>();
    profile.properties().values().stream().filter(term->!term.range().isEmpty())
        .forEach(term->ranges.computeIfAbsent(term.range(),r->new ArrayList<>()).add(term.uri()));
    var best=new HashMap<String,ValueClass>();
    var bySample=new LinkedHashMap<String,List<String>>();
    for(String sample:values)bySample.put(sample,ItalianDiscoveryText.tokens(sample).stream()
        .filter(word->!ItalianDiscoveryText.ignored(word)).toList());
    var order=Comparator.comparingInt(ValueClass::words).thenComparing(item->!item.local())
        .thenComparing(ValueClass::uri);
    for(var row:rows){
      String kind=required(row,"kind");
      switch(kind){
        case "concept","notation"->{
          String type=required(row,"ct");
          if(!admits(type,true))continue;
          String label=required(row,"lab");
          for(String property:ranges.getOrDefault(type,List.of())){
            var covered=rangeSamples.computeIfAbsent(property,ignored->new HashSet<>());
            for(String sample:values){
              if("notation".equals(kind)?label.equals(sample):ItalianDiscoveryText.tokens(label).equals(ItalianDiscoveryText.tokens(sample)))
                covered.add(sample);
            }
          }
          scores.putIfAbsent(type,weights.conceptTypeEvidence());
        }
        case "class"->{
          String uri=required(row,"x"),label=required(row,"lab");
          if(!admits(uri,true))continue;
          var words=ItalianDiscoveryText.tokens(label);
          var candidate=new ValueClass(uri,label,words.size(),profile.classes().containsKey(uri));
          bySample.forEach((sample,tokens)->{
            if(!tokens.isEmpty() && tokens.stream().allMatch(token->ItalianDiscoveryText.matches(token,words))){
              best.merge(sample,candidate,(a,b)->order.compare(a,b)<=0?a:b);
            }
          });
        }
        default->throw invalid();
      }
    }
    rangeSamples.forEach((property,covered)->{
      if(!covered.isEmpty()){
        rangeMatches.add(property);
        scores.merge(property,weights.rangeEvidence()*covered.size()/values.size(),Math::max);
      }
    });
    for(String sample:values){
      var item=best.get(sample);
      if(item==null)continue;
      scores.merge(item.uri(),weights.classValueCoverage()/values.size()
          +(item.local()?weights.profileClassValueBonus():weights.globalClassValueBonus()),Double::sum);
      classes.putIfAbsent(item.uri(),new Term(item.uri(),CLASS,List.of(item.label()),"",0,""));
    }
    return new ValueEvidence(scores,classes,rangeMatches);
  }

  private List<Scored> rank(Query query,List<ItalianDiscoveryText.Group> groups,Map<String,Term> pool,ValueEvidence evidence,
      boolean profileKnown){
    boolean conceptValued=evidence.rangeMatches().stream().anyMatch(uri->pool.containsKey(uri) && OBJECT.equals(pool.get(uri).type()));
    var result=new ArrayList<Scored>();
    var description=ItalianDiscoveryText.rankingGroups(
        Objects.toString(query.context().description(),""),config.maxSearchWords());
    var sampleType=DiscoveryLexicalRanking.sense(query.context().sampleValues());
    for(var term:pool.values()){
      var text=ItalianDiscoveryText.score(groups,term.labels(),term.comment(),term.uri(),weights);
      double value=evidence.scores().getOrDefault(term.uri(),0.0);
      if(text.raw()<=0 && value<=0)continue;
      var secondary=ItalianDiscoveryText.score(description,term.labels(),term.comment(),term.uri(),weights);
      double adjusted=text.raw()+weights.descriptionFactor()*secondary.raw()
          +weights.sampleTypeWeight()*DiscoveryLexicalRanking.compatibility(
              sampleType,term.range().isEmpty()?Set.of():Set.of(term.range()));
      if(DATATYPE.equals(term.type()) && !conceptValued)adjusted+=weights.datatypeBonus();
      if(OBJECT.equals(term.type())){
        adjusted+=conceptValued?weights.objectWithValuesBonus():-weights.objectWithoutValuesPenalty();
        if((OWL+"Thing").equals(term.range()))adjusted-=weights.inversePenalty();
      }
      if(term.hop()==0 && profileKnown)adjusted-=weights.outsideProfilePenalty();
      else if(adjusted>.5){
        adjusted+=switch(term.hop()){
          case 1->weights.directDomainBonus();case 2->weights.relatedDomainBonus();case 3->weights.thingDomainBonus();
          default->0;
        };
      }
      double raw=adjusted+value;
      result.add(new Scored(term,raw,text,value,adjusted-text.raw()));
    }
    return result.stream().sorted(ORDER).toList();
  }

  private SchemaGovRanking.Match match(Query query,Scored item){
    var term=item.term();
    String type=CLASS.equals(term.type())?"CLASS":query.artifactType();
    var score=item.text();
    String reason=String.format(Locale.ITALIAN,
        "H_lazy %.3f, copertura label %.2f, precisione label %.2f, nome locale %.2f, commento %.2f, "
            +"testa %s, correzioni tipo/profilo %+.2f, evidenza valori %.2f",
        item.raw(),score.labelCoverage(),score.labelPrecision(),score.localName(),score.comment(),
        score.head()?"presente":"assente",item.adjustments(),item.evidence());
    return new SchemaGovRanking.Match(term.uri(),normalize(item.raw()),term.labels().stream().findFirst().orElse(""),"",reason,type);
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
    return new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID");
  }
}

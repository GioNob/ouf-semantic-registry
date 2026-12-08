package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProvider.sparqlLiteral;
import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProvider.SearchTerms;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.util.*;
import java.util.regex.Pattern;

final class SchemaGovRanking {
  private static final int MAX_LANGUAGE_POINTS=5;

  record Match(String uri,double score,String label,String language,String reason,String artifactType) {
    Match(String uri,double score,String label,String language,String reason){
      this(uri,score,label,language,reason,null);
    }
    List<String> reasons(){
      String source=label.isEmpty()?"schema.gov.it SPARQL match":"label: "+label+(language.isEmpty()?"":" ["+language+"]");
      return List.of(source,reason+" (score "+score+")");
    }
  }

  private static final String SPACE_RUN="[ \t\n\u000b\f\r\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]+";
  private static final String EDGE_SPACES="^[ \u001c-\u001f]+|[ \u001c-\u001f]+$";
  // Include the enclosed Latin letters in Other_Alphabetic to match Java's Unicode \w in SPARQL.
  private static final String NON_WORD="[^\\p{L}\\p{M}\\p{Nl}\\p{Nd}\\p{Pc}\u200c\u200d"
      +"\u24b6-\u24e9\ud83c\udd30-\ud83c\udd49\ud83c\udd50-\ud83c\udd69\ud83c\udd70-\ud83c\udd89]";
  private static final Pattern SPACES=Pattern.compile(SPACE_RUN);
  private static final Pattern REGEX_META=Pattern.compile("[\\\\.^$|?*+()\\[\\]{}]");
  private static final Comparator<Match> ORDER=Comparator.comparingDouble(Match::score).reversed()
      .thenComparingInt(match->match.label().codePointCount(0,match.label().length()))
      .thenComparing(Match::uri).thenComparing(Match::label).thenComparing(Match::language);

  static String sparqlOrder(Query query,SearchTerms search){
    return sparqlOrder(query,search,"","");
  }

  static String sparqlOrder(Query query,SearchTerms search,String evidence,String orderPrefix){
    String intent=rankingIntent(search);
    String languagePoints="0";
    var languages=query.preferredLanguages();
    for(int i=Math.min(languages.size(),MAX_LANGUAGE_POINTS)-1;i>=0;i--){
      languagePoints="IF(LCASE(COALESCE(LANG(?label),\"\"))="+sparqlLiteral(languages.get(i))+","
          +(MAX_LANGUAGE_POINTS-i)+","+languagePoints+")";
    }
    String quality="IF(REPLACE(?normalizedLabel,\" \",\"\")="+sparqlLiteral(intent.replace(" ",""))+",95,"
        +"IF(STRSTARTS(?normalizedLabel,"+sparqlLiteral(intent)+"),80,"
        +"IF(REGEX(?normalizedLabel,"+sparqlLiteral(wordPattern(intent))+"),65,"
        +"IF(CONTAINS(?normalizedLabel,"+sparqlLiteral(intent)+"),50,20))))";
    String relevanceOrder=search.byWords()
        ?"DESC(?matchCount) DESC(?labelMatchCount) DESC(?languagePoints) DESC(?labelQuality)"
        :"DESC(?labelMatchCount) DESC(?labelQuality) DESC(?languagePoints)";
    // Apply the same ranking dimensions before the endpoint truncates the result set.
    return " BIND(REPLACE(REPLACE(?searchLabel,"+sparqlLiteral(SPACE_RUN)+",\" \"),"
        +sparqlLiteral(EDGE_SPACES)+",\"\") AS ?normalizedLabel)"
        +" BIND("+languagePoints+" AS ?languagePoints) BIND("+quality+" AS ?labelQuality)"
        +evidence+" } ORDER BY "+orderPrefix+relevanceOrder+" STRLEN(?searchLabel) ?resource ?label LIMIT 50";
  }

  static List<Match> rank(JsonNode rows,Query query,SearchTerms search,List<ItalianDiscoveryText.Group> groups,
      SchemaGovProperties.HLazy settings){
    if(rows.size()>50)throw new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID");
    var terms=search.terms();
    String intent=rankingIntent(search);
    String compactIntent=intent.replace(" ","");
    Pattern word=Pattern.compile(search.byWords()?wordPattern(intent):"(?U)(?<!\\w)"+Pattern.quote(intent)+"(?!\\w)");
    var matches=new ArrayList<Match>();
    for(JsonNode row:rows){
      String uri=row.path("resource").path("value").textValue();
      if(uri==null || uri.isBlank())throw new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID");
      var binding=row.path("label");
      String label=binding.path("value").asText("");
      String language=binding.path("xml:lang").asText("").toLowerCase(Locale.ROOT);
      if("false".equals(row.path("legacyMatch").path("value").asText())){
        String comment=row.path("matchedComment").path("value").asText("");
        long covered=ItalianDiscoveryText.coveredGroups(groups,label,comment);
        int minimum=groups.size()<3?1:Math.min(search.minMatchedWords(),groups.size());
        if(covered>=minimum){
          double raw=ItalianDiscoveryText.score(groups,label.isEmpty()?List.of():List.of(label),comment,uri,settings.scoring()).raw();
          matches.add(new Match(uri,raw/(raw+settings.acceptThreshold()),label,language,
              "corrispondenza normalizzata su "+covered+" termini"));
        }
        continue;
      }
      String normalized=normalize(label);
      var descriptionBinding=row.get("descriptionMatchCount");
      int described=descriptionBinding==null?0:descriptionBinding.path("value").asInt(-1);
      if(described<0 || described>terms.size()){
        throw new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID");
      }
      int points;
      String reason;
      if(!search.byWords() && described>0){points=10;reason="description match (lower weight)";}
      else if(normalized.isEmpty()){points=20;reason=search.byWords()?"provider match":"URI match";}
      else if(normalized.replace(" ","").equals(compactIntent)){points=95;reason="exact label";}
      else if(normalized.startsWith(intent)){points=80;reason="label prefix";}
      else if(word.matcher(normalized).find()){points=65;reason="whole word in label";}
      else if(normalized.contains(intent)){points=50;reason="substring in label";}
      else {points=20;reason="provider match";}
      // Requests accept at most five ordered language preferences.
      int index=query.preferredLanguages().indexOf(language);
      int languagePoints=0;
      if(index>=0 && index<MAX_LANGUAGE_POINTS && !normalized.isEmpty() && (search.byWords() || described==0)){
        languagePoints=MAX_LANGUAGE_POINTS-index;
        reason+=", preferred language "+language;
      }
      double score=(points+languagePoints)/100.0;
      if(search.byWords()){
        String searchLabel=label.toLowerCase(Locale.ROOT);
        int labelMatches=(int)terms.stream().filter(searchLabel::contains).count();
        int matchedWords=labelMatches+described;
        if(matchedWords>terms.size()){
          throw new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID");
        }
        if(matchedWords<search.minMatchedWords())continue;
        // Coverage comes first, then matches in the label, then language and label quality.
        double quality=(languagePoints+score)/(MAX_LANGUAGE_POINTS+1);
        score=(matchedWords+(labelMatches+quality)/(matchedWords+1))/(terms.size()+1);
        score=Math.round(score*100_000)/100_000.0;
        reason="matched "+matchedWords+" of "+terms.size()+" search words, "+reason;
        if(described>0)reason+=", "+described+" from description (lower weight)";
      }
      matches.add(new Match(uri,score,label,language,reason));
    }
    return matches.stream().sorted(ORDER).toList();
  }

  private static String rankingIntent(SearchTerms search){
    return normalize(String.join(" ",search.terms()));
  }

  private static String wordPattern(String intent){
    return "(^|"+NON_WORD+")"+REGEX_META.matcher(intent).replaceAll("\\\\$0")+"($|"+NON_WORD+")";
  }

  private static String normalize(String text){
    return SPACES.matcher(text).replaceAll(" ").strip().toLowerCase(Locale.ROOT);
  }
}

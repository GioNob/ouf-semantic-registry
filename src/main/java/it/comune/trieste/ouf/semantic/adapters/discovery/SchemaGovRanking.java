package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProvider.sparqlLiteral;
import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProvider.SearchTerms;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.util.*;
import java.util.regex.Pattern;

final class SchemaGovRanking {
  private static final int MAX_LANGUAGE_POINTS=5;

  record Match(String uri,double score,String label,String language,String reason) {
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
      .thenComparing(Match::uri).thenComparing(Match::label).thenComparing(Match::language);

  static String sparqlOrder(Query query,List<String> terms){
    String intent=rankingIntent(query,terms);
    String languagePoints="0";
    var languages=query.preferredLanguages();
    for(int i=Math.min(languages.size(),MAX_LANGUAGE_POINTS)-1;i>=0;i--){
      languagePoints="IF(LCASE(LANG(?label))="+sparqlLiteral(languages.get(i))+","
          +(MAX_LANGUAGE_POINTS-i)+","+languagePoints+")";
    }
    String quality="IF(REPLACE(?normalizedLabel,\" \",\"\")="+sparqlLiteral(intent.replace(" ",""))+",95,"
        +"IF(STRSTARTS(?normalizedLabel,"+sparqlLiteral(intent)+"),80,"
        +"IF(REGEX(?normalizedLabel,"+sparqlLiteral(wordPattern(intent))+"),65,"
        +"IF(CONTAINS(?normalizedLabel,"+sparqlLiteral(intent)+"),50,20))))";
    // Apply the same ranking dimensions before the endpoint truncates the result set.
    return " BIND(REPLACE(REPLACE(?searchLabel,"+sparqlLiteral(SPACE_RUN)+",\" \"),"
        +sparqlLiteral(EDGE_SPACES)+",\"\") AS ?normalizedLabel)"
        +" BIND("+languagePoints+" AS ?languagePoints) BIND("+quality+" AS ?labelQuality)"
        +" } ORDER BY DESC(?matchCount) DESC(?languagePoints) DESC(?labelQuality) ?resource ?label LIMIT 50";
  }

  static List<Match> rank(JsonNode rows,Query query,SearchTerms search){
    if(rows.size()>50)throw new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID");
    var terms=search.terms();
    String intent=rankingIntent(query,terms);
    String compactIntent=intent.replace(" ","");
    Pattern word=Pattern.compile(search.byWords()?wordPattern(intent):"(?U)(?<!\\w)"+Pattern.quote(intent)+"(?!\\w)");
    var matches=new ArrayList<Match>();
    for(JsonNode row:rows){
      String uri=row.path("resource").path("value").textValue();
      if(uri==null || uri.isBlank())throw new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID");
      var binding=row.path("label");
      String label=binding.path("value").asText("");
      String language=binding.path("xml:lang").asText("").toLowerCase(Locale.ROOT);
      String normalized=normalize(label);
      int points;
      String reason;
      if(normalized.isEmpty()){points=20;reason="URI match";}
      else if(normalized.replace(" ","").equals(compactIntent)){points=95;reason="exact label";}
      else if(normalized.startsWith(intent)){points=80;reason="label prefix";}
      else if(word.matcher(normalized).find()){points=65;reason="whole word in label";}
      else if(normalized.contains(intent)){points=50;reason="substring in label";}
      else {points=20;reason="provider match";}
      // Requests accept at most five ordered language preferences.
      int index=query.preferredLanguages().indexOf(language);
      int languagePoints=0;
      if(index>=0 && index<MAX_LANGUAGE_POINTS && !normalized.isEmpty()){
        languagePoints=MAX_LANGUAGE_POINTS-index;
        reason+=", preferred language "+language;
      }
      double score=(points+languagePoints)/100.0;
      if(search.byWords()){
        int matchedWords=(int)terms.stream().filter(normalized::contains).count();
        // Keep score in [0,1] and preserve coverage, language and quality order after storage.
        score=(matchedWords+(languagePoints+score)/(MAX_LANGUAGE_POINTS+1))/(terms.size()+1);
        score=Math.round(score*100_000)/100_000.0;
        reason="matched "+matchedWords+" of "+terms.size()+" search words, "+reason;
      }
      matches.add(new Match(uri,score,label,language,reason));
    }
    return matches.stream().sorted(ORDER).toList();
  }

  private static String rankingIntent(Query query,List<String> terms){
    return normalize(terms.size()==1?terms.getFirst():query.intent());
  }

  private static String wordPattern(String intent){
    return "(^|"+NON_WORD+")"+REGEX_META.matcher(intent).replaceAll("\\\\$0")+"($|"+NON_WORD+")";
  }

  private static String normalize(String text){
    return SPACES.matcher(text).replaceAll(" ").strip().toLowerCase(Locale.ROOT);
  }
}

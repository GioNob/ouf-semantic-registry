package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogProvider.sparqlLiteral;

import it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogProvider.SearchTerms;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.util.Locale;
import java.util.regex.Pattern;

/** R3 wire ordering from Semantic #79 for the bounded SPARQL recall window. */
final class LiveCatalogSparqlOrder {
  private static final int MAX_LANGUAGE_POINTS=5;
  private static final String SPACE_RUN="[ \t\n\u000b\f\r\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]+";
  private static final String EDGE_SPACES="^[ \u001c-\u001f]+|[ \u001c-\u001f]+$";
  // Include the enclosed Latin letters in Other_Alphabetic to match Java's Unicode \w in SPARQL.
  private static final String NON_WORD="[^\\p{L}\\p{M}\\p{Nl}\\p{Nd}\\p{Pc}\u200c\u200d"
      +"\u24b6-\u24e9\ud83c\udd30-\ud83c\udd49\ud83c\udd50-\ud83c\udd69\ud83c\udd70-\ud83c\udd89]";
  private static final Pattern SPACES=Pattern.compile(SPACE_RUN);
  private static final Pattern REGEX_META=Pattern.compile("[\\\\.^$|?*+()\\[\\]{}]");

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
    // Virtuoso 7 refuses a constant sort key (SQ200), as in a probe without preferred languages.
    if(languages.isEmpty())relevanceOrder=relevanceOrder.replace(" DESC(?languagePoints)","");
    // Keep the relay's ordering before the endpoint truncates its recall window.
    return " BIND(REPLACE(REPLACE(?searchLabel,"+sparqlLiteral(SPACE_RUN)+",\" \"),"
        +sparqlLiteral(EDGE_SPACES)+",\"\") AS ?normalizedLabel)"
        +" BIND("+languagePoints+" AS ?languagePoints) BIND("+quality+" AS ?labelQuality)"
        +evidence+" } ORDER BY "+orderPrefix+relevanceOrder+" STRLEN(?searchLabel) ?resource ?label LIMIT 50";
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

  private LiveCatalogSparqlOrder(){}
}

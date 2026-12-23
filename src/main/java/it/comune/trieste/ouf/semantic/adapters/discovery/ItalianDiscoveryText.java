package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.text.Normalizer;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Italian concept groups and score_text2 from strategies.py in the discovery spike. */
final class ItalianDiscoveryText {
  private static final Set<String> STOP=Set.of("campo","colonna","attributo","valore","valori",
      "entita","oggetto","dato","dati","elenco","anagrafica","anagrafe","riga","righe");
  private static final Set<String> WEAK=Set.of("codice","data","nome","tipo","fonte","url",
      "riferimento","anagrafica","numero","sede");
  private static final Set<String> NO_STEM=Set.of("cap","pec","url","istat","lat","long","web","email","mail");
  private static final Set<String> LABEL_STOP=Set.of("ha","has","is","of","the","e");
  private static final List<String> QUERY_SUFFIXES=List.of("zioni","zione","mente","ita","ici","ico","ica",
      "che","chi","i","e","o","a");
  private static final List<String> SUFFIXES=List.of("zioni","zione","mente","ita","ici","ico","ica",
      "che","chi","i","e","o","a","es","s");
  private static final Pattern ACCENTS=Pattern.compile("\\p{Mn}+");
  private static final Pattern SEPARATOR=Pattern.compile("[^a-z0-9]+");
  private static final Pattern DIGITS=Pattern.compile("[0-9]+");
  private static final Pattern DECIMAL=Pattern.compile("-?[0-9]+[.,][0-9]+");
  private static final Pattern PERIOD=Pattern.compile("[0-9]{4}[/-][0-9]{2,4}");
  private static final Pattern CODE=Pattern.compile("[A-Z]+:[0-9]+");
  private static final Set<String> BOOLEAN=Set.of("SI","NO","S","N","TRUE","FALSE","0","1","Y","YES");

  record Group(String token,List<List<String>> alternatives,double weight){}
  record Word(String text,boolean prefix){
    String bif(){return "'"+text+(prefix?"*":"")+"'";}
  }
  record Score(double raw,double labelCoverage,double labelPrecision,double localName,double comment,boolean head){}

  static String stripAccents(String value){
    return ACCENTS.matcher(Normalizer.normalize(value,Normalizer.Form.NFD)).replaceAll("");
  }

  static List<String> tokens(String text){return OntopiaKeywords.words(text);}

  static List<String> queryTokens(String text){
    return SEPARATOR.splitAsStream(stripAccents(text.toLowerCase(Locale.ROOT)))
        .filter(word->!word.isEmpty()).toList();
  }

  // Sources: discovery spike strategies.py (#79, directional R3 recall), OntoPiA labels
  // and local names (schools-index-v1.ttl). "Codice postale" for CAP comes from
  // prova-umano-20261223.md, matched to the Italian and English mirror labels.
  // Keep directional query expansions out of equivalence matching and vice versa.
  private record Forms(String word, List<String> recall, List<String> equivalent) {}
  private static Forms both(String word, String... variants) {
    return new Forms(word, List.of(variants), List.of(variants));
  }
  private static Forms recall(String word, String... variants) {
    return new Forms(word, List.of(variants), List.of());
  }
  private static Forms fold(String word, String... variants) {
    return new Forms(word, List.of(), List.of(variants));
  }
  private static final List<Forms> FORMS = List.of(
      new Forms("cap", List.of("codice avviamento postale","post code"),
          List.of("codice postale","codice di avviamento postale","post code","postal code","postcode","zip code")),
      both("pec","posta elettronica certificata","certified email","email certificata"),
      new Forms("email", List.of("posta elettronica","email address"),
          List.of("posta elettronica","email address","indirizzo email","mail")),
      recall("mail","email"), recall("sito","website","pagina web"), recall("web","website"),
      fold("website","sito web","pagina web","web site","sito"),
      new Forms("indirizzo",List.of("address"),List.of("address","addresses","indirizzo completo","full address")),
      both("latitudine","lat","latitude"), both("longitudine","long","longitude"),
      recall("denominazione","nome","name","legal name"), fold("nome","denominazione","name"),
      new Forms("comune",List.of("citta","city","municipality"),List.of("city","cities","municipality","citt\u00e0")),
      both("regione","region"), new Forms("provincia",List.of("province"),List.of("province","sigla provincia")),
      new Forms("paese",List.of("country"),List.of("country","nazione")), recall("nazione","country"),
      both("sistema","system"), both("coordinate","coordinata"), fold("metodo","method"),
      fold("assegnazione","assignment","attribuzione"), recall("abbinamento","attribuzione","assignment"),
      new Forms("codice",List.of("identificativo","identifier"),List.of("code","identifier","identificativo")),
      both("data","date"), fold("nota","note","notes"), recall("note","nota","descrizione","description"),
      new Forms("fonte",List.of("sorgente","provenienza","source"),List.of("source","provenienza")),
      new Forms("scuola",List.of("istituzione scolastica","school"),List.of("school")),
      fold("ordine","level"), both("anno","year"), recall("istituto","istituzione scolastica","institute"),
      recall("teatro","theatre","theater"), recall("plesso","punto di erogazione"),
      recall("scolastico","accademico"), recall("direttivo","direzione","centrale"),
      recall("categoria","tipo","tipologia"));
  private static final Map<String,List<String>> SYNONYMS = FORMS.stream()
      .collect(java.util.stream.Collectors.toUnmodifiableMap(Forms::word, Forms::recall));
  private static final Set<String> GRAMMAR=Set.of("has","have","ha","is","are");
  record Alias(List<String> words,String concept){}
  private static final List<Alias> ALIASES=aliases(true);
  static final List<Alias> LITERAL_ALIASES=aliases(false);

  private static List<Alias> aliases(boolean stemmed){
    return FORMS.stream().filter(entry -> !entry.equivalent().isEmpty())
        .flatMap(entry->java.util.stream.Stream.concat(java.util.stream.Stream.of(entry.word()),entry.equivalent().stream())
            .map(phrase->new Alias(contentWords(phrase,stemmed),entry.word())))
        .sorted(Comparator.comparingInt((Alias alias)->alias.words().size()).reversed().thenComparing(Alias::concept))
        .toList();
  }

  static boolean contentWord(String word){
    return !ignored(word) && !GRAMMAR.contains(word);
  }

  private static List<String> contentWords(String text,boolean stemmed){
    var words=OntopiaKeywords.words(text,!stemmed).stream().filter(ItalianDiscoveryText::contentWord);
    return (stemmed?words.map(ItalianDiscoveryText::stem):words).toList();
  }

  static Set<String> concepts(String text){return concepts(text,Integer.MAX_VALUE);}

  static Set<String> concepts(String text,int limit){
    var words=contentWords(text,true);
    var result=new LinkedHashSet<String>();
    for(int i=0;i<words.size() && result.size()<limit;){
      Alias matched=null;
      for(var alias:ALIASES){
        int end=i+alias.words().size();
        if(end<=words.size() && words.subList(i,end).equals(alias.words())){
          matched=alias;
          break;
        }
      }
      if(matched==null)result.add(words.get(i++));
      else{
        result.add(matched.concept());
        i+=matched.words().size();
      }
    }
    return Collections.unmodifiableSet(result);
  }

  static boolean ignored(String word){
    return STOP.contains(word) || DiscoveryStopWords.ignored(word);
  }

  // The R3 recall templates use the #79 tokens, stems and sample classification.
  static List<Group> groups(String text,int limit){
    return groups(queryTokens(text),limit,ItalianDiscoveryText::queryTokens);
  }

  static List<Group> rankingGroups(String text,int limit){
    return groups(tokens(text),limit,ItalianDiscoveryText::tokens);
  }

  private static List<Group> groups(List<String> words,int limit,Function<String,List<String>> tokenize){
    return words.stream().filter(word->!ignored(word)).distinct().limit(limit)
        .map(word->new Group(word,SYNONYMS.getOrDefault(word,List.of()).stream()
            .map(tokenize).toList(),WEAK.contains(word)?.5:1)).toList();
  }

  static Word queryStem(String token){
    if(token.length()>4 && !NO_STEM.contains(token) && !DIGITS.matcher(token).matches()){
      for(String suffix:QUERY_SUFFIXES){
        if(token.endsWith(suffix) && token.length()-suffix.length()>=4)
          return new Word(token.substring(0,token.length()-suffix.length()),true);
      }
    }
    return new Word(token,false);
  }

  static List<List<Word>> searchAlternatives(List<Group> groups){
    return groups.stream().flatMap(group->java.util.stream.Stream.concat(
        java.util.stream.Stream.of(List.of(group.token())),group.alternatives().stream()))
        .map(words->words.stream().map(ItalianDiscoveryText::queryStem).toList()).distinct().toList();
  }

  static boolean textSamples(List<String> values){
    return !values.isEmpty() && !values.stream().allMatch(v->BOOLEAN.contains(v.toUpperCase(Locale.ROOT)))
        && !values.stream().allMatch(DECIMAL.asMatchPredicate())
        && !values.stream().allMatch(PERIOD.asMatchPredicate())
        && !values.stream().allMatch(CODE.asMatchPredicate());
  }

  static List<List<Word>> sampleAlternatives(List<String> values){
    return values.stream().flatMap(v->queryTokens(v).stream()).filter(w->w.length()>=3 && !ignored(w)
            && !DIGITS.matcher(w).matches()).distinct().limit(32)
        .map(w->List.of(w.length()>4?queryStem(w):new Word(w,false))).toList();
  }

  private static String stem(String token){
    if(token.length()>4 && !NO_STEM.contains(token) && !DIGITS.matcher(token).matches()){
      for(String suffix:SUFFIXES){
        if(suffix.equals("es") && !(token.endsWith("sses") || token.endsWith("ches") || token.endsWith("shes")
            || token.endsWith("xes") || token.endsWith("zes")))continue;
        if(suffix.equals("s") && token.endsWith("ss"))continue;
        if(token.endsWith(suffix) && token.length()-suffix.length()>=4)
          return token.substring(0,token.length()-suffix.length());
      }
    }
    return token;
  }

  static boolean matches(String token,List<String> field){
    var root=stem(token);
    return field.stream().anyMatch(word->stem(word).equals(root));
  }

  static String localName(String uri){
    String trimmed=uri.endsWith("/")?uri.substring(0,uri.length()-1):uri;
    return trimmed.substring(Math.max(trimmed.lastIndexOf('/'),trimmed.lastIndexOf('#'))+1);
  }

  private static double hit(Group group,List<String> field){
    if(matches(group.token(),field))return 1;
    return group.alternatives().stream().anyMatch(alt->alt.stream().allMatch(t->matches(t,field)))?.8:0;
  }

  private static double coverage(List<Group> groups,List<String> tokens,double totalWeight){
    return groups.stream().mapToDouble(group->group.weight()*hit(group,tokens)).sum()/totalWeight;
  }

  private static double precision(List<String> label,List<String> alternatives){
    var content=label.stream().filter(word->!ignored(word) && !LABEL_STOP.contains(word)).toList();
    if(content.isEmpty())return 0;
    return (double)content.stream().filter(word->alternatives.stream().anyMatch(t->matches(t,List.of(word))))
        .count()/content.size();
  }

  static Score score(List<Group> groups,List<String> labels,String comment,String uri,SchemaGovProperties.Scoring config){
    if(groups.isEmpty())return new Score(0,0,0,0,0,false);
    var local=tokens(localName(uri));
    var effectiveLabels=labels.isEmpty()?List.of(String.join(" ",local)):labels;
    var alternatives=groups.stream().flatMap(group->java.util.stream.Stream.concat(
        java.util.stream.Stream.of(group.token()),group.alternatives().stream().flatMap(List::stream)))
        .distinct().toList();
    double totalWeight=groups.stream().mapToDouble(Group::weight).sum();
    double bestCoverage=0,bestPrecision=0;
    for(String label:effectiveLabels){
      var words=tokens(label);
      double coverage=coverage(groups,words,totalWeight);
      double precision=precision(words,alternatives);
      if(config.labelCoverage()*coverage+config.labelPrecision()*precision
          >config.labelCoverage()*bestCoverage+config.labelPrecision()*bestPrecision){
        bestCoverage=coverage;
        bestPrecision=precision;
      }
    }
    double localCoverage=coverage(groups,local,totalWeight);
    double commentCoverage=coverage(groups,tokens(comment),totalWeight);
    boolean head=hit(groups.getFirst(),tokens(String.join(" ",effectiveLabels)))>0 || hit(groups.getFirst(),local)>0;
    double raw=config.labelCoverage()*bestCoverage+config.labelPrecision()*bestPrecision
        +config.localName()*localCoverage+config.comment()*commentCoverage;
    if(!head && groups.size()>1)raw*=config.missingHeadFactor();
    return new Score(raw,bestCoverage,bestPrecision,localCoverage,commentCoverage,head);
  }

  private ItalianDiscoveryText(){}
}

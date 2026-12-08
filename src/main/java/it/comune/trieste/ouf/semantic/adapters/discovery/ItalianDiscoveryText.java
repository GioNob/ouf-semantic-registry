
package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Italian concept groups and score_text2 from strategies.py in the discovery spike. */
final class ItalianDiscoveryText {
  private static final Set<String> STOP=Set.of("campo","colonna","attributo","valore","valori",
      "entita","oggetto","dato","dati","elenco","anagrafica","anagrafe","riga","righe");
  private static final Set<String> WEAK=Set.of("codice","data","nome","tipo","fonte","url",
      "riferimento","anagrafica","numero","sede");
  private static final Set<String> NO_STEM=Set.of("cap","pec","url","istat","lat","long","web","email","mail");
  private static final Set<String> LABEL_STOP=Set.of("ha","has","is","of","the","e");
  private static final List<String> SUFFIXES=List.of("zioni","zione","mente","ita","ici","ico","ica",
      "che","chi","i","e","o","a");
  private static final Map<String,List<String>> SYNONYMS=Map.ofEntries(
      syn("denominazione","nome","name","legal name"),
      syn("pec","posta elettronica certificata","certified email","email certificata"),
      syn("email","posta elettronica","email address"),syn("mail","email"),
      syn("sito","website","pagina web"),syn("web","website"),
      syn("cap","codice avviamento postale","post code"),
      syn("latitudine","lat","latitude"),syn("longitudine","long","longitude"),
      syn("paese","country"),syn("nazione","country"),syn("comune","citta","city","municipality"),
      syn("indirizzo","address"),syn("codice","identificativo","identifier"),
      syn("abbinamento","attribuzione","assignment"),syn("note","nota","descrizione","description"),
      syn("fonte","sorgente","provenienza","source"),syn("istituto","istituzione scolastica","institute"),
      syn("scuola","istituzione scolastica","school"),syn("teatro","theatre","theater"),
      syn("plesso","punto di erogazione"),syn("anno","year"),syn("data","date"),
      syn("scolastico","accademico"),syn("coordinate","coordinata"),syn("sistema","system"),
      syn("provincia","province"),syn("regione","region"),syn("direttivo","direzione","centrale"),
      syn("categoria","tipo","tipologia"));
  private static final Pattern ACCENTS=Pattern.compile("\\p{Mn}+");
  private static final Pattern SEPARATOR=Pattern.compile("[^a-z0-9]+");
  private static final Pattern CAMEL=Pattern.compile("([a-z0-9])([A-Z])");
  private static final Pattern DIGITS=Pattern.compile("[0-9]+");
  private static final Pattern DECIMAL=Pattern.compile("-?[0-9]+[.,][0-9]+");
  private static final Pattern PERIOD=Pattern.compile("[0-9]{4}[/-][0-9]{2,4}");
  private static final Pattern CODE=Pattern.compile("[A-Z]+:[0-9]+");
  private static final Set<String> BOOLEAN=Set.of("SI","NO","S","N","TRUE","FALSE","0","1","Y","YES");

  private static Map.Entry<String,List<String>> syn(String word,String... alternatives){
    return Map.entry(word,List.of(alternatives));
  }

  record Group(String token,List<List<String>> alternatives,double weight){}
  record Word(String text,boolean prefix){
    String bif(){return "'"+text+(prefix?"*":"")+"'";}
  }
  record Score(double raw,double labelCoverage,double labelPrecision,double localName,double comment,boolean head){}

  static String stripAccents(String value){
    return ACCENTS.matcher(Normalizer.normalize(value,Normalizer.Form.NFD)).replaceAll("");
  }

  static List<String> tokens(String text){
    return SEPARATOR.splitAsStream(stripAccents(text.toLowerCase(Locale.ROOT)))
        .filter(word->!word.isEmpty()).toList();
  }

  static boolean ignored(String word){
    return STOP.contains(word) || DiscoveryStopWords.ignored(word);
  }

  static List<Group> groups(String text,int limit){
    return tokens(text).stream().filter(word->!ignored(word)).distinct().limit(limit)
        .map(word->new Group(word,SYNONYMS.getOrDefault(word,List.of()).stream()
            .map(ItalianDiscoveryText::tokens).toList(),WEAK.contains(word)?.5:1)).toList();
  }

  static Word stem(String token){
    if(token.length()>4 && !NO_STEM.contains(token) && !DIGITS.matcher(token).matches()){
      for(String suffix:SUFFIXES){
        if(token.endsWith(suffix) && token.length()-suffix.length()>=4)
          return new Word(token.substring(0,token.length()-suffix.length()),true);
      }
    }
    return new Word(token,false);
  }

  static List<List<Word>> searchAlternatives(List<Group> groups){
    return groups.stream().flatMap(group->java.util.stream.Stream.concat(
        java.util.stream.Stream.of(List.of(group.token())),group.alternatives().stream()))
        .map(words->words.stream().map(ItalianDiscoveryText::stem).toList()).distinct().toList();
  }

  static boolean textSamples(List<String> values){
    return !values.isEmpty() && !values.stream().allMatch(v->BOOLEAN.contains(v.toUpperCase(Locale.ROOT)))
        && !values.stream().allMatch(DECIMAL.asMatchPredicate())
        && !values.stream().allMatch(PERIOD.asMatchPredicate())
        && !values.stream().allMatch(CODE.asMatchPredicate());
  }

  static List<List<Word>> sampleAlternatives(List<String> values){
    return values.stream().flatMap(v->tokens(v).stream()).filter(w->w.length()>=3 && !ignored(w)
            && !DIGITS.matcher(w).matches()).distinct().limit(32)
        .map(w->List.of(w.length()>4?stem(w):new Word(w,false))).toList();
  }

  static boolean matches(String token,List<String> field){
    var root=stem(token);
    return field.stream().anyMatch(word->word.equals(token) || (root.prefix() && word.startsWith(root.text())));
  }

  static String localName(String uri){
    String trimmed=uri.endsWith("/")?uri.substring(0,uri.length()-1):uri;
    return trimmed.substring(Math.max(trimmed.lastIndexOf('/'),trimmed.lastIndexOf('#'))+1);
  }

  private static double hit(Group group,List<String> field){
    if(matches(group.token(),field))return 1;
    return group.alternatives().stream().anyMatch(alt->alt.stream().allMatch(t->matches(t,field)))?.8:0;
  }

  static long coveredGroups(List<Group> groups,String label,String comment){
    var words=tokens(label+" "+comment);
    return groups.stream().filter(group->hit(group,words)>0).count();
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
    var local=tokens(CAMEL.matcher(localName(uri)).replaceAll("$1 $2"));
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

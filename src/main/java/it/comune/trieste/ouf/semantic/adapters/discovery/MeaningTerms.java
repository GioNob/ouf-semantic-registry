package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import com.ibm.icu.text.Normalizer2;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Only the dedicated meaning slots cross the boundary. Never derive them from free text. */
public final class MeaningTerms {
  static boolean word(String term){
    return term!=null && term.length()>=2 && term.length()<=32 && term.matches("\\p{L}+(?:_\\p{L}+)*");
  }

  static Query external(Query local,int limit){
    var context=local.context();
    var terms=context.meaningTerms();
    if(!eligible(context,limit))return null;
    var classes=context.classTerms();
    String subject=classes.isEmpty()?null:String.join(" ",classes);
    // No row class identifier, context description or sample survives this projection.
    return new Query(local.artifactType(),String.join(" ",terms),local.preferredLanguages().stream()
        .filter(l->"it".equals(l) || "en".equals(l)).limit(5).toList(),local.deadline(),new Context(subject,List.of()));
  }

  public static boolean eligible(Context context,int limit){
    if(!context.verifiedTerms() || context.meaningTerms().isEmpty())return false;
    int cost=Stream.concat(context.meaningTerms().stream(),context.classTerms().stream())
        .mapToInt(String::length).sum();
    if(cost>48)return false;
    var samples=context.sampleValues().stream().flatMap(MeaningTerms::tokens).collect(Collectors.toSet());
    return safe(context.meaningTerms(),context,limit,samples)
        && (context.classTerms().isEmpty() || safe(context.classTerms(),context,limit,samples));
  }

  // Match compatibility forms and case folds, including the accent-free terms used by full text.
  private static Stream<String> tokens(String text){
    String folded=Normalizer2.getNFKCCasefoldInstance().normalize(text);
    return Stream.of(ItalianDiscoveryText.stripAccents(folded).split("[^\\p{L}]+")).filter(t->!t.isEmpty());
  }

  private static boolean safe(List<String> terms,Context context,int limit,Set<String> samples){
    if(terms.size()>limit || !terms.stream().allMatch(MeaningTerms::word))return false;
    if(context.origin()!=null && terms.stream().map(Normalizer2.getNFKCCasefoldInstance()::normalize)
        .distinct().count()!=terms.size())return false;
    String text=String.join(" ",terms);
    var words=tokens(text).toList();
    if(words.isEmpty() || words.size()>3 || words.stream().anyMatch(w->!word(w) || samples.contains(w)))return false;
    if(context.description()!=null && words.equals(tokens(context.description()).toList()))return false;
    return ItalianDiscoveryText.searchAlternatives(ItalianDiscoveryText.groups(text,limit)).stream()
        .flatMap(List::stream).allMatch(w->word(w.text()) && tokens(w.text()).noneMatch(samples::contains));
  }

  private MeaningTerms(){}
}

package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/** Only the dedicated meaning slots cross the boundary. Never derive them from free text. */
final class MeaningTerms {
  static boolean word(String term){
    return term!=null && term.length()>=2 && term.length()<=32 && term.matches("\\p{L}+(?:_\\p{L}+)*");
  }

  static Query external(Query local,int limit){
    var context=local.context();
    var terms=context.meaningTerms();
    if(!eligible(context,limit))return null;
    var classes=context.classTerms();
    String subject=classes.isEmpty() || !safe(classes,context,limit)?null:String.join(" ",classes);
    // No row class identifier, context description or sample survives this projection.
    return new Query(local.artifactType(),String.join(" ",terms),local.preferredLanguages().stream()
        .filter(l->"it".equals(l) || "en".equals(l)).limit(5).toList(),local.deadline(),new Context(subject,List.of()));
  }

  static boolean eligible(Context context,int limit){
    return !context.meaningTerms().isEmpty() && safe(context.meaningTerms(),context,limit);
  }

  private static boolean safe(List<String> terms,Context context,int limit){
    if(terms.size()>limit || !terms.stream().allMatch(MeaningTerms::word))return false;
    var tokens=terms.stream().flatMap(t->Stream.of(t.toLowerCase(Locale.ROOT).split("_"))).toList();
    if(tokens.size()>3 || tokens.stream().anyMatch(t->!word(t)))return false;
    var samples=context.sampleValues().stream().flatMap(v->Stream.of(v.toLowerCase(Locale.ROOT).split("[^\\p{L}]+"))).toList();
    if(tokens.stream().anyMatch(samples::contains))return false;
    String text=String.join(" ",terms);
    return !text.equalsIgnoreCase(context.description()) &&
        ItalianDiscoveryText.searchAlternatives(ItalianDiscoveryText.groups(text,limit)).stream()
            .flatMap(List::stream).allMatch(w->word(w.text()) && !samples.contains(w.text()));
  }

  private MeaningTerms(){}
}

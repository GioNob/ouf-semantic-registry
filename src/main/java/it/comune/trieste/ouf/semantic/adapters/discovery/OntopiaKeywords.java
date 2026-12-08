package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

final class OntopiaKeywords {
  private static final Pattern ONTOPIA = Pattern.compile("(?i)\\bontopia\\b");
  private static final Pattern CAMEL_CASE = Pattern.compile("(?<=[\\p{Ll}\\p{Nd}])(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})");
  private static final Pattern ACCENTS = Pattern.compile("\\p{M}+");
  private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{Nd}]+");

  record Term(String word, String root) {}

  static List<Term> terms(String text) {
    var tokens = new LinkedHashSet<Term>();
    for (String word : words(text)) {
      if (!DiscoveryStopWords.ignored(word)) tokens.add(new Term(word, root(word)));
    }
    return List.copyOf(tokens);
  }

  static List<String> words(String text) {
    String split = CAMEL_CASE.matcher(ONTOPIA.matcher(text).replaceAll("ontopia")).replaceAll(" ");
    String normalized = ACCENTS.matcher(Normalizer.normalize(split, Normalizer.Form.NFKD))
        .replaceAll("").toLowerCase(Locale.ROOT);
    return WORD.matcher(normalized).results().map(MatchResult::group).toList();
  }

  static Set<String> roots(String text) {
    var result = new LinkedHashSet<String>();
    for (var term : terms(text)) result.add(term.root());
    return Set.copyOf(result);
  }

  private static String root(String word) {
    if (word.length() > 5 && word.endsWith("ies")) return word.substring(0, word.length() - 3) + "y";
    if (word.length() > 5 && (word.endsWith("sses") || word.endsWith("ches") || word.endsWith("shes")
        || word.endsWith("xes") || word.endsWith("zes"))) return word.substring(0, word.length() - 2);
    if (word.length() > 5 && word.endsWith("s") && !word.endsWith("ss")) return word.substring(0, word.length() - 1);
    if (word.length() > 5 && "aeio".indexOf(word.charAt(word.length() - 1)) >= 0) {
      return word.substring(0, word.length() - 1);
    }
    return word;
  }
}

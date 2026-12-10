package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

final class OntopiaKeywords {
  private static final Pattern ONTOPIA = Pattern.compile("(?i)\\bontopia\\b");
  private static final Pattern CAMEL_CASE = Pattern.compile("(?<=[\\p{Ll}\\p{Nd}])(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})");
  private static final Pattern ACCENTS = Pattern.compile("\\p{M}+");
  private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{Nd}]+");

  static List<String> words(String text) {
    String split = CAMEL_CASE.matcher(ONTOPIA.matcher(text).replaceAll("ontopia")).replaceAll(" ");
    String normalized = ACCENTS.matcher(Normalizer.normalize(split, Normalizer.Form.NFKD))
        .replaceAll("").toLowerCase(Locale.ROOT);
    return WORD.matcher(normalized).results().map(MatchResult::group).toList();
  }

  private OntopiaKeywords() {}
}

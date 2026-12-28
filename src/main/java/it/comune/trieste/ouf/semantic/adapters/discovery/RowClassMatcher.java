package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.RowClassMatcher.Match.*;

import java.util.*;

/** One lexical index per release, shared by class names, hints and property domains. */
final class RowClassMatcher {
  enum Match { WEAK, EXACT_CONTAINED, EXACT }

  private record Phrase(String iri, List<String> words, String language) {}
  private final Map<String, List<Phrase>> literals = new HashMap<>();
  private final Map<String, List<Phrase>> proposals = new HashMap<>();
  private final Map<Set<String>, Set<String>> byConcepts = new HashMap<>();
  private final Set<String> iris = new HashSet<>();

  RowClassMatcher(Collection<OntopiaIndex.Entry> entries) {
    for (var entry : entries) {
      iris.add(entry.uri());
      index(entry.uri(), entry.localName(), "und", entry.term().localName());
      for (var label : entry.term().labels()) index(entry.uri(), label.text(), label.language(), label.tokens());
    }
  }

  private void index(String iri, String text, String language, Set<String> concepts) {
    if (!concepts.isEmpty()) byConcepts.computeIfAbsent(concepts, ignored -> new HashSet<>()).add(iri);
    var words = OntopiaKeywords.words(text);
    if (words.isEmpty()) return;
    literals.computeIfAbsent(words.getFirst(), ignored -> new ArrayList<>()).add(new Phrase(iri, words, language));
    for (var phrase : projections(text))
      proposals.computeIfAbsent(prefix(phrase.getFirst()), ignored -> new ArrayList<>())
          .add(new Phrase(iri, phrase, language));
  }

  Map<String, Match> historical(String text) {
    var hits = new HashMap<String, Match>();
    for (String iri : byConcepts.getOrDefault(ItalianDiscoveryText.concepts(text, 16), Set.of()))
      hits.put(iri, WEAK);
    return hits;
  }

  Map<String, Match> match(String text) {
    var hits = new HashMap<String, Match>();
    var words = OntopiaKeywords.words(text);
    for (int i = 0; i < words.size(); i++) {
      for (var phrase : literals.getOrDefault(words.get(i), List.of())) {
        int end = i + phrase.words().size();
        if (end > words.size() || !words.subList(i, end).equals(phrase.words())) continue;
        if (words.size() == phrase.words().size()) hits.put(phrase.iri(), EXACT);
        else hits.putIfAbsent(phrase.iri(), EXACT_CONTAINED);
      }
    }

    // No projection can produce or overwrite literal evidence.
    historical(text).keySet().forEach(iri -> hits.putIfAbsent(iri, WEAK));
    for (var projected : projections(text)) {
      for (int i = 0; i < projected.size(); i++) {
        for (var phrase : proposals.getOrDefault(prefix(projected.get(i)), List.of()))
          if (matches(phrase.words(), projected, i, phrase.language())) hits.putIfAbsent(phrase.iri(), WEAK);
      }
    }
    return hits;
  }

  /** A person can copy the IRI itself, alone or in a sentence. */
  Set<String> named(String text) {
    var found = new TreeSet<String>();
    for (String word : text.split("[\\s<>\"«»]+")) {
      if (!iris.contains(word)) word = word.replaceAll("^\\(+|[.,;:!?)]+$", "");
      if (iris.contains(word)) found.add(word);
    }
    return found;
  }

  private static List<List<String>> projections(String text) {
    var words = OntopiaKeywords.words(text, true).stream().filter(w -> !DiscoveryStopWords.WORDS.contains(w)).toList();
    if (words.isEmpty()) return List.of();
    var folded = new ArrayList<String>();
    outer: for (int i = 0; i < words.size();) {
      for (var alias : ItalianDiscoveryText.LITERAL_ALIASES) {
        if (matches(alias.words(), words, i, "und")) {
          folded.add("#" + alias.concept());
          i += alias.words().size();
          continue outer;
        }
      }
      folded.add(words.get(i++));
    }
    return folded.equals(words) ? List.of(words) : List.of(words, folded);
  }

  private static String prefix(String word) {
    return word.substring(0, Math.min(2, word.length()));
  }

  private static boolean matches(List<String> phrase, List<String> words, int start, String language) {
    if (start + phrase.size() > words.size()) return false;
    for (int i = 0; i < phrase.size(); i++) {
      String a = phrase.get(i), b = words.get(start + i);
      if (a.equals(b)) continue;
      if (a.startsWith("#") || b.startsWith("#") || !related(a, b, language)) return false;
    }
    return true;
  }

  // Compare only the observed endings. No generated forms or alias strength.
  private static boolean related(String a, String b, String language) {
    if (a.length() > b.length()) return related(b, a, language);
    int end = a.length() - 1;
    if (end < 2 || !b.regionMatches(0, a, 0, end)) return false;
    if (!language.equals("it")) {
      String suffix = b.substring(a.length());
      if (b.startsWith(a) && (suffix.equals("s") || suffix.equals("es"))) return true;
      if (a.endsWith("y") && b.substring(end).equals("ies")) return true;
    }
    if (language.equals("en")) return false;
    boolean hard = "cg".indexOf(a.charAt(end - 1)) >= 0;
    return switch (a.substring(end) + "/" + b.substring(end)) {
      case "a/he", "o/hi" -> hard;
      case "a/e", "e/a" -> !hard;
      case "o/i", "i/o" -> a.charAt(end - 1) != 'i';
      case "i/io", "e/i", "i/e" -> true;
      default -> false;
    };
  }
}

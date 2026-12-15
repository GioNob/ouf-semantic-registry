package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.RowClassMatcher.Strength.*;

import java.util.*;

/** One lexical index per release, shared by class names, hints and property domains. */
final class RowClassMatcher {
  enum Strength {
    NONE, INFLECTED, EXACT;

    Strength through(Strength next) {
      return compareTo(next) <= 0 ? this : next;
    }
  }

  // Extent determines the evidence code, independently of lexical strength.
  record Match(Strength strength, boolean whole) {
    Match best(Match other) {
      int order = strength.compareTo(other.strength);
      return order > 0 || (order == 0 && whole) ? this : other;
    }
  }

  private record Word(String spelling, String key, Strength strength) {
    Word(String spelling, Strength strength) {
      this(spelling, ItalianDiscoveryText.stripAccents(spelling), strength);
    }
  }

  private record Part(String literal, Set<String> variants, Strength strength) {
    static Part of(Word word, String language) {
      String key = word.key();
      return new Part(key, key.startsWith("#") ? Set.of(key) : forms(word.spelling(), language), word.strength());
    }

    Strength match(Word word) {
      String key = word.key();
      var edge = literal.equals(key) ? EXACT : variants.contains(key) ? INFLECTED : NONE;
      return strength.through(edge).through(word.strength());
    }
  }

  private static Strength compare(List<Part> phrase, List<Word> words, int start) {
    if (start + phrase.size() > words.size()) return NONE;
    var strength = EXACT;
    for (int i = 0; i < phrase.size() && strength != NONE; i++)
      strength = strength.through(phrase.get(i).match(words.get(start + i)));
    return strength;
  }

  private record Alias(List<Part> phrase, String concept, Strength strength) {}
  private static final List<Alias> ALIASES = aliases();

  // An explicitly listed variant of an earlier spelling in the same group
  // still traverses an inflection. Keep that edge on both sides of the lookup.
  private static List<Alias> aliases() {
    var result = new ArrayList<Alias>();
    for (var alias : ItalianDiscoveryText.LITERAL_ALIASES) {
      var words = alias.words().stream().map(s -> new Word(s, EXACT)).toList();
      String concept = "#" + alias.concept();
      var strength = EXACT;
      for (var prior : result) {
        if (!prior.concept().equals(concept) || prior.phrase().size() != words.size()) continue;
        var edge = compare(prior.phrase(), words, 0);
        if (edge != NONE) {
          strength = prior.strength().through(edge);
          break;
        }
      }
      result.add(new Alias(parts(words, "und"), concept, strength));
    }
    return List.copyOf(result);
  }

  // Longest phrase first, as in the search index. A folded token retains the
  // weakest edge instead of becoming a new literal.
  private static List<Word> fold(List<Word> words) {
    var folded = new ArrayList<Word>();
    for (int i = 0; i < words.size();) {
      Alias found = null;
      var strength = NONE;
      for (var alias : ALIASES) {
        var edge = compare(alias.phrase(), words, i);
        if (edge == NONE) continue;
        found = alias;
        strength = edge.through(alias.strength());
        break;
      }
      if (found == null) folded.add(words.get(i++));
      else {
        folded.add(new Word(found.concept(), strength));
        i += found.phrase().size();
      }
    }
    return folded;
  }

  private static List<Word> words(String text) {
    var tokens = OntopiaKeywords.words(text, true);
    var content = tokens.stream().filter(s -> !DiscoveryStopWords.WORDS.contains(s)).toList();
    return (content.isEmpty() ? tokens : content).stream().map(s -> new Word(s, EXACT)).toList();
  }

  private static List<Part> parts(List<Word> words, String language) {
    return words.stream().map(w -> Part.of(w, language)).toList();
  }

  private record Phrase(String iri, List<Part> parts) {}
  private final Map<String, List<Phrase>> byFirst = new HashMap<>();
  private final Map<Set<String>, List<Phrase>> byConcepts = new HashMap<>();

  RowClassMatcher(Collection<OntopiaIndex.Entry> entries) {
    for (var entry : entries) {
      index(entry.uri(), entry.localName(), "und", entry.term().localName());
      for (var label : entry.term().labels()) index(entry.uri(), label.text(), label.language(), label.tokens());
    }
  }

  private void index(String iri, String text, String language, Set<String> concepts) {
    var words = words(text);
    if (words.isEmpty()) return;
    add(new Phrase(iri, parts(words, language)));
    var folded = fold(words);
    if (!folded.equals(words)) add(new Phrase(iri, parts(folded, language)));
    if (!concepts.isEmpty()) {
      var content = parts(content(words), language);
      byConcepts.computeIfAbsent(concepts, ignored -> new ArrayList<>()).add(new Phrase(iri, content));
    }
  }

  private void add(Phrase phrase) {
    for (String first : phrase.parts().getFirst().variants())
      byFirst.computeIfAbsent(first, ignored -> new ArrayList<>()).add(phrase);
  }

  private static List<Word> content(List<Word> words) {
    return fold(words.stream().filter(w -> ItalianDiscoveryText.contentWord(w.key())).toList());
  }

  private List<Phrase> conceptHits(String text) {
    return byConcepts.getOrDefault(ItalianDiscoveryText.concepts(text, 16), List.of());
  }

  // The legacy endpoint uses the original unordered search projection as-is.
  Map<String, Match> historical(String text) {
    var hits = new HashMap<String, Match>();
    for (var phrase : conceptHits(text)) hits.put(phrase.iri(), new Match(EXACT, true));
    return hits;
  }

  Map<String, Match> match(String text) {
    var hits = new LinkedHashMap<String, Match>();
    var words = words(text);
    collect(words, hits);
    var folded = fold(words);
    if (!folded.equals(words)) collect(folded, hits);
    // The unordered search projection can only propose. Validate both sides
    // with the same lexical edges so a common stem cannot invent a form.
    var projected = conceptHits(text);
    if (!projected.isEmpty()) {
      var content = content(words);
      for (var phrase : projected) {
        if (hits.containsKey(phrase.iri())) continue;
        if (sameVocabulary(phrase.parts(), content)) hits.put(phrase.iri(), new Match(INFLECTED, false));
      }
    }
    return hits;
  }

  private static boolean sameVocabulary(List<Part> parts, List<Word> words) {
    return !parts.isEmpty() && !words.isEmpty()
        && parts.stream().allMatch(p -> words.stream().anyMatch(w -> p.match(w) != NONE))
        && words.stream().allMatch(w -> parts.stream().anyMatch(p -> p.match(w) != NONE));
  }

  private void collect(List<Word> words, Map<String, Match> hits) {
    for (int i = 0; i < words.size(); i++) {
      for (var phrase : byFirst.getOrDefault(words.get(i).key(), List.of())) {
        var strength = compare(phrase.parts(), words, i);
        if (strength != NONE)
          hits.merge(phrase.iri(), new Match(strength, phrase.parts().size() == words.size()), Match::best);
      }
    }
  }

  private static boolean italian(String language) {
    return language.equals("it") || language.equals("und");
  }

  private static Set<String> forms(String spelling, String language) {
    String word = ItalianDiscoveryText.stripAccents(spelling);
    var forms = new HashSet<String>();
    forms.add(word);
    if (word.length() < 3) return forms;
    String root = word.substring(0, word.length() - 1);
    // Keep literal matching accent-insensitive, but a stressed final vowel is invariable.
    if (italian(language) && spelling.charAt(spelling.length() - 1) == word.charAt(word.length() - 1))
      italianForms(word, root, forms);
    if (language.equals("en") || language.equals("und")) {
      if (word.endsWith("ies")) forms.add(word.substring(0, word.length() - 3) + "y");
      if (word.endsWith("y")) forms.add(root + "ies");
      if (word.endsWith("s") && !word.endsWith("ss")) forms.add(root);
      if (word.matches(".*(ss|ch|sh|x|z)es")) forms.add(word.substring(0, word.length() - 2));
      forms.add(word + (word.matches(".*(s|ch|sh|x|z)") ? "es" : "s"));
    }
    return forms;
  }

  // One step only. Without stress or a lexicon both hard and soft -co/-go plurals
  // are possible, and a plural in -i can have several singulars.
  private static void italianForms(String word, String root, Set<String> forms) {
    switch (word.charAt(word.length() - 1)) {
      case 'a' -> forms.add(root + (root.endsWith("c") || root.endsWith("g") ? "he" : "e"));
      case 'o' -> {
        if (root.endsWith("c") || root.endsWith("g")) forms.add(root + "hi");
        // Includes -cio/-ci and -gio/-gi. Never double the unstressed i.
        forms.add(root.endsWith("i") ? root : root + "i");
      }
      case 'e' -> {
        if (word.endsWith("che") || word.endsWith("ghe"))
          forms.add(root.substring(0, root.length() - 1) + "a");
        else {
          if (!root.endsWith("c") && !root.endsWith("g")) forms.add(root + "a");
          forms.add(root + "i");
        }
      }
      case 'i' -> {
        if (word.endsWith("ii")) return;
        forms.add(word + "o");
        if (word.endsWith("chi") || word.endsWith("ghi"))
          forms.add(root.substring(0, root.length() - 1) + "o");
        else {
          forms.add(root + "o");
          forms.add(root + "e");
        }
      }
    }
  }
}

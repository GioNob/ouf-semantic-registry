package it.comune.trieste.ouf.semantic.application;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Vocabulary learned only from the authorized projection of a release. */
final class ColumnLexicon {
  enum Role { NAME, IDENTIFIER }
  record Generics(String name, String identifier) {
    Generics {
      if (!ColumnMeaning.iri(name) || !ColumnMeaning.iri(identifier) || name.equals(identifier))
        throw new IllegalArgumentException("SEM_BATCH_CONFIG_INVALID");
    }
    Role role(String iri) {
      return name.equals(iri) ? Role.NAME : identifier.equals(iri) ? Role.IDENTIFIER : null;
    }
  }

  private static final Set<String> GRAMMAR = Set.copyOf(Arrays.asList((
      "di del della dello dell dei degli delle da dal dalla dalle in nel nella nell a ad al alla allo all ai " +
      "alle per con su sul sulla il lo la i gli le l un uno una e ed o od d of the to for and on at by an " +
      "ha has have is are che se si s").split(" ")));
  private static final String LITERAL = org.apache.jena.vocabulary.RDFS.Literal.getURI();
  private static final Pattern CAMEL = Pattern.compile("(?<=[\\p{Ll}0-9])(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})");
  private static final Pattern MARKS = Pattern.compile("\\p{M}+");
  private static final Pattern WORD = Pattern.compile("[\\p{L}0-9]+");

  static List<String> words(String text) {
    String separated = CAMEL.matcher(text).replaceAll(" ");
    String plain = MARKS.matcher(Normalizer.normalize(separated, Normalizer.Form.NFKD)).replaceAll("");
    return WORD.matcher(plain.toLowerCase(Locale.ROOT)).results().map(m -> m.group())
        .filter(w -> !GRAMMAR.contains(w)).toList();
  }

  private static String stem(String w) {
    if (w.length() <= 4) return w;
    if (w.endsWith("s") && !w.endsWith("ss")) w = w.substring(0, w.length()-1);
    int end = w.length();
    while (end > 0 && "aeiou".indexOf(w.charAt(end-1)) >= 0) end--;
    if (end < 4) return w;
    return w.substring(0, w.charAt(end-1) == 'h' ? end-1 : end);
  }

  private static double similarity(String w, String v, String root, String other) {
    if (w.equals(v)) return 1;
    if (root.equals(other)) return .95;
    if (w.length() < 3 || v.length() <= w.length()+1 || w.charAt(0) != v.charAt(0)) return 0;
    if (v.startsWith(w)) return .8;
    int pos = 0;
    for (int i = 1; i < w.length(); i++) {
      char c = w.charAt(i);
      if ("aeiou".indexOf(c) >= 0 || (pos = v.indexOf(c, pos+1)) < 0) return 0;
    }
    return .7;
  }

  // Only Italian and English have a head rule. Other translations are display-only.
  private static final List<String> ROLE_LANGUAGES = List.of("it", "en");

  record Forms(List<List<String>> labels, Set<String> words, Set<String> heads, Set<String> labelHeads, String localHead) {
    static Forms of(Map<String,List<String>> names, String local) {
      var labels = new LinkedHashSet<List<String>>();
      var heads = new TreeSet<String>();
      var labelHeads = new TreeSet<String>();
      var all = new TreeSet<String>();
      var localWords = ColumnLexicon.words(local);
      for (String language : ROLE_LANGUAGES) {
        var variants = new TreeSet<String>();
        names.forEach((tag, values) -> {
          if (language.equalsIgnoreCase(tag.split("-", 2)[0])) variants.addAll(values);
        });
        for (String label : variants) {
          var tokens = ColumnLexicon.words(label);
          if (tokens.isEmpty()) continue;
          String head = language.equals("it") ? tokens.getFirst() : tokens.getLast();
          heads.add(head);
          labelHeads.add(head);
          all.addAll(tokens);
          labels.add(tokens.stream().distinct().toList());
        }
      }
      if (!localWords.isEmpty()) {
        heads.add(localWords.getLast());
        all.addAll(localWords);
        labels.add(localWords.stream().distinct().toList());
      }
      return new Forms(List.copyOf(labels), Set.copyOf(all), Set.copyOf(heads), Set.copyOf(labelHeads),
          localWords.isEmpty() ? "" : localWords.getLast());
    }
  }

  record Signal(Role role, double confidence) {}
  private final Map<String,Double> weights;
  private final Map<String,String> stems;
  /** The words that mean a role in this release. */
  final Map<String,Signal> signals;
  private final Map<String,Role> roles, declared;
  final Generics generics;

  ColumnLexicon(Map<String,ColumnIndex.Term> terms, Generics generics) {
    this.generics = generics;
    var counts = new TreeMap<String,Integer>();
    var families = new HashMap<String,String>();
    var assigned = new HashMap<String,Role>();
    var votes = new Votes();
    for (var term : terms.values()) {
      term.forms().words().forEach(w -> counts.merge(w, 1, Integer::sum));
      if (term.kind() == ColumnIndex.Kind.CLASS) continue;
      var parents = ColumnIndex.ancestors(Set.of(term.iri()), terms);
      String top = parents.containsKey(generics.name()) ? generics.name()
          : parents.containsKey(generics.identifier()) ? generics.identifier()
          : parents.keySet().stream().max(Comparator.<String>comparingInt(parents::get)
              .thenComparing(Comparator.naturalOrder())).orElseThrow();
      Role role = generics.role(top);
      if (role != null) assigned.put(term.iri(), role);
      if (role == null && parents.size() == 1) continue;
      families.put(term.iri(), top);
      votes.add(term.forms().heads(), top, term.namespace());
    }
    declared = Map.copyOf(assigned);
    votes.namesBesideCodes(terms, families.keySet(), assigned, generics);
    var learned = votes.signals(generics);
    for (var term : terms.values()) {
      if (families.containsKey(term.iri()) || term.kind() != ColumnIndex.Kind.LITERAL) continue;
      Role role = learned(term.forms(), learned);
      if (role != null) assigned.put(term.iri(), role);
    }
    var idf = new HashMap<String,Double>();
    var roots = new TreeMap<String,String>();
    double n = Math.max(2, terms.size());
    counts.forEach((word, count) -> {
      idf.put(word, Math.max(.15, Math.log(n / count) / Math.log(n)));
      roots.put(word, stem(word));
    });
    weights = Map.copyOf(idf);
    stems = Collections.unmodifiableMap(roots);
    signals = Map.copyOf(learned);
    roles = Map.copyOf(assigned);
  }

  /** The local name decides. When its last word means nothing here, as in a name made of initials, the labels
   * decide, provided that all participating labels agree. */
  private static Role learned(Forms forms, Map<String,Signal> signals) {
    boolean known = signals.containsKey(forms.localHead()) || forms.labelHeads().isEmpty();
    Role role = null;
    for (String head : known ? Set.of(forms.localHead()) : forms.labelHeads()) {
      var signal = signals.get(head);
      if (signal == null || signal.confidence() < .75 || role != null && role != signal.role()) return null;
      role = signal.role();
    }
    return role;
  }

  /** Families seen for each head word, and the independent sources that prove them. */
  private static final class Votes {
    private final Map<String,Map<String,Integer>> counts = new TreeMap<>();
    private final Map<String,Map<String,Set<String>>> sources = new HashMap<>();

    void add(Set<String> heads, String family, String source) {
      for (String head : heads) {
        counts.computeIfAbsent(head, k -> new TreeMap<>()).merge(family, 1, Integer::sum);
        sources.computeIfAbsent(head, k -> new HashMap<>()).computeIfAbsent(family, k -> new HashSet<>()).add(source);
      }
    }

    Map<String,Signal> signals(Generics generics) {
      var learned = new TreeMap<String,Signal>();
      counts.forEach((head, histogram) -> {
        var best = Collections.max(histogram.entrySet(), Map.Entry.<String,Integer>comparingByValue()
            .thenComparing(Map.Entry.comparingByKey()));
        Role role = generics.role(best.getKey());
        double ratio = best.getValue() / (.5 + histogram.values().stream().mapToInt(Integer::intValue).sum());
        if (role != null && ratio >= .6 && best.getValue() >= 3 && sources.get(head).get(best.getKey()).size() >= 2)
          learned.put(head, new Signal(role, ratio));
      });
      return learned;
    }

    /** Many ontologies leave "code of X" and "designation of X" without a family. On the class X the code is known
     * by its head: the only other text that just adds a word to the class name is its name. Every class is a source. */
    void namesBesideCodes(Map<String,ColumnIndex.Term> terms, Set<String> declared, Map<String,Role> assigned,
        Generics generics) {
      var learned = signals(generics);
      var owned = new TreeMap<String,List<ColumnIndex.Term>>();
      for (var term : terms.values())
        if (term.kind() == ColumnIndex.Kind.LITERAL && term.domains().size() == 1 && term.domains().getFirst().size() == 1)
          owned.computeIfAbsent(term.domains().getFirst().iterator().next(), k -> new ArrayList<>()).add(term);
      owned.forEach((iri, properties) -> {
        if (!terms.containsKey(iri)) return;
        var subject = terms.get(iri).forms().words();
        boolean code = false;
        var texts = new TreeMap<String,Set<String>>();
        for (var p : properties) {
          var heads = new TreeSet<String>();
          for (String head : p.forms().heads()) for (var label : p.forms().labels())
            if (label.size() > 1 && label.contains(head)
                && label.stream().allMatch(w -> w.equals(head) || subject.contains(w))) heads.add(head);
          if (heads.isEmpty()) continue;
          boolean family = declared.contains(p.iri());
          if (family ? assigned.get(p.iri()) == Role.IDENTIFIER : heads.stream().map(learned::get)
              .anyMatch(s -> s != null && s.role() == Role.IDENTIFIER)) code = true;
          else if (p.ranges().stream().flatMap(Set::stream).allMatch(t -> t.equals(LITERAL)
              || AssessmentRules.literalType(t) == TableDiscovery.DataType.STRING)) texts.put(p.iri(), heads);
        }
        if (code && texts.size() == 1 && !declared.contains(texts.firstKey()))
          add(texts.firstEntry().getValue(), generics.name(), iri);
      });
    }
  }

  Role role(String iri) { return roles.get(iri); }
  /** The role that the ontology gives to a property, never one learned from the words of its name. */
  Role declared(String iri) { return declared.get(iri); }
  private double weight(String word) { return weights.getOrDefault(word, 1.0); }

  record Match(double fraction, Map<Integer,Double> used, double silent) {
    boolean touched() { return !used.isEmpty(); }
    boolean abbreviated() { return used.containsValue(.7) || used.containsValue(.8); }
  }
  private record Token(int index, double score) {}

  final class Title {
    private final Map<String,Token> matched = new HashMap<>();
    private final Map<Role,Map<Integer,Double>> implied = new EnumMap<>(Role.class);
    private final double[] importance;
    private final double total;

    Title(String title) {
      var parts = Arrays.stream(title.split("\\.")).map(ColumnLexicon::words).filter(p -> !p.isEmpty()).toList();
      var tokens = parts.stream().flatMap(List::stream).toList();
      importance = tokens.stream().mapToDouble(ColumnLexicon.this::weight).toArray();
      int front = parts.isEmpty() ? 0 : tokens.size()-parts.getLast().size();
      double context = Arrays.stream(importance, 0, front).sum();
      double tail = Arrays.stream(importance, front, importance.length).sum();
      for (int i = 0; i < front; i++) importance[i] *= Math.min(1, tail / context);
      total = Arrays.stream(importance).sum();
      for (int i = 0; i < tokens.size(); i++) {
        String word = tokens.get(i), root = stem(word);
        double best = 0;
        Signal chosen = null;
        for (var entry : stems.entrySet()) {
          String v = entry.getKey();
          double score = similarity(word, v, root, entry.getValue());
          if (score == 0) continue;
          var prior = matched.get(v);
          if (prior == null || score >= prior.score()) matched.put(v, new Token(i, score));
          if (score > best && signals.containsKey(v)) { chosen = signals.get(v); best = score; }
        }
        if (chosen != null) implied.computeIfAbsent(chosen.role(), k -> new TreeMap<>())
            .put(i, best * Math.min(1, chosen.confidence()+.2));
      }
    }

    /** Reserve a slot only when the role and the row class explain the entire title. */
    boolean asks(Role role, Map<Integer,Double> rowWords) {
      var roleWords = implied.get(role);
      if (roleWords == null) return false;
      for (int i = 0; i < importance.length; i++)
        if (!roleWords.containsKey(i) && rowWords.getOrDefault(i, 0.) < .95) return false;
      return true;
    }

    double coverage(Map<Integer,Double> used, Role role) {
      var extra = role == null ? Map.<Integer,Double>of() : implied.getOrDefault(role, Map.of());
      double sum = 0;
      for (int i = 0; i < importance.length; i++)
        sum += importance[i] * Math.max(used.getOrDefault(i, 0.), extra.getOrDefault(i, 0.));
      return total == 0 ? 0 : sum / total;
    }

    Match best(Forms forms, Set<String> help) {
      double best = -1, fraction = 0, silent = 1;
      Map<Integer,Double> selected = Map.of();
      for (var label : forms.labels()) {
        double possible = 0, explained = 0, missing = 0;
        var used = new TreeMap<Integer,Double>();
        for (String v : label) {
          var token = matched.get(v);
          double w = weight(v);
          possible += w;
          if (token != null) used.merge(token.index(), token.score(), Math::max);
          explained += w * Math.max(token == null ? 0 : token.score(), help.contains(v) ? .8 : 0);
          if (token == null && !help.contains(v) && (!signals.containsKey(v) || signals.get(v).confidence() < .85))
            missing += w;
        }
        silent = Math.min(silent, missing / possible);
        double ratio = explained / possible;
        double score = coverage(used, null) * (.3 + .7 * ratio);
        if (score > best || score == best && ratio > fraction) {
          best = score;
          fraction = ratio;
          selected = used;
        }
      }
      return new Match(fraction, selected, silent);
    }
  }
}

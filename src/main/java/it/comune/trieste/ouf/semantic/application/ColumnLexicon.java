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

  record Forms(List<List<String>> labels, Set<String> words, Set<String> heads, String localHead) {
    static Forms of(Map<String,List<String>> names, String local) {
      var labels = new LinkedHashSet<List<String>>();
      var heads = new TreeSet<String>();
      var all = new TreeSet<String>();
      var localWords = ColumnLexicon.words(local);
      for (String language : List.of("it", "en", "")) {
        for (String label : language.isEmpty() ? List.of(local) : names.getOrDefault(language, List.of())) {
          var tokens = ColumnLexicon.words(label);
          if (tokens.isEmpty()) continue;
          heads.add(language.equals("it") ? tokens.getFirst() : tokens.getLast());
          all.addAll(tokens);
          labels.add(tokens.stream().distinct().toList());
        }
      }
      return new Forms(List.copyOf(labels), Set.copyOf(all), Set.copyOf(heads),
          localWords.isEmpty() ? "" : localWords.getLast());
    }
  }

  record Signal(Role role, double confidence) {}
  private final Map<String,Double> weights;
  private final Map<String,String> stems;
  private final Map<String,Signal> signals;
  private final Map<String,Role> roles;
  final Generics generics;

  ColumnLexicon(Map<String,ColumnIndex.Term> terms, Generics generics) {
    this.generics = generics;
    var counts = new TreeMap<String,Integer>();
    var families = new HashMap<String,String>();
    var assigned = new HashMap<String,Role>();
    var votes = new HashMap<String,Map<String,Integer>>();
    var sources = new HashMap<String,Map<String,Set<String>>>();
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
      for (String head : term.forms().heads()) {
        votes.computeIfAbsent(head, k -> new TreeMap<>()).merge(top, 1, Integer::sum);
        sources.computeIfAbsent(head, k -> new HashMap<>()).computeIfAbsent(top, k -> new HashSet<>())
            .add(term.namespace());
      }
    }
    var learned = new TreeMap<String,Signal>();
    votes.forEach((head, histogram) -> {
      var best = Collections.max(histogram.entrySet(), Map.Entry.<String,Integer>comparingByValue()
          .thenComparing(Map.Entry.comparingByKey()));
      Role role = generics.role(best.getKey());
      double ratio = best.getValue() / (.5 + histogram.values().stream().mapToInt(Integer::intValue).sum());
      if (role != null && ratio >= .6 && best.getValue() >= 3 && sources.get(head).get(best.getKey()).size() >= 2)
        learned.put(head, new Signal(role, ratio));
    });
    for (var term : terms.values()) {
      var head = learned.get(term.forms().localHead());
      if (!families.containsKey(term.iri()) && term.kind() == ColumnIndex.Kind.LITERAL
          && head != null && head.confidence() >= .75) assigned.put(term.iri(), head.role());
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

  Role role(String iri) { return roles.get(iri); }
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

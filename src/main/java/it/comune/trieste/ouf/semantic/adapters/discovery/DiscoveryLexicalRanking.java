package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.net.URI;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.ToDoubleFunction;
import org.springframework.boot.context.properties.bind.DefaultValue;

final class DiscoveryLexicalRanking {
  static final String NO_CANDIDATE = "NO_CREDIBLE_CANDIDATE";

  public record Settings(@DefaultValue("0.59") double threshold,
      @DefaultValue("0.90") double labelWeight, @DefaultValue("0.81") double localNameWeight,
      @DefaultValue("0.04") double commentWeight, @DefaultValue("0.045") double descriptionWeight,
      @DefaultValue("0.05") double sampleWeight, @DefaultValue("0.06") double domainWeight) {
    static final Settings DEFAULT = new Settings(.59, .90, .81, .04, .045, .05, .06);

    public Settings {
      if (!Double.isFinite(threshold) || threshold <= 0 || threshold > 1)
        throw new IllegalArgumentException("Invalid discovery threshold");
      for (double weight : new double[]{labelWeight, localNameWeight, commentWeight,
          descriptionWeight, sampleWeight, domainWeight}) {
        if (!Double.isFinite(weight) || weight < 0 || weight > 1)
          throw new IllegalArgumentException("Invalid discovery weight");
      }
    }
  }

  record Label(String text, String language, Set<String> tokens) {
    Label(String text, String language) { this(text, language, ItalianDiscoveryText.concepts(text)); }
  }

  record Term(List<Label> labels, Set<String> localName, Set<String> comments, Set<String> ranges,
              Set<Set<String>> commentForms) {
    Term(List<Label> labels, Set<String> localName, Set<String> comments, Set<String> ranges) {
      this(labels, localName, comments, ranges, Set.of());
    }
    Term(List<Label> labels, String localName, String comments, Set<String> ranges) {
      this(labels, ItalianDiscoveryText.concepts(localName), ItalianDiscoveryText.concepts(comments), ranges);
    }
    Set<String> vocabulary() {
      var words = new HashSet<>(localName);
      words.addAll(comments);
      for (var label : labels) words.addAll(label.tokens());
      return words;
    }
  }

  record Corpus(Map<String, Double> idf, double unseen) implements ToDoubleFunction<String> {
    static Corpus of(List<Term> terms) {
      var counts = new HashMap<String, Integer>();
      for (var term : terms) for (String token : term.vocabulary()) counts.merge(token, 1, Integer::sum);
      return fromCounts(terms.size(), counts);
    }

    static Corpus fromCounts(int termCount, Map<String, Integer> counts) {
      var idf = new HashMap<String, Double>();
      double size = termCount + 1.0;
      counts.forEach((token, count) -> idf.put(token, 1 + Math.log(size / (1 + count))));
      return new Corpus(Map.copyOf(idf), 1 + Math.log(size));
    }
    @Override public double applyAsDouble(String token) { return idf.getOrDefault(token, unseen); }
  }

  record Evidence(Set<String> intent, Set<String> description, List<String> samples,
                  List<String> languages, DataType sampleType) {
    Evidence withIntent(Set<String> property) {
      return new Evidence(property, description, samples, languages, sampleType);
    }

    Evidence(Query query, int limit) {
      this(ItalianDiscoveryText.concepts(query.intent(), limit),
          ItalianDiscoveryText.concepts(Objects.toString(query.context().description(), ""), 48),
          query.context().sampleValues(), query.preferredLanguages(), sense(query.context().sampleValues()));
    }
  }

  record Match(double score, String reason, Label label) {}

  static Match score(Evidence query, Term term, Corpus corpus, Settings settings, int hop, double valueCoverage) {
    Label best = null;
    double label = 0;
    for (var candidate : term.labels()) {
      double similarity = similarity(query.intent(), candidate.tokens(), corpus);
      int language = query.languages().indexOf(candidate.language());
      double weighted = similarity * settings.labelWeight() * (language < 0 ? .98 : 1 - .004 * language);
      if (weighted > label) {
        label = weighted;
        best = candidate;
      }
    }
    double local = settings.localNameWeight() * similarity(query.intent(), term.localName(), corpus);
    double primary = Math.max(label, local);
    boolean commentForm = term.commentForms().contains(query.intent()) && primary < settings.localNameWeight();
    if (commentForm) primary = settings.localNameWeight();
    if (primary == 0) return new Match(0, "NO_HEADER_TOKEN_MATCH", best);
    double comments = settings.commentWeight() * coverage(query.intent(), term.comments(), corpus);
    Set<String> vocabulary = term.vocabulary();
    double description = settings.descriptionWeight() * coverage(query.description(), vocabulary, corpus);
    double type = compatibility(query.sampleType(), term.ranges());
    double samples = settings.sampleWeight() * (type < 0 ? type : Math.max(type, valueCoverage));
    double domain = settings.domainWeight() * switch (hop) {
      case 1 -> 1;
      case 2 -> .8;
      case 3 -> .55;
      default -> 0;
    };
    var matched = new TreeSet<>(query.intent());
    if (!commentForm) matched.retainAll(local > label ? term.localName() : best.tokens());
    String reason = "TOKEN_MATCH:" + String.join(",", matched) + (commentForm ? " [COMMENT]" : local > label ? " [LOCAL_NAME]" : " [LABEL]");
    if (description > 0) reason += "; DESCRIPTION";
    if (samples != 0) reason += samples > 0 ? "; SAMPLE_COMPATIBLE" : "; SAMPLE_TYPE_CONFLICT";
    if (hop > 0) reason += switch (hop) {
      case 1 -> "; DIRECT_DOMAIN";
      case 2 -> "; INHERITED_DOMAIN";
      default -> "; ONE_RANGE_STEP";
    };
    double support = comments + description + Math.max(samples, 0) + domain;
    double score = primary + (1 - primary) * support + Math.min(samples, 0);
    return new Match(Math.clamp(score, 0, 1), reason, best);
  }

  /** Require distinctive overlap before definitions alone can recall a class. */
  static double definitionMatch(Set<String> intent, Term term, Corpus corpus) {
    if (intent.isEmpty() || term.comments().isEmpty()) return 0;
    long overlap = intent.stream().filter(term.comments()::contains).count();
    if (overlap < Math.min(2, intent.size())) return 0;
    double coverage = coverage(intent, term.comments(), corpus);
    return coverage < .40 ? 0 : coverage * (.80 + .20 * coverage(term.comments(), intent, corpus));
  }

  private static double similarity(Set<String> intent, Set<String> field, Corpus corpus) {
    return coverage(intent, field, corpus) * (.30 + .70 * coverage(field, intent, corpus));
  }

  private static double coverage(Set<String> from, Set<String> to, Corpus corpus) {
    if (from.isEmpty()) return 0;
    double hit = 0, total = 0;
    for (String token : from) {
      double weight = corpus.applyAsDouble(token);
      total += weight;
      if (to.contains(token)) hit += weight;
    }
    return hit / total;
  }

  enum DataType { DATE, DECIMAL, URL, EMAIL, TEXT, UNKNOWN }

  static double compatibility(DataType type, Set<String> ranges) {
    if (ranges.isEmpty() || type == DataType.UNKNOWN) return 0;
    var known = ranges.stream().map(DiscoveryLexicalRanking::rangeType).filter(t -> t != DataType.UNKNOWN).toList();
    if (known.contains(type)) return 1;
    if ((type == DataType.EMAIL || type == DataType.URL) && known.contains(DataType.TEXT)) return .5;
    return known.size() == ranges.size() ? -2 : 0;
  }

  private static DataType rangeType(String range) {
    if ("https://w3id.org/italia/onto/SM/Email".equals(range)
        || "https://w3id.org/italia/onto/SM/CertifiedEmail".equals(range)) return DataType.EMAIL;
    if ("https://w3id.org/italia/onto/SM/WebSite".equals(range)) return DataType.URL;
    String xsd = "http://www.w3.org/2001/XMLSchema#";
    if (!range.startsWith(xsd)) return DataType.UNKNOWN;
    return switch (range.substring(xsd.length())) {
      case "date", "dateTime", "dateTimeStamp" -> DataType.DATE;
      case "decimal", "float", "double" -> DataType.DECIMAL;
      case "anyURI" -> DataType.URL;
      case "string", "normalizedString", "token" -> DataType.TEXT;
      default -> DataType.UNKNOWN;
    };
  }

  static DataType sense(List<String> values) {
    if (values.isEmpty()) return DataType.UNKNOWN;
    var type = sampleType(values.getFirst());
    return values.stream().allMatch(value -> sampleType(value) == type) ? type : DataType.UNKNOWN;
  }

  private static DataType sampleType(String value) {
    if (value.matches("[^\\s@]+@[^\\s@.]+(?:\\.[^\\s@.]+)+")) return DataType.EMAIL;
    try {
      var uri = URI.create(value);
      if (uri.getHost() != null && ("https".equalsIgnoreCase(uri.getScheme())
          || "http".equalsIgnoreCase(uri.getScheme()))) return DataType.URL;
    } catch (IllegalArgumentException ignored) {}
    if (value.matches("[+-]?\\d+[.,]\\d+")) return DataType.DECIMAL;
    if (value.matches("\\d{4}-\\d{2}-\\d{2}(?:T.*)?")) {
      try {
        if (value.length() == 10) LocalDate.parse(value);
        else if (value.matches(".*(?:Z|[+-]\\d{2}:\\d{2})$")) OffsetDateTime.parse(value);
        else LocalDateTime.parse(value);
        return DataType.DATE;
      } catch (DateTimeParseException ignored) {}
    }
    return DataType.TEXT;
  }

  private DiscoveryLexicalRanking() {}
}

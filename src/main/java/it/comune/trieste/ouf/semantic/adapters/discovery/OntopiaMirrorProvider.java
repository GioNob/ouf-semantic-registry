package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.application.NamespaceFilteredDiscoveryProvider;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties(OntopiaMirrorProperties.class)
public class OntopiaMirrorProvider implements NamespaceFilteredDiscoveryProvider {
  public static final String ID = "ONTOPIA_MIRROR";
  private static final String LINEAGE = "https://w3id.org/ouf/semantic/provenance#";
  private static final double LOCAL_NAME_WEIGHT = 0.65;
  private static final double COMMENT_WEIGHT = 0.21;
  private static final double LABEL_PRECISION_WEIGHT = 0.20;
  private static final double LABEL_PREFIX_WEIGHT = 0.48;
  private static final double DEFINITION_SUPPORT_WEIGHT = 0.06;
  private static final double EXACT_LABEL_BONUS = 0.6;
  private static final double EXACT_ITALIAN_LABEL_BONUS = 1.0;
  private final OntopiaMirrorProperties config;
  private final OntopiaSnapshot.Verified snapshot;
  private final Map<String, Corpus> index;

  private record Label(String language, List<String> words, Set<String> roots, int definitionMentions) {}
  private record Indexed(OntopiaSnapshot.Definition definition, Set<String> labels, Set<String> localName,
                         Set<String> comments, List<Label> phrases) {}
  private record Corpus(List<Indexed> entries, Map<String, Double> inverseDocumentFrequencies, double unseenIdf) {
    double idf(String root) {
      return inverseDocumentFrequencies.getOrDefault(root, unseenIdf);
    }
  }
  private record Keyword(OntopiaKeywords.Term term, double idf) {}
  private record Match(Indexed entry, double points, double labelPrecision, List<String> matchedTerms) {}

  public OntopiaMirrorProvider(OntopiaMirrorProperties config) {
    this.config = config;
    OntopiaSnapshot.Verified verified = null;
    if (config.enabled()) {
      try {
        verified = OntopiaSnapshot.read(config.snapshotDirectory(), config.manifestSha256());
      } catch (IOException | RuntimeException error) {
        // Keep the rejection scoped to the mirror. Paths and source content stay out of operational logs.
        LoggerFactory.getLogger(OntopiaMirrorProvider.class).warn("ONTOPIA_SNAPSHOT_REJECTED");
      }
    }
    snapshot = verified;
    index = snapshot == null ? Map.of() : index(snapshot.definitions());
  }

  @Override public String providerId() { return ID; }
  @Override public boolean enabled() { return config.enabled(); }

  @Override
  public FilteredResult searchWithNamespaceFilter(Query query) {
    return searchWithNamespaceFilter(query, DiscoveryTraffic.NONE);
  }

  @Override
  public FilteredResult searchWithNamespaceFilter(Query query, DiscoveryTraffic traffic) {
    if (!enabled()) return new FilteredResult(new SearchResult(List.of(), 0), 0);
    if (snapshot == null) throw new BoundedGatewayClient.ProviderFailure("ONTOPIA_SNAPSHOT_REJECTED");
    var terms = OntopiaKeywords.terms(query.intent());
    var phrase = OntopiaKeywords.words(query.intent());
    if (terms.isEmpty()) return new FilteredResult(new SearchResult(List.of(), 0), 0);
    // The registry can request kinds for which OntoPiA has no definitions (e.g. RULE).
    var corpus = index.get(query.artifactType());
    if (corpus == null) return new FilteredResult(new SearchResult(List.of(), 0), 0);
    var keywords = terms.stream().map(term -> new Keyword(term, corpus.idf(term.root()))).toList();
    var first = keywords.getFirst();
    double queryWeight = keywords.stream().mapToDouble(Keyword::idf).sum();
    double maxScore = queryWeight * (1 + LABEL_PRECISION_WEIGHT + EXACT_ITALIAN_LABEL_BONUS)
        + (LABEL_PREFIX_WEIGHT + 2 * DEFINITION_SUPPORT_WEIGHT) * first.idf();
    var matches = new ArrayList<Match>();
    int excluded = 0;
    for (var entry : corpus.entries()) {
      checkDeadline(query);
      var matched = new ArrayList<String>();
      double points = 0;
      for (var keyword : keywords) {
        double weight = weight(entry, keyword.term().root());
        if (weight > 0) {
          points += weight * keyword.idf();
          matched.add(keyword.term().word());
        }
      }
      if (points == 0) continue;
      if (!config.admits(entry.definition().uri())) {
        excluded++;
        continue;
      }
      double labelPrecision = 0;
      double labelPrefix = 0;
      double exact = 0;
      for (var label : entry.phrases()) {
        double matchedWeight = 0;
        int matchedRoots = 0;
        for (var keyword : keywords) {
          if (label.roots().contains(keyword.term().root())) {
            matchedWeight += keyword.idf();
            matchedRoots++;
          }
        }
        double precision = matchedWeight * Math.min(1.0, matchedRoots / (double) label.roots().size());
        labelPrecision = Math.max(labelPrecision, precision);
        // The leading keyword can identify the field itself, with later words supplying context.
        if (label.words().getFirst().equals(first.term().word())) {
          double support = DEFINITION_SUPPORT_WEIGHT * label.definitionMentions();
          labelPrefix = Math.max(labelPrefix, (LABEL_PREFIX_WEIGHT + support) * first.idf());
        }
        if (label.words().equals(phrase)) {
          exact = Math.max(exact, "it".equals(label.language()) ? EXACT_ITALIAN_LABEL_BONUS : EXACT_LABEL_BONUS);
        }
      }
      matches.add(new Match(entry, points + LABEL_PRECISION_WEIGHT * labelPrecision + labelPrefix + exact * queryWeight,
          labelPrecision, matched));
    }
    matches.sort(Comparator.comparingDouble(Match::points).thenComparingDouble(Match::labelPrecision)
        .thenComparingInt(match -> match.matchedTerms().size()).reversed());
    var results = matches.stream().limit(config.maxCandidates())
        .map(match -> candidate(match, maxScore)).toList();
    checkDeadline(query);
    return new FilteredResult(new SearchResult(results, 0), excluded);
  }

  private static void checkDeadline(Query query) {
    if (Thread.currentThread().isInterrupted()) throw new BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
    if (!Instant.now().isBefore(query.deadline())) throw new BoundedGatewayClient.ProviderFailure("PROVIDER_TIMEOUT");
  }

  private static double weight(Indexed entry, String term) {
    if (entry.labels().contains(term)) return 1.0;
    if (entry.localName().contains(term)) return LOCAL_NAME_WEIGHT;
    return entry.comments().contains(term) ? COMMENT_WEIGHT : 0;
  }

  private static Map<String, Corpus> index(List<OntopiaSnapshot.Definition> definitions) {
    var entries = new EnumMap<OntopiaSnapshot.Kind, List<Indexed>>(OntopiaSnapshot.Kind.class);
    for (var definition : definitions) {
      entries.computeIfAbsent(definition.type(), key -> new ArrayList<>()).add(indexed(definition));
    }
    var corpora = new HashMap<String, Corpus>();
    entries.forEach((type, documents) -> {
      var frequencies = new HashMap<String, Integer>();
      for (var document : documents) {
        var roots = new HashSet<>(document.labels());
        roots.addAll(document.localName());
        roots.addAll(document.comments());
        for (var root : roots) frequencies.merge(root, 1, Integer::sum);
      }
      double size = documents.size() + 1.0;
      var idf = new HashMap<String, Double>();
      frequencies.forEach((root, count) -> idf.put(root, 1 + Math.log(size / (count + 1.0))));
      corpora.put(type.name(), new Corpus(List.copyOf(documents), Map.copyOf(idf), 1 + Math.log(size)));
    });
    return Map.copyOf(corpora);
  }

  private static Indexed indexed(OntopiaSnapshot.Definition definition) {
    String uri = definition.uri();
    String local = uri.substring(Math.max(uri.lastIndexOf('/'), uri.lastIndexOf('#')) + 1);
    var phrases = new ArrayList<Label>();
    var labelRoots = new HashSet<String>();
    definition.labels().forEach((language, labels) -> {
      var comments = definition.comments().getOrDefault(language, List.of()).stream()
          .map(OntopiaKeywords::words).toList();
      for (String label : labels) {
        var roots = OntopiaKeywords.roots(label);
        if (roots.isEmpty()) continue;
        var words = OntopiaKeywords.words(label);
        labelRoots.addAll(roots);
        phrases.add(new Label(language, words, roots, definitionMentions(words, comments)));
      }
    });
    return new Indexed(definition, Set.copyOf(labelRoots), OntopiaKeywords.roots(local),
        roots(definition.comments()), List.copyOf(phrases));
  }

  private static int definitionMentions(List<String> label, List<List<String>> comments) {
    int count = 0;
    for (var comment : comments) {
      var remaining = comment;
      int offset;
      while ((offset = Collections.indexOfSubList(remaining, label)) >= 0) {
        if (++count == 2) return count;
        remaining = remaining.subList(offset + label.size(), remaining.size());
      }
    }
    return count;
  }

  private static Set<String> roots(Map<String, List<String>> values) {
    var result = new HashSet<String>();
    for (var group : values.values()) {
      for (var value : group) result.addAll(OntopiaKeywords.roots(value));
    }
    return Set.copyOf(result);
  }

  private Candidate candidate(Match match, double maxScore) {
    var definition = match.entry().definition();
    var manifest = snapshot.manifest();
    String source = OntopiaSnapshot.sourceLocation(config.provenanceBaseUrl(), manifest.commit(), definition.sourceFile());
    var labels = new TreeMap<String, String>();
    definition.labels().forEach((language, values) -> {
      if (!values.isEmpty()) labels.put(language, values.getFirst());
    });
    String lineage = triple(source, "providerId", ID) + triple(source, "commit", manifest.commit())
        + triple(source, "fileSha256", definition.fileSha256())
        + triple(source, "snapshotSha256", manifest.artifactSha256())
        + triple(source, "manifestSha256", snapshot.manifestSha256());
    var reasons = match.matchedTerms().stream().map(term -> "KEYWORD_MATCH:" + term).toList();
    return new Candidate(definition.uri(), source, definition.type().name(), "HIGH",
        match.points() / maxScore, reasons, List.of(),
        definition.rdf().getBytes(StandardCharsets.UTF_8), "application/n-triples",
        (lineage + (definition.ontologyRdf() == null ? "" : definition.ontologyRdf())).getBytes(StandardCharsets.UTF_8),
        Map.copyOf(labels));
  }

  private static String triple(String source, String property, String value) {
    // Values here are the fixed provider ID or validated hexadecimal digests.
    return "<" + source + "> <" + LINEAGE + property + "> \"" + value + "\" .\n";
  }
}

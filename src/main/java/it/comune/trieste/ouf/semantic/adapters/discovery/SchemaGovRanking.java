package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.util.*;

final class SchemaGovRanking {
  record Match(String uri,double score,String label,String language,String reason,String artifactType) {
    List<String> reasons(){
      String source=label.isEmpty()?"schema.gov.it SPARQL match":"label: "+label+(language.isEmpty()?"":" ["+language+"]");
      return List.of(source,reason+" (score "+score+")");
    }
  }

  private static final class Resource {
    final Set<DiscoveryLexicalRanking.Label> labels = new LinkedHashSet<>();
    final Set<String> comments = new TreeSet<>();
    final Set<String> ranges = new TreeSet<>();
  }

  static List<Match> rank(JsonNode rows, Query query, int wordLimit, int minimum,
      SchemaGovProperties.HLazy settings) {
    if (rows.size() > 50) throw invalid();
    var resources = new TreeMap<String, Resource>();
    for (var row : rows) {
      String uri = row.path("resource").path("value").textValue();
      if (uri == null || uri.isBlank()) throw invalid();
      var entry = resources.computeIfAbsent(uri, ignored -> new Resource());
      String label = value(row, "label");
      if (!label.isBlank()) entry.labels.add(new DiscoveryLexicalRanking.Label(label,
          row.path("label").path("xml:lang").asText("").toLowerCase(Locale.ROOT)));
      entry.comments.addAll(ItalianDiscoveryText.concepts(value(row, "comment")));
      String range = value(row, "range");
      if (!range.isBlank()) entry.ranges.add(range);
    }

    var documents = new TreeMap<String, DiscoveryLexicalRanking.Term>();
    resources.forEach((uri, entry) -> {
      var labels = entry.labels.stream().sorted(Comparator.comparing(DiscoveryLexicalRanking.Label::text)
          .thenComparing(DiscoveryLexicalRanking.Label::language)).toList();
      documents.put(uri, new DiscoveryLexicalRanking.Term(labels,
          ItalianDiscoveryText.concepts(ItalianDiscoveryText.localName(uri)), entry.comments, entry.ranges));
    });
    var corpus = DiscoveryLexicalRanking.Corpus.of(List.copyOf(documents.values()));
    var evidence = new DiscoveryLexicalRanking.Evidence(query, wordLimit);
    var weights = settings.scoring();
    double normalization = Math.max(1, weights.labelCoverage() + weights.labelPrecision());
    // Reuse the national provider's existing weights and its normalized acceptance threshold.
    var scoring = new DiscoveryLexicalRanking.Settings(settings.acceptThreshold()/(settings.acceptThreshold()+normalization),
        .94 * (weights.labelCoverage() + weights.labelPrecision()) / normalization,
        Math.min(.89, .89 * (weights.labelCoverage() + weights.localName()) / normalization),
        Math.min(1, weights.comment() / normalization), weights.descriptionFactor(),
        Math.min(1, weights.sampleTypeWeight() / normalization), 0);
    int coverage = evidence.intent().size() < 3 ? 1 : Math.min(minimum, evidence.intent().size());
    var matches = new ArrayList<Match>();
    documents.forEach((uri, term) -> {
      var vocabulary = term.vocabulary();
      if (evidence.intent().stream().filter(vocabulary::contains).count() < coverage) return;
      var match = DiscoveryLexicalRanking.score(evidence, term, corpus, scoring, 0, 0);
      if (match.score() < scoring.threshold()) return;
      String label = match.label() == null ? "" : match.label().text();
      String language = match.label() == null ? "" : match.label().language();
      matches.add(new Match(uri, match.score(), label, language, match.reason(), null));
    });
    return matches.stream().sorted(Comparator.comparingDouble(Match::score).reversed().thenComparing(Match::uri)).toList();
  }

  private static String value(JsonNode row, String name) {
    return row.path(name).path("value").asText("");
  }

  private static BoundedGatewayClient.ProviderFailure invalid() {
    return new BoundedGatewayClient.ProviderFailure("SCHEMA_GOV_SPARQL_RESULT_INVALID");
  }
}

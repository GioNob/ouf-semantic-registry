package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.application.NamespaceFilteredDiscoveryProvider;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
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
  private final OntopiaMirrorProperties config;
  private final OntopiaSnapshot.Verified snapshot;
  private final List<Indexed> index;

  private record Indexed(OntopiaSnapshot.Definition definition, Set<String> labels, Set<String> localName,
                         Set<String> comments, Set<List<String>> completeLabels) {}
  private record Match(Indexed entry, int points, List<String> matchedTerms) {}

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
    index = snapshot == null ? List.of() : snapshot.definitions().stream().map(OntopiaMirrorProvider::indexed).toList();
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
    var requested = OntopiaSnapshot.Kind.valueOf(query.artifactType());
    var matches = new ArrayList<Match>();
    int excluded = 0;
    for (var entry : index) {
      checkDeadline(query);
      if (entry.definition().type() != requested) continue;
      var matched = new ArrayList<String>();
      int points = 0;
      for (var term : terms) {
        int weight = weight(entry, term.root());
        if (weight > 0) {
          points += weight;
          matched.add(term.word());
        }
      }
      if (points == 0) continue;
      if (!config.admits(entry.definition().uri())) {
        excluded++;
        continue;
      }
      if (entry.completeLabels().contains(phrase)) points += 10;
      matches.add(new Match(entry, points, matched));
    }
    matches.sort(Comparator.comparingInt(Match::points).reversed().thenComparing(m -> m.entry().definition().uri()));
    var results = matches.stream().limit(config.maxCandidates())
        .map(match -> candidate(match, terms.size())).toList();
    checkDeadline(query);
    return new FilteredResult(new SearchResult(results, 0), excluded);
  }

  private static void checkDeadline(Query query) {
    if (Thread.currentThread().isInterrupted()) throw new BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
    if (!Instant.now().isBefore(query.deadline())) throw new BoundedGatewayClient.ProviderFailure("PROVIDER_TIMEOUT");
  }

  private static int weight(Indexed entry, String term) {
    if (entry.labels().contains(term)) return 10;
    if (entry.localName().contains(term)) return 8;
    return entry.comments().contains(term) ? 2 : 0;
  }

  private static Indexed indexed(OntopiaSnapshot.Definition definition) {
    String uri = definition.uri();
    String local = uri.substring(Math.max(uri.lastIndexOf('/'), uri.lastIndexOf('#')) + 1);
    var phrases = new HashSet<List<String>>();
    for (var labels : definition.labels().values()) {
      for (String label : labels) phrases.add(OntopiaKeywords.words(label));
    }
    return new Indexed(definition, roots(definition.labels()), OntopiaKeywords.roots(local),
        roots(definition.comments()), Set.copyOf(phrases));
  }

  private static Set<String> roots(Map<String, List<String>> values) {
    var result = new HashSet<String>();
    for (var group : values.values()) {
      for (var value : group) result.addAll(OntopiaKeywords.roots(value));
    }
    return Set.copyOf(result);
  }

  private Candidate candidate(Match match, int termCount) {
    var definition = match.entry().definition();
    var manifest = snapshot.manifest();
    String source = sourceLocation(manifest.commit(), definition.sourceFile());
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
        match.points() / (10.0 * termCount + 10), reasons, List.of(),
        definition.rdf().getBytes(StandardCharsets.UTF_8), "application/n-triples",
        (lineage + (definition.ontologyRdf() == null ? "" : definition.ontologyRdf())).getBytes(StandardCharsets.UTF_8),
        Map.copyOf(labels));
  }

  static String sourceLocation(String commit, String file) {
    try {
      return new URI("https", "github.com", "/italia/daf-ontologie-vocabolari-controllati/blob/"
          + commit + "/" + file, null).toASCIIString();
    } catch (URISyntaxException invalid) {
      throw new IllegalArgumentException("Invalid snapshot source path", invalid);
    }
  }

  private static String triple(String source, String property, String value) {
    // Values here are the fixed provider ID or validated hexadecimal digests.
    return "<" + source + "> <" + LINEAGE + property + "> \"" + value + "\" .\n";
  }
}

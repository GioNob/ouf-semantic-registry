package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Search a local snapshot with the registry's provider without starting Spring or PostgreSQL. */
public final class OntopiaMirrorSearch {
  private OntopiaMirrorSearch() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 3 || args.length % 2 == 0) {
      throw new IllegalArgumentException("Usage: OntopiaMirrorSearch <snapshot-dir> <type> <intent> [<type> <intent> ...]");
    }
    var config = new OntopiaMirrorProperties(true, Path.of(args[0]), System.getProperty("ontopia.manifestSha256"),
        System.getProperty("ontopia.provenanceBaseUrl"),
        List.of(OntopiaSnapshot.ONTO, OntopiaSnapshot.CV), 5);
    var provider = new OntopiaMirrorProvider(config);
    var output = new ArrayList<Object>();
    for (int i = 1; i < args.length; i += 2) {
      var query = new Query(args[i], args[i + 1], List.of("it", "en"));
      var hits = new ArrayList<Object>();
      var search = provider.searchWithExclusions(query);
      for (var candidate : search.candidates()) {
        var row = new LinkedHashMap<String, Object>();
        row.put("uri", candidate.canonicalUri());
        row.put("label", candidate.labels().getOrDefault("it",
            candidate.labels().getOrDefault("en", candidate.labels().get("und"))));
        row.put("score", candidate.score());
        row.put("source", candidate.sourceLocation());
        row.put("reasons", candidate.reasons());
        hits.add(row);
      }
      var result = new LinkedHashMap<String, Object>();
      result.put("providerId", provider.providerId());
      result.put("artifactType", query.artifactType());
      result.put("intent", query.intent());
      result.put("candidates", hits);
      if (search.diagnostics() != null) result.put("diagnostics", search.diagnostics());
      output.add(result);
    }
    System.out.write(OntopiaSnapshot.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(output));
    System.out.println();
  }
}

package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import java.util.UUID;

/** Invalid term data is local to a revision. Never downgrade a failed digest or a storage failure. */
public final class CatalogTerm {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CatalogTerm.class);

  private CatalogTerm() {}

  public static boolean valid(String iri, UUID revision, String version) {
    return ColumnMeaning.iri(iri) && validVersion(revision,version);
  }

  static boolean validVersion(UUID revision, String version) {
    return revision != null && PublishedBatchSearch.boundedText(version,128) && !version.isBlank();
  }

  public static void exclude(UUID revision, String code) {
    log.warn("catalog term excluded revision={} cause={}",revision,code);
  }

  static void malformed(UUID revision, RuntimeException failure) {
    if (failure instanceof SafeRdfParser.UnsafeRdf || failure instanceof org.apache.jena.riot.RiotException) {
      exclude(revision,"SEM_TERM_RDF_INVALID");
      return;
    }
    if (!(failure instanceof IllegalStateException || failure instanceof IllegalArgumentException)) throw failure;
    switch (failure.getMessage()) {
      case "SEM_READ_RDF_SIZE_LIMIT", "SEM_READ_RDF_REMOTE_CONTEXT_FORBIDDEN", "SEM_READ_RDF_JSON_INVALID",
           "SEM_READ_JSON_INVALID" -> exclude(revision,failure.getMessage());
      case "JSON_INVALID", "JSON_OBJECT", "JSON_SURROGATE", "JSON_UNSAFE_NUMBER" -> exclude(revision,"SEM_READ_JSON_INVALID");
      case null, default -> throw failure;
    }
  }
}

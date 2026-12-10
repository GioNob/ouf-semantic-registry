package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties("ouf.semantic.providers.ontopia-mirror")
public record OntopiaMirrorProperties(
    boolean enabled,
    Path snapshotDirectory,
    String manifestSha256,
    String provenanceBaseUrl,
    @DefaultValue({"https://w3id.org/italia/onto/", "https://w3id.org/italia/controlled-vocabulary/"})
    List<String> namespacePrefixes,
    @DefaultValue("10") int maxCandidates,
    @DefaultValue DiscoveryLexicalRanking.Settings ranking) {
  public OntopiaMirrorProperties(boolean enabled, Path snapshotDirectory, String manifestSha256,
      String provenanceBaseUrl, List<String> namespacePrefixes, int maxCandidates) {
    this(enabled, snapshotDirectory, manifestSha256, provenanceBaseUrl, namespacePrefixes, maxCandidates,
        DiscoveryLexicalRanking.Settings.DEFAULT);
  }

  @ConstructorBinding
  public OntopiaMirrorProperties {
    if (enabled && !OntopiaSnapshot.validPin(manifestSha256)) {
      throw new IllegalArgumentException("ontopia-mirror.manifest-sha256 is required and must be a SHA-256 digest");
    }
    if (provenanceBaseUrl == null || provenanceBaseUrl.isBlank()) {
      provenanceBaseUrl = null;
    } else {
      // The publisher's URL prefix is an operator assertion about where the checkout is available.
      var base = URI.create(provenanceBaseUrl.strip());
      if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null
          || base.getQuery() != null || base.getFragment() != null) {
        throw new IllegalArgumentException("ontopia-mirror.provenance-base-url must be an HTTPS URL prefix");
      }
      provenanceBaseUrl = base.toASCIIString();
      if (!provenanceBaseUrl.endsWith("/")) provenanceBaseUrl += "/";
    }
    namespacePrefixes = List.copyOf(namespacePrefixes);
    if (maxCandidates < 1 || maxCandidates > 64 || namespacePrefixes.isEmpty() || ranking == null
        || namespacePrefixes.stream().anyMatch(prefix -> !OntopiaSnapshot.admits(prefix))) {
      throw new IllegalArgumentException("Invalid OntoPiA mirror search bounds");
    }
  }

  boolean admits(String uri) {
    return namespacePrefixes.stream().anyMatch(uri::startsWith);
  }
}

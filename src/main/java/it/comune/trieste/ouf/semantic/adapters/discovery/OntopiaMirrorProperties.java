package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("ouf.semantic.providers.ontopia-mirror")
public record OntopiaMirrorProperties(
    boolean enabled,
    Path snapshotDirectory,
    String manifestSha256,
    @DefaultValue({"https://w3id.org/italia/onto/", "https://w3id.org/italia/controlled-vocabulary/"})
    List<String> namespacePrefixes,
    @DefaultValue("10") int maxCandidates) {
  public OntopiaMirrorProperties {
    namespacePrefixes = List.copyOf(namespacePrefixes);
    if (maxCandidates < 1 || maxCandidates > 64 || namespacePrefixes.isEmpty()
        || namespacePrefixes.stream().anyMatch(prefix -> !OntopiaSnapshot.admits(prefix))) {
      throw new IllegalArgumentException("Invalid OntoPiA mirror search bounds");
    }
  }

  boolean admits(String uri) {
    return namespacePrefixes.stream().anyMatch(uri::startsWith);
  }
}

package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate;
import java.util.stream.Stream;

/** Include both projections of every object property so either adoption route is exercised. */
public final class MirrorTerms {
  private MirrorTerms() {}
  public static Stream<Candidate> all(OntopiaMirrorProvider mirror) {
    return Stream.of("CLASS", "PROPERTY", "RELATIONSHIP")
        .flatMap(kind -> mirror.tableIndex().corpus(kind).terms().stream()).map(mirror::exact);
  }
}

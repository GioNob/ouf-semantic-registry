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

  /** The class scope applied by the mirror search, without its text score: (row class, property). */
  public static java.util.function.BiPredicate<String,String> domainSearch(OntopiaMirrorProvider mirror) {
    var index = mirror.tableIndex();
    var properties = new java.util.HashMap<String,OntopiaIndex.Entry>();
    index.corpus("PROPERTY").terms().forEach(entry -> properties.put(entry.uri(), entry));
    var profiles = new java.util.HashMap<String,OntopiaIndex.Profile>();
    return (row, iri) -> {
      int hop = profiles.computeIfAbsent(row, key -> index.profile(key, mirror::admits, true)).hop(properties.get(iri));
      return hop == 1 || hop == 2;
    };
  }
}

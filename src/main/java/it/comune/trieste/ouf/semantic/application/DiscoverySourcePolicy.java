package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy;
import it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProvider;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.util.ArrayList;
import java.util.List;

public enum DiscoverySourcePolicy {
  NATIONAL_ONLY, NATIONAL_THEN_MIRROR, MIRROR_ONLY;

  List<SemanticDiscoveryProvider> select(List<SemanticDiscoveryProvider> configured) {
    if (this == NATIONAL_ONLY) return configured.stream().filter(DiscoverySourcePolicy::national).toList();
    if (this == MIRROR_ONLY) return configured.stream().filter(DiscoverySourcePolicy::mirror).toList();
    var selected = new ArrayList<SemanticDiscoveryProvider>();
    for (var provider : configured) {
      if (!mirror(provider)) selected.add(provider);
    }
    configured.stream().filter(DiscoverySourcePolicy::mirror).forEach(selected::add);
    return List.copyOf(selected);
  }

  boolean canFallback(SemanticDiscoveryProvider provider, List<SemanticDiscoveryProvider> enabled) {
    return this == NATIONAL_THEN_MIRROR && national(provider) && enabled.stream().anyMatch(DiscoverySourcePolicy::mirror);
  }

  static boolean national(SemanticDiscoveryProvider provider) {
    return SchemaGovProvider.ID.equals(provider.providerId());
  }

  static boolean mirror(SemanticDiscoveryProvider provider) {
    return OntopiaMirrorProvider.ID.equals(provider.providerId());
  }

  static boolean allowsFallback(ProviderFailurePolicy.Decision decision) {
    return decision.kind() == ProviderFailurePolicy.Kind.TRANSIENT;
  }
}

package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProvider;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.util.ArrayList;
import java.util.List;

public enum DiscoverySourcePolicy {
  NATIONAL_ONLY, MIRROR_THEN_NATIONAL, NATIONAL_THEN_MIRROR, MIRROR_ONLY;

  List<SemanticDiscoveryProvider> select(List<SemanticDiscoveryProvider> configured) {
    if (this == NATIONAL_ONLY) return configured.stream().filter(DiscoverySourcePolicy::national).toList();
    if (this == MIRROR_ONLY) return configured.stream().filter(DiscoverySourcePolicy::mirror).toList();
    var selected = new ArrayList<SemanticDiscoveryProvider>();
    configured.stream().filter(DiscoverySourcePolicy::mirror).forEach(selected::add);
    configured.stream().filter(provider -> !mirror(provider)).forEach(selected::add);
    return List.copyOf(selected);
  }

  boolean hasResidualRoute(List<SemanticDiscoveryProvider> enabled) {
    return this != NATIONAL_ONLY && this != MIRROR_ONLY
        && enabled.stream().anyMatch(DiscoverySourcePolicy::mirror)
        && enabled.stream().anyMatch(DiscoverySourcePolicy::national);
  }

  // #85 filtered only the mirror by enablement, after applying the source policy.
  List<String> legacyIds(List<SemanticDiscoveryProvider> configured,boolean mirrorEnabled) {
    return select(configured).stream().filter(p -> mirrorEnabled || !mirror(p))
        .map(SemanticDiscoveryProvider::providerId).sorted().toList();
  }

  static boolean national(SemanticDiscoveryProvider provider) {
    return SchemaGovProvider.ID.equals(provider.providerId());
  }

  static boolean mirror(SemanticDiscoveryProvider provider) {
    return mirrorId(provider.providerId());
  }

  static boolean mirrorId(String id) {
    return OntopiaMirrorProvider.ID.equals(id);
  }
}

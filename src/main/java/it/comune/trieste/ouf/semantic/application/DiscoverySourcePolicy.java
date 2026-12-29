package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.util.Comparator;
import java.util.List;

public enum DiscoverySourcePolicy {
  MIRROR_THEN_LIVE, MIRROR_ONLY;

  public List<SemanticDiscoveryProvider> select(List<SemanticDiscoveryProvider> configured) {
    return configured.stream().filter(p->this!=MIRROR_ONLY || mirror(p))
        .sorted(Comparator.comparingInt((SemanticDiscoveryProvider p)->mirror(p)?0:1)
            .thenComparingInt(SemanticDiscoveryProvider::order)
            .thenComparing(SemanticDiscoveryProvider::providerId)).toList();
  }

  static SemanticDiscoveryProvider available(List<SemanticDiscoveryProvider> remaining,
      java.util.function.Function<String,DiscoveryRecovery.Denial> admission){
    var chosen=remaining.getFirst();
    DiscoveryRecovery.Denial earliest=null;
    for(var provider:remaining){
      var denial=admission.apply(provider.providerId());
      if(denial==null)return provider;
      if("RETRY_WAIT".equals(denial.state()) && (earliest==null || denial.next()==null
          || earliest.next()!=null && denial.next().isBefore(earliest.next()))){
        chosen=provider;
        earliest=denial;
      }
    }
    return chosen;
  }

  static void afterResult(List<SemanticDiscoveryProvider> remaining,SemanticDiscoveryProvider source,boolean adequate){
    if(adequate && (mirror(source) || source instanceof SemanticDiscoveryProvider.GatewayCatalog))
      remaining.removeIf(p->p instanceof SemanticDiscoveryProvider.GatewayCatalog);
  }

  boolean hasResidualRoute(List<SemanticDiscoveryProvider> enabled) {
    return enabled.size()>1 && enabled.stream().anyMatch(DiscoverySourcePolicy::mirror);
  }

  static boolean mirror(SemanticDiscoveryProvider provider) {
    return mirrorId(provider.providerId());
  }

  static boolean mirrorId(String id) {
    return OntopiaMirrorProvider.ID.equals(id);
  }
}

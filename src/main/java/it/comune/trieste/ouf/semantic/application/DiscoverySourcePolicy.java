package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.util.Comparator;
import java.util.List;

public enum DiscoverySourcePolicy {
  MIRROR_THEN_LIVE, MIRROR_ONLY;

  static boolean supportsSelfcheck(String policy){
    return MIRROR_ONLY.name().equals(policy) || MIRROR_THEN_LIVE.name().equals(policy);
  }

  // Admission and checkpoint replay must use the same restriction, even if a
  // catalog would accept an empty context or another adapter shares the ID.
  static List<SemanticDiscoveryProvider> selfcheck(List<SemanticDiscoveryProvider> enabled){
    var local=enabled.stream().filter(OntopiaMirrorProvider.class::isInstance).filter(DiscoverySourcePolicy::mirror).toList();
    if(local.size()!=1)throw new IllegalStateException("SEM_DISCOVERY_PROVIDER_IDENTITY_INVALID");
    return local;
  }

  public List<SemanticDiscoveryProvider> select(List<SemanticDiscoveryProvider> configured) {
    return configured.stream().filter(p->this!=MIRROR_ONLY || mirror(p))
        .sorted(Comparator.comparingInt((SemanticDiscoveryProvider p)->mirror(p)?0:1)
            .thenComparingInt(SemanticDiscoveryProvider::order)
            .thenComparing(p->p instanceof SemanticDiscoveryProvider.GatewayCatalog?"":p.providerId())).toList();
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

  static boolean adequate(SemanticDiscoveryProvider.Context context,List<java.util.Map<String,Object>> candidates){
    if(context.origin()==null)return !candidates.isEmpty();
    if(!DiscoveryLocalCatalog.specific(context))return false;
    String intent=String.join(" ",context.meaningTerms()).replace('_',' ');
    return candidates.stream().anyMatch(c->"PROPERTY".equals(c.get("type"))
        && c.get("labels") instanceof java.util.Map<?,?> labels
        && labels.values().stream().anyMatch(label->label instanceof String s && intent.equalsIgnoreCase(s)));
  }

  static void afterResult(List<SemanticDiscoveryProvider> remaining,SemanticDiscoveryProvider source,boolean adequate){
    if(adequate && mirror(source))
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

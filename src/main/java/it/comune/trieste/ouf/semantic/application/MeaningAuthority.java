package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;

/**
 * The owner resolves the selectors from tenant, operation, generation and evidence.
 * Never send the local subject digest or words. A persisted receipt is never a live grant.
 */
@FunctionalInterface
public interface MeaningAuthority {
  enum State { CURRENT, WAIT, REVOKED, STALE }
  State current(String scope,Context context);
  default java.util.List<String> configurationIdentity(){return java.util.List.of();}

  /** Only explicitly transient owner failures may carry a Retry-After. */
  final class Temporary extends RuntimeException {
    private final java.time.Duration retryAfter;
    public Temporary(java.time.Duration retryAfter){
      if(retryAfter==null || retryAfter.isNegative())throw new IllegalArgumentException();
      this.retryAfter=retryAfter;
    }
  }

  final class Denial extends RuntimeException {
    final State state;
    final boolean confirmed;
    final long retrySeconds;
    Denial(State state){this(state,0);}
    Denial(State state,long retrySeconds){
      super(switch(state){
        case WAIT -> "MEANING_VERIFICATION_UNAVAILABLE";
        case STALE -> "MEANING_METADATA_STALE";
        case null, default -> "MEANING_ORIGIN_DENIED";
      });
      this.state=java.util.Objects.requireNonNullElse(state,State.REVOKED);
      this.confirmed=state!=null;
      this.retrySeconds=retrySeconds;
    }
  }

  static void require(MeaningAuthority owner,String scope,Context context){
    if(context.origin()==null)return;
    State decision;
    try{decision=owner==null?null:owner.current(scope,context);}
    catch(Temporary wait){
      throw new Denial(State.WAIT,it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy.retrySeconds(wait.retryAfter));
    }
    catch(RuntimeException unknown){decision=null;}
    if(decision!=State.CURRENT)throw new Denial(decision);
  }
}

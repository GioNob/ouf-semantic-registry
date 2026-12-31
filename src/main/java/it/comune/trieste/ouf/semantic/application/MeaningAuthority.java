package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;

/**
 * Current owner decision for this exact issuer/tenant/subject digest, operation,
 * generation, evidence and both word lists. Implementations must re-read the
 * authenticated owner on each call. A persisted receipt is never a live grant.
 */
@FunctionalInterface
public interface MeaningAuthority {
  enum State { CURRENT, WAIT, REVOKED, STALE }
  State current(String scope,Context context);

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
    final long retrySeconds;
    Denial(State state){this(state,0);}
    Denial(State state,long retrySeconds){
      super(switch(state){
        case WAIT -> "MEANING_VERIFICATION_UNAVAILABLE";
        case STALE -> "MEANING_METADATA_STALE";
        default -> "MEANING_ORIGIN_DENIED";
      });
      this.state=state;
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
    if(decision!=State.CURRENT)throw new Denial(decision==null?State.REVOKED:decision);
  }
}

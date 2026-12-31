package it.comune.trieste.ouf.semantic.ports;

import java.time.Duration;

/** Only owner callbacks. No route allows a caller-selected destination or scope. */
public interface RowModelGateway {
  default byte[] pin(java.util.UUID profileId, int profileVersion) { throw new Rejected(); }
  record Selectors(java.util.UUID practiceRef, String batchId, java.util.UUID analysisId, int expectedRevision) {
    public Selectors {
      if (practiceRef == null || analysisId == null || batchId == null || !batchId.matches("[0-9a-f]{64}")
          || expectedRevision < 0) throw new Rejected();
    }
  }

  default byte[] verificationPin(java.util.UUID profile, int version, Runnable check, Selectors selectors) {
    if (selectors != null) throw new Rejected();
    return pin(profile, version, check, true);
  }

  default byte[] verificationPinV2(java.util.UUID profile, int version, Runnable check, Selectors selectors) {
    return verificationPin(profile,version,check,selectors);
  }

  default boolean readerProbe(String scope, String cause) { return false; }

  record TlsProof(String iam, String gateway, String authority) {
    public TlsProof {
      for (String pin : java.util.List.of(iam, gateway, authority))
        if (!pin.matches("[0-9a-f]{64}")) throw new IllegalArgumentException();
    }
  }
  default TlsProof tlsProbe() { throw new UnsupportedOperationException(); }
  byte[] csvEvidence(byte[] body);
  byte[] attest(byte[] body);
  void catalogChanged(byte[] body);

  // The HTTP adapter runs the check after any token refresh, immediately before dispatch.
  default byte[] pin(java.util.UUID profile, int version, Runnable check, boolean durable) {
    check.run();
    return pin(profile, version);
  }

  default byte[] csvEvidence(byte[] body, Runnable check) {
    check.run();
    return csvEvidence(body);
  }

  default byte[] attest(byte[] body, Runnable check) {
    check.run();
    return attest(body);
  }

  final class Unavailable extends RuntimeException {
    public final Duration retryAfter;
    public final boolean retryAfterSupplied;
    public final String route;
    public Unavailable(Duration retryAfter) { this(retryAfter, null); }
    /** The code is safe to log, never issuer or recipient content. */
    public Unavailable(Duration retryAfter, String code) {
      this(retryAfter, code, "EVIDENCE");
    }
    public Unavailable(Duration retryAfter, String code, String route) {
      this(retryAfter,code,route,retryAfter.isPositive());
    }
    public Unavailable(Duration retryAfter,String code,String route,boolean retryAfterSupplied) {
      super(code);
      this.retryAfterSupplied=retryAfterSupplied;
      this.route = route;
      this.retryAfter = retryAfter;
    }
  }

  enum Denial { VETO, REVOKED, CONTENT_CHANGED, CONSENT_EXPIRED }
  final class Rejected extends RuntimeException {
    public final Denial denial;
    public Rejected() { this(null); }
    public Rejected(Denial denial) { this.denial = denial; }
  }
}

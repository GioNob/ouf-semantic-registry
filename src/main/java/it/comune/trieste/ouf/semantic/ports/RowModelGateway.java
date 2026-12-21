package it.comune.trieste.ouf.semantic.ports;

import java.time.Duration;

/** Only owner callbacks. No route allows a caller-selected destination or scope. */
public interface RowModelGateway {
  default byte[] pin(java.util.UUID profileId, int profileVersion) { throw new Rejected(); }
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
    public Unavailable(Duration retryAfter) { this(retryAfter, null); }
    /** The code is safe to log, never issuer or recipient content. */
    public Unavailable(Duration retryAfter, String code) {
      super(code);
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

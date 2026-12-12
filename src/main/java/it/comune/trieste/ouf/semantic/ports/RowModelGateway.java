package it.comune.trieste.ouf.semantic.ports;

import java.time.Duration;

/** Only the two owner callbacks. Neither route allows a caller-selected destination or scope. */
public interface RowModelGateway {
  byte[] attest(byte[] body);
  void catalogChanged(byte[] body);

  final class Unavailable extends RuntimeException {
    public final Duration retryAfter;
    public Unavailable(Duration retryAfter) { this.retryAfter = retryAfter; }
  }

  final class Rejected extends RuntimeException {}
}

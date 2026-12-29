package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.Duration;
import java.util.function.LongSupplier;

/** One monotonic clock for synchronous owner work, including any nested callbacks. */
public final class OwnerDeadline implements AutoCloseable {
  public static final Duration ROWS = Duration.ofSeconds(45);
  public static final Duration INTERACTIVE = Duration.ofSeconds(10);
  public static final Duration CALLBACK = Duration.ofSeconds(40);
  // Covers token acquisition (5s), dispatch and checkpointing. Renew before each send.
  static final int CALLBACK_LEASE_SECONDS = 60;

  private static final ThreadLocal<OwnerDeadline> CURRENT = new ThreadLocal<>();
  private final OwnerDeadline previous = CURRENT.get();
  private final LongSupplier clock;
  private final long end;
  private final boolean interactive;
  private volatile boolean expired;

  public OwnerDeadline(Duration budget, LongSupplier clock) {
    this(budget, clock, clock.getAsLong());
  }

  public OwnerDeadline(Duration budget, LongSupplier clock, long started) {
    this(budget, clock, started, INTERACTIVE.equals(budget));
  }

  private OwnerDeadline(Duration budget, LongSupplier clock, long started, boolean interactive) {
    this.clock = clock;
    this.interactive = interactive || previous != null && previous.interactive;
    this.end = started + java.util.concurrent.TimeUnit.NANOSECONDS.convert(budget);
    CURRENT.set(this);
  }

  public long remainingNanos() {
    if (expired) return 0;
    long left = end - clock.getAsLong();
    return previous == null ? left : Math.min(left, previous.remainingNanos());
  }

  public void expire() { expired = true; }

  static OwnerDeadline until(java.time.Clock clock, java.time.Instant deadline) {
    long started = System.nanoTime();
    return new OwnerDeadline(Duration.between(clock.instant(), deadline), System::nanoTime, started, false);
  }

  public static Duration limit(Duration maximum) {
    var deadline = CURRENT.get();
    if (deadline == null) return maximum;
    long remaining = deadline.remainingNanos();
    if (remaining <= 0) throw new RowModelGateway.Unavailable(Duration.ofSeconds(5), "PROVIDER_TIMEOUT");
    return Duration.ofNanos(Math.min(maximum.toNanos(), remaining));
  }

  static OwnerDeadline interactive() {
    var current = CURRENT.get();
    return current != null && current.interactive ? current : null;
  }

  @Override public void close() {
    if (previous == null) CURRENT.remove();
    else CURRENT.set(previous);
  }
}

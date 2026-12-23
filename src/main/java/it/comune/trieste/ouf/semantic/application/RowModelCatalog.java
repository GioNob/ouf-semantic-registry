package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** The trusted release file is mounted separately from the data it authenticates. */
public final class RowModelCatalog {
  public record Catalog(String version, UUID publicationSetId, String hash) {}
  public record View(Catalog catalog, String generation) {}
  record Pins(long epoch, String catalogHash, String mirrorManifestSha256) {}
  record Revision(long epoch, View view) {}
  record Release(Pins pins, View view, byte[] manifest, RowModelAssessmentService evaluator, Pins installed) {
    Release(Pins pins, View view, byte[] manifest, RowModelAssessmentService evaluator) {
      this(pins, view, manifest, evaluator, pins);
    }
    Revision revision() { return new Revision(pins.epoch(), view); }
  }
  public static class Unavailable extends RuntimeException {}
  public static class Temporary extends Unavailable {
    final Instant next;
    Temporary() { this(Instant.EPOCH); }
    Temporary(Instant next) { this.next = next; }
    public long retrySeconds() { return Math.max(5, Duration.between(Instant.now(), next).toSeconds() + 1); }
  }
  static final class Exhausted extends Unavailable {}
  private static final class Advancing extends Temporary {}
  // Only after load, pin recheck and destination verification. Reads still return 503.
  static final class AdmissionFull extends Temporary {
    final Revision validated;
    AdmissionFull(Revision validated) { this.validated = validated; }
  }

  enum Phase { BUILDING, READY, PAUSED, BLOCKED, EXHAUSTED }
  private record State(Phase phase, Release release, Instant next) {}
  // Only a new service instance can clear a permanent database diagnosis.
  private static final State DATABASE_BLOCKED = new State(Phase.BLOCKED, null, Instant.EPOCH);
  private final AtomicReference<State> state = new AtomicReference<>(new State(Phase.BUILDING, null, Instant.EPOCH));
  private final Path releaseFile, catalogFile;
  private final OntopiaMirrorProperties mirror;
  private final RowModelOutbox outbox;
  private final OntopiaMirrorProvider discovery;
  private final RowModelCatalogAttempts attempts;
  private final LiveCatalog live;
  private final OntopiaPublicationWorker publication;
  boolean live() { return live != null; }
  private volatile Release current;
  private int storageFailures;
  private Instant storageDeadline;

  public RowModelCatalog(Path releaseFile, Path catalogFile, OntopiaMirrorProperties mirror, RowModelOutbox outbox) {
    this(releaseFile, catalogFile, mirror, outbox, null, null);
  }

  RowModelCatalog(Path releaseFile, Path catalogFile, OntopiaMirrorProperties mirror, RowModelOutbox outbox,
      OntopiaMirrorProvider discovery, RowModelCatalogAttempts attempts) {
    this(releaseFile, catalogFile, mirror, outbox, discovery, attempts, null);
  }

  RowModelCatalog(Path releaseFile, Path catalogFile, OntopiaMirrorProperties mirror, RowModelOutbox outbox,
      OntopiaMirrorProvider discovery, RowModelCatalogAttempts attempts, LiveCatalog live) {
    this.live = live;
    publication = live == null || live.publisher == null ? null
        : new OntopiaPublicationWorker(live, attempts, discovery);
    this.releaseFile = releaseFile;
    this.catalogFile = catalogFile;
    this.mirror = mirror;
    this.outbox = outbox;
    this.discovery = discovery;
    this.attempts = attempts;
  }

  Phase phase() { return state.get().phase; }
  boolean databaseBlocked() { return state.get() == DATABASE_BLOCKED; }

  private static byte[] bounded(Path path, int limit) throws IOException {
    if (!Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class).isRegularFile())
      throw new Unavailable();
    try (var stream = Files.newInputStream(path)) {
      var bytes = stream.readNBytes(limit + 1);
      if (bytes.length > limit) throw new Unavailable();
      return bytes;
    }
  }

  private Pins readPins() throws IOException {
    var file = read(bounded(releaseFile, 4096));
    var epoch = file.path("epoch");
    if (file.size() != 3 || !epoch.isIntegralNumber() || !epoch.canConvertToLong() || epoch.longValue() <= 0
        || !file.path("catalogHash").asText().matches("sha256:[a-f0-9]{64}")
        || !file.path("mirrorManifestSha256").asText().matches("[a-f0-9]{64}")) throw new Unavailable();
    return new Pins(epoch.longValue(), file.get("catalogHash").textValue(), file.get("mirrorManifestSha256").textValue());
  }

  private byte[] manifest(Pins pins) throws IOException {
    byte[] bytes = bounded(catalogFile, RowModelRemote.LIMIT);
    if (!hash(read(bytes)).equals(pins.catalogHash())) throw new Unavailable();
    if (!pins.equals(readPins())) throw attempts == null ? new Unavailable() : new Temporary();
    return bytes;
  }

  private Release load(Pins pins, byte[] manifest) throws IOException {
    return load(pins, manifest, pins, null);
  }

  private Release load(Pins pins, byte[] manifest, Pins installed, Release reuse) throws IOException {
    ObjectNode parsed = read(manifest);
    var id = UUID.fromString(parsed.path("publicationSetId").asText());
    String version = parsed.path("version").textValue();
    if (version == null || version.isBlank() || !id.toString().equals(parsed.path("publicationSetId").textValue())
        || !parsed.path("valueMaps").isArray() || !mirror.enabled()
        // The v2 attestation repeats the manifest, and its contract always has this field.
        || attempts != null && !parsed.path("turtle").isTextual()) throw new Unavailable();
    var config = new OntopiaMirrorProperties(true, mirror.snapshotDirectory(), pins.mirrorManifestSha256(),
        mirror.provenanceBaseUrl(), mirror.namespacePrefixes(), mirror.maxCandidates(), mirror.ranking());
    var provider = attempts == null ? new OntopiaMirrorProvider(config)
        : OntopiaMirrorProvider.forCatalog(config, reuse == null ? discovery : reuse.evaluator().mirror());
    var evaluator = reuse != null && provider == reuse.evaluator().mirror()
        ? reuse.evaluator().rebind(pins.catalogHash()) : new RowModelAssessmentService(provider, pins.catalogHash(), live());
    var view = new View(new Catalog(version, id, pins.catalogHash()), evaluator.generation());
    return new Release(pins, view, manifest, evaluator, installed);
  }

  private static Unavailable classify(Exception error) {
    if (error instanceof Unavailable known) return known;
    if (error instanceof NoSuchFileException || RowModelFailure.transientDatabase(error)) return new Temporary();
    return new Unavailable();
  }

  Release snapshot() {
    var seen = state.get();
    if (attempts != null && seen.phase != Phase.READY && seen.release == null) {
      if (seen == DATABASE_BLOCKED) throw new RowModelFailure.DatabaseBlocked();
      if (seen.phase == Phase.BLOCKED) throw new Unavailable();
      throw new Temporary(seen.next);
    }
    try {
      var pins = readPins();
      var cached = attempts == null ? current : seen.release;
      if (attempts != null && !pins.equals(cached.installed())) {
        if (pins.epoch() <= cached.installed().epoch()) throw new Unavailable();
        throw new Temporary();
      }
      var bytes = manifest(pins);
      if (live != null) return follow(seen, pins);
      if (cached == null || !pins.equals(cached.pins())) return legacyRefresh(pins, bytes);
      outbox.requireCurrent(cached);
      if (attempts != null && state.get() != seen) throw new Temporary();
      return cached;
    } catch (IOException | RuntimeException error) {
      var failure = classify(error);
      if (failure instanceof Advancing) throw failure;
      if (attempts != null && !(failure instanceof Temporary) && RowModelFailure.database(error)) {
        state.compareAndSet(seen, DATABASE_BLOCKED);
        throw new RowModelFailure.DatabaseBlocked();
      }
      if (attempts != null) state.compareAndSet(seen, new State(Phase.BUILDING, null, Instant.EPOCH));
      throw failure;
    }
  }

  // A lagging replica can serve an already admitted manifest with the same verified installation.
  // Never publish, advance a checkpoint or construct a mirror on the request thread.
  private Release follow(State seen, Pins base) {
    var cached = seen.release;
    var revision = outbox.currentRevision();
    if (revision.equals(cached.revision())) return cached;
    long floor = cached.pins().epoch();
    // At most three local manifest reads. Never retry a regression or a same-epoch mutation.
    for (int i = 0; i < 3; i++) {
      if (revision.epoch() <= floor) throw new Unavailable();
      if (!revision.view().generation().equals(cached.view().generation())) throw new Temporary();
      byte[] bytes = live.admitted(base, revision);
      var catalog = revision.view().catalog();
      var data = read(bytes);
      if (!hash(data).equals(catalog.hash()) || !catalog.version().equals(data.path("version").asText())
          || !catalog.publicationSetId().toString().equals(data.path("publicationSetId").asText())) throw new Unavailable();
      var head = outbox.currentRevision();
      if (!head.equals(revision)) {
        floor = revision.epoch();
        if (head.epoch() <= floor) throw new Unavailable();
        revision = head;
        continue;
      }
      var next = withProofs(new Release(new Pins(revision.epoch(), catalog.hash(), base.mirrorManifestSha256()),
          revision.view(), bytes, cached.evaluator().rebind(catalog.hash()), base));
      if (state.compareAndSet(seen, new State(Phase.READY, next, Instant.EPOCH))) return next;
      var actual = state.get();
      if (actual.phase == Phase.READY && actual.release.revision().equals(revision)) return actual.release;
      throw new Advancing();
    }
    throw new Advancing();
  }

  // Only legacy callers retain lazy loading. V2 has a single writer, the existing notification worker.
  private synchronized Release legacyRefresh(Pins pins, byte[] bytes) throws IOException {
    if (current != null && current.pins().epoch() > pins.epoch()) throw new Unavailable();
    if (current == null || !current.pins().equals(pins)) {
      var next = load(pins, bytes);
      if (!readPins().equals(pins)) throw new Unavailable();
      outbox.observe(next);
      current = next;
    }
    outbox.requireCurrent(current);
    return current;
  }

  Release poll() {
    var ready = loadCatalog();
    return publication == null ? ready : publication.advance(this, ready);
  }

  OntopiaPublicationWorker.Phase publicationPhase() { return publication == null ? null : publication.phase(); }

  private Release loadCatalog() {
    if (attempts == null) return snapshot();
    Release ready = null;
    if (phase() == Phase.READY) {
      try { ready = snapshot(); }
      catch (Advancing advanced) { throw advanced; }
      catch (RowModelFailure.DatabaseBlocked blocked) { throw new Unavailable(); }
      catch (Unavailable changed) { /* Validate again under a durable reservation. */ }
    }
    var seen = state.get();
    if (seen == DATABASE_BLOCKED) throw new Unavailable();
    if (seen.phase == Phase.EXHAUSTED) throw new Exhausted();
    if (Instant.now().isBefore(seen.next)) throw new Temporary(seen.next);
    try {
      // An empty registry is waiting for its first human publication, not a failed build.
      var head = live == null ? null : live.latest();
      if (ready != null) {
        // A replica may have committed between snapshot() and latest(). Follow its admitted
        // revision instead of racing another catalog build for that same commit.
        if (publication != null && head.previous() != null && head.previous().epoch() > ready.pins().epoch())
          return snapshot();
        if (head == null || head.target() == null || head.target().equals(ready.view().catalog().publicationSetId()))
          return ready;
      }
      return build(head);
    } catch (Exhausted exhausted) {
      state.set(new State(Phase.EXHAUSTED, null, Instant.EPOCH));
      throw exhausted;
    } catch (Temporary paused) {
      // Another replica may hold the reservation. Keep serving only the fenced, admitted release.
      if (!(paused instanceof AdmissionFull)) state.updateAndGet(s -> s == DATABASE_BLOCKED ? s :
          new State(Phase.PAUSED, live == null ? null : s.release, paused.next));
      throw paused;
    } catch (RuntimeException error) {
      if (!(classify(error) instanceof Temporary)) {
        state.set(RowModelFailure.database(error) ? DATABASE_BLOCKED : new State(Phase.BLOCKED, null, Instant.EPOCH));
        throw new Unavailable();
      }
      // If the budget store itself is offline, do not build. Its outstanding lease survives restart.
      var now = Instant.now();
      if (storageFailures == 0) storageDeadline = now.plus(Duration.ofHours(24));
      var next = RowModelCatalogAttempts.retryAt(now, ++storageFailures);
      if (storageFailures >= 128 || !next.isBefore(storageDeadline)) {
        state.set(new State(Phase.EXHAUSTED, null, Instant.EPOCH));
        throw new Exhausted();
      }
      state.set(new State(Phase.PAUSED, null, next));
      throw new Temporary(next);
    }
  }

  private boolean superseded(Pins pins, LiveCatalog.Head head) {
    if (live == null) return outbox.supersedes(pins);
    return head.previous() != null && head.previous().baseEpoch() > pins.epoch();
  }

  private Release build(LiveCatalog.Head head) {
    Pins pins = null;
    Exception missing = null;
    try { pins = readPins(); }
    catch (IOException | RuntimeException failure) { missing = failure; }
    // A newer release is already admitted. This replica waits alone for a new installation.
    if (pins != null && superseded(pins, head)) throw new Unavailable();
    String key = pins == null ? "invalid" : pins.toString();
    var attempt = attempts.begin(key);
    storageFailures = 0;
    var prior = state.get();
    boolean serving = live != null && prior.release != null && prior.release.installed().equals(pins);
    try {
      if (prior == DATABASE_BLOCKED) throw new RowModelFailure.DatabaseBlocked();
      if (!serving) state.compareAndSet(prior, new State(Phase.BUILDING, null, Instant.EPOCH));
      if (missing != null) throw classify(missing);
      if (current != null && !current.installed().equals(pins) && pins.epoch() <= current.installed().epoch())
        throw new Unavailable();
      var bytes = manifest(pins);
      var installed = pins;
      var derived = head == null ? new LiveCatalog.Manifest(pins, bytes) : LiveCatalog.derive(pins, bytes, head);
      var reuse = serving ? prior.release : current;
      // forCatalog rechecks both files before the admission transaction, even on a warm switch.
      var prepared = live == null && reuse != null && reuse.pins().equals(derived.pins()) ? reuse
          : load(derived.pins(), derived.bytes(), installed, live == null ? null : reuse);
      if (Thread.currentThread().isInterrupted() || !pins.equals(readPins())) throw new Temporary();
      manifest(pins);
      return admit(attempts, attempt, prepared, head, null);
    } catch (IOException | RuntimeException error) {
      var failure = classify(error);
      // Do not reacquire the failed database or reject a valid pin. The existing lease survives restart.
      if (!(failure instanceof Temporary) && RowModelFailure.database(error))
        throw new RowModelFailure.DatabaseBlocked();
      if (!(failure instanceof Temporary) && pins != null && superseded(pins, live == null ? null : live.latest())) {
        attempts.withdraw(attempt);
        throw failure;
      }
      var retry = attempts.failed(attempt, failure instanceof Temporary ? null : key);
      if (failure instanceof AdmissionFull full) {
        state.set(new State(Phase.PAUSED, null, retry));
        throw full;
      }
      if (failure instanceof Temporary) throw new Temporary(retry);
      throw failure;
    }
  }

  Release publish(RowModelCatalogAttempts budget, RowModelCatalogAttempts.Attempt attempt, Release ready,
      LiveCatalog.Head head, OntopiaPublication.Plan plan) throws IOException {
    var installed = ready.installed();
    var target = new LiveCatalog.Head(plan.set(), Math.incrementExact(head.number()), head.previous());
    var derived = LiveCatalog.derive(installed, manifest(installed), target);
    var prepared = load(derived.pins(), derived.bytes(), installed, ready);
    if (Thread.currentThread().isInterrupted() || !installed.equals(readPins())) throw new Temporary();
    manifest(installed);
    return admit(budget, attempt, prepared, head, plan);
  }

  private Release withProofs(Release next) {
    if (publication == null) return next;
    var proofs = live.publisher.proofs(next.view().catalog().publicationSetId());
    return new Release(next.pins(), next.view(), next.manifest(),
        new RowModelAssessmentService(next.evaluator(), proofs), next.installed());
  }

  private Release admit(RowModelCatalogAttempts budget, RowModelCatalogAttempts.Attempt attempt, Release prepared,
      LiveCatalog.Head head, OntopiaPublication.Plan plan) {
    var installed = prepared.installed();
    var result = new AtomicReference<>(prepared);
    budget.publish(attempt, () -> {
      if (state.get() == DATABASE_BLOCKED) throw new RowModelFailure.DatabaseBlocked();
      if (live != null) {
        if (plan != null) live.publisher.boundTransaction();
        live.fence(head);
        var previous = head.previous();
        if (previous != null && previous.set() == null && installed.epoch() == previous.epoch()
            && !outbox.currentRevision().view().generation().equals(prepared.view().generation())) throw new Unavailable();
      }
      if (plan != null) {
        live.publisher.publish(plan, attempt.number());
        outbox.observePublication(prepared);
      } else outbox.observe(prepared);
      boolean registered = live != null && (plan != null || head.target() != null);
      if (registered) live.recordRelease(prepared);
      outbox.requireCurrent(prepared);
      if (registered) result.set(withProofs(prepared));
      try {
        if (!installed.equals(readPins())) throw new Temporary();
      } catch (IOException changed) {
        throw classify(changed);
      }
    });
    var next = result.get();
    current = next;
    var active = state.updateAndGet(s -> {
      if (s == DATABASE_BLOCKED) return s;
      // A request may already have followed this commit (or a newer one) on this replica.
      var admitted = live != null && s.release != null && s.release.pins().epoch() >= next.pins().epoch()
          ? s.release : next;
      return new State(Phase.READY, admitted, Instant.EPOCH);
    });
    if (active == DATABASE_BLOCKED) throw new RowModelFailure.DatabaseBlocked();
    return active.release;
  }
}

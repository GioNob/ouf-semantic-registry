package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** The trusted release file is mounted separately from the data it authenticates. */
public final class RowModelCatalog {
  public record Catalog(String version, UUID publicationSetId, String hash) {}
  public record View(Catalog catalog, String generation) {}
  public record ExchangeView(Catalog catalog, String generation, List<String> extensions) {}
  static ExchangeView exchangeView(View view) {
    var result = new ExchangeView(view.catalog(), CodelistEvidenceReader.generation(view), List.of(CODELIST));
    exchange(JSON.valueToTree(result), "release");
    return result;
  }

  record Pins(long epoch, String catalogHash, String mirrorManifestSha256) {}
  record Revision(long epoch, View view) {}
  record Release(Pins pins, View view, byte[] manifest, RowModelAssessmentService evaluator, Pins installed, LiveCatalog live) {
    Release(Pins pins, View view, byte[] manifest, RowModelAssessmentService evaluator) {
      this(pins, view, manifest, evaluator, pins, null);
    }
    String verificationBinding(RowModelNegotiation config, com.fasterxml.jackson.databind.JsonNode proposal,
        String pinHash) {
      return hash(JSON.createArrayNode().add(pinHash).add(hash(JSON.valueToTree(vocabularies(config, proposal)))));
    }

    // VERIFY receives the proposal, reconciliation receives its published rule.
    private static String scheme(com.fasterxml.jackson.databind.JsonNode proposal) {
      return proposal.has("schemeIri") ? proposal.get("schemeIri").textValue()
          : proposal.at("/vocabulary/schemeIri").textValue();
    }

    List<RowModelNegotiation.Vocabulary> configuredVocabularies(RowModelNegotiation config,
        com.fasterxml.jackson.databind.JsonNode proposal) {
      String scheme = scheme(proposal);
      return config.applicable(view, proposal.path("propertyIri").asText()).stream()
          .filter(v -> !config.codelistV1Enabled() || java.util.Objects.equals(v.schemeIri(), scheme))
          .filter(v -> proposal.path("rangeIri").asText().equals(v.rangeIri())).toList();
    }

    List<RowModelNegotiation.Vocabulary> vocabularies(RowModelNegotiation config,
        com.fasterxml.jackson.databind.JsonNode proposal) {
      var configured = configuredVocabularies(config, proposal);
      if (!config.codelistV1Enabled() || evaluator == null || !evaluator.live()) return configured;
      String scheme = scheme(proposal);
      if (scheme == null) return List.of();
      String property = proposal.path("propertyIri").asText(), range = proposal.path("rangeIri").asText();
      if (live != null && !live.vocabularies(view.catalog().publicationSetId(), property).allows(scheme))
        return List.of();
      if (!configured.isEmpty()) return configured;
      String catalog = view.catalog().hash();
      var key = JSON.createArrayNode().add(scheme).add(catalog).add(view.generation());
      UUID revision = evaluator.second().enumeration(property) ? evaluator.second().revision(scheme) : null;
      if (revision == null) revision = UUID.nameUUIDFromBytes(canonical(key).getBytes(java.nio.charset.StandardCharsets.UTF_8));
      try {
        String edition = evaluator.second().edition(property, range, scheme, revision.toString());
        return List.of(new RowModelNegotiation.Vocabulary(catalog, view.generation(), property, range,
            scheme, edition, revision, null, null, null, null, null, null));
      } catch (RowModelIndex.Violation incompatible) {
        return List.of();
      }
    }
    // Catalog and generation select configuration. Only the selected definitions are
    // compared across publications, including schemes beyond the displayed suggestions.
    static String vocabularyHash(View view, RowModelNegotiation config, RowModelIndex index,
        TableOntology.Term term) {
      var facts = JSON.createObjectNode().put("negotiated", index != null)
          .put("valid", term.vocabularies().valid());
      facts.set("constraints", JSON.valueToTree(new java.util.TreeSet<>(term.vocabularies().schemes())));
      var configured = new java.util.ArrayList<String>();
      if (config != null) for (var v : config.applicable(view, term.iri())) {
        if (!term.vocabularies().allows(v.schemeIri())) continue;
        var definition = JSON.<ObjectNode>valueToTree(v);
        definition.remove(List.of("catalogHash", "generation"));
        configured.add(hash(definition));
      }
      facts.set("configured", JSON.valueToTree(configured.stream().sorted().toList()));
      var schemes = facts.putArray("schemes");
      if (index != null && term.objectProperty()) {
        for (var scheme : index.schemes(term.iri())) {
          if (!term.vocabularies().allows(scheme.schemeIri())) continue;
          var row = schemes.addObject();
          row.set("scheme", JSON.valueToTree(scheme));
          row.set("revision", JSON.valueToTree(index.revision(scheme.schemeIri())));
          row.put("edition", index.edition(term.iri(), scheme.rangeIri(), scheme.schemeIri(), ""));
          // The mirror generation covers mirror values. Local concepts can change independently.
          if (index.enumeration(term.iri()))
            row.put("indexHash", index.vocabularyValues(term.iri()).scheme(scheme.schemeIri()).hash());
        }
      }
      return hash(facts);
    }

    static Reuse attest(PreviousProof previous, ProofBasis origin, ProofBasis destination, String refusal) {
      String reason = refusal;
      if (reason == null) {
        if (origin == null) reason = "BASIS_UNAVAILABLE";
        else if (origin.revisionId() == null || !origin.revisionId().equals(destination.revisionId()))
          reason = "REVISION_CHANGED";
        else if (!origin.profileHash().equals(destination.profileHash())) reason = "PROFILE_CHANGED";
        else if (!origin.transformHash().equals(destination.transformHash())) reason = "TRANSFORM_CHANGED";
        else if (!origin.vocabularyHash().equals(destination.vocabularyHash())) reason = "VOCABULARY_CHANGED";
        else if (!origin.pathHash().equals(destination.pathHash())) reason = "PATH_CHANGED";
      }
      return new Reuse(previous, origin, destination, reason == null, reason == null ? "UNCHANGED" : reason);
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
  static final class Rejected extends Unavailable {
    final Instant next;
    Rejected(Instant next) { this.next = next; }
  }
  private static final class Advancing extends Temporary {}
  public static final class Updating extends Temporary {
    public static final String MESSAGE = "Aggiornamento del catalogo in corso, riprende da solo.";
  }

  // Private to the loader. No state, index or outbox reader can observe this candidate.
  private record Stage(LiveCatalog.Head head, Release release) {}
  private volatile Stage staged;
  boolean staging(Release candidate) { var stage = staged; return stage != null && stage.release == candidate; }
  boolean matchesStage(LiveCatalog.Head head) { var stage = staged; return stage != null && stage.head.equals(head); }

  /**
   * BUILDING -> READY, else PAUSED until next. BLOCKED means that the installed files were refused, and every
   * poll asks again: the durable reservation decides when. Only READY, or a live release still admitted, serves.
   */
  enum Phase { BUILDING, READY, PAUSED, BLOCKED }
  private record State(Phase phase, Release release, Instant next) {}
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RowModelCatalog.class);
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
  private volatile String cause = "";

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

  Release admittedForIndex() {
    var current = state.get();
    return current.phase()==Phase.READY && publication!=null ? current.release() : null;
  }

  Phase phase() { return state.get().phase; }
  /** The last failed load, as a code. */
  String cause() { return cause; }

  private void waiting(Throwable failure, Instant next) {
    cause = failure instanceof Temporary ? "RELEASE_CHANGING" : failure instanceof Unavailable ? "RELEASE_REFUSED"
        : RowModelFailure.code(failure);
    log.warn("row-model catalog not ready cause={} next={}", cause, next);
  }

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
    if (!hash(read(bytes)).equals(pins.catalogHash())) throw new IllegalStateException("SEM_CATALOG_HASH_MISMATCH");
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
    return new Release(pins, view, manifest, evaluator, installed, live);
  }

  private static Unavailable classify(Exception error) {
    if (error instanceof Unavailable known) return known;
    if (error instanceof it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable gateway)
      return new Temporary(Instant.now().plus(gateway.retryAfter));
    if (error instanceof NoSuchFileException || RowModelFailure.database(error)) return new Temporary();
    return new Unavailable();
  }

  Release snapshot() {
    var seen = state.get();
    if (attempts != null && seen.phase != Phase.READY && seen.release == null) {
      if (staged != null || publication != null && seen.phase == Phase.BUILDING) throw new Updating();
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
      if (live != null) {
        var release = follow(seen, pins);
        requireActive(release);
        return release;
      }
      if (cached == null || !pins.equals(cached.pins())) return legacyRefresh(pins, bytes);
      outbox.requireCurrent(cached);
      if (attempts != null && state.get() != seen) throw new Temporary();
      return cached;
    } catch (IOException | RuntimeException error) {
      var failure = classify(error);
      if (failure instanceof Advancing) throw failure;
      if (attempts != null) state.compareAndSet(seen, new State(Phase.BUILDING, null, Instant.EPOCH));
      throw failure;
    }
  }

  private void requireActive(Release release) {
    int count = release.evaluator().second().publishedCount();
    if (count > 0 && live.withdrawn(release.view().catalog().publicationSetId(),count)) throw new Temporary();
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
      var rows = live.published(catalog.publicationSetId());
      if (!data.path("valueMaps").equals(LiveCatalog.maps(catalog.publicationSetId(),rows))) throw new Temporary();
      var next = withProofs(new Release(new Pins(revision.epoch(), catalog.hash(), base.mirrorManifestSha256()),
          revision.view(), bytes, cached.evaluator().rebind(catalog.hash()), base, live),rows);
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
    if (publication == null) return ready;
    var result = publication.advance(this, ready);
    if (staging(result)) throw new Updating();
    return result;
  }

  OntopiaPublicationWorker.Phase publicationPhase() { return publication == null ? null : publication.phase(); }

  String publicationCause() { return publication == null ? null : publication.cause(); }

  private Release loadCatalog() {
    if (attempts == null) return snapshot();
    Release ready = null;
    if (phase() == Phase.READY) {
      try { ready = snapshot(); }
      catch (Advancing advanced) { throw advanced; }
      catch (Unavailable changed) { /* Validate again under a durable reservation. */ }
    }
    var seen = state.get();
    if (Instant.now().isBefore(seen.next)) {
      throw new Temporary(seen.next);
    }
    try {
      // An empty registry is waiting for its first human publication, not a failed build.
      var head = live == null ? null : live.latest();
      if (ready != null) {
        // A replica may have committed between snapshot() and latest(). Follow its admitted
        // revision instead of racing another catalog build for that same commit.
        if (publication != null && head.previous() != null && head.previous().epoch() > ready.pins().epoch())
          return snapshot();
        if (head == null || head.target() == null) return ready;
        if (head.target().equals(ready.view().catalog().publicationSetId())) return ready;
      }
      return build(head);
    } catch (Temporary paused) {
      // Another replica may hold the reservation. Keep serving only the fenced, admitted release.
      state.updateAndGet(s -> new State(Phase.PAUSED, live == null ? null : s.release, paused.next));
      throw paused;
    } catch (RuntimeException error) {
      if (!(classify(error) instanceof Temporary)) {
        if (!(error instanceof Unavailable)) waiting(error,Instant.EPOCH);
        state.set(new State(Phase.BLOCKED, null, Instant.EPOCH));
        throw new Unavailable();
      }
      // If the budget store itself is offline, do not build. Its outstanding lease survives restart.
      var now = Instant.now();
      if (storageFailures == 0) storageDeadline = now.plus(Duration.ofHours(24));
      var next = RowModelCatalogAttempts.retryAt(now, ++storageFailures);
      if (!now.isBefore(storageDeadline)) next = now.plus(RowModelFailure.SLOW);
      waiting(error, next);
      state.set(new State(Phase.PAUSED, null, next));
      throw new Temporary(next);
    }
  }

  private boolean superseded(Pins pins, LiveCatalog.Head head) {
    if (live == null) return outbox.supersedes(pins);
    return head.previous() != null && head.previous().baseEpoch() > pins.epoch();
  }

  // Only a hint to recheck a refused installation. Admission still verifies the actual digests.
  private static String stamp(Path file) {
    try {
      var attributes = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
      return attributes.size() + ":" + attributes.lastModifiedTime();
    } catch (IOException | SecurityException inaccessible) {
      return "missing";
    }
  }

  private Release build(LiveCatalog.Head head) {
    Pins pins = null;
    Exception missing = null;
    try { pins = readPins(); }
    catch (IOException | RuntimeException failure) { missing = failure; }
    // A newer release is already admitted. This replica waits alone for a new installation.
    if (pins != null && superseded(pins, head)) throw new Unavailable();
    if (staged != null) {
      if (staged.head.equals(head) && staged.release.installed().equals(pins)) return staged.release;
      staged = null;
    }
    String key = stamp(releaseFile) + "/" + stamp(catalogFile) + "/" + (pins == null ? "invalid" : pins);
    var attempt = attempts.begin(key);
    storageFailures = 0;
    var prior = state.get();
    boolean serving = live != null && prior.release != null && prior.release.installed().equals(pins);
    try {
      if (!serving) state.compareAndSet(prior, new State(Phase.BUILDING, null, Instant.EPOCH));
      if (missing != null) throw classify(missing);
      if (current != null && !current.installed().equals(pins) && pins.epoch() <= current.installed().epoch())
        throw new Unavailable();
      var bytes = manifest(pins);
      var installed = pins;
      var rows = head == null || head.target() == null ? List.<RowModelIndex.Published>of() : live.published(head.target());
      var derived = head == null ? new LiveCatalog.Manifest(pins, bytes) : LiveCatalog.derive(pins, bytes, head, rows);
      var reuse = serving ? prior.release : current;
      // forCatalog rechecks both files before the admission transaction, even on a warm switch.
      var prepared = live == null && reuse != null && reuse.pins().equals(derived.pins()) ? reuse
          : load(derived.pins(), derived.bytes(), installed, live == null ? null : reuse);
      if (Thread.currentThread().isInterrupted() || !pins.equals(readPins())) throw new Temporary();
      manifest(pins);
      if (publication != null && head.set() != null && (head.previous() == null
          || !installed.mirrorManifestSha256().equals(head.previous().mirror()))) {
        attempts.publish(attempt, () -> {});
        staged = new Stage(head, prepared);
        return prepared;
      }
      return admit(attempts, attempt, prepared, head, null, rows);
    } catch (IOException | RuntimeException error) {
      var failure = classify(error);
      if (!(failure instanceof Temporary) && pins != null && superseded(pins, live == null ? null : live.latest())) {
        attempts.withdraw(attempt);
        throw failure;
      }
      Instant retry;
      if (failure instanceof Temporary wait) {
        retry = wait.next.equals(Instant.EPOCH) ? attempts.failed(attempt, null) : attempts.failed(attempt, null, wait.next);
      } else {
        retry = attempts.refusedFile(attempt, key);
      }
      waiting(error, retry);
      if (failure instanceof Temporary) throw new Temporary(retry);
      throw failure;
    }
  }

  Release admitStage(RowModelCatalogAttempts budget, RowModelCatalogAttempts.Attempt attempt, Release prepared,
      LiveCatalog.Head head) {
    return admit(budget, attempt, prepared, head, null, live.published(head.target()));
  }

  Release publish(RowModelCatalogAttempts budget, RowModelCatalogAttempts.Attempt attempt, Release ready,
      LiveCatalog.Head head, OntopiaPublication.Plan plan) throws IOException {
    var installed = ready.installed();
    var target = new LiveCatalog.Head(plan.set(), Math.incrementExact(head.number()), head.previous());
    var rows = head.set() == null ? List.<RowModelIndex.Published>of() : live.preparing(head.set(),plan.retained().keySet());
    var derived = LiveCatalog.derive(installed, manifest(installed), target, rows);
    var prepared = load(derived.pins(), derived.bytes(), installed, ready);
    if (Thread.currentThread().isInterrupted() || !installed.equals(readPins())) throw new Temporary();
    manifest(installed);
    return admit(budget, attempt, prepared, head, plan, rows);
  }

  private Release withProofs(Release next, List<RowModelIndex.Published> rows) {
    var set = next.view().catalog().publicationSetId();
    if (publication == null && rows.isEmpty() && next.evaluator().second().publishedCount()==0) return next;
    var proofs = publication == null ? null : live.publisher.proofs(set);
    return new Release(next.pins(), next.view(), next.manifest(),
        new RowModelAssessmentService(next.evaluator(), proofs, rows), next.installed(), next.live());
  }

  private Release admit(RowModelCatalogAttempts budget, RowModelCatalogAttempts.Attempt attempt, Release prepared,
      LiveCatalog.Head head, OntopiaPublication.Plan plan, List<RowModelIndex.Published> rows) {
    var installed = prepared.installed();
    // D-180 carries the independent local members forward. Parse them before taking the publication lock.
    var result = new AtomicReference<>(prepared);
    if (live != null && plan == null && head.target() != null) result.set(withProofs(prepared,rows));
    if (plan != null && head.set() != null) {
      var evaluator = new RowModelAssessmentService(prepared.evaluator(),null,rows);
      result.set(new Release(prepared.pins(),prepared.view(),prepared.manifest(),evaluator,installed,live));
    }
    var publicationPlan = plan == null ? null : plan.withConflicts(result.get().evaluator().second().conflicts());
    budget.publish(attempt, () -> {
      if (live != null) {
        if (plan != null) live.publisher.boundTransaction();
        live.fence(head);
        var previous = head.previous();
        if (previous != null && previous.set() == null && installed.epoch() == previous.epoch()) {
          // currentRevision checks the destination before observe can redirect the stream.
          outbox.redirect();
          if (!outbox.currentRevision().view().generation().equals(prepared.view().generation())) throw new Unavailable();
        }
      }
      if (plan != null) {
        live.publisher.publish(publicationPlan, attempt.number());
        outbox.observePublication(prepared);
      } else outbox.observe(prepared);
      boolean registered = live != null && (plan != null || head.target() != null);
      if (registered) live.recordRelease(prepared);
      outbox.requireCurrent(prepared);
      if (registered) requireActive(result.get());
      if (plan != null) {
        var evaluator = new RowModelAssessmentService(result.get().evaluator(),live.publisher.proofs(plan.set()));
        result.set(new Release(prepared.pins(),prepared.view(),prepared.manifest(),evaluator,installed,live));
      }
      try {
        if (!installed.equals(readPins())) throw new Temporary();
      } catch (IOException changed) {
        throw classify(changed);
      }
    });
    var next = result.get();
    current = next;
    staged = null;
    var active = state.updateAndGet(s -> {
      // A request may already have followed this commit (or a newer one) on this replica.
      var admitted = live != null && s.release != null && s.release.pins().epoch() >= next.pins().epoch()
          ? s.release : next;
      return new State(Phase.READY, admitted, Instant.EPOCH);
    });
    return active.release;
  }
}

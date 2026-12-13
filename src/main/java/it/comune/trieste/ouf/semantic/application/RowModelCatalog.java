package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;

/** The trusted release file is mounted separately from the data it authenticates. */
public final class RowModelCatalog {
  public record Catalog(String version, UUID publicationSetId, String hash) {}
  public record View(Catalog catalog, String generation) {}
  record Pins(long epoch, String catalogHash, String mirrorManifestSha256) {}
  record Revision(long epoch, View view) {}
  record Release(Pins pins, View view, byte[] manifest, RowModelAssessmentService evaluator) {
    Revision revision() { return new Revision(pins.epoch(), view); }
  }
  public static class Unavailable extends RuntimeException {}
  // Only after load, pin recheck and destination verification. Reads still return 503.
  static final class AdmissionFull extends Unavailable {
    final Revision validated;
    AdmissionFull(Revision validated) { this.validated = validated; }
  }

  private final Path releaseFile, catalogFile;
  private final OntopiaMirrorProperties mirror;
  private final RowModelOutbox outbox;
  private volatile Release current;

  public RowModelCatalog(Path releaseFile, Path catalogFile, OntopiaMirrorProperties mirror, RowModelOutbox outbox) {
    this.releaseFile = releaseFile;
    this.catalogFile = catalogFile;
    this.mirror = mirror;
    this.outbox = outbox;
  }

  private static byte[] bounded(Path path, int limit) throws IOException {
    if (!Files.isRegularFile(path)) throw new Unavailable();
    try (var stream = Files.newInputStream(path)) {
      var bytes = stream.readNBytes(limit + 1);
      if (bytes.length > limit) throw new Unavailable();
      return bytes;
    }
  }

  private Pins readPins() throws IOException {
    var file = read(bounded(releaseFile, 4096));
    var epoch = file.path("epoch");
    if (file.size() != 3 || !epoch.isIntegralNumber() || epoch.longValue() <= 0
        || !file.path("catalogHash").asText().matches("sha256:[a-f0-9]{64}")
        || !file.path("mirrorManifestSha256").asText().matches("[a-f0-9]{64}")) throw new Unavailable();
    return new Pins(epoch.longValue(), file.get("catalogHash").textValue(), file.get("mirrorManifestSha256").textValue());
  }

  private Release load(Pins pins, byte[] manifest, ObjectNode parsed) {
    var id = UUID.fromString(parsed.path("publicationSetId").asText());
    String version = parsed.path("version").textValue();
    if (version == null || version.isBlank() || !id.toString().equals(parsed.path("publicationSetId").textValue())
        || !parsed.path("valueMaps").isArray() || !mirror.enabled()) throw new Unavailable();
    var config = new OntopiaMirrorProperties(true, mirror.snapshotDirectory(), pins.mirrorManifestSha256(),
        mirror.provenanceBaseUrl(), mirror.namespacePrefixes(), mirror.maxCandidates(), mirror.ranking());
    var evaluator = new RowModelAssessmentService(new OntopiaMirrorProvider(config), pins.catalogHash());
    var view = new View(new Catalog(version, id, pins.catalogHash()), evaluator.generation());
    return new Release(pins, view, manifest, evaluator);
  }

  Release snapshot() {
    try {
      var pins = readPins();
      byte[] manifest = bounded(catalogFile, RowModelRemote.LIMIT);
      var parsed = read(manifest);
      if (!hash(parsed).equals(pins.catalogHash()) || !pins.equals(readPins())) throw new Unavailable();
      var cached = current;
      if (cached != null && cached.pins().equals(pins)) {
        outbox.requireCurrent(cached);
        return cached;
      }
      return refresh(pins, manifest, parsed);
    } catch (AdmissionFull full) {
      throw full;
    } catch (IOException | RuntimeException invalid) {
      throw new Unavailable();
    }
  }

  // Serialise index builds within this process. No lock is held during the owner callback.
  private synchronized Release refresh(Pins pins, byte[] manifest, ObjectNode parsed) throws IOException {
    if (current != null && current.pins().epoch() > pins.epoch()) throw new Unavailable();
    if (current == null || !current.pins().equals(pins)) {
      var next = load(pins, manifest, parsed);
      if (!readPins().equals(pins)) throw new Unavailable();
      outbox.observe(next);
      current = next;
    }
    outbox.requireCurrent(current);
    return current;
  }
}

package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.DigestException;
import java.security.NoSuchAlgorithmException;
import java.security.DigestInputStream;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class OntopiaSnapshot {
  static final String ONTO = "https://w3id.org/italia/onto/";
  static final String CV = "https://w3id.org/italia/controlled-vocabulary/";
  static final String MANIFEST = "manifest.json";
  static final String ARTIFACT = "resources.json";
  static final String REBUILD_REQUIRED = "ONTOPIA_SNAPSHOT_TOP_CONCEPT_REBUILD_REQUIRED";
  static final int VERSION = 1;
  static final int MAX_ARTIFACT_BYTES = 384 * 1024 * 1024;
  static final int MAX_MANIFEST_BYTES = 4 * 1024 * 1024;
  static final int MAX_ONTOLOGY_BYTES = 60 * 1024;
  static final ObjectMapper JSON = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  enum Kind { CLASS, PROPERTY, RELATIONSHIP, VOCABULARY, CONCEPT, ONTOLOGY }

  @JsonIgnoreProperties("repository")
  record Manifest(int formatVersion, String commit, String date, String artifactSha256,
                  Map<String, String> files, Map<Kind, Integer> counts, Map<String, String> excludedFiles,
                  boolean topConceptLinksPreserved, String closureSha256, List<String> unclassifiedSubjects) {
    Manifest(int version, String commit, String date, String artifact, Map<String,String> files,
             Map<Kind,Integer> counts, Map<String,String> exclusions, boolean preserved, String closure) {
      this(version, commit, date, artifact, files, counts, exclusions, preserved, closure, null);
    }
    Manifest(int version, String commit, String date, String artifact, Map<String,String> files,
             Map<Kind,Integer> counts, Map<String,String> exclusions, boolean preserved) {
      this(version, commit, date, artifact, files, counts, exclusions, preserved, null);
    }
    Manifest {
      if (excludedFiles == null) excludedFiles = Map.of();
    }
  }
  record Definition(String uri, Kind type, Map<String, List<String>> labels, Map<String, List<String>> comments,
                    String ontology, String sourceFile, String fileSha256, String rdf, String ontologyRdf) {}
  record Key(String uri, Kind type) {}
  record Verified(Manifest manifest, String manifestSha256, List<Definition> definitions, OntopiaClosure.Summary closure) {
    // Frozen lineage field of the asserted RDF. Rebuilding the in-memory search
    // index must not change catalog pins or the bytes of an adopted companion.
    String structuralHash() {
      return sha256(("ontopia-index-v2\n" + manifest.artifactSha256()).getBytes(StandardCharsets.UTF_8));
    }

    Verified(Manifest manifest, String pin, List<Definition> definitions) {
      this(manifest, pin, definitions, OntopiaClosure.LEGACY);
    }
  }

  static final class TopConceptRebuildRequired extends IOException {
    TopConceptRebuildRequired() { super(REBUILD_REQUIRED); }
  }

  static Verified read(Path directory, String pin) throws IOException {
    if (!validPin(pin)) throw new IOException("Missing or invalid manifest SHA-256");
    if (directory == null || directory.toString().isBlank()) throw new IOException("Missing snapshot directory");
    var manifestBytes = bounded(directory.resolve(MANIFEST), MAX_MANIFEST_BYTES);
    String manifestHash = sha256(manifestBytes);
    if (!manifestHash.equalsIgnoreCase(pin.strip())) {
      throw new IOException("Manifest digest mismatch", new DigestException());
    }
    var manifest = JSON.readValue(manifestBytes, Manifest.class);
    if (manifest == null || manifest.formatVersion() != VERSION && manifest.formatVersion() != 2
        || manifest.commit() == null || !manifest.commit().matches("[0-9a-f]{40}")
        || manifest.files() == null || manifest.files().isEmpty()
        || manifest.files().entrySet().stream().anyMatch(e -> !sourcePath(e.getKey()) || !digest(e.getValue()))
        || manifest.excludedFiles().entrySet().stream().anyMatch(e -> !manifest.files().containsKey(e.getKey())
            || e.getValue() == null || !e.getValue().matches("[A-Z0-9_]{1,80}"))) {
      throw new IOException("Invalid snapshot manifest");
    }
    OffsetDateTime.parse(manifest.date());
    Path artifact = directory.resolve(ARTIFACT);
    if (!Files.isRegularFile(artifact) || Files.size(artifact) > MAX_ARTIFACT_BYTES) {
      throw new IOException("Invalid snapshot artifact");
    }
    Definition[] definitions;
    var hash = sha256Digest();
    try (var file = Files.newInputStream(artifact);
         var input = new DigestInputStream(new BoundedInput(file, MAX_ARTIFACT_BYTES), hash);
         var parser = JSON.createParser(input)) {
      definitions = JSON.readValue(parser, Definition[].class);
    }
    if (!HexFormat.of().formatHex(hash.digest()).equals(manifest.artifactSha256())) {
      throw new IOException("Snapshot digest mismatch", new DigestException());
    }
    var keys = new HashSet<Key>();
    Definition previous = null;
    for (int i = 0; i < definitions.length; i++) {
      var definition = definitions[i];
      if (definition == null || !admits(definition.uri()) || !URI.create(definition.uri()).isAbsolute()
          || definition.type() == null || !keys.add(new Key(definition.uri(), definition.type()))
          || !digest(definition.fileSha256())
          || !definition.fileSha256().equals(manifest.files().get(definition.sourceFile()))
          || manifest.excludedFiles().containsKey(definition.sourceFile())
          || definition.rdf() == null || definition.rdf().isBlank()
          || definition.ontologyRdf() != null && (previous == null || !definition.ontologyRdf().equals(previous.ontologyRdf()))
              && definition.ontologyRdf().getBytes(StandardCharsets.UTF_8).length > MAX_ONTOLOGY_BYTES
          || !validText(definition.labels()) || !validText(definition.comments())) {
        throw new IOException("Invalid snapshot definition");
      }
      // Adjacent terms often repeat the same source and its entire ontology header.
      if (previous != null && definition.sourceFile().equals(previous.sourceFile())) {
        definitions[i] = new Definition(definition.uri(), definition.type(), definition.labels(), definition.comments(),
            shared(definition.ontology(), previous.ontology()), previous.sourceFile(), previous.fileSha256(),
            definition.rdf(), shared(definition.ontologyRdf(), previous.ontologyRdf()));
      }
      previous = definitions[i];
    }
    var entries = List.of(definitions);
    if (!counts(entries).equals(manifest.counts())) throw new IOException("Snapshot counts mismatch");
    // Older builders discarded the forward edge. A valid hash cannot recover triples absent from the artifact.
    if (!manifest.topConceptLinksPreserved()
        && (manifest.counts().get(Kind.CONCEPT) > 0 || manifest.counts().get(Kind.VOCABULARY) > 0)) {
      throw new TopConceptRebuildRequired();
    }
    return new Verified(manifest, manifestHash, entries, OntopiaClosure.verify(directory, manifest));
  }

  static void verifyFiles(Path directory, Verified verified) throws IOException {
    if (!verified.manifestSha256().equals(sha256(bounded(directory.resolve(MANIFEST), MAX_MANIFEST_BYTES))))
      throw new IOException("Manifest digest mismatch", new DigestException());
    OntopiaClosure.verifyDigest(directory, verified.manifest());
    var digest = sha256Digest();
    try (var file = Files.newInputStream(directory.resolve(ARTIFACT));
         var input = new DigestInputStream(new BoundedInput(file, MAX_ARTIFACT_BYTES), digest)) {
      input.transferTo(java.io.OutputStream.nullOutputStream());
    }
    if (!HexFormat.of().formatHex(digest.digest()).equals(verified.manifest().artifactSha256()))
      throw new IOException("Snapshot digest mismatch", new DigestException());
  }

  private static boolean validText(Map<String, List<String>> values) {
    return values != null && values.entrySet().stream().allMatch(entry ->
        List.of("it", "en", "und").contains(entry.getKey()) && entry.getValue() != null
            && entry.getValue().stream().allMatch(value -> value != null && !value.isBlank()));
  }

  static Map<Kind, Integer> counts(List<Definition> definitions) {
    var counts = new TreeMap<Kind, Integer>();
    for (var kind : Kind.values()) counts.put(kind, 0);
    for (var definition : definitions) counts.merge(definition.type(), 1, Integer::sum);
    return counts;
  }

  static boolean admits(String uri) {
    return uri != null && (uri.startsWith(ONTO) || uri.startsWith(CV));
  }

  static boolean sourcePath(String path) {
    return path != null && (path.startsWith("Ontologie/") || path.startsWith("VocabolariControllati/"))
        && path.endsWith(".ttl") && path.indexOf('\\') < 0
        && java.util.Arrays.stream(path.split("/")).noneMatch(p -> p.isEmpty() || p.equals(".") || p.equals(".."));
  }

  static String sourceLocation(String base, String commit, String file) {
    try {
      String path = new URI(null, null, "/" + file, null).toASCIIString();
      return base == null ? "urn:ouf:ontopia:checkout:" + commit + path : base + commit + path;
    } catch (URISyntaxException invalid) {
      throw new IllegalArgumentException("Invalid snapshot source path", invalid);
    }
  }

  private static byte[] bounded(Path path, int maxBytes) throws IOException {
    if (!Files.isRegularFile(path) || Files.size(path) > maxBytes) throw new IOException("Invalid snapshot file");
    try (var input = Files.newInputStream(path)) {
      var bytes = input.readNBytes(maxBytes + 1);
      if (bytes.length > maxBytes) throw new IOException("Snapshot size limit exceeded");
      return bytes;
    }
  }

  private static String shared(String value, String previous) {
    return java.util.Objects.equals(value, previous) ? previous : value;
  }

  private static final java.util.regex.Pattern DIGEST = java.util.regex.Pattern.compile("[0-9a-f]{64}");

  private static boolean digest(String value) {
    return value != null && DIGEST.matcher(value).matches();
  }

  static boolean validPin(String value) {
    return value != null && value.strip().matches("[0-9a-fA-F]{64}");
  }

  static String sha256(byte[] bytes) {
    return HexFormat.of().formatHex(sha256Digest().digest(bytes));
  }

  static MessageDigest sha256Digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static final class BoundedInput extends FilterInputStream {
    private int remaining;

    BoundedInput(InputStream input, int limit) {
      super(input);
      remaining = limit;
    }

    @Override public int read() throws IOException {
      int value = in.read();
      if (value >= 0) consumed(1);
      return value;
    }

    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
      int count = in.read(buffer, offset, Math.min(length, remaining + 1));
      if (count > 0) consumed(count);
      return count;
    }

    private void consumed(int count) throws IOException {
      remaining -= count;
      if (remaining < 0) throw new IOException("Snapshot size limit exceeded");
    }
  }
}

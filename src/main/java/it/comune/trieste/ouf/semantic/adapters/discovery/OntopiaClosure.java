package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshot.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshotBuilder.sourceVersion;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import java.io.*;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.util.function.Consumer;
import java.nio.file.*;
import java.security.*;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.apache.jena.rdf.model.*;

/** Local projection only. Neither links nor equivalences are dereferenced. */
record OntopiaClosure(int profileVersion, String profileSha256, List<Node> nodes) {
  static final String FILE = "closure.json";
  enum Role { IDENTIFIER, INTERVAL, REFERENCE, TYPE, LABEL, NOTATION, VALUE, DECLARATION, START, END }
  enum Cause { UNDEFINED, CYCLE, MALFORMED, DEPTH_LIMIT, FACT_LIMIT, BYTE_LIMIT, MISSING_VALUE, MISSING_TYPE }
  record Id(String version, String subject) {}
  record Fact(String sourceFile, String predicate, Role role, String target,
              String lexical, String language, String datatype) {}
  record Issue(Cause cause, String predicate, String target) {}
  record Content(Id id, Map<String,String> sources, List<Fact> facts, List<Issue> issues) {}
  record Node(Content content, String sha256) {}
  record Profile(int version, int maxDepth, int maxFacts, int maxNodeBytes, int maxNodes,
                 int maxBytes, List<Role> follow, Map<String,Role> predicates) {}

  private static final Profile PROFILE = load();
  private static Profile load() {
    try (var stream = OntopiaClosure.class.getResourceAsStream("/ontopia-closure-v1.json")) {
      return JSON.readValue(stream, Profile.class);
    } catch (IOException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  record Summary(int profileVersion, String profileSha256, String closureSha256,
                 int nodeCount, long factCount, long issueCount) {
    boolean linkedDefinitionsPreserved() { return profileVersion > 0; }
  }

  static final Summary LEGACY = new Summary(0, null, null, 0, 0, 0);
  private static final Comparator<Id> ORDER = Comparator.comparing(Id::version).thenComparing(Id::subject);

  String write(Path directory) throws IOException {
    var hash = sha256Digest();
    try (var out = new DigestOutputStream(Files.newOutputStream(directory.resolve(FILE)), hash)) {
      JSON.writeValue(out, this);
    }
    return HexFormat.of().formatHex(hash.digest());
  }

  static Summary verify(Path directory, Manifest manifest) throws IOException {
    if (manifest.formatVersion() == 1 && manifest.closureSha256() == null) return LEGACY;
    var hash = sha256Digest();
    Summary summary;
    try (var in = open(directory, manifest, hash)) {
      summary = scan(in, manifest, node -> {});
    }
    checkDigest(hash, manifest);
    return summary;
  }

  static void verifyDigest(Path directory, Manifest manifest) throws IOException {
    if (manifest.formatVersion() == 1 && manifest.closureSha256() == null) return;
    copyVerified(directory, manifest, OutputStream.nullOutputStream());
  }

  private static void copyVerified(Path directory, Manifest manifest, OutputStream out) throws IOException {
    var hash = sha256Digest();
    try (var in = open(directory, manifest, hash)) {
      in.transferTo(out);
    }
    checkDigest(hash, manifest);
  }

  private static DigestInputStream open(Path directory, Manifest manifest, MessageDigest hash) throws IOException {
    if (manifest.formatVersion() != 2 || !validPin(manifest.closureSha256()))
      throw new IOException("Invalid closure manifest");
    var path = directory.resolve(FILE);
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > PROFILE.maxBytes())
      throw new IOException("Invalid closure file");
    var file = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
    return new DigestInputStream(new BoundedInput(file, PROFILE.maxBytes()), hash);
  }

  private static void checkDigest(MessageDigest hash, Manifest manifest) throws IOException {
    if (!HexFormat.of().formatHex(hash.digest()).equals(manifest.closureSha256()))
      throw new OntopiaClosureIntegrity("Closure digest mismatch");
  }

  // The sink is private staging only. No observation may escape until the final digest succeeds.
  static void stage(Path directory, Verified snapshot, Consumer<Node> sink) throws IOException {
    if (!snapshot.closure().linkedDefinitionsPreserved()) throw new IOException("CLOSURE_REQUIRED");
    if (Files.notExists(directory.resolve(FILE),LinkOption.NOFOLLOW_LINKS)) throw new NoSuchFileException(FILE);
    var hash = sha256Digest();
    try (var in = open(directory,snapshot.manifest(),hash)) {
      var summary = scan(in,snapshot.manifest(),sink);
      if (!snapshot.closure().equals(summary)) throw new OntopiaClosureIntegrity("CLOSURE_CHANGED");
    }
    checkDigest(hash,snapshot.manifest());
  }

  static void forEach(Path directory, Verified snapshot, Set<Id> requested, Consumer<Node> sink) throws IOException {
    forEach(directory, snapshot, node -> {
      if (requested.contains(node.content().id())) sink.accept(node);
    });
  }

  static void forEach(Path directory, Verified snapshot, Consumer<Node> sink) throws IOException {
    if (!snapshot.closure().linkedDefinitionsPreserved()) return;
    // Authenticate the exact bytes replayed to the consumer. Never reopen the source after hashing.
    var path = Path.of(System.getProperty("java.io.tmpdir"), "closure-" + UUID.randomUUID());
    try (var copy = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
        StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE)) {
      copyVerified(directory, snapshot.manifest(), Channels.newOutputStream(copy));
      copy.position(0);
      scan(Channels.newInputStream(copy), snapshot.manifest(), sink);
    }
  }

  private static Summary scan(InputStream input, Manifest manifest, Consumer<Node> sink) throws IOException {
    var reader = JSON.readerFor(Node.class).without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    int nodes = 0;
    long facts = 0, issues = 0;
    Id previous = null;
    String profileHash = sha256(JSON.writeValueAsBytes(PROFILE));
    try (var parser = JSON.createParser(input)) {
      if (parser.nextToken() != JsonToken.START_OBJECT
          || !"profileVersion".equals(parser.nextFieldName()) || parser.nextIntValue(-1) != PROFILE.version()
          || !"profileSha256".equals(parser.nextFieldName()) || !profileHash.equals(parser.nextTextValue())
          || !"nodes".equals(parser.nextFieldName()) || parser.nextToken() != JsonToken.START_ARRAY)
        throw new IOException("Invalid closure profile or size");
      while (parser.nextToken() != JsonToken.END_ARRAY) {
        if (++nodes > PROFILE.maxNodes()) throw new IOException("Invalid closure profile or size");
        Node node = reader.readValue(parser);
        validate(node, manifest, previous);
        previous = node.content().id();
        facts += node.content().facts().size();
        issues += node.content().issues().size();
        sink.accept(node);
      }
      if (parser.nextToken() != JsonToken.END_OBJECT || parser.nextToken() != null)
        throw new IOException("Invalid closure profile or size");
    }
    return new Summary(PROFILE.version(), profileHash, manifest.closureSha256(), nodes, facts, issues);
  }

  private static void validate(Node node, Manifest manifest, Id previous) throws IOException {
    if (node == null || node.content() == null) throw new IOException("Missing closure node");
    var c = node.content();
    if (c.id() == null || c.id().subject() == null || c.id().subject().isBlank()
        || c.sources() == null || c.sources().isEmpty() || c.facts() == null || c.issues() == null
        || c.id().version() == null || (previous != null && ORDER.compare(previous, c.id()) >= 0)
        || c.facts().size() > PROFILE.maxFacts()
        || !sha256(JSON.writeValueAsBytes(c)).equals(node.sha256()))
      throw new IOException("Invalid closure node");
    for (var source : c.sources().entrySet()) {
      if (source.getValue() == null || !source.getValue().equals(manifest.files().get(source.getKey()))
          || manifest.excludedFiles().containsKey(source.getKey())
          || !sourceVersion(source.getKey()).equals(c.id().version()))
        throw new IOException("Invalid closure provenance");
    }
    long size = 0;
    for (var fact : c.facts()) {
      size += JSON.writeValueAsBytes(fact).length;
      if (fact == null || size > PROFILE.maxNodeBytes() || !c.sources().containsKey(fact.sourceFile())
          || (fact.target() == null) == (fact.lexical() == null)
          || fact.role() == null || PROFILE.predicates().get(fact.predicate()) != fact.role())
        throw new IOException("Invalid closure source or predicate");
    }
  }

  private static final class Bucket {
    final Map<String,String> sources = new TreeMap<>();
    final List<Fact> facts = new ArrayList<>();
    final Set<Issue> issues = new LinkedHashSet<>();
    int bytes;
    Cause limit;
  }

  static final class Extractor {
    private final Map<Id,Bucket> candidates = new HashMap<>();
    private final Map<Id,Bucket> selected = new TreeMap<>(ORDER);
    private long bytes;

    void collect(Model model, String path, String digest) throws IOException {
      String version = sourceVersion(path);
      var statements = model.listStatements();
      try {
        while (statements.hasNext()) {
          var s = statements.next();
          String predicate = s.getPredicate().getURI();
          Role role = PROFILE.predicates().get(predicate);
          if (role == null) continue;
          var id = new Id(version, key(s.getSubject(), path));
          var bucket = candidates.computeIfAbsent(id, ignored -> new Bucket());
          if (candidates.size() > PROFILE.maxNodes()) throw new IOException("Closure candidate limit");
          if (bucket.limit != null) continue;
          bucket.sources.put(path, digest);
          if (bucket.facts.size() >= PROFILE.maxFacts()) {
            bucket.limit = Cause.FACT_LIMIT;
            continue;
          }
          var l = s.getObject().isLiteral() ? s.getLiteral() : null;
          var fact = l == null
              ? new Fact(path, predicate, role, key(s.getResource(), path), null, null, null)
              : new Fact(path, predicate, role, null, l.getLexicalForm(), l.getLanguage(), l.getDatatypeURI());
          int size = JSON.writeValueAsBytes(fact).length;
          if (size > PROFILE.maxNodeBytes() - bucket.bytes) {
            bucket.limit = Cause.BYTE_LIMIT;
            continue;
          }
          bucket.bytes += size;
          bytes += size;
          if (bytes > PROFILE.maxBytes()) throw new IOException("Closure candidate byte limit");
          bucket.facts.add(fact);
          if (!valid(fact, l)) bucket.issues.add(new Issue(Cause.MALFORMED, predicate, fact.target()));
        }
      } finally {
        statements.close();
      }
    }

    private static String key(Resource resource, String path) {
      return resource.isURIResource() ? resource.getURI() : "_:" + path + "#" + resource.getId().getLabelString();
    }

    private static boolean valid(Fact fact, Literal literal) {
      if (literal == null) return switch (fact.role()) {
        case IDENTIFIER, INTERVAL, TYPE, REFERENCE -> true;
        default -> false;
      };
      if (fact.lexical().isBlank() || literal.getDatatype() != null
          && !literal.getDatatype().isValid(fact.lexical())) return false;
      return switch (fact.role()) {
        case IDENTIFIER, INTERVAL, TYPE, REFERENCE -> false;
        case START, END -> {
          try {
            LocalDate.parse(fact.lexical(), java.time.format.DateTimeFormatter.ISO_DATE);
            yield true;
          } catch (DateTimeParseException invalid) { yield false; }
        }
        default -> true;
      };
    }

    OntopiaClosure finish(List<Definition> definitions) throws IOException {
      for (var definition : definitions) {
        if (definition.type() != Kind.CONCEPT) continue;
        var id = new Id(sourceVersion(definition.sourceFile()), definition.uri());
        visit(id, new HashSet<>(), new HashSet<>());
      }
      candidates.clear();
      var nodes = new ArrayList<Node>(selected.size());
      long total = 256;
      for (var entry : selected.entrySet()) {
        var b = entry.getValue();
        var issues = b.issues.stream().sorted(Comparator.comparing(Issue::cause)
            .thenComparing(i -> Objects.toString(i.predicate(), ""))
            .thenComparing(i -> Objects.toString(i.target(), ""))).toList();
        var content = new Content(entry.getKey(), Collections.unmodifiableMap(b.sources), Collections.unmodifiableList(b.facts), issues);
        byte[] encoded = JSON.writeValueAsBytes(content);
        total += encoded.length + 128;
        if (total > PROFILE.maxBytes()) throw new IOException("Closure byte limit");
        nodes.add(new Node(content, sha256(encoded)));
      }
      selected.clear();
      return new OntopiaClosure(PROFILE.version(), sha256(JSON.writeValueAsBytes(PROFILE)), List.copyOf(nodes));
    }

    private void visit(Id id, Set<Id> path, Set<Id> visited) {
      if (!visited.add(id)) return;
      var b = candidates.get(id);
      if (b == null) return;
      if (selected.putIfAbsent(id, b) == null) {
        if (b.limit != null) {
          b.facts.clear();
          b.issues.clear();
          b.issues.add(new Issue(b.limit, null, null));
        }
        b.facts.sort(Comparator.comparing(Fact::sourceFile).thenComparing(Fact::predicate)
            .thenComparing(f -> Objects.toString(f.target(), "")).thenComparing(f -> Objects.toString(f.lexical(), ""))
            .thenComparing(f -> Objects.toString(f.language(), "")).thenComparing(f -> Objects.toString(f.datatype(), "")));
      }
      path.add(id);
      for (var f : b.facts) {
        if (f.target() == null || !PROFILE.follow().contains(f.role())) continue;
        var next = new Id(id.version(), f.target());
        var child = candidates.get(next);
        Cause reason = null;
        if (path.contains(next)) reason = Cause.CYCLE;
        else if (child == null) reason = Cause.UNDEFINED;
        else if (path.size() > PROFILE.maxDepth()) reason = Cause.DEPTH_LIMIT;
        else if (visited.size() >= PROFILE.maxFacts()) reason = Cause.FACT_LIMIT;
        else {
          visit(next, path, visited);
          if (child.limit != null) continue;
          Role required = f.role() == Role.IDENTIFIER ? Role.VALUE : Role.START;
          if (child.facts.stream().noneMatch(value -> value.role() == required))
            child.issues.add(new Issue(Cause.MISSING_VALUE, f.predicate(), null));
          if (f.role() == Role.IDENTIFIER && child.facts.stream().noneMatch(value -> value.role() == Role.DECLARATION))
            child.issues.add(new Issue(Cause.MISSING_TYPE, f.predicate(), null));
        }
        if (reason != null) b.issues.add(new Issue(reason, f.predicate(), f.target()));
      }
      path.remove(id);
    }
  }
}

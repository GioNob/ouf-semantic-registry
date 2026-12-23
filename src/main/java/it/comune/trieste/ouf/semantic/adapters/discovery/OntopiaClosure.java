package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshot.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshotBuilder.sourceVersion;

import java.io.*;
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

  static OntopiaClosure legacy() { return new OntopiaClosure(0, null, List.of()); }
  boolean linkedDefinitionsPreserved() { return profileVersion > 0; }

  String write(Path directory) throws IOException {
    var hash = sha256Digest();
    try (var out = new DigestOutputStream(Files.newOutputStream(directory.resolve(FILE)), hash)) {
      JSON.writeValue(out, this);
    }
    return HexFormat.of().formatHex(hash.digest());
  }

  static OntopiaClosure read(Path directory, Manifest manifest, boolean verifyOnly) throws IOException {
    if (manifest.formatVersion() == 1 && manifest.closureSha256() == null) return legacy();
    if (manifest.formatVersion() != 2 || !validPin(manifest.closureSha256()))
      throw new IOException("Invalid closure manifest");
    var hash = sha256Digest();
    var path = directory.resolve(FILE);
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > PROFILE.maxBytes())
      throw new IOException("Invalid closure file");
    OntopiaClosure closure = null;
    try (var file = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
         var in = new DigestInputStream(new BoundedInput(file, PROFILE.maxBytes()), hash)) {
      if (verifyOnly) in.transferTo(OutputStream.nullOutputStream());
      else closure = JSON.readValue(in, OntopiaClosure.class);
    }
    if (!HexFormat.of().formatHex(hash.digest()).equals(manifest.closureSha256()))
      throw new IOException("Closure digest mismatch");
    if (verifyOnly) return null;
    if (closure == null || closure.profileVersion != PROFILE.version()
        || !sha256(JSON.writeValueAsBytes(PROFILE)).equals(closure.profileSha256)
        || closure.nodes == null || closure.nodes.size() > PROFILE.maxNodes())
      throw new IOException("Invalid closure profile or size");
    var seen = new HashSet<Id>();
    for (var node : closure.nodes) {
      if (node == null || node.content() == null) throw new IOException("Missing closure node");
      var c = node.content();
      if (c.id() == null || c.id().subject() == null || c.id().subject().isBlank()
          || c.sources() == null || c.sources().isEmpty() || c.facts() == null || c.issues() == null
          || !seen.add(c.id()) || c.facts().size() > PROFILE.maxFacts()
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
    return new OntopiaClosure(closure.profileVersion, closure.profileSha256, List.copyOf(closure.nodes));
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
    private final Map<Id,Bucket> selected = new LinkedHashMap<>();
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
      var nodes = new ArrayList<Node>();
      long total = 256;
      for (var entry : selected.entrySet()) {
        var b = entry.getValue();
        var issues = b.issues.stream().sorted(Comparator.comparing(Issue::cause)
            .thenComparing(i -> Objects.toString(i.predicate(), ""))
            .thenComparing(i -> Objects.toString(i.target(), ""))).toList();
        var content = new Content(entry.getKey(), Collections.unmodifiableMap(b.sources), List.copyOf(b.facts), issues);
        byte[] encoded = JSON.writeValueAsBytes(content);
        total += encoded.length + 128;
        if (total > PROFILE.maxBytes()) throw new IOException("Closure byte limit");
        nodes.add(new Node(content, sha256(encoded)));
      }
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

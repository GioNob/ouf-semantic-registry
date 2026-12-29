package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshot.*;

import it.comune.trieste.ouf.semantic.domain.ItalianTermLabel;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.DigestOutputStream;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Property;
import org.apache.jena.rdf.model.RDFNode;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.rdf.model.ResourceFactory;
import org.apache.jena.rdf.model.Statement;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.riot.out.NodeFmtLib;
import org.apache.jena.riot.lang.LabelToNode;
import org.apache.jena.vocabulary.DCTerms;
import org.apache.jena.vocabulary.DC;
import org.apache.jena.vocabulary.OWL;
import org.apache.jena.vocabulary.RDF;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.SKOS;

/** Offline CLI. Checked-out Turtle bytes are verified against the commit tree, including in partial clones. */
public final class OntopiaSnapshotBuilder {
  private static final Pattern VERSION_DIRECTORY = Pattern.compile("/v(\\d+(?:\\.\\d+)*)/");
  private static final List<Property> LABELS = List.of(SKOS.prefLabel, RDFS.label, DCTerms.title, DC.title, SKOS.altLabel);
  private static final List<Property> COMMENTS = List.of(RDFS.comment, SKOS.definition, DCTerms.description, DC.description);
  private static final List<Property> ONTOLOGY_METADATA = List.of(DCTerms.publisher, DCTerms.license,
      DCTerms.rightsHolder, DC.publisher, OWL.versionInfo, ResourceFactory.createProperty(OWL.NS + "versionIRI"), RDFS.label);
  private static final String LIMIT_OPTION = "--max-turtle-bytes=";
  private static final int DEFAULT_TURTLE_BYTES = 128 * 1024 * 1024;
  private static final int MAX_TURTLE_BYTES = 256 * 1024 * 1024;
  private static final String POI_ALIGNMENT_SHA256 = "da21af742fe1e3733274b308335fb959768b871251ab6eeb5c7e5068d26f913c";
  private static final String POI_EXCLUSION = "UNPARSEABLE_LEGACY_ALIGNMENT_OUTSIDE_SCOPE";
  static final String PARSER_BASE = "https://ontopia-checkout.invalid/";

  private OntopiaSnapshotBuilder() {}

  public static void main(String[] args) throws Exception {
    int limit = maxTurtleBytes(args);
    Path checkout = Path.of(args[0]).toRealPath();
    String[] head = gitText(checkout, "show", "-s", "--format=%H %cI", "HEAD").split(" ", 2);
    String commit = head[0];
    if (!commit.matches("[0-9a-f]{40}")) throw new IOException("Invalid Git HEAD");
    Path output = Path.of(args[1]).toAbsolutePath().normalize();
    var blobs = trackedTurtle(checkout, commit);
    write(build(blobs, path -> checkoutBytes(checkout, path, limit), commit, head[1]), output);
    System.out.println("manifestSha256=" + sha256(Files.readAllBytes(output.resolve(MANIFEST))));
  }

  static int maxTurtleBytes(String[] args) {
    if (args.length == 2) return DEFAULT_TURTLE_BYTES;
    if (args.length != 3 || !args[2].startsWith(LIMIT_OPTION)) {
      throw new IllegalArgumentException("Usage: OntopiaSnapshotBuilder <checkout> <new-snapshot-dir> ["
          + LIMIT_OPTION + "<bytes>]");
    }
    String value = args[2].substring(LIMIT_OPTION.length());
    if (value.matches("[0-9]{1,9}")) {
      int limit = Integer.parseInt(value);
      if (limit >= 1 && limit <= MAX_TURTLE_BYTES) return limit;
    }
    throw new IllegalArgumentException(LIMIT_OPTION + "<bytes> must be an integer from 1 to " + MAX_TURTLE_BYTES);
  }

  record Build(String commit, String date, Map<String, String> files, Map<String, String> exclusions,
               List<Definition> definitions, Map<String, byte[]> labelSources, OntopiaClosure closure,
               List<String> unclassifiedSubjects) {}
  private record Sourced(Definition definition, boolean declaresOwner) {}
  record OwnedTerm(Key key, String ontology) {}
  private record VersionedConcept(String uri, String version) {}

  @FunctionalInterface interface ReadSource { byte[] read(String path) throws IOException; }

  static Build build(Map<String, String> blobs, ReadSource source, String commit, String date) throws IOException {
    var closure = new OntopiaClosure.Extractor();
    var unclassified = new TreeSet<String>();
    var files = new TreeMap<String, String>();
    var exclusions = new TreeMap<String, String>();
    var definitions = new HashMap<Key, Sourced>();
    var italian = new HashMap<OwnedTerm, String>();
    var missing = new HashSet<Key>();
    var topConceptOf = new HashMap<VersionedConcept, Set<String>>();
    for (var entry : new TreeMap<>(blobs).entrySet()) {
      String path = entry.getKey();
      byte[] bytes = source.read(path);
      checkTurtleSize(path, bytes.length, MAX_TURTLE_BYTES);
      if (!gitBlob(bytes).equals(entry.getValue())) {
        // core.autocrlf changes the worktree byte representation on Windows.
        bytes = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
        if (!gitBlob(bytes).equals(entry.getValue())) throw new IOException("Git blob mismatch: " + path);
      }
      String digest = sha256(bytes);
      files.put(path, digest);
      if (isOutOfScopeLegacyAlignment(path, digest)) {
        exclusions.put(path, POI_EXCLUSION);
        continue;
      }
      extract(definitions, italian, missing, topConceptOf, commit, path, digest, bytes, closure, unclassified);
    }
    if (files.isEmpty() || definitions.isEmpty()) throw new IOException("Checkout has no OntoPiA definitions");
    // Materialize links from the selected definition's version, including links in separate files.
    var sorted = definitions.values().stream().map(Sourced::definition)
        .map(definition -> withTopConceptOf(definition, topConceptOf))
        .sorted(Comparator.comparing(Definition::uri).thenComparing(Definition::type)).toList();
    var sourcePaths = new TreeSet<String>();
    for (var key : missing) {
      var selected = definitions.get(key).definition();
      String backup = italian.get(new OwnedTerm(key, selected.ontology()));
      if (backup != null && compareSources(selected.sourceFile(), backup) < 0) sourcePaths.add(backup);
    }
    var labelSources = new TreeMap<String, byte[]>();
    long remaining = OntopiaHistoricalLabels.MAX_BYTES;
    for (var path : sourcePaths) {
      byte[] bytes = source.read(path);
      if (!files.get(path).equals(sha256(bytes)))
        bytes = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
      if (!files.get(path).equals(sha256(bytes))) throw new IOException("Historical source changed");
      if (bytes.length > remaining) throw new IOException("Historical label sources exceed size limit");
      remaining -= bytes.length;
      labelSources.put(path, bytes);
    }
    sorted.forEach(term -> unclassified.remove(term.uri()));
    return new Build(commit, OffsetDateTime.parse(date).toString(), files, exclusions, sorted, labelSources,
        closure.finish(sorted), List.copyOf(unclassified));
  }

  private static boolean isOutOfScopeLegacyAlignment(String path, String digest) {
    // Both pinned inputs use legacy HTTP vocabularies and have undeclared prefixes and a missing separator.
    return POI_ALIGNMENT_SHA256.equals(digest)
        && List.of("Ontologie/POI/v0.1/poiapit-aligns.ttl", "Ontologie/POI/v0.2/poiapit-aligns.ttl").contains(path);
  }

  private static Map<String, String> trackedTurtle(Path checkout, String commit) throws IOException, InterruptedException {
    var blobs = new TreeMap<String, String>();
    String tree = gitText(checkout, "ls-tree", "-r", "-z", commit, "--", "Ontologie", "VocabolariControllati");
    for (String line : tree.split("\\x00")) {
      int tab = line.indexOf('\t');
      if (tab < 0) continue;
      String path = line.substring(tab + 1);
      if (!sourcePath(path)) continue;
      String[] metadata = line.substring(0, tab).split(" ");
      if (metadata.length != 3 || !List.of("100644", "100755").contains(metadata[0]) || !metadata[1].equals("blob")) {
        throw new IOException("Unsupported Turtle file mode: " + path);
      }
      blobs.put(path, metadata[2]);
    }
    return blobs;
  }

  private static void checkTurtleSize(String path, long size, int limit) throws IOException {
    if (size > limit) {
      throw new IOException("Turtle size limit exceeded: " + path + " (" + size + " bytes, limit " + limit + " bytes)");
    }
  }

  static byte[] checkoutBytes(Path checkout, String path, int limit) throws IOException {
    var file = checkout.resolve(path);
    var actual = file.toRealPath();
    if (!actual.startsWith(checkout) || Files.isSymbolicLink(file) || !Files.isRegularFile(actual)) {
      throw new IOException("Invalid Turtle path: " + path);
    }
    checkTurtleSize(path, Files.size(actual), limit);
    try (var input = Files.newInputStream(actual)) {
      // Keep the read bounded even if the file grows after the size check.
      byte[] bytes = input.readNBytes(limit + 1);
      if (bytes.length > limit) checkTurtleSize(path, Math.max(bytes.length, Files.size(actual)), limit);
      return bytes;
    }
  }

  static String gitBlob(byte[] bytes) {
    try {
      var digest = MessageDigest.getInstance("SHA-1");
      digest.update(("blob " + bytes.length + "\0").getBytes(StandardCharsets.US_ASCII));
      return HexFormat.of().formatHex(digest.digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static void write(Build build, Path output) throws IOException {
    if (Files.exists(output)) throw new IOException("Snapshot path already exists");
    var parent = Files.createDirectories(output.getParent());
    var staging = Files.createTempDirectory(parent, ".ontopia-");
    try {
      var digest = sha256Digest();
      try (var artifact = new DigestOutputStream(Files.newOutputStream(staging.resolve(ARTIFACT)), digest);
           var generator = JSON.createGenerator(artifact)) {
        JSON.writeValue(generator, build.definitions());
        generator.writeRaw('\n');
      }
      var manifest = new Manifest(2, build.commit(), build.date(), HexFormat.of().formatHex(digest.digest()),
          build.files(), counts(build.definitions()), build.exclusions(), true, build.closure().write(staging),
          build.unclassifiedSubjects());
      byte[] manifestBytes = jsonBytes(manifest);
      Files.write(staging.resolve(MANIFEST), manifestBytes);
      for (var source : build.labelSources().entrySet()) {
        var target = staging.resolve(OntopiaHistoricalLabels.DIRECTORY).resolve(source.getKey());
        Files.createDirectories(target.getParent());
        Files.write(target, source.getValue());
      }
      OntopiaSnapshot.read(staging, sha256(manifestBytes));
      Files.move(staging, output, StandardCopyOption.ATOMIC_MOVE);
    } finally {
      if (Files.exists(staging)) {
        try (var tree = Files.walk(staging)) {
          for (var path : tree.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
      }
    }
  }

  private static byte[] jsonBytes(Object value) throws IOException {
    return (JSON.writeValueAsString(value) + "\n").getBytes(StandardCharsets.UTF_8);
  }

  private static void extract(Map<Key, Sourced> definitions, Map<OwnedTerm, String> italian, Set<Key> missing,
                              Map<VersionedConcept, Set<String>> topConceptOf,
                              String commit, String path, String digest, byte[] bytes,
                              OntopiaClosure.Extractor closure, Set<String> unclassified) throws IOException {
    var model = ModelFactory.createDefaultModel();
    try {
      RDFParser.create().source(new ByteArrayInputStream(bytes)).lang(Lang.TURTLE)
          .base(sourceLocation(PARSER_BASE, commit, path)).labelToNode(LabelToNode.createIncremental())
          .parse(model);
      closure.collect(model, path, digest);
      String version = sourceVersion(path);
      model.listStatements(null, SKOS.hasTopConcept, (RDFNode) null).forEachRemaining(statement -> {
        var scheme = statement.getSubject();
        var concept = statement.getObject();
        if (scheme.isURIResource() && concept.isURIResource() && admits(concept.asResource().getURI())) {
          var key = new VersionedConcept(concept.asResource().getURI(), version);
          topConceptOf.computeIfAbsent(key, ignored -> new TreeSet<>()).add(scheme.getURI());
        }
      });
      var ontologies = model.listSubjectsWithProperty(RDF.type, OWL.Ontology).toList().stream()
          .filter(Resource::isURIResource).map(Resource::getURI).sorted().toList();
      var schemes = model.listSubjectsWithProperty(RDF.type, SKOS.ConceptScheme).toList().stream()
          .filter(Resource::isURIResource).map(Resource::getURI).sorted().toList();
      var ownerMetadata = new HashMap<String, List<String>>();
      for (var subject : model.listSubjects().toList()) {
        if (!subject.isURIResource() || !admits(subject.getURI())) continue;
        var kinds = kinds(subject);
        if (kinds.isEmpty()) {
          // A subject losing its recognized RDF type has not disappeared from the source.
          if (subject.getURI().startsWith(ONTO)) unclassified.add(subject.getURI());
          continue;
        }
        String uri = subject.getURI();
        String ontology = ontology(subject, ontologies, schemes);
        boolean declaresOwner = ontology != null && (ontologies.contains(ontology) || schemes.contains(ontology));
        var labels = texts(subject, LABELS);
        var comments = texts(subject, COMMENTS);
        String rdf = block(subject);
        String companion = ontologyMetadata(model, subject, ontology, ownerMetadata);
        for (var kind : kinds) {
          var key = new Key(uri, kind);
          var definition = new Definition(uri, kind, labels, comments, ontology, path, digest, rdf, companion);
          String label = ItalianTermLabel.select(subject, kind.name());
          var candidate = new Sourced(definition, declaresOwner);
          if (definitions.merge(key, candidate, OntopiaSnapshotBuilder::preferred) == candidate) {
            if (label == null) missing.add(key);
            else missing.remove(key);
          }
          if (declaresOwner && label != null) {
            italian.merge(new OwnedTerm(key, ontology), path, (a, b) -> compareSources(a, b) <= 0 ? a : b);
          }
        }
      }
    } catch (RuntimeException error) {
      throw new IOException("Cannot extract OntoPiA Turtle: " + path, error);
    } finally {
      model.close();
    }
  }

  static EnumSet<Kind> kinds(Resource subject) {
    var kinds = EnumSet.noneOf(Kind.class);
    if (subject.hasProperty(RDF.type, OWL.Class) || subject.hasProperty(RDF.type, RDFS.Class)) kinds.add(Kind.CLASS);
    if (subject.hasProperty(RDF.type, RDF.Property) || subject.hasProperty(RDF.type, OWL.DatatypeProperty)
        || subject.hasProperty(RDF.type, OWL.AnnotationProperty)) kinds.add(Kind.PROPERTY);
    if (subject.hasProperty(RDF.type, OWL.ObjectProperty)) {
      kinds.add(Kind.PROPERTY);
      kinds.add(Kind.RELATIONSHIP);
    }
    if (subject.hasProperty(RDF.type, SKOS.Concept)) kinds.add(Kind.CONCEPT);
    if (subject.hasProperty(RDF.type, SKOS.ConceptScheme)) kinds.add(Kind.VOCABULARY);
    if (subject.hasProperty(RDF.type, OWL.Ontology)) kinds.add(Kind.ONTOLOGY);
    return kinds;
  }

  static String ontology(Resource subject, List<String> ontologies, List<String> schemes) {
    var explicit = namedObjects(subject, RDFS.isDefinedBy);
    if (!explicit.isEmpty()) return explicit.getFirst();
    var inScheme = namedObjects(subject, SKOS.inScheme);
    if (!inScheme.isEmpty()) return inScheme.getFirst();
    var topConceptOf = namedObjects(subject, SKOS.topConceptOf);
    if (!topConceptOf.isEmpty()) return topConceptOf.getFirst();
    String uri = subject.getURI();
    return java.util.stream.Stream.concat(ontologies.stream(), schemes.stream())
        .filter(owner -> uri.equals(owner) || uri.startsWith(owner.endsWith("/") || owner.endsWith("#") ? owner : owner + "/")
            || uri.startsWith(owner + "#"))
        .max(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder())).orElse(null);
  }

  private static List<String> namedObjects(Resource subject, Property predicate) {
    return subject.listProperties(predicate).toList().stream().map(Statement::getObject).filter(RDFNode::isURIResource)
        .map(node -> node.asResource().getURI()).distinct().sorted().toList();
  }

  private static String ontologyMetadata(Model model, Resource subject, String ontology, Map<String, List<String>> cache) {
    if (ontology == null || ontology.equals(subject.getURI())) return null;
    var lines = new TreeSet<String>();
    var owners = new TreeSet<>(namedObjects(subject, RDFS.isDefinedBy));
    if (owners.isEmpty()) {
      owners.add(ontology);
      lines.add(line(model.createStatement(subject, RDFS.isDefinedBy, model.getResource(ontology))));
    }
    for (var owner : owners) {
      lines.addAll(cache.computeIfAbsent(owner, uri -> ownerMetadata(model.getResource(uri))));
    }
    String rdf = String.join("", lines);
    return rdf.isEmpty() || rdf.getBytes(StandardCharsets.UTF_8).length > MAX_ONTOLOGY_BYTES ? null : rdf;
  }

  private static List<String> ownerMetadata(Resource owner) {
    var lines = new ArrayList<String>();
    for (var predicate : ONTOLOGY_METADATA) {
      owner.listProperties(predicate).forEachRemaining(statement -> {
        if (!statement.getObject().isAnon()) lines.add(line(statement));
      });
    }
    return lines;
  }

  private static Map<String, List<String>> texts(Resource subject, List<Property> predicates) {
    var texts = new TreeMap<String, List<String>>();
    for (var predicate : predicates) {
      var values = new TreeMap<String, TreeSet<String>>();
      subject.listProperties(predicate).forEachRemaining(statement -> {
        if (!statement.getObject().isLiteral()) return;
        var literal = statement.getLiteral();
        String lang = literal.getLanguage().toLowerCase(Locale.ROOT).split("-", 2)[0];
        String value = literal.getLexicalForm().strip();
        if (lang.isEmpty()) lang = "und";
        if (!value.isEmpty() && List.of("it", "en", "und").contains(lang)) {
          values.computeIfAbsent(lang, key -> new TreeSet<>()).add(value);
        }
      });
      values.forEach((language, group) -> {
        var list = texts.computeIfAbsent(language, key -> new ArrayList<>());
        for (var value : group) if (!list.contains(value)) list.add(value);
      });
    }
    return texts;
  }

  private static String block(Resource subject) {
    var queue = new ArrayDeque<Resource>();
    var seen = new HashSet<Resource>();
    var lines = new TreeSet<String>();
    queue.add(subject);
    while (!queue.isEmpty()) {
      var resource = queue.removeFirst();
      if (!seen.add(resource)) continue;
      resource.listProperties().forEachRemaining(statement -> {
        if (statement.getPredicate().equals(SKOS.hasTopConcept)) return;
        lines.add(line(statement));
        if (statement.getObject().isAnon()) queue.add(statement.getResource());
      });
    }
    return String.join("", lines);
  }

  private static String line(Statement statement) {
    return NodeFmtLib.strNT(statement.getSubject().asNode()) + " "
        + NodeFmtLib.strNT(statement.getPredicate().asNode()) + " "
        + NodeFmtLib.strNT(statement.getObject().asNode()) + " .\n";
  }

  private static Definition withTopConceptOf(Definition definition, Map<VersionedConcept, Set<String>> topConceptOf) {
    if (definition.type() != Kind.CONCEPT) return definition;
    var key = new VersionedConcept(definition.uri(), sourceVersion(definition.sourceFile()));
    var schemes = topConceptOf.get(key);
    if (schemes == null) return definition;
    var lines = new TreeSet<>(definition.rdf().lines().toList());
    var concept = ResourceFactory.createResource(definition.uri());
    for (String scheme : schemes) {
      lines.add(line(ResourceFactory.createStatement(concept, SKOS.topConceptOf, ResourceFactory.createResource(scheme))).stripTrailing());
    }
    return new Definition(definition.uri(), definition.type(), definition.labels(), definition.comments(),
        definition.ontology(), definition.sourceFile(), definition.fileSha256(), String.join("\n", lines) + "\n", definition.ontologyRdf());
  }

  private static Sourced preferred(Sourced first, Sourced second) {
    if (first.declaresOwner() != second.declaresOwner()) return first.declaresOwner() ? first : second;
    return compareSources(first.definition().sourceFile(), second.definition().sourceFile()) <= 0 ? first : second;
  }

  static String sourceVersion(String path) {
    if (path.contains("/latest/")) return "latest";
    var historical = VERSION_DIRECTORY.matcher(path);
    return historical.find() ? historical.group(1) : "unversioned";
  }

  static int compareSources(String a, String b) {
    var av = VERSION_DIRECTORY.matcher(a);
    var bv = VERSION_DIRECTORY.matcher(b);
    boolean historicalA = av.find();
    boolean historicalB = bv.find();
    int rankA = a.contains("/latest/") ? 0 : historicalA ? 2 : 1;
    int rankB = b.contains("/latest/") ? 0 : historicalB ? 2 : 1;
    if (rankA != rankB) return Integer.compare(rankA, rankB);
    if (historicalA && historicalB) {
      String[] partsA = av.group(1).split("\\.");
      String[] partsB = bv.group(1).split("\\.");
      for (int i = 0; i < Math.min(partsA.length, partsB.length); i++) {
        int cmp = Integer.compare(Integer.parseInt(partsB[i]), Integer.parseInt(partsA[i]));
        if (cmp != 0) return cmp;
      }
      if (partsA.length != partsB.length) return Integer.compare(partsB.length, partsA.length);
    }
    int alignment = Boolean.compare(a.contains("align"), b.contains("align"));
    return alignment == 0 ? a.compareTo(b) : alignment;
  }

  private static Process git(Path checkout, String... args) throws IOException {
    var path = checkout.toString().replace('\\', '/');
    var command = new ArrayList<>(List.of("git", "-c", "safe.directory=" + path, "-C", path));
    command.addAll(List.of(args));
    var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT);
    process.environment().put("GIT_NO_LAZY_FETCH", "1");
    process.environment().put("GIT_NO_REPLACE_OBJECTS", "1");
    process.environment().put("GIT_ALLOW_PROTOCOL", "");
    return process.start();
  }

  private static String gitText(Path checkout, String... args) throws IOException, InterruptedException {
    var process = git(checkout, args);
    try (InputStream input = process.getInputStream()) {
      String output = new String(input.readAllBytes(), StandardCharsets.UTF_8).strip();
      if (process.waitFor() != 0) throw new IOException("Cannot read checkout HEAD");
      return output;
    } finally {
      if (process.isAlive()) process.destroyForcibly();
    }
  }
}

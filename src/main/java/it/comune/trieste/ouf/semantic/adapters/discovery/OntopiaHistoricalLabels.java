package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshot.*;
import static it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaSnapshotBuilder.*;

import it.comune.trieste.ouf.semantic.domain.ItalianTermLabel;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.rdf.model.Resource;
import org.apache.jena.riot.Lang;
import org.apache.jena.riot.RDFParser;
import org.apache.jena.vocabulary.*;

/** Optional local evidence. Every Turtle file must match the already admitted manifest. */
final class OntopiaHistoricalLabels {
  static final String DIRECTORY = "label-sources";
  static final int MAX_BYTES = 64 * 1024 * 1024;
  record Assertion(String value, String predicate, String path) {}

  record Sources(Map<Key, Assertion> labels, Map<String, String> files) {
    static final Sources EMPTY = new Sources(Map.of(), Map.of());
  }

  static Sources read(Path directory, Verified snapshot) throws IOException {
    var root = directory.resolve(DIRECTORY);
    if (Files.notExists(root)) return Sources.EMPTY;
    var verifiedFiles = new TreeMap<String,String>();
    var candidates = new HashMap<OwnedTerm, Assertion>();
    var manifest = snapshot.manifest();
    int remaining = MAX_BYTES;
    for (var entry : new TreeMap<>(manifest.files()).entrySet()) {
      String path = entry.getKey();
      var file = root.resolve(path);
      if (manifest.excludedFiles().containsKey(path) || Files.notExists(file)) continue;
      byte[] bytes = checkoutBytes(root.toRealPath(), path, remaining);
      if (!entry.getValue().equals(sha256(bytes))) throw new IOException("Historical label source digest mismatch");
      verifiedFiles.put(path, entry.getValue());
      remaining -= bytes.length;
      var model = ModelFactory.createDefaultModel();
      try {
        RDFParser.create().source(new ByteArrayInputStream(bytes)).lang(Lang.TURTLE)
            .base(sourceLocation(PARSER_BASE, manifest.commit(), path)).parse(model);
        var ontologies = model.listSubjectsWithProperty(RDF.type, OWL.Ontology).toList().stream()
            .filter(Resource::isURIResource).map(Resource::getURI).sorted().toList();
        var schemes = model.listSubjectsWithProperty(RDF.type, SKOS.ConceptScheme).toList().stream()
            .filter(Resource::isURIResource).map(Resource::getURI).sorted().toList();
        model.listSubjectsWithProperty(RDF.type).forEachRemaining(subject -> {
          if (!subject.isURIResource() || !admits(subject.getURI())) return;
          String owner = ontology(subject, ontologies, schemes);
          if (owner == null || !ontologies.contains(owner) && !schemes.contains(owner)) return;
          for (var kind : kinds(subject)) {
            String value = ItalianTermLabel.select(subject, kind.name());
            if (value == null) continue;
            String predicate = ItalianTermLabel.select(subject, RDFS.label) == null
                ? SKOS.prefLabel.getURI() : RDFS.label.getURI();
            var term = new OwnedTerm(new Key(subject.getURI(), kind), owner);
            candidates.merge(term, new Assertion(value, predicate, path),
                (a, b) -> compareSources(a.path(), b.path()) <= 0 ? a : b);
          }
        });
      } finally {
        model.close();
      }
    }
    var result = new HashMap<Key, Assertion>();
    for (var definition : snapshot.definitions()) {
      var key = new Key(definition.uri(), definition.type());
      var candidate = candidates.get(new OwnedTerm(key, definition.ontology()));
      if (candidate != null && compareSources(definition.sourceFile(), candidate.path()) < 0) result.put(key, candidate);
    }
    return new Sources(Map.copyOf(result), Collections.unmodifiableMap(verifiedFiles));
  }
}

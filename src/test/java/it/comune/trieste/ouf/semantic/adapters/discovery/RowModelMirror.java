package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.riot.*;
import org.apache.jena.vocabulary.*;
import static org.mockito.Mockito.*;

/** Exercise the production snapshot builder and manifest verification even for synthetic releases. */
public final class RowModelMirror {
  private RowModelMirror() {}

  /** Test-only namespace adapter. Production admission stays limited to the configured mirror. */
  public static OntopiaMirrorProvider synthetic(String turtle, String generation) {
    var model = ModelFactory.createDefaultModel();
    try {
      RDFParser.fromString(turtle.replace("urn:ns:rdf:", RDF.getURI()).replace("urn:ns:rdfs:", RDFS.getURI())
          .replace("urn:ns:owl:", OWL.NS).replace("urn:ns:xsd:", XSD.xstring.getNameSpace()).replace("urn:ns:skos:", SKOS.Concept.getNameSpace())
          .replace("urn:ns:dcterms:", DCTerms.identifier.getNameSpace())).lang(Lang.TURTLE).parse(model);
      var output = new java.io.ByteArrayOutputStream();
      RDFDataMgr.write(output, model, Lang.NTRIPLES);
      var definitions = new ArrayList<OntopiaSnapshot.Definition>();
      var kinds = Map.of(OWL.Class, OntopiaSnapshot.Kind.CLASS, OWL.ObjectProperty, OntopiaSnapshot.Kind.PROPERTY,
          OWL.DatatypeProperty, OntopiaSnapshot.Kind.PROPERTY, SKOS.Concept, OntopiaSnapshot.Kind.CONCEPT,
          SKOS.ConceptScheme, OntopiaSnapshot.Kind.VOCABULARY);
      kinds.forEach((type, kind) -> model.listSubjectsWithProperty(RDF.type, type).forEachRemaining(term -> {
        if (term.isURIResource()) definitions.add(new OntopiaSnapshot.Definition(term.getURI(), kind,
            Map.of(), Map.of(), null, "model.ttl", generation, output.toString(StandardCharsets.UTF_8), null));
      }));
      var manifest = new OntopiaSnapshot.Manifest(1, "", "", generation, Map.of(), Map.of(), Map.of(), true);
      var mirror = mock(OntopiaMirrorProvider.class);
      when(mirror.tableIndex()).thenReturn(new OntopiaIndex(new OntopiaSnapshot.Verified(manifest, generation, definitions)));
      when(mirror.catalogIdentity()).thenReturn(generation);
      when(mirror.tableRelease()).thenReturn(generation);
      when(mirror.admits(anyString())).thenReturn(true);
      return mirror;
    } finally {
      model.close();
    }
  }

  public static OntopiaMirrorProperties settings(Path directory) throws IOException {
    return new OntopiaMirrorProperties(true, directory, OntopiaMirrorProviderTest.manifestPin(directory),
        null, java.util.List.of(OntopiaSnapshot.ONTO, OntopiaSnapshot.CV), 10);
  }

  public static OntopiaMirrorProvider homonym(Path directory) throws IOException {
    return load(directory,"""
        @prefix : <https://w3id.org/italia/onto/Fixture/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        <https://w3id.org/italia/onto/Fixture> a owl:Ontology .
        :other a owl:Class .
        :value a owl:DatatypeProperty ; rdfs:label "latitudine"@it ; rdfs:domain :other .
        """);
  }

  public static OntopiaMirrorProvider load(Path directory, String turtle) throws IOException {
    return load(directory, Map.of("Ontologie/Fixture/v1.0/model.ttl", turtle));
  }

  public static OntopiaMirrorProvider load(Path directory, Map<String,String> turtle) throws IOException {
    var blobs = new HashMap<String,String>();
    var sources = new HashMap<String,byte[]>();
    turtle.forEach((path, value) -> {
      byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
      blobs.put(path, OntopiaSnapshotBuilder.gitBlob(bytes));
      sources.put(path, bytes);
    });
    var build = OntopiaSnapshotBuilder.build(blobs, sources::get, "a".repeat(40), "2026-12-12T00:00:00Z");
    OntopiaSnapshotBuilder.write(build, directory);
    return OntopiaMirrorProviderTest.provider(directory, OntopiaMirrorProviderTest.manifestPin(directory),
        OntopiaSnapshot.ONTO, OntopiaSnapshot.CV);
  }
}

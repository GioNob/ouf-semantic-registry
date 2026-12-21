package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.*;
import java.util.*;
import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class MirrorAdoptionTest {
  private final CandidateAdoptionService adoption = new CandidateAdoptionService(null, JSON, null, true);

  @Test void defaultModePreservesOrdinaryAdoptionEvenForTheMirror() {
    var legacy = new CandidateAdoptionService(null, JSON, null);
    var model = ModelFactory.createDefaultModel();
    var subject = model.createResource("urn:example:relation").addProperty(RDF.type, OWL.ObjectProperty)
        .addProperty(RDFS.domain, model.createResource()).addProperty(RDFS.range, model.createResource("urn:external:Other"));
    assertThatThrownBy(() -> legacy.referenceDefinition(subject, "RELATIONSHIP", OntopiaMirrorProvider.ID))
        .hasMessage("CANDIDATE_REFERENCE_UNRESOLVED");
    assertThat(legacy.referenceDefinition(subject, "PROPERTY", OntopiaMirrorProvider.ID).isEmpty()).isTrue();
  }

  private com.fasterxml.jackson.databind.JsonNode projection(Resource subject, String type) {
    return adoption.referenceDefinition(subject, type, OntopiaMirrorProvider.ID);
  }

  @Test void namedDomainsRemainSearchableBeforeTheClassIsCollected() {
    var model = ModelFactory.createDefaultModel();
    var subject = model.createResource("urn:example:p").addProperty(RDF.type, OWL.DatatypeProperty)
        .addProperty(RDFS.domain, model.createResource("urn:example:Class"))
        .addProperty(RDFS.range, XSD.integer);
    var definition = projection(subject, "PROPERTY");
    assertThat(definition.at("/domainRefs/0").asText()).isEqualTo("urn:example:Class");
    assertThat(definition.path("rangeRefs").isEmpty()).isTrue();
  }

  @Test void anonymousUnionIsNeverFlattenedAndExternalTargetsNeedNoLocalArtifact() {
    var model = ModelFactory.createDefaultModel();
    var union = model.createResource().addProperty(OWL.unionOf,
        model.createList(new RDFNode[]{model.createResource("urn:example:A"), model.createResource("urn:example:B")}));
    var subject = model.createResource("urn:example:relation").addProperty(RDF.type, OWL.ObjectProperty)
        .addProperty(RDFS.domain, union).addProperty(RDFS.range, model.createResource("urn:external:Other"));
    assertThatThrownBy(() -> adoption.referenceDefinition(subject, "RELATIONSHIP", "OTHER"))
        .hasMessage("CANDIDATE_REFERENCE_UNRESOLVED");
    for (String kind : List.of("RELATIONSHIP", "PROPERTY")) {
      var definition = projection(subject, kind);
      assertThat(definition.path("domainRefs").isEmpty()).isTrue();
      assertThat(definition.at("/rangeRefs/0").asText()).isEqualTo("urn:external:Other");
      assertThat(subject.getPropertyResourceValue(RDFS.domain)).isEqualTo(union);
    }
  }

  @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="mirror.dir", matches=".+")
  void verifiedMirror(@TempDir Path temp) throws Exception {
    var config = new OntopiaMirrorProperties(true, Path.of(System.getProperty("mirror.dir")),
        "33cf72b7f9f268c7f00a8022c949367d83d5d7b5a2f85da055ebf1bab59f8811", null,
        List.of("https://w3id.org/italia/onto/"), 10);
    var start = System.nanoTime();
    var provider = new OntopiaMirrorProvider(config);
    var first = UUID.randomUUID();
    var second = UUID.randomUUID();
    var data = JSON.createObjectNode().put("version", "v4").put("publicationSetId", first.toString());
    data.put("turtle", "").putArray("valueMaps");
    var catalog = Files.writeString(temp.resolve("catalog"), canonical(data));
    var pins = Files.writeString(temp.resolve("release"), JSON.createObjectNode().put("epoch", 4)
        .put("catalogHash", hash(data)).put("mirrorManifestSha256", config.manifestSha256()).toString());
    var source = mock(LiveCatalog.class);
    var attempts = mock(RowModelCatalogAttempts.class);
    var outbox = mock(RowModelOutbox.class);
    var worker = new RowModelCatalog(pins, catalog, config, outbox, provider, attempts, source);
    when(source.latest()).thenReturn(new LiveCatalog.Head(first, 1, null));
    var before = worker.poll();
    before.evaluator().table();
    when(outbox.currentRevision()).thenReturn(before.revision());
    when(source.latest()).thenReturn(new LiveCatalog.Head(second, 2, new LiveCatalog.Previous(4,4,
        hash(data), config.manifestSha256(), first, 1)));
    var warmed = System.nanoTime();
    var after = worker.poll();
    long elapsed = (System.nanoTime() - warmed)/1_000_000;
    System.out.printf("Mirror cold=%d ms, switch=%d ms%n", (warmed-start)/1_000_000, elapsed);
    assertThat(after.evaluator().table()).isSameAs(before.evaluator().table());
    assertThat(after.evaluator().second()).isSameAs(before.evaluator().second());
    assertThat(after.view().catalog().publicationSetId()).isEqualTo(second);

    var hash = java.security.MessageDigest.getInstance("SHA-256");
    var results = new TreeMap<String,Integer>();
    var missing = new TreeMap<String,Integer>();
    var failures = new TreeMap<String,Integer>();
    var distinct = new HashSet<String>();
    var links = new HashSet<String>();
    var candidates = MirrorTerms.all(provider).toList();
    for (var term : candidates) {
      String iri = term.canonicalUri();
      distinct.add(iri);
      if ("RELATIONSHIP".equals(term.artifactType())) links.add(iri);
      try {
        var rdf = new PublishedRdfSnapshot().verifiedModel(term.content(), term.mediaType(),
            HexFormat.of().formatHex(hash.digest(term.content())));
        try {
          var subject = rdf.getResource(iri);
          var definition = projection(subject, term.artifactType());
          var metadata = CandidateAdoptionService.metadata(subject, term.ontologyProvenance(),
              HexFormat.of().formatHex(hash.digest(term.ontologyProvenance())));
          if (metadata.publisher() == null) {
            missing.merge(term.artifactType(), 1, Integer::sum);
            continue;
          }
          var expected = new TreeSet<String>();
          subject.listProperties(RDFS.domain).forEachRemaining(s -> {
            if (s.getObject().isURIResource()) expected.add(s.getResource().getURI());
          });
          var actual = new TreeSet<String>();
          definition.path("domainRefs").forEach(v -> actual.add(v.asText()));
          if (!expected.equals(actual)) throw new IllegalStateException("DOMAIN_PROJECTION");
          results.merge(term.artifactType(), 1, Integer::sum);
        } finally { rdf.close(); }
      } catch (RuntimeException error) {
        failures.merge(Objects.toString(error.getMessage(), error.getClass().getSimpleName()), 1, Integer::sum);
      }
    }
    System.out.printf("Mirror unique=%d, object=%d, per projection passed=%s, no publisher=%s, failed=%s%n",
        distinct.size(), links.size(), results, missing, failures);
    System.out.printf("Distinct IRI: passed=%d, CANDIDATE_PUBLISHER_MISSING=%d%n",
        results.get("CLASS")+results.get("PROPERTY"), missing.get("CLASS")+missing.get("PROPERTY"));
    assertThat(distinct).hasSize(2193);
    assertThat(links).hasSize(835);
    assertThat(results).containsExactlyInAnyOrderEntriesOf(Map.of("CLASS",746,"PROPERTY",1306,"RELATIONSHIP",762));
    assertThat(missing).containsExactlyInAnyOrderEntriesOf(Map.of("CLASS",31,"PROPERTY",110,"RELATIONSHIP",73));
    assertThat(failures).isEmpty();
    assertThat(elapsed).isLessThan(1000);
  }
}

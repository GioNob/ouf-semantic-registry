package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.CandidateAdoptionOrderTest.Fault.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import org.apache.jena.vocabulary.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.jdbc.core.simple.JdbcClient;

class CandidateAdoptionOrderTest {
  private static JdbcClient.StatementSpec statement(JdbcClient db, String fragment) {
    var statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
    when(db.sql(contains(fragment))).thenReturn(statement);
    return statement;
  }

  private static void adopt(JdbcClient db) {
    new CandidateAdoptionService(db, JSON, null, false)
        .adopt(UUID.randomUUID(), UUID.randomUUID(), "scope", "actor");
  }

  @Test void missingPublisherPrecedesUnknownDomain(@TempDir Path temp) throws Exception {
    var mirror = RowModelMirror.load(temp.resolve("mirror"), """
        @prefix x: <https://w3id.org/italia/onto/PrismaFittizio/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        x: a owl:Ontology .
        x:Modulo a owl:Class ; rdfs:label "Modulo"@it ; rdfs:isDefinedBy x: .
        x:Ente a owl:Class ; rdfs:label "Ente"@it ; rdfs:isDefinedBy x: .
        x:gestitoDa a owl:ObjectProperty ; rdfs:label "Gestito da"@it ; rdfs:isDefinedBy x: ;
          rdfs:domain x:Modulo ; rdfs:range x:Ente .
        """);
    var relation = MirrorTerms.all(mirror).filter(term -> "RELATIONSHIP".equals(term.artifactType())
        && URI.equals(term.canonicalUri())).findFirst().orElseThrow();
    var hash = java.security.MessageDigest.getInstance("SHA-256");
    var db = mock(JdbcClient.class);
    references(db, Set.of(UNKNOWN_DOMAIN), new ArrayList<>());
    rows(db, "for update of c,j", List.of(Map.of("provider_id", OntopiaMirrorProvider.ID, "artifact_type", relation.artifactType(),
        "canonical_uri", relation.canonicalUri(), "media_type", relation.mediaType(),
        "content_bytes", relation.content(), "content_hash", HexFormat.of().formatHex(hash.digest(relation.content())),
        "ontology_rdf", relation.ontologyProvenance(),
        "ontology_sha256", HexFormat.of().formatHex(hash.digest(relation.ontologyProvenance())))));
    assertThatThrownBy(() -> adopt(db)).isInstanceOf(GovernanceService.Conflict.class)
        .hasMessage("CANDIDATE_PUBLISHER_MISSING");
    verify(db, never()).sql(contains("semantic_id=any(:refs)"));
  }

  // b5decbe order. Alternatives for one field and different artifact/lifecycle branches
  // cannot coexist. All remaining pairs must report the first failure.
  enum Fault {
    NOT_FOUND("SEMANTIC_CANDIDATE_NOT_FOUND"), EXPIRED("CANDIDATE_EXPIRED"),
    EMPTY("SEM_READ_RDF_SIZE_LIMIT"), HASH("SEM_READ_RDF_SNAPSHOT_MISMATCH"), INVALID_RDF("RDF_PARSE_FAILED"),
    ONTOLOGY_EMPTY("SEM_READ_RDF_SIZE_LIMIT"), ONTOLOGY_HASH("SEM_READ_RDF_SNAPSHOT_MISMATCH"),
    ONTOLOGY_RDF("RDF_PARSE_FAILED"),
    BAD_PUBLISHER("CANDIDATE_METADATA_UNRESOLVED"), TWO_PUBLISHERS("CANDIDATE_METADATA_AMBIGUOUS"),
    BAD_LICENSE("CANDIDATE_METADATA_UNRESOLVED"), TWO_LICENSES("CANDIDATE_METADATA_AMBIGUOUS"),
    NO_PUBLISHER("CANDIDATE_PUBLISHER_MISSING"),
    NO_DOMAIN("CANDIDATE_REFERENCE_UNRESOLVED"), UNKNOWN_DOMAIN("CANDIDATE_REFERENCE_UNRESOLVED"),
    NO_RANGE("CANDIDATE_REFERENCE_UNRESOLVED"), UNKNOWN_RANGE("CANDIDATE_REFERENCE_UNRESOLVED"),
    NO_SCHEME("CANDIDATE_REFERENCE_UNRESOLVED"), UNKNOWN_SCHEME("CANDIDATE_REFERENCE_UNRESOLVED"),
    TWO_SCHEMES("CANDIDATE_VOCABULARY_UNRESOLVED"),
    IDENTITY("SEMANTIC_IDENTITY_MISMATCH"), WRITE_EXPIRED("CANDIDATE_EXPIRED"),
    NO_REVISION("SEMANTIC_IDENTITY_MISMATCH"),
    MANY_REVISIONS("ADOPTION_RECONCILIATION_REQUIRED"), NO_PUBLICATION("PUBLICATION_RECONCILIATION_REQUIRED"),
    WRONG_SUBJECT("SEMANTIC_CANDIDATE_NOT_FOUND"), NO_CHALLENGE("REVIEW_RECONCILIATION_REQUIRED"),
    UNAVAILABLE("SEMANTIC_REVISION_UNAVAILABLE"), PROVENANCE("ADOPTION_PROVENANCE_INVALID"),
    LEGACY_PUBLISHER("CANDIDATE_PUBLISHER_MISSING"), BIND_EXPIRED("CANDIDATE_EXPIRED");

    final String code;
    Fault(String code) { this.code = code; }

    Class<? extends RuntimeException> exception() {
      return switch (this) {
        case NOT_FOUND, WRONG_SUBJECT -> NoSuchElementException.class;
        case EMPTY, ONTOLOGY_EMPTY -> IllegalArgumentException.class;
        case HASH, ONTOLOGY_HASH, PROVENANCE -> IllegalStateException.class;
        case INVALID_RDF, ONTOLOGY_RDF -> it.comune.trieste.ouf.semantic.domain.SafeRdfParser.UnsafeRdf.class;
        default -> GovernanceService.Conflict.class;
      };
    }
  }

  static Stream<Arguments> failures() {
    var incompatible = List.of(
        Set.of(EMPTY, INVALID_RDF), Set.of(ONTOLOGY_EMPTY, ONTOLOGY_RDF),
        Set.of(BAD_PUBLISHER, TWO_PUBLISHERS, NO_PUBLISHER), Set.of(BAD_LICENSE, TWO_LICENSES),
        Set.of(NO_DOMAIN, UNKNOWN_DOMAIN), Set.of(NO_RANGE, UNKNOWN_RANGE),
        Set.of(NO_SCHEME, UNKNOWN_SCHEME, TWO_SCHEMES), Set.of(IDENTITY, WRITE_EXPIRED),
        Set.of(NO_REVISION, MANY_REVISIONS),
        Set.of(NO_PUBLICATION, WRONG_SUBJECT, UNAVAILABLE), Set.of(NO_PUBLICATION, NO_CHALLENGE, UNAVAILABLE));
    var cases = Stream.<Arguments>builder();
    for (var first : Fault.values()) {
      cases.add(Arguments.of(first, null));
      for (var second : Fault.values()) {
        if (first.ordinal() >= second.ordinal()) continue;
        if (EnumSet.range(NO_DOMAIN, UNKNOWN_RANGE).contains(first)
            && EnumSet.range(NO_SCHEME, TWO_SCHEMES).contains(second)) continue;
        if (incompatible.stream().noneMatch(group -> group.contains(first) && group.contains(second)))
          cases.add(Arguments.of(first, second));
      }
    }
    return cases.build();
  }

  private static final String NS = "https://w3id.org/italia/onto/PrismaFittizio/";
  private static final String URI = NS+"gestitoDa";

  private static Map<String,Object> candidate(Set<Fault> faults) {
    boolean concept = !Collections.disjoint(faults, EnumSet.range(NO_SCHEME, TWO_SCHEMES));
    String subject = "<"+URI+"> ";
    String rdf = subject+"<"+RDFS.isDefinedBy+"> <"+NS+"> .\n";
    if (concept) {
      if (!faults.contains(NO_SCHEME)) rdf += subject+"<"+SKOS.inScheme+"> <"+NS+"Schema> .\n";
      if (faults.contains(TWO_SCHEMES)) rdf += subject+"<"+SKOS.inScheme+"> <"+NS+"Altro> .\n";
    } else {
      if (!faults.contains(NO_DOMAIN)) rdf += subject+"<"+RDFS.domain+"> <"+NS+"Modulo> .\n";
      if (!faults.contains(NO_RANGE)) rdf += subject+"<"+RDFS.range+"> <"+NS+"Ente> .\n";
    }
    String ontology = "<"+NS+"> <"+RDF.type+"> <"+OWL.Ontology+"> .\n";
    if (!faults.contains(NO_PUBLISHER)) {
      ontology += field("publisher", faults.contains(BAD_PUBLISHER) ? "" : "Comune");
      if (faults.contains(TWO_PUBLISHERS)) ontology += field("publisher", "Regione");
    }
    if (faults.contains(BAD_LICENSE)) ontology += field("license", "");
    if (faults.contains(TWO_LICENSES)) ontology += field("license", "A")+field("license", "B");
    if (faults.contains(EMPTY)) rdf = "";
    if (faults.contains(INVALID_RDF)) rdf = "invalid";
    if (faults.contains(ONTOLOGY_EMPTY)) ontology = "";
    if (faults.contains(ONTOLOGY_RDF)) ontology = "invalid";
    return Map.of("canonical_uri", URI, "artifact_type", concept ? "CONCEPT" : "RELATIONSHIP",
        "provider_id", OntopiaMirrorProvider.ID, "expired", faults.contains(EXPIRED),
        "media_type", "application/n-triples", "content_bytes", rdf.getBytes(UTF_8),
        "content_hash", faults.contains(HASH) ? "0".repeat(64) : SemanticReadService.definitionSha256(rdf),
        "ontology_rdf", ontology.getBytes(UTF_8),
        "ontology_sha256", faults.contains(ONTOLOGY_HASH) ? "0".repeat(64) : SemanticReadService.definitionSha256(ontology));
  }

  private static String field(String key, String value) {
    return "<"+NS+"> <http://purl.org/dc/terms/"+key+"> \""+value+"\" .\n";
  }

  private static void rows(JdbcClient db, String fragment, List<Map<String,Object>> values) {
    var result = mock(JdbcClient.ResultQuerySpec.class);
    when(statement(db, fragment).query()).thenReturn(result);
    when(result.listOfRows()).thenReturn(values);
  }

  private static void references(JdbcClient db, Set<Fault> faults, List<String> lookups) {
    var count = mock(JdbcClient.MappedQuerySpec.class);
    var query = statement(db, "semantic_id=any(:refs)");
    doReturn(count).when(query).query(Long.class);
    when(query.param(eq("refs"), any(String[].class))).thenAnswer(call -> {
      String[] refs = call.getArgument(1);
      lookups.addAll(List.of(refs));
      long known = Arrays.stream(refs).filter(ref -> switch (ref) {
        case NS+"Modulo" -> !faults.contains(UNKNOWN_DOMAIN);
        case NS+"Ente" -> !faults.contains(UNKNOWN_RANGE);
        case NS+"Schema" -> !faults.contains(UNKNOWN_SCHEME);
        default -> true;
      }).count();
      when(count.single()).thenReturn(known);
      return query;
    });
  }

  private static void persistence(JdbcClient db, Set<Fault> faults) {
    var write = mock(JdbcClient.MappedQuerySpec.class);
    var insert = statement(db, "adopt_or_find_candidate");
    doReturn(write).when(insert).query(UUID.class);
    if (faults.contains(IDENTITY) || faults.contains(WRITE_EXPIRED)) {
      var cause = faults.contains(IDENTITY) ? new java.sql.SQLException("identity", "P1503")
          : new java.sql.SQLException("CANDIDATE_EXPIRED", "23514");
      when(write.single()).thenThrow(new org.springframework.dao.DataIntegrityViolationException(
          "adoption", cause));
    } else when(write.single()).thenReturn(UUID.randomUUID());
    String status = faults.contains(NO_PUBLICATION) ? "ACTIVE" : faults.contains(UNAVAILABLE) ? "RETIRED"
        : faults.contains(NO_CHALLENGE) ? "UNDER_REVIEW" : "DRAFT";
    var revision = new HashMap<String,Object>();
    revision.put("revision_id", UUID.randomUUID());
    revision.put("lifecycle_status", status);
    revision.put("same_subject", !faults.contains(WRONG_SUBJECT));
    revision.put("semantic_id", URI);
    var source = JSON.createObjectNode().put("canonicalUri", URI);
    if (faults.contains(LEGACY_PUBLISHER)) {
      var legacy = candidate(Set.of(NO_PUBLISHER));
      revision.put("legacy_bytes", legacy.get("content_bytes"));
      revision.put("media_type", legacy.get("media_type"));
      source.put("rdfSha256", (String)legacy.get("content_hash"));
    }
    revision.put("provenance", faults.contains(PROVENANCE) ? "invalid" : source.toString());
    var audit = statement(db,"select (detail_json->>'revisionId')::uuid");
    var inserted = mock(JdbcClient.MappedQuerySpec.class);
    doReturn(inserted).when(audit).query(UUID.class);
    when(inserted.optional()).thenReturn(Optional.empty());
    rows(db, "select a.semantic_id,r.revision_id", faults.contains(NO_REVISION) ? List.of()
        : faults.contains(MANY_REVISIONS) ? List.of(revision, revision) : List.of(revision));
    var publications = mock(JdbcClient.MappedQuerySpec.class);
    var publication = statement(db, "select m.publication_set_id");
    doReturn(publications).when(publication).query(UUID.class);
    when(publications.list()).thenReturn(List.of());
    rows(db, "select challenge_id", List.of());
    when(statement(db, "update ouf_sem.discovery_candidate set").update()).thenReturn(faults.contains(BIND_EXPIRED) ? 0 : 1);
  }

  @ParameterizedTest(name = "{0} before {1}")
  @MethodSource("failures")
  void ordinaryAdoption(Fault first, Fault second) {
    var faults = EnumSet.of(first);
    if (second != null) faults.add(second);
    var db = mock(JdbcClient.class);
    rows(db, "for update of c,j", faults.contains(NOT_FOUND) ? List.of() : List.of(candidate(faults)));
    var lookups = new ArrayList<String>();
    references(db, faults, lookups);
    persistence(db, faults);
    assertThatThrownBy(() -> adopt(db)).isExactlyInstanceOf(first.exception()).hasMessage(first.code);
    // Domain and range share a code. Verify which reference actually failed first.
    if (first.ordinal() < NO_DOMAIN.ordinal()) assertThat(lookups).isEmpty();
    switch (first) {
      case NO_DOMAIN, NO_SCHEME -> assertThat(lookups).isEmpty();
      case UNKNOWN_DOMAIN, NO_RANGE -> assertThat(lookups).containsExactly(NS+"Modulo");
      case UNKNOWN_RANGE -> assertThat(lookups).containsExactly(NS+"Modulo", NS+"Ente");
      case UNKNOWN_SCHEME -> assertThat(lookups).containsExactly(NS+"Schema");
      default -> { }
    }
    if (first.ordinal() < IDENTITY.ordinal()) verify(db, never()).sql(contains("adopt_or_find_candidate"));
    if (first == IDENTITY || first == WRITE_EXPIRED) verify(db, never()).sql(contains("select a.semantic_id,r.revision_id"));
    if (first != BIND_EXPIRED) verify(db, never()).sql(contains("update ouf_sem.discovery_candidate set"));
  }

  @ParameterizedTest
  @EnumSource(value = Fault.class, names = {"EXPIRED", "HASH", "NO_PUBLISHER", "UNKNOWN_DOMAIN"})
  void alreadyAdoptedChecksTheBoundRevisionFirst(Fault fault) {
    var db = mock(JdbcClient.class);
    var bound = new HashMap<>(candidate(Set.of(fault)));
    bound.put("adopted_artifact_id", UUID.randomUUID());
    rows(db, "for update of c,j", List.of(bound));
    rows(db, "select a.semantic_id,r.revision_id", List.of());
    assertThatThrownBy(() -> adopt(db)).isExactlyInstanceOf(GovernanceService.Conflict.class)
        .hasMessage("SEMANTIC_IDENTITY_MISMATCH");
    verify(db, never()).sql(contains("adopt_or_find_candidate"));
  }
}

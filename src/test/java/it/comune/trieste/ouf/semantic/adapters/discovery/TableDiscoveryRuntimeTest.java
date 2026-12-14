package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.application.DiscoveryFixtures;

import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation;
import it.comune.trieste.ouf.semantic.application.*;
import it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService.AuthorityGeneration;
import it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Query;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest(properties = {"ouf.semantic.review-batch.enabled=true", "ouf.semantic.discovery-worker.enabled=false",
    "ouf.semantic.providers.schema-gov.enabled=false", "ouf.authorization.ths.public-origin=https://ths.example.test"})
@Import(TableDiscoveryRuntimeTest.Fixture.class)
class TableDiscoveryRuntimeTest extends it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext {
  private static final String CLV = OntopiaSnapshot.ONTO + "CLV/dt6-" + UUID.randomUUID() + "/";
  private static final String SCHOOL = OntopiaSnapshot.ONTO + "School/";
  private static final String ROW_CLASS = SCHOOL + "Sede";
  private static final String CROSS_SCOPE = "SEM_ASSESS_RECEIPT_NOT_FOUND";
  private static final String STALE = "SEM_ASSESS_BINDING_STALE";
  private static final String CATALOG = "b".repeat(64);
  private static final AuthorityGeneration AUTHORITY = new AuthorityGeneration("fixture", 1, "d".repeat(64));
  private static final PrincipalContext ACTOR = human("tenant-a");
  private static final Profile PROFILE = new Profile("school-profile", 1, "table:0", "a".repeat(64), "c".repeat(64));
  private static final CurrentContext CURRENT = new CurrentContext(PROFILE.profileDigest(), CATALOG, ROW_CLASS);

  @Autowired it.comune.trieste.ouf.semantic.application.DiscoveryService frameService;
  @Autowired JdbcClient db;
  @Autowired ObjectMapper json;
  @Autowired OntopiaMirrorProvider mirror;
  @Autowired TableOntology ontology;
  @Autowired RdfInterchangeCodec rdf;
  @Autowired InterchangeService interchange;
  @Autowired DiscoveryAssessmentService assessments;
  @Autowired ProposalCommandService commands;
  @Autowired GovernanceService governance;

  @Test void bindsTwoTargetsToOneDiscoveryAndReusesThePublishedRevision() throws Exception {
    String analysis = UUID.randomUUID().toString();
    var candidate = seed("sistema coordinate", "coordinateSystem");
    var path = List.of(CLV + "hasGeometry", CLV + "coordinateSystem");
    var to13 = assess(analysis, candidate, 13, path, DataType.STRING);
    var to29 = assess(analysis, candidate, 29, path, DataType.STRING);
    assertThat(to13.verdict()).isEqualTo(Verdict.FIT);
    assertThat(to29.verdict()).isEqualTo(Verdict.FIT);
    assertThat(to13.assessRef()).isNotEqualTo(to29.assessRef());
    assertThat(to13.bindingHash()).isNotEqualTo(to29.bindingHash());
    assertThat(to13.evidence()).anySatisfy(e -> assertThat(e.details().toString()).contains("hasGeometry"));
    var wrongPath = assess(analysis, candidate, 29, List.of(CLV + "hasGeometry", CLV + "hasCoordinateAssignmentMethodType"),
        DataType.STRING);
    assertThat(wrongPath.verdict()).isEqualTo(Verdict.INCOMPATIBLE);
    assertThatThrownBy(() -> adopt(analysis, wrongPath, key())).hasMessage("SEM_ASSESS_FIT_REQUIRED");
    assertThat(assess(analysis,candidate,13,path,DataType.DECIMAL).reasonCodes()).contains("RANGE_TYPE_INCOMPATIBLE");

    String adoptionKey = key();
    Map<String,Object> adopted;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      var first = pool.submit(() -> { start.await(); return adopt(analysis, to13, adoptionKey); });
      var second = pool.submit(() -> { start.await(); return adopt(analysis, to13, adoptionKey); });
      start.countDown();
      adopted = first.get(20, TimeUnit.SECONDS);
      assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(adopted);
    }
    assertThat(adopted).containsEntry("status", "DRAFT").containsEntry("origin", "DISCOVERY")
        .containsEntry("targetOrdinal", 13).containsEntry("bindingHash", to13.bindingHash());
    assertThat(adopted).doesNotContainKey("publicationSetId");
    assertThatThrownBy(() -> adopt(analysis, to29, adoptionKey)).hasMessage("IDEMPOTENCY_KEY_REUSE");
    var secondTarget = adopt(analysis, to29, key());
    assertThat(secondTarget).containsEntry("targetOrdinal", 29).containsEntry("assessRef", to29.assessRef().toString())
        .containsEntry("revisionId", adopted.get("revisionId"));

    UUID revision = UUID.fromString(adopted.get("revisionId").toString());
    UUID validation = validateDraft(revision);
    assertThatThrownBy(() -> assess(analysis, new CandidateRef(null, null, revision), 13, path, DataType.STRING))
        .hasMessage("SEM_ASSESS_PUBLISHED_TERM_NOT_FOUND");
    UUID published = publish(revision, validation, analysis);
    String catalogHash = catalogLeaf(revision, published);
    var catalogRequest = request(analysis, new CandidateRef(null, null, revision), 29, path);
    var catalog = assessments.assess(ACTOR, AUTHORITY, () -> AUTHORITY, catalogRequest,
        context(29, DataType.STRING, catalogHash, new CatalogMembership(1, List.of())));
    assertThat(catalog.verdict()).isEqualTo(Verdict.FIT);
    var reused = commands.adoptAssessed(ACTOR, key(), analysis, catalog.assessRef(),
        new CurrentContext(PROFILE.profileDigest(), catalogHash, ROW_CLASS), AUTHORITY, () -> AUTHORITY);
    assertThat(reused).containsEntry("requestId", null).containsEntry("candidateId", null)
        .containsEntry("status", "ACTIVE").containsEntry("origin", "PUBLISHED").containsEntry("semanticVersion", "1.0.0")
        .containsEntry("revisionId", revision.toString())
        .containsEntry("publicationSetId", published.toString());
    String activeKey = key();
    var activeAdoption = adopt(analysis, to29, activeKey);
    assertThat(activeAdoption).containsEntry("origin", "PUBLISHED");
    assertThat(adopt(analysis, to29, activeKey)).isEqualTo(activeAdoption);
    assertThat(adopt(analysis, to13, adoptionKey)).isEqualTo(adopted);
    assertThat(db.sql("select count(*) from ouf_sem.artifact_revision where artifact_id=:artifact")
        .param("artifact", UUID.fromString(adopted.get("artifactId").toString())).query(Long.class).single()).isOne();
    governance.lifecycle(revision, "DEPRECATED", ACTOR.subjectId(), "HUMAN", "fixture", analysis);
    assertThatThrownBy(() -> adopt(analysis, to29, activeKey)).hasMessage(STALE);
    assertThat(commands.receipt(ACTOR.tenantId(), ACTOR.subjectId(), activeKey)).containsEntry("result", activeAdoption);
  }

  @Test void activeTermOutsideCatalogCannotReceiveAnAssessment() {
    String analysis = key();
    var member = importProperty();
    var outsider = importProperty();
    UUID publication = publish(member.revision(), analysis);
    publish(outsider.revision(), analysis);
    var membership = new CatalogMembership(1, List.of());
    var context = context(13, DataType.STRING, catalogLeaf(member.revision(), publication), membership);
    var request = request(analysis, new CandidateRef(null, null, outsider.revision()), 13, List.of(outsider.iri()));
    assertThatThrownBy(() -> assessments.assess(ACTOR, AUTHORITY, () -> AUTHORITY, request, context))
        .hasMessage("SEM_ASSESS_PUBLISHED_TERM_NOT_FOUND");
    assertThat(db.sql("select count(*) from ouf_sem.discovery_assessment where analysis_id=:id")
        .param("id", analysis).query(Long.class).single()).isZero();
  }

  @Test void importedPropertyUsesItsImmutableRdfDomainAndRange() {
    String analysis = key();
    var term = importProperty();
    var request = request(analysis, new CandidateRef(null, null, term.revision()), 13, List.of(term.iri()));
    UUID publication = publish(term.revision(), analysis);
    String leaf = catalogLeaf(term.revision(), publication);
    String sibling = "f".repeat(64);
    byte[] branch = HexFormat.of().parseHex("01" + leaf + sibling);
    var context = context(13, DataType.STRING, OntopiaSnapshot.sha256(branch), new CatalogMembership(1, List.of(sibling)));
    var receipt = assessments.assess(ACTOR, AUTHORITY, () -> AUTHORITY, request, context);
    assertThat(receipt.verdict()).isEqualTo(Verdict.FIT);
    assertThat(receipt.evidence()).extracting(Evidence::code).contains("ASSERTED_DOMAIN", "ASSERTED_RANGE");
    assertThat(receipt.gaps()).isEmpty();
  }

  @Test void deniesCrossScopeChangedContextAuthorityAndExpiryBeforeEffects() {
    String analysis = UUID.randomUUID().toString();
    var candidate = seed("sistema coordinate", "coordinateSystem");
    var path = List.of(CLV + "hasGeometry", CLV + "coordinateSystem");
    var request = request(analysis, candidate, 13, path);
    var context = context(13, DataType.STRING);
    var other = human("tenant-b");
    assertThatThrownBy(() -> assessments.assess(other, AUTHORITY, () -> AUTHORITY, request, context))
        .hasMessage("SEMANTIC_CANDIDATE_NOT_FOUND");
    var receipt = assessments.assess(ACTOR, AUTHORITY, () -> AUTHORITY, request, context);
    assertThatThrownBy(() -> commands.adoptAssessed(other, key(), analysis, receipt.assessRef(), CURRENT, AUTHORITY, () -> AUTHORITY))
        .hasMessage(CROSS_SCOPE);
    assertThatThrownBy(() -> adopt("different-analysis", receipt, key())).hasMessage(CROSS_SCOPE);
    for (var drift : List.of(new CurrentContext("e".repeat(64), CATALOG, ROW_CLASS),
        new CurrentContext(PROFILE.profileDigest(), "e".repeat(64), ROW_CLASS),
        new CurrentContext(PROFILE.profileDigest(), CATALOG, SCHOOL + "IstituzioneScolastica"))) {
      assertThatThrownBy(() -> commands.adoptAssessed(ACTOR, key(), analysis, receipt.assessRef(), drift, AUTHORITY, () -> AUTHORITY))
          .hasMessage(STALE);
    }
    var next = new AuthorityGeneration("fixture", 2, "f".repeat(64));
    assertThatThrownBy(() -> commands.adoptAssessed(ACTOR, key(), analysis, receipt.assessRef(), CURRENT, next, () -> next))
        .hasMessage(STALE);
    assertThatThrownBy(() -> commands.adoptAssessed(ACTOR, key(), analysis, receipt.assessRef(), CURRENT, AUTHORITY, () -> next))
        .hasMessage(STALE);
    db.sql("update ouf_sem.discovery_assessment set expires_at=clock_timestamp() where assess_ref=:ref")
        .param("ref", receipt.assessRef()).update();
    assertThatThrownBy(() -> adopt(analysis, receipt, key())).hasMessage(STALE);
    assertThat(db.sql("select count(*) from ouf_sem.discovery_candidate where candidate_id=:candidate and adopted_at is not null")
        .param("candidate", candidate.candidateId()).query(Long.class).single()).isZero();
    assertThat(db.sql("select count(*) from ouf_sem.proposal_command_receipt where result_json->>'assessRef'=:ref")
        .param("ref", receipt.assessRef().toString()).query(Long.class).single()).isZero();
  }

  @Test void missingDomainAndDisabledFlagCannotAuthorizeAnAdoption() {
    String analysis = UUID.randomUUID().toString();
    var candidate = seed("provincia", "acronym");
    var path = List.of(CLV + "acronym");
    var receipt = assess(analysis, candidate, 8, path, DataType.STRING);
    assertThat(receipt.verdict()).isEqualTo(Verdict.INSUFFICIENT_EVIDENCE);
    assertThat(receipt.gaps()).contains("DOMAIN_EVIDENCE_MISSING");
    assertThat(receipt.evidence()).noneMatch(e -> e.code().equals("ASSERTED_DOMAIN"));
    assertThatThrownBy(() -> adopt(analysis, receipt, key())).hasMessage("SEM_ASSESS_FIT_REQUIRED");
    var disabled = new DiscoveryAssessmentService(db, json,
        new ReviewBatchProperties(false, 10, java.time.Duration.ofHours(1), 1024), ontology, rdf);
    assertThatThrownBy(disabled::requireEnabled).hasMessage("SEM_REVIEW_BATCH_DISABLED");
    assertThatThrownBy(() -> disabled.assess(ACTOR, AUTHORITY, () -> AUTHORITY, request(analysis,candidate,8,path),
        context(8,DataType.STRING))).hasMessage("SEM_REVIEW_BATCH_DISABLED");
    assertThatThrownBy(() -> disabled.rowClasses(null)).hasMessage("SEM_REVIEW_BATCH_DISABLED");
  }

  private Assessment assess(String analysis, CandidateRef candidate, int ordinal, List<String> path, DataType type) {
    return assessments.assess(ACTOR, AUTHORITY, () -> AUTHORITY, request(analysis, candidate, ordinal, path),
        context(ordinal, type));
  }

  private static AssessRequest request(String analysis, CandidateRef candidate, int ordinal, List<String> path) {
    return new AssessRequest(analysis, 3L, candidate,
        new Target(ordinal, "school", path, new Transform("IDENTITY", 1, new ObjectMapper().createObjectNode())));
  }

  private static AssessContext context(int ordinal, DataType type) {
    return context(ordinal, type, CATALOG, null);
  }

  private static AssessContext context(int ordinal, DataType type, String catalogHash, CatalogMembership membership) {
    return new AssessContext(PROFILE, catalogHash, ROW_CLASS, String.format(Locale.ROOT, "%064x", ordinal),
        new TargetProfile(ordinal, "school", type, 2L, 0L, null), "2".repeat(64), membership);
  }

  private static String catalogLeaf(UUID revision, UUID publication) {
    return OntopiaSnapshot.sha256(("\0" + revision + publication).getBytes(StandardCharsets.US_ASCII));
  }

  private UUID validateDraft(UUID revision) {
    var validation = commands.validate(ACTOR.tenantId(), ACTOR.subjectId(), key(), revision, 0);
    assertThat(validation).containsEntry("status", "PASS");
    return UUID.fromString(validation.get("validation_run_id").toString());
  }

  private UUID publish(UUID revision, String analysis) {
    return publish(revision, validateDraft(revision), analysis);
  }

  private UUID publish(UUID revision, UUID validation, String analysis) {
    var review = commands.review(ACTOR.tenantId(), ACTOR.subjectId(), "HUMAN", key(), revision, 0,
        validation, analysis);
    var decision = governance.decide(UUID.fromString(review.get("challengeId").toString()), "APPROVED",
        ACTOR.subjectId(), "HUMAN", "fixture", analysis);
    return (UUID) governance.publish(revision, (UUID) decision.get("decisionId"), key(),
        (String) review.get("targetContentHash"), ACTOR.subjectId(), "HUMAN", analysis).get("publicationSetId");
  }

  private record ImportedProperty(UUID revision, String iri) {}

  private ImportedProperty importProperty() {
    String namespace = "https://example.test/imported/";
    String local = "property-" + key();
    String iri = namespace + local;
    byte[] turtle = """
        <%s> a <http://www.w3.org/2002/07/owl#DatatypeProperty> ;
          <http://www.w3.org/2000/01/rdf-schema#domain> <%s> ;
          <http://www.w3.org/2000/01/rdf-schema#range> <http://www.w3.org/2001/XMLSchema#string> .
        """.formatted(iri, ROW_CLASS).getBytes(StandardCharsets.UTF_8);
    var draft = interchange.importDraft(iri, "PROPERTY", namespace, local, "owner", "authority", "1.0.0",
        "text/turtle", turtle, ACTOR.subjectId());
    return new ImportedProperty((UUID) draft.get("revisionId"), iri);
  }

  private Map<String,Object> adopt(String analysis, Assessment receipt, String key) {
    return commands.adoptAssessed(ACTOR, key, analysis, receipt.assessRef(), CURRENT, AUTHORITY, () -> AUTHORITY);
  }

  private CandidateRef seed(String search, String localName) {
    UUID request = UUID.randomUUID(), candidate = UUID.randomUUID();
    var term = mirror.search(new Query("PROPERTY", search, List.of("it"))).stream()
        .filter(result -> result.canonicalUri().equals(CLV + localName)).findFirst().orElseThrow();
    DiscoveryFixtures.completed(db,frameService,request,"PROPERTY","source ordinal 26: " + search,SemanticDiscoveryDelegation.jobSubject(ACTOR,json));
    db.sql("""
        insert into ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,canonical_uri,source_location,
          artifact_type,provider_trust,score,normalized_payload,content_hash,media_type,content_bytes,ontology_rdf,ontology_sha256,expires_at)
        values(:candidate,:request,:provider,:iri,:source,'PROPERTY','HIGH',1,'{}',:hash,:media,:bytes,:ontology,:companion,
          clock_timestamp()+interval '1 hour')
        """).param("candidate", candidate).param("request", request).param("provider", mirror.providerId())
        .param("iri", term.canonicalUri()).param("source", term.sourceLocation()).param("hash", OntopiaSnapshot.sha256(term.content()))
        .param("media", term.mediaType()).param("bytes", term.content()).param("ontology", term.ontologyProvenance())
        .param("companion", OntopiaSnapshot.sha256(term.ontologyProvenance())).update();
    return new CandidateRef(request, candidate, null);
  }

  private static PrincipalContext human(String tenant) {
    return new PrincipalContext("table-mapper", tenant, PrincipalContext.ActorType.HUMAN, "gateway", "1",
        "issuer", "audience", Set.of("ouf.semantic.discovery"));
  }

  private static String key() { return UUID.randomUUID().toString(); }

  @TestConfiguration
  static class Fixture {
    @Bean @Primary OntopiaMirrorProvider tableMirror() throws Exception {
      try (var in = Objects.requireNonNull(getClass().getResourceAsStream("/discovery/ontopia/schools-index-v1.ttl"))) {
        String metadata = "\nclv:coordinateSystem <http://purl.org/dc/terms/publisher> <https://example.test/ontology-owner> .\n";
        byte[] turtle = (new String(in.readAllBytes(), StandardCharsets.UTF_8)
            .replace(OntopiaSnapshot.ONTO + "CLV/", CLV) + metadata).getBytes(StandardCharsets.UTF_8);
        var temp = Files.createTempDirectory("d129-ontopia");
        var dir = temp.resolve("release");
        try {
          var build = OntopiaSnapshotBuilder.build(Map.of("Ontologie/School/v1.0.0/schools.ttl", OntopiaSnapshotBuilder.gitBlob(turtle)),
              ignored -> turtle, "c".repeat(40), "2026-12-08T00:00:00Z");
          OntopiaSnapshotBuilder.write(build, dir);
          return OntopiaMirrorProviderTest.provider(dir, OntopiaMirrorProviderTest.manifestPin(dir), OntopiaSnapshot.ONTO);
        } finally {
          Files.deleteIfExists(dir.resolve(OntopiaSnapshot.ARTIFACT));
          Files.deleteIfExists(dir.resolve(OntopiaSnapshot.MANIFEST));
          Files.deleteIfExists(dir);
          Files.deleteIfExists(temp);
        }
      }
    }
  }
}

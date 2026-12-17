package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionProxyFactoryBean;

@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.schema-gov.enabled=false",
    "ouf.semantic.review-batch.enabled=true"})
@Transactional
class TermGovernanceRuntimeTest extends IsolatedDiscoveryContext {
  private static final String NS = "https://w3id.org/italia/onto/CLV/";
  private static final String TENANT = "tenant-a", ACTOR = "mapper", CORRELATION = "term-governance";
  private static final PrincipalContext HUMAN = new PrincipalContext(ACTOR, TENANT, PrincipalContext.ActorType.HUMAN,
      "gateway", "1", "issuer", "audience", Set.of("ouf.semantic.discovery"));
  private static final String TURTLE = """
      @prefix : <https://w3id.org/italia/onto/CLV/> .
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      @prefix dct: <http://purl.org/dc/terms/> .
      <https://w3id.org/italia/onto/CLV> a owl:Ontology ; dct:publisher <urn:fixture:publisher> ;
          rdfs:label "Altro"@it .
      :Address a owl:Class ; rdfs:label "Accesso Esterno"@it, "Indirizzo"@it, "Address"@en .
      :Unlabelled a owl:Class ; rdfs:label "English"@en, "Italiana regionale"@it-IT .
      :hasAddress a owl:ObjectProperty ; rdfs:label "Ha indirizzo"@it .
      :Historic a owl:Class .
      :Place a owl:Class ; rdfs:label "Punto di interesse"@it ;
          dct:description "Luogo destinato alla rivendita di giornali e periodici."@it .
      """;
  @TempDir static Path temp;
  @Autowired OntopiaMirrorProvider mirror;
  @Autowired CandidateAdoptionService adoption;
  @Autowired ProposalCommandService commands;
  @Autowired PlatformTransactionManager transactions;
  @Autowired GovernanceService governance;
  @Autowired ReviewBatchGovernance batches;
  @Autowired ProposalObservation observation;
  @Autowired SemanticReadService reads;
  @Autowired InterchangeService interchange;
  @Autowired JdbcClient db;
  @Autowired ObjectMapper json;

  @DynamicPropertySource static void mirror(DynamicPropertyRegistry properties) throws Exception {
    var dir = temp.resolve("mirror");
    RowModelMirror.load(dir, Map.of("Ontologie/CLV/latest/CLV.ttl", TURTLE,
        "Ontologie/CLV/v0.6/CLV.ttl", """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            <https://w3id.org/italia/onto/CLV> a owl:Ontology .
            <https://w3id.org/italia/onto/CLV/Historic> a owl:Class ; rdfs:label "Archivio"@it .
            """));
    properties.add("ouf.semantic.providers.ontopia-mirror.enabled", () -> true);
    properties.add("ouf.semantic.providers.ontopia-mirror.snapshot-directory", () -> dir.toString());
    properties.add("ouf.semantic.providers.ontopia-mirror.manifest-sha256", RowModelMirror.settings(dir)::manifestSha256);
  }

  @Test void adoptionUsesTheSubjectLabelInsteadOfCachedDiscoveryLabels() {
    var term = new TableOntology(mirror).csvCandidate(NS + "Address", "CLASS");
    assertThat(term.labels()).containsEntry("it", "Indirizzo");
    var stale = new Candidate(term.canonicalUri(), term.sourceLocation(), term.artifactType(), term.trust(),
        term.score(), term.reasons(), term.gaps(), term.content(), term.mediaType(), term.ontologyProvenance(),
        Map.of("it", "Accesso Esterno", "en", "Address"));
    var revision = adopt(stale);
    assertThat(db.sql("select label_json->>'it' from ouf_sem.artifact_revision where revision_id=?")
        .param(revision).query(String.class).single()).isEqualTo("Indirizzo");
    assertThat(validate(revision)).containsEntry("status", "PASS");
  }

  @Test void italianLabelIsMandatoryForAdoptedAndNativeTerms() {
    var revision = adopt(new TableOntology(mirror).csvCandidate(NS + "Unlabelled", "CLASS"));
    assertFailure(validate(revision), "SEMANTIC_ITALIAN_LABEL_REQUIRED");
    for (var label : List.of(Map.<String,Object>of("en", "Probe"), Map.<String,Object>of("it", "\u00a0\t"),
        Map.<String,Object>of("it", 42))) {
      assertFailure(validate(create("urn:fixture:", key(), "CLASS", label)), "SEMANTIC_ITALIAN_LABEL_REQUIRED");
    }
  }

  @Test void publicationRejectsEvenAnApprovalBasedOnAnOlderGreenValidation() {
    var revision = create("urn:fixture:", key(), "CLASS", Map.of("en", "Probe"));
    var run = predecessorValidation(revision);
    var review = review(revision, run);
    var decision = approve(review);
    var hash = (String) review.get("targetContentHash");
    assertThatThrownBy(() -> governance.publish(revision, decision, key(), hash, ACTOR, "HUMAN", CORRELATION))
        .hasMessage("SEMANTIC_ITALIAN_LABEL_REQUIRED");
    // Same database, using the unmodified SQL entry point used by e9eec83.
    UUID publication = db.sql("select ouf_sem.publish_revision(?,?,?,?,?,?)")
        .param(revision).param(decision).param(key()).param(hash).param(ACTOR).param(CORRELATION)
        .query(UUID.class).single();
    assertThat(reads.search("Probe", "ACTIVE", 5, "CLASS", "urn:fixture:", null, null))
        .anySatisfy(row -> assertThat(row).containsEntry("revision_id", revision));
    assertThat(db.sql("select status from ouf_sem.semantic_publication_set where publication_set_id=?")
        .param(publication).query(String.class).single()).isEqualTo("PUBLISHED");
  }

  @Test void nativeProposalForAMirrorIriPointsToAdoptionEvenWithADifferentKind() {
    var revision = legacyNative("hasAddress");
    var result = validate(revision);
    assertFailure(result, "SEMANTIC_MIRROR_ADOPTION_REQUIRED");
    assertThat(json.valueToTree(result).at("/issues/0/details_json/capability").asText())
        .isEqualTo("semantic.discovery.adopt");
    assertThat(validate(create(NS, "localExtension", "CLASS", Map.of("it", "Prova"))))
        .containsEntry("status", "PASS");
    var adopted = adopt(new TableOntology(mirror).csvCandidate(NS + "hasAddress", "PROPERTY"));
    assertThat(adopted).isNotEqualTo(revision);
    assertThat(db.sql("""
        select a.retired_at is not null from ouf_sem.semantic_artifact a join ouf_sem.artifact_revision r using(artifact_id)
        where r.revision_id=?
        """).param(revision).query(Boolean.class).single()).isTrue();
    assertFailure(commands.validate(TENANT, ACTOR, key(), revision, 1), "SEMANTIC_NATIVE_DRAFT_WITHDRAWN");
    assertThat(observation.current(revision)).containsEntry("state", ProposalObservation.State.RETIRED);
    assertThat(db.sql("""
        select a.origin_kind || ':' || r.lifecycle_status from ouf_sem.semantic_artifact a
        join ouf_sem.artifact_revision r using(artifact_id) where r.revision_id=?
        """).param(adopted).query(String.class).single()).isEqualTo("EXTERNAL:DRAFT");
    assertThat(adopt(new TableOntology(mirror).csvCandidate(NS + "hasAddress", "PROPERTY"))).isEqualTo(adopted);
  }

  @Test void anOldNativeApprovalCannotPublish() {
    var revision = legacyNative("hasAddress");
    var review = review(revision, predecessorValidation(revision));
    var decision = approve(review);
    assertThatThrownBy(() -> governance.publish(revision, decision, key(), (String) review.get("targetContentHash"),
        ACTOR, "HUMAN", CORRELATION))
        .hasMessage("SEMANTIC_MIRROR_ADOPTION_REQUIRED");
    assertThat(adopt(new TableOntology(mirror).csvCandidate(NS + "hasAddress", "PROPERTY"))).isNotEqualTo(revision);
    assertThat(governance.card(id(review.get("challengeId")))).containsEntry("approvalDecisionId", decision);
  }

  @Test void adoptionInAnotherTenantCannotWithdrawTheNativeDraft() {
    var revision = legacyNative("hasAddress");
    var other = new PrincipalContext(ACTOR, "tenant-b", PrincipalContext.ActorType.HUMAN,
        "gateway", "1", "issuer", "audience", Set.of("ouf.semantic.discovery"));
    var term = new TableOntology(mirror).csvCandidate(NS + "hasAddress", "PROPERTY");
    var capture = adoption.capture(term, SemanticDiscoveryDelegation.jobSubject(other, json), Instant.now().plusSeconds(120));
    assertThatThrownBy(() -> commands.adopt(other, key(), capture.requestId(), capture.candidateId()))
        .hasMessage("SEMANTIC_NATIVE_DRAFT_RECONCILIATION_REQUIRED");
    assertThat(db.sql("""
        select a.semantic_id from ouf_sem.semantic_artifact a join ouf_sem.artifact_revision r using(artifact_id)
        where r.revision_id=?
        """).param(revision).query(String.class).single()).isEqualTo(NS + "hasAddress");
  }

  @Test void aPreviouslyAdoptedDraftGetsTheHistoricLabelWithoutChangingItsSnapshotOrArmedValidation() {
    var term = new TableOntology(mirror).csvCandidate(NS + "Historic", "CLASS");
    var old = new Candidate(term.canonicalUri(), term.sourceLocation(), term.artifactType(), term.trust(), term.score(),
        term.reasons(), term.gaps(), term.content(), term.mediaType(), term.ontologyProvenance(), Map.of());
    var captured = adoption.capture(old, SemanticDiscoveryDelegation.jobSubject(HUMAN, json),
        Instant.now().plusSeconds(120));
    UUID artifact = db.sql("select ouf_sem.adopt_or_find_candidate(?,?,?,?,?,?,?,'{}'::jsonb,'{}'::jsonb)")
        .param(captured.candidateId()).param(term.canonicalUri()).param(NS).param("Historic").param(ACTOR)
        .param("urn:fixture:publisher").param(null).query(UUID.class).single();
    var revision = db.sql("select revision_id from ouf_sem.artifact_revision where artifact_id=?")
        .param(artifact).query(UUID.class).single();
    var baseline = db.sql("select snapshot_id from ouf_sem.revision_adoption where revision_id=?")
        .param(revision).query(UUID.class).single();
    predecessorValidation(revision);
    assertThat(adopt(term)).isEqualTo(revision);
    assertThat(db.sql("select snapshot_id from ouf_sem.revision_adoption where revision_id=?")
        .param(revision).query(UUID.class).single()).isEqualTo(baseline);
    assertThat(db.sql("select label_json->>'it' from ouf_sem.artifact_revision where revision_id=?")
        .param(revision).query(String.class).single()).isEqualTo("Archivio");
    assertThat(commands.validate(TENANT, ACTOR, key(), revision, 1)).containsEntry("status", "PASS");
    assertThat(db.sql("""
        select detail_json->>'sourceRef' from ouf_sem.audit_event
        where resource_id=cast(? as text) and event_type='SEMANTIC_ADOPTION_LABEL_RESOLVED'
        """).param(revision).query(String.class).single()).endsWith("Ontologie/CLV/v0.6/CLV.ttl");
  }

  @Test void batchRechecksItalianLabelAndMirrorIdentityBeforeItRecordsAnyDecision() {
    var unlabelled = create("urn:fixture:", key(), "CLASS", Map.of("en", "Probe"));
    assertBatchBlocked(unlabelled, "SEMANTIC_ITALIAN_LABEL_REQUIRED");
    assertBatchBlocked(legacyNative("hasAddress"), "SEMANTIC_MIRROR_ADOPTION_REQUIRED");
  }

  private void assertBatchBlocked(UUID revision, String code) {
    String context = key().replace("-", "").repeat(2);
    var item = new it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Item(revision, 0L, predecessorValidation(revision));
    var batch = id(commands.reviewBatch(TENANT, ACTOR, "HUMAN", key(),
        new it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Review(null, null, null, "ADD", context, null, item),
        CORRELATION).get("reviewBatchId"));
    commands.reviewBatch(TENANT, ACTOR, "HUMAN", key(),
        new it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Review(null, null, null, "SUBMIT", context, batch, null),
        CORRELATION);
    var card = batches.card(batch);
    var decision = batches.parse(json.valueToTree(Map.of("expectedContentHash", card.get("target_content_hash"),
        "items", List.of(Map.of("position", 1, "revisionId", revision, "decision", "APPROVED")))));
    assertThatThrownBy(() -> batches.decide(batch, decision, "reviewer", "HUMAN", "fixture", CORRELATION))
        .hasMessage(code);
    assertThat(batches.card(batch)).containsEntry("status", "OPEN");
  }

  @Test void authorCanReconcileLegacyRestAndRdfDraftsWithoutCreateReceipts() {
    var rest = legacyNative("Address",false);
    db.sql("""
        insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
        select gen_random_uuid(),'SEMANTIC_ARTIFACT_CREATED',:actor,'ARTIFACT',artifact_id::text,
          jsonb_build_object('actorType','HUMAN','detail',jsonb_build_object('revisionId',revision_id,'semanticId',:iri))
        from ouf_sem.artifact_revision where revision_id=:revision
        """).param("actor",ACTOR).param("iri",NS+"Address").param("revision",rest).update();
    assertThat(adopt(new TableOntology(mirror).csvCandidate(NS+"Address","CLASS"))).isNotEqualTo(rest);

    var imported = legacyNative("Historic",false);
    db.sql("""
        update ouf_sem.semantic_artifact set origin_kind='IMPORTED'
        where artifact_id=(select artifact_id from ouf_sem.artifact_revision where revision_id=?)
        """).param(imported).update();
    byte[] bytes = ("<"+NS+"Historic> a <http://www.w3.org/2002/07/owl#Class> .")
        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    db.sql("""
        insert into ouf_sem.revision_interchange_snapshot
        values(?,'text/turtle',encode(sha256(?),'hex'),?,1,?,transaction_timestamp())
        """).param(imported).param(bytes).param(bytes).param(ACTOR).update();
    assertThatThrownBy(() -> interchange.importDraft(NS+"Historic","CLASS",NS,"Historic","owner","authority",
        "1.0.0","text/turtle",bytes,ACTOR)).hasMessage("SEMANTIC_MIRROR_ADOPTION_REQUIRED");
    assertThat(adopt(new TableOntology(mirror).csvCandidate(NS+"Historic","CLASS"))).isNotEqualTo(imported);
  }

  @Test void incorrectDraftFailsValidationAndOldApprovalThenReturnsToDraftWithNewVersion() {
    var term = new TableOntology(mirror).csvCandidate(NS+"Address","CLASS");
    UUID revision = legacyAdoption(term, "Accesso Esterno");
    assertFailure(validate(revision), "SEMANTIC_ADOPTION_LABEL_MISMATCH");
    var review = review(revision, predecessorValidation(revision));
    UUID decision = approve(review);
    assertThatThrownBy(() -> governance.publish(revision, decision, key(), (String) review.get("targetContentHash"),
        ACTOR,"HUMAN",CORRELATION)).hasMessage("SEMANTIC_ADOPTION_LABEL_MISMATCH");
    assertThat(adopt(term)).isEqualTo(revision);
    assertThat(label(revision)).isEqualTo("Indirizzo");
    String staleKey = key();
    assertThatThrownBy(() -> nestedCommands().validate(TENANT,ACTOR,staleKey,revision,0)).hasMessage("DRAFT_VERSION_CONFLICT");
    assertNoReceipt(staleKey);
    var validation = commands.validate(TENANT,ACTOR,key(),revision,1);
    assertThat(validation).containsEntry("status","PASS");
    var fresh = commands.review(TENANT,ACTOR,"HUMAN",key(),revision,1,
        id(validation.get("validation_run_id")),CORRELATION);
    assertThat(fresh.get("targetContentHash")).isNotEqualTo(review.get("targetContentHash"));
    assertThatThrownBy(() -> governance.publish(revision, decision, key(), (String) fresh.get("targetContentHash"),
        ACTOR,"HUMAN",CORRELATION)).isInstanceOf(org.springframework.dao.DataAccessException.class);
  }

  @Test void incorrectActiveRevisionIsReplacedOnlyThroughGovernance() {
    var term = new TableOntology(mirror).csvCandidate(NS+"Address","CLASS");
    UUID original = legacyAdoption(term, "Accesso Esterno");
    var review = review(original, predecessorValidation(original));
    UUID originalSet = db.sql("select ouf_sem.publish_revision(?,?,?,?,?,?)")
        .param(original).param(approve(review)).param(key()).param(review.get("targetContentHash"))
        .param(ACTOR).param(CORRELATION).query(UUID.class).single();

    UUID successor = adopt(term);
    assertThat(successor).isNotEqualTo(original).isEqualTo(adopt(term));
    assertThat(label(original)).isEqualTo("Accesso Esterno");
    assertThat(label(successor)).isEqualTo("Indirizzo");
    assertThat(reads.publishedTerms(List.of(original,successor)).terms())
        .extracting(SemanticReadService.PublishedTerm::revisionId).containsExactly(original);
    publish(successor,id(validate(successor).get("validation_run_id")));
    assertThat(reads.publishedTerms(List.of(original,successor)).terms())
        .extracting(SemanticReadService.PublishedTerm::revisionId).containsExactly(successor);
    assertThat(reads.resolve(NS+"Address",original,originalSet)).containsEntry("status","DEPRECATED");
    assertThat(label(original)).isEqualTo("Accesso Esterno");
  }

  @Test void newMirrorReleaseReusesEquivalentRdfAndStagesChangedRdf(@TempDir Path releases) throws Exception {
    var term = new TableOntology(mirror).csvCandidate(NS+"Address","CLASS");
    UUID original = adopt(term);
    publish(original,id(validate(original).get("validation_run_id")));

    var equivalent = RowModelMirror.load(releases.resolve("same"), Map.of("Ontologie/CLV/latest/CLV.ttl",
        TURTLE + ":NewClass a owl:Class ."));
    var same = new TableOntology(equivalent).csvCandidate(NS+"Address","CLASS");
    assertThat(same.content()).isEqualTo(term.content());
    assertThat(same.ontologyProvenance()).isNotEqualTo(term.ontologyProvenance());
    assertThat(adoptFrom(same,equivalent)).containsEntry("revisionId",original).containsEntry("status","ACTIVE");

    var changed = RowModelMirror.load(releases.resolve("changed"), Map.of("Ontologie/CLV/latest/CLV.ttl",
        TURTLE + ":Address rdfs:subClassOf :Place ."));
    var next = new TableOntology(changed).csvCandidate(NS+"Address","CLASS");
    var result = adoptFrom(next,changed);
    assertThat(result).containsEntry("status","DRAFT");
    var successor = id(result.get("revisionId"));
    assertThat(successor).isNotEqualTo(original);
    assertThat(adoptFrom(next,changed)).containsEntry("revisionId",successor);
    for (var entry : Map.of(original,term,successor,next).entrySet()) {
      assertThat(db.sql("select content_bytes from ouf_sem.revision_rdf_snapshot where revision_id=?")
          .param(entry.getKey()).query(byte[].class).single()).isEqualTo(entry.getValue().content());
    }
  }

  private Map<String,Object> adoptFrom(Candidate term, OntopiaMirrorProvider release) {
    var subject = SemanticDiscoveryDelegation.jobSubject(HUMAN,json);
    var ref = adoption.capture(term, subject, Instant.now().plusSeconds(120));
    return adoption.adopt(ref.requestId(),ref.candidateId(),subject,ACTOR,TENANT,release);
  }

  private String label(UUID revision) {
    return db.sql("select label_json->>'it' from ouf_sem.artifact_revision where revision_id=?")
        .param(revision).query(String.class).single();
  }

  private UUID legacyAdoption(Candidate term, String italian) {
    var old = new Candidate(term.canonicalUri(),term.sourceLocation(),term.artifactType(),term.trust(),
        term.score(),term.reasons(),term.gaps(),term.content(),term.mediaType(),term.ontologyProvenance(),Map.of("it",italian));
    var ref = adoption.capture(old,SemanticDiscoveryDelegation.jobSubject(HUMAN,json),Instant.now().plusSeconds(120));
    var artifact = db.sql("select ouf_sem.adopt_or_find_candidate(?,?,?,?,?,?,?,'{}'::jsonb,'{}'::jsonb)")
        .param(ref.candidateId()).param(term.canonicalUri()).param(NS).param("Address").param(ACTOR)
        .param("urn:fixture:publisher").param(null).query(UUID.class).single();
    return db.sql("select revision_id from ouf_sem.artifact_revision where artifact_id=?")
        .param(artifact).query(UUID.class).single();
  }

  private UUID legacyNative(String name) {
    return legacyNative(name,true);
  }

  private UUID legacyNative(String name, boolean receipt) {
    var artifact = db.sql("""
        insert into ouf_sem.semantic_artifact(artifact_id,semantic_id,artifact_type,namespace,local_name,
          owner_ref,authority_ref,origin_kind)
        values(gen_random_uuid(),:iri,'CLASS',:namespace,:name,'owner','authority','OUF') returning artifact_id
        """).param("iri", NS + name).param("namespace", NS).param("name", name).query(UUID.class).single();
    var revision = db.sql("""
        insert into ouf_sem.artifact_revision(revision_id,artifact_id,revision_no,lifecycle_status,
          semantic_version,label_json,created_by_subject)
        values(gen_random_uuid(),:artifact,1,'DRAFT','1.0.0','{"it":"Prova"}',:actor) returning revision_id
        """).param("artifact", artifact).param("actor", ACTOR).query(UUID.class).single();
    if (receipt) db.sql("""
        insert into ouf_sem.proposal_command_receipt(tenant_id,principal_id,idempotency_key,operation,request_hash,result_json)
        values(:tenant,:actor,:key,'CREATE',repeat('0',64),jsonb_build_object('revisionId',cast(:revision as uuid)))
        """).param("tenant", TENANT).param("actor", ACTOR).param("key", key()).param("revision", revision).update();
    return revision;
  }

  private UUID predecessorValidation(UUID revision) {
    return db.sql("select ouf_sem.validate_revision(?,?)").param(revision).param(ACTOR).query(UUID.class).single();
  }

  @Test void nativeCreationDoesNotReserveAnIriThatCanBeAdopted() {
    String rejectedKey = key();
    assertThatThrownBy(() -> nestedCommands().create(TENANT, ACTOR, "HUMAN", rejectedKey,
        new CreateArtifact(NS+"Address", "CLASS", NS, "Address", "owner", "authority", "1.0.0",
            Map.of("it", "Prova"), Map.of()), CORRELATION))
        .isInstanceOfSatisfying(GovernanceService.Conflict.class, error -> {
          assertThat(error).hasMessage("SEMANTIC_MIRROR_ADOPTION_REQUIRED");
          assertThat(error.reason()).isEqualTo("semantic.discovery.adopt");
        });
    assertNoReceipt(rejectedKey);
    assertThat(db.sql("select count(*) from ouf_sem.semantic_artifact where semantic_id=?")
        .param(NS + "Address").query(Long.class).single()).isZero();
    assertThat(validate(adopt(new TableOntology(mirror).csvCandidate(NS + "Address", "CLASS"))))
        .containsEntry("status", "PASS");
  }

  @Test void consultationFindsAPublishedClassThroughPartOfItsDefinition() {
    var revision = adopt(new TableOntology(mirror).csvCandidate(NS + "Place", "CLASS"));
    publish(revision, id(validate(revision).get("validation_run_id")));
    assertThat(reads.search("cerco una rivendita di giornali", "ACTIVE", 5, "CLASS", NS, null, null))
        .extracting(row -> row.get("semantic_id")).containsExactly(NS + "Place");
  }

  private static String key() { return UUID.randomUUID().toString(); }
  private static UUID id(Object value) { return UUID.fromString(value.toString()); }

  // The command inserts its receipt before checking the draft or IRI. Replace its REQUIRED
  // boundary for expected failures: wrapping that proxy would still mark the test rollback-only.
  private ProposalCommandService nestedCommands() {
    var proxy = new TransactionProxyFactoryBean();
    proxy.setProxyTargetClass(true);
    proxy.setTransactionManager(transactions);
    proxy.setTarget(AopTestUtils.getTargetObject(commands));
    var attributes = new Properties();
    attributes.setProperty("*", "PROPAGATION_NESTED,timeout_10");
    proxy.setTransactionAttributes(attributes);
    proxy.afterPropertiesSet();
    return (ProposalCommandService) proxy.getObject();
  }

  private void assertNoReceipt(String commandKey) {
    assertThat(db.sql("""
        select count(*) from ouf_sem.proposal_command_receipt
        where tenant_id=? and principal_id=? and idempotency_key=?
        """).param(TENANT).param(ACTOR).param(commandKey).query(Long.class).single()).isZero();
  }

  private UUID create(String namespace, String name, String kind, Map<String,Object> label) {
    return id(commands.create(TENANT, ACTOR, "HUMAN", key(),
        new CreateArtifact(namespace + name, kind, namespace, name, "owner", "authority", "1.0.0", label, Map.of()),
        CORRELATION).get("revisionId"));
  }

  private UUID adopt(Candidate candidate) {
    var ref = adoption.capture(candidate, SemanticDiscoveryDelegation.jobSubject(HUMAN, json),
        Instant.now().plusSeconds(120));
    return id(commands.adopt(HUMAN, key(), ref.requestId(), ref.candidateId()).get("revisionId"));
  }

  private Map<String,Object> validate(UUID revision) {
    return commands.validate(TENANT, ACTOR, key(), revision, 0);
  }

  private void assertFailure(Map<String,Object> result, String code) {
    assertThat(result).containsEntry("status", "FAIL");
    assertThat(json.valueToTree(result).path("issues").findValuesAsText("rule_id")).contains(code);
  }

  private void publish(UUID revision, UUID validation) {
    var review = review(revision, validation);
    governance.publish(revision, approve(review), key(), (String) review.get("targetContentHash"),
        ACTOR, "HUMAN", CORRELATION);
  }

  private Map<String,Object> review(UUID revision, UUID validation) {
    return commands.review(TENANT, ACTOR, "HUMAN", key(), revision, 0, validation, CORRELATION);
  }

  private UUID approve(Map<String,Object> review) {
    return id(governance.decide(id(review.get("challengeId")), "APPROVED", "reviewer", "HUMAN",
        "fixture", CORRELATION).get("decisionId"));
  }
}

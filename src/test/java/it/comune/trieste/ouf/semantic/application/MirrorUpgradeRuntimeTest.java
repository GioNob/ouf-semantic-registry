package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"spring.flyway.target=37", "ouf.semantic.row-model.live-catalog=false",
    "ouf.semantic.review-batch.enabled=true", "ouf.semantic.discovery-worker.enabled=false",
    "ouf.semantic.providers.schema-gov.enabled=false", "ouf.authorization.ths.public-origin=https://ths.example.test"})
class MirrorUpgradeRuntimeTest extends IsolatedDiscoveryContext {
  private static final String NS = "https://w3id.org/italia/onto/Orbite/";
  private static final String TENANT = "tenant-a", ACTOR = "mapper", ANALYSIS = "a".repeat(64);
  private static final PrincipalContext HUMAN = new PrincipalContext(ACTOR, TENANT, PrincipalContext.ActorType.HUMAN,
      "gateway", "1", "issuer", "audience", Set.of("ouf.semantic.discovery"));
  @Autowired DataSource source;
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  @Autowired ProposalCommandService commands;
  @Autowired GovernanceService governance;
  @Autowired CandidateAdoptionService adoption;
  @Autowired PublishedBatchSearch ordinary;
  @Autowired ObjectMapper json;
  private static String key() { return UUID.randomUUID().toString(); }
  private static UUID id(Object value) { return UUID.fromString(value.toString()); }

  private UUID adopt(TableOntology ontology, String name) {
    var scope = SemanticDiscoveryDelegation.jobSubject(HUMAN, json);
    var candidate = tx.execute(status -> adoption.capture(ontology.csvCandidate(NS+name, "PROPERTY"),
        scope, Instant.now().plusSeconds(600)));
    return id(commands.adopt(HUMAN, key(), candidate.requestId(), candidate.candidateId()).get("revisionId"));
  }

  private Map<String,Object> ordinaryReview(UUID revision) {
    var validation = commands.validate(TENANT, ACTOR, key(), revision, 0);
    assertThat(validation).containsEntry("validator_version", "ouf-sem-validator/1.0").containsEntry("status","PASS");
    var review = commands.review(TENANT, ACTOR, "HUMAN", key(), revision, 0,
        id(validation.get("validation_run_id")), ANALYSIS);
    assertThat(governance.card(id(review.get("challengeId")))).containsKey("adoptionProvenance")
        .doesNotContainKey("adoptionNote");
    return review;
  }

  private Map<String,Object> evidence(UUID revision) {
    return db.queryForMap("""
        select to_jsonb(r)::text revision, to_jsonb(b)::text adoption,
          (select jsonb_agg(to_jsonb(c) order by c.idempotency_key)::text from ouf_sem.proposal_command_receipt c) receipts,
          (select jsonb_agg(to_jsonb(m) order by m.publication_set_id)::text from ouf_sem.semantic_publication_member m) members
        from ouf_sem.artifact_revision r join ouf_sem.revision_adoption b using(revision_id) where r.revision_id=?
        """, revision);
  }

  @Test void v37DraftBecomesSearchableWithoutRewritingHistory(@TempDir Path temp) throws Exception {
    var flyway = Flyway.configure().dataSource(source).schemas("ouf_sem").defaultSchema("ouf_sem").load();
    assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("37");
    var dir = temp.resolve("mirror");
    RowModelMirror.load(dir, LiveCatalogTest.TURTLE);
    var ontology = new TableOntology(new OntopiaMirrorProvider(RowModelMirror.settings(dir)));
    // Seed the predecessor draft through the V19 SQL contract available at V37.
    var scope = SemanticDiscoveryDelegation.jobSubject(HUMAN, json);
    var candidate = tx.execute(status -> adoption.capture(ontology.csvCandidate(NS+"focale", "PROPERTY"),
        scope, Instant.now().plusSeconds(600)));
    var artifact = db.queryForObject("""
        select ouf_sem.adopt_or_find_candidate(?,?,?,'focale',?,'https://example.test/planetario',
          null,'{}'::jsonb,'{}'::jsonb)
        """, UUID.class, candidate.candidateId(), NS+"focale", NS, ACTOR);
    var revision = db.queryForObject("select revision_id from ouf_sem.artifact_revision where artifact_id=?",
        UUID.class, artifact);
    var initial = evidence(revision);
    assertThat(initial.get("revision").toString()).doesNotContain("domainRefs");
    flyway.migrate();
    db.update("""
        insert into ouf_sem.row_model_catalog_outbox
          (tenant_id,epoch,event_id,catalog_version,publication_set_id,catalog_hash,generation,
           destination_hash,state,deadline,next_at)
        values (?,1,gen_random_uuid(),'v1',gen_random_uuid(),?,?,?,'BASELINE',now()+interval '1 day',now())
        """, TENANT, "sha256:"+ANALYSIS, ANALYSIS, ANALYSIS);
    var catalog = new LiveCatalog(db, TENANT);
    assertThatThrownBy(catalog::latest).isExactlyInstanceOf(RowModelCatalog.Temporary.class);
    var startup = new ApplicationContextRunner()
        .withPropertyValues("ouf.semantic.row-model.live-catalog=true")
        .withBean(JdbcTemplate.class, () -> db)
        .withBean(ObjectMapper.class, () -> json)
        .withUserConfiguration(MirrorDomainProjection.class, PublishedBatchSearch.class);
    assertThat(projectedDomains(revision)).isEmpty();
    for (int boot = 0; boot < 2; boot++) {
      startup.run(context -> {
        assertThat(context).hasSingleBean(MirrorDomainProjection.class);
        context.getBean(MirrorDomainProjection.class).rebuild();
        assertThat(projectedDomains(revision)).containsExactly(NS+"Strumento");
      });
    }
    assertThat(evidence(revision)).isEqualTo(initial);
    // V38 is installed but the ordinary path still uses V19 for new mirror properties.
    var other = adopt(ontology, "osservataCon");
    assertThat(evidence(other).get("revision").toString()).doesNotContain("domainRefs","rangeRefs");
    ordinaryReview(other);
    var review = ordinaryReview(revision);
    var decision = governance.decide(id(review.get("challengeId")), "APPROVED", "reviewer", "HUMAN", "fixture", ANALYSIS);
    var set = id(governance.publish(revision, id(decision.get("decisionId")), key(),
        (String) review.get("targetContentHash"), ACTOR, "HUMAN", ANALYSIS).get("publicationSetId"));
    var published = evidence(revision);
    assertThat(catalog.latest().target()).isEqualTo(set);
    db.update("delete from ouf_sem.mirror_domain_projection");
    assertThat(projectedDomains(revision)).isEmpty();
    startup.run(context -> {
      context.getBean(MirrorDomainProjection.class).rebuild();
      assertThat(projectedDomains(revision)).containsExactly(NS+"Strumento");
      assertThat(evidence(revision)).isEqualTo(published);
      checkSearch(context.getBean(PublishedBatchSearch.class), revision, set);
    });
  }

  private List<String> projectedDomains(UUID revision) {
    return db.queryForList("""
        select unnest(p.domains) from ouf_sem.mirror_domain_projection p
        join ouf_sem.revision_adoption b using(snapshot_id) where b.revision_id=?
        """, String.class, revision);
  }

  private void checkSearch(PublishedBatchSearch live, UUID revision, UUID set) {
    for (String domain : List.of("Strumento", "Occultazione")) {
      var filter = new PublishedBatchSearch.Filter(PublishedBatchSearch.ArtifactType.PROPERTY, null, NS+domain, null);
      var intents = List.of(new PublishedBatchSearch.Intent("csv", "focale", List.of("it"), filter));
      assertThat(ordinary.search(intents, 5, ignored -> true).results().getFirst().hits()).isEmpty();
      var hits = live.search(intents, 5, ignored -> true, set).results().getFirst().hits();
      if (domain.equals("Strumento")) {
        assertThat(hits).singleElement().satisfies(hit -> {
          assertThat(hit.revisionId()).isEqualTo(revision);
          assertThat(hit.publicationSetId()).isEqualTo(set);
        });
      } else assertThat(hits).isEmpty();
    }
  }
}

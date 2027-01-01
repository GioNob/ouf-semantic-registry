package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static it.comune.trieste.ouf.semantic.application.OntopiaReleaseTest.A;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.semantic.IsolatedSemanticDatabase;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.*;
import it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation;
import it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import javax.crypto.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

/** One database, three independent application contexts. No real gateway or THS. */
class MaintenanceReturnRuntimeTest {
  private static final String TENANT = "municipal", AUTHOR = "author";
  private static final PrincipalContext ACTOR = new PrincipalContext(AUTHOR,TENANT,PrincipalContext.ActorType.HUMAN,
      "gateway","1","issuer","audience",Set.of("ouf.semantic.discovery"));
  private static final String OLD = "1.0.3", PATCH = "1.0.4";
  private static final String LIST = A+"elenco";
  @TempDir Path temp;
  private final RowModelGateway gateway = mock(RowModelGateway.class);
  private final String adoptionKey = key(), reviewContext = "a".repeat(64);
  private final Instant start = Instant.parse("2026-12-01T10:00:00Z");
  private SecretKey custody;
  private UUID adopted, original, batch, vocabulary, entry, pending, event;
  private CandidateRef candidate;
  private ReviewBatchGovernance.Decision decision;
  private Map<String,Object> outcome;
  private RowModelCatalog.Revision initial, updated;
  private RowModelCsvStore.Claim prefix;
  private String proof, frame;
  private Assessment reader;
  private List<String> indexes,revisions;

  private static String key() { return UUID.randomUUID().toString(); }
  private static UUID id(Object value) { return UUID.fromString(value.toString()); }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void restartPatchWriteAndReturn(boolean migrate) throws Exception {
    var generator = KeyGenerator.getInstance("AES");
    generator.init(256);
    custody = generator.generateKey();
    var directory = temp.resolve("mirror");
    RowModelMirror.load(directory,LiveCatalogTest.TURTLE + """
        @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
        x:elenco a skos:ConceptScheme .
        x:voce a skos:Concept, x:Strumento ; skos:inScheme x:elenco ; skos:notation "A" .
        """);
    var pin = RowModelMirror.settings(directory).manifestSha256();
    var base = JSON.createObjectNode().put("version","v1").put("publicationSetId",new UUID(0,0).toString());
    base.put("turtle","").putArray("valueMaps");
    Files.writeString(temp.resolve("catalog"),canonical(base));
    Files.writeString(temp.resolve("release"),JSON.createObjectNode().put("epoch",1)
        .put("catalogHash",hash(base)).put("mirrorManifestSha256",pin).toString());
    try (var database = new IsolatedSemanticDatabase()) {
      var app = new WebApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
          .withUserConfiguration(RowModelSwitchRuntimeTest.Application.class)
          .withPropertyValues("spring.config.location=classpath:/application.yml","spring.datasource.url="+database.create(),
              "ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.catalogs=",
              "ouf.semantic.providers.source-policy=MIRROR_ONLY","ouf.semantic.review-batch.enabled=true",
              "ouf.authorization.ths.public-origin=https://ths.example.test","ouf.semantic.row-model.live-catalog=true",
              "ouf.semantic.ontopia-publication.enabled=true","ouf.semantic.ontopia-publication.policy-ref=D-180",
              "OUF_ONTOPIA_MIRROR_ENABLED=true","OUF_ONTOPIA_SNAPSHOT_DIRECTORY="+directory,"OUF_ONTOPIA_MANIFEST_SHA256="+pin);
      for (int step=0; step<3; step++) {
        int phase = step;
        String version = phase==1 ? PATCH : OLD;
        var boot = app.withBean(BuildProperties.class,() -> MaintenanceCompatibilityTest.build(version));
        if (phase==1 && migrate) {
          // A test-only additive migration. A's Flyway inventory never sees its file.
          var extra = Files.createDirectory(temp.resolve("patch"));
          int next = it.comune.trieste.ouf.semantic.MigrationInventory.scripts().lastKey()+1;
          Files.writeString(extra.resolve("V"+next+"__maintenance_fixture.sql"),
              "alter table ouf_sem.discovery_request add column maintenance_note text");
          boot = boot.withPropertyValues("spring.flyway.locations=classpath:db/migration,filesystem:"+extra);
        }
        boot.run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(context.getBean(StartupDatabase.class).probe()).isTrue();
          exercise(context,phase,version,migrate);
        });
      }
    }
  }

  private void exercise(WebApplicationContext app, int phase, String version, boolean migrate) throws Exception {
    var db = app.getBean(JdbcTemplate.class);
    var client = JdbcClient.create(db);
    var tx = app.getBean(TransactionTemplate.class);
    var discovery = app.getBean(DiscoveryService.class);
    var commands = app.getBean(ProposalCommandService.class);
    var ths = app.getBean(ReviewBatchGovernance.class);
    var mirror = app.getBean(OntopiaMirrorProvider.class);
    var config = RowModelMirror.settings(temp.resolve("mirror"));
    var queue = new RowModelOutbox(db,tx,TENANT,"e".repeat(64),Clock.systemUTC());
    var publisher = new OntopiaPublication(db,discovery,config,"D-180");
    var catalog = new RowModelCatalog(temp.resolve("release"),temp.resolve("catalog"),config,queue,mirror,
        new RowModelCatalogAttempts(db,tx,TENANT,Clock.systemUTC()),new LiveCatalog(db,TENANT,publisher));
    assertThat(discovery.requireActiveFrame()).isZero();
    if (phase==0) {
      frame = discovery.configurationDigest();
      var subject = SemanticDiscoveryDelegation.jobSubject(ACTOR,app.getBean(ObjectMapper.class));
      var term = new TableOntology(mirror).csvCandidate(A+"Occultazione","CLASS");
      candidate = tx.execute(status -> app.getBean(CandidateAdoptionService.class)
          .capture(term,subject,Instant.now().plusSeconds(900)));
      var draft = commands.adopt(ACTOR,adoptionKey,candidate.requestId(),candidate.candidateId());
      adopted = id(draft.get("revisionId"));
      var run = validate(commands,adopted,((Number)draft.get("expectedRowVersion")).longValue());
      var review = commands.review(TENANT,AUTHOR,"HUMAN",key(),adopted,run.expectedRowVersion(),run.validationRunId(),"fixture");
      var governance = app.getBean(GovernanceService.class);
      var approval = governance.decide(id(review.get("challengeId")),"APPROVED","reviewer","HUMAN","fixture","fixture");
      original = id(governance.publish(adopted,id(approval.get("decisionId")),key(),
          (String)review.get("targetContentHash"),AUTHOR,"HUMAN","fixture").get("publicationSetId"));
    }
    assertThat(discovery.configurationDigest()).isEqualTo(frame);
    var release = catalog.poll();
    assertThat(app.getBean(SemanticReadService.class).resolve(A+"Occultazione",adopted,original))
        .containsEntry("status","ACTIVE").containsKey("rdf_snapshot");
    assertThat(commands.adopt(ACTOR,adoptionKey,candidate.requestId(),candidate.candidateId()))
        .containsEntry("status","ACTIVE").containsEntry("revisionId",adopted.toString());
    var formats = new RowModelNegotiation(true,List.of(),false,true,List.of(),false,true);
    new CodelistV2Worker(db,tx,TENANT,formats).advance(release);
    var store = new CodelistV2Store(db,TENANT);
    var manifests = List.of(false,true).stream().map(third ->
        store.index(LIST,release.view().generation(),third).manifest()).toList();
    var hashes = manifests.stream().map(m -> m.required("indexHash").asText()).toList();
    var lists = manifests.stream().map(m -> m.required("revisionId").asText()).toList();
    var proofs = new RowModelProofs(db);
    var evidence = JSON.createObjectNode().put("scheme",LIST).put("indexHash",phase==0 ? hashes.getFirst() : indexes.getFirst());
    var restart = start.plusSeconds((long) OwnerDeadline.CALLBACK_LEASE_SECONDS * phase);
    var csv = new RowModelCsvStore(db,tx,custody,Clock.fixed(restart,ZoneOffset.UTC));
    var claim = csv.open("practice",CsvReaderRecovery.PREFIX+"intent");
    if (phase==0) {
      initial = release.revision();
      indexes = hashes;
      revisions = lists;
      proof = proofs.save(TENANT,evidence);
      prefix = claim;
      event = db.queryForObject("select event_id from ouf_sem.row_model_catalog_outbox where state='READY'",UUID.class);
      reader = assess(app,release);
      decision = submit(commands,ths);
    } else {
      // The approval of phase 1 publishes local terms: the same lists are sealed again for that publication.
      if (phase==1) assertThat(hashes).isEqualTo(indexes);
      else assertThat(hashes).doesNotContainAnyElementsOf(indexes);
      assertThat(lists).isEqualTo(revisions);
      assertThat(proofs.find(TENANT,evidence)).isEqualTo(proof);
      assertThat(claim.session()).isEqualTo(prefix.session());
      assertThat(claim.deadline()).isEqualTo(prefix.deadline());
      assertThat(claim.attempt()).isEqualTo(phase+1);
      assertThat(claim.cursor().pages()).isEqualTo(phase);
      for (int page=0; page<phase; page++) assertThat(csv.load(claim,page)).isEqualTo(("page-"+page).getBytes(UTF_8));
      assertThatThrownBy(() -> csv.complete(prefix)).isInstanceOf(RowModelRemote.Stale.class);
      assertThat(new RowModelPins(TENANT,catalog,gateway,db,Clock.systemUTC()).receipt(reader.assessRef(),reader.bindingHash())
          .at("/result/verdict").textValue()).isEqualTo("FIT");
      assertThat(db.queryForObject("select event_id from ouf_sem.row_model_catalog_outbox where state='READY'",UUID.class))
          .isEqualTo(event);
      queue.deliver(gateway,release.revision());
      assertThat(queue.pending()).isZero();
      assertThat(discovery.executeOne()).isOne();
      assertThat(db.queryForMap("select state,attempt_count from ouf_sem.discovery_request where request_id=?",pending))
          .containsEntry("state","SUCCEEDED").containsEntry("attempt_count",1);
      assertThat(db.queryForList("select worker_version from ouf_sem.discovery_attempt where request_id=? and outcome='SUCCESS'",
          String.class,pending)).containsExactly(version);
    }
    if (phase==1) {
      assertThat(release.revision()).isEqualTo(initial);
      assertThat(assess(app,release)).isEqualTo(reader);
      // Same rule contract, same question, additional derived evidence in the patch.
      // Reverting the evaluator must find the original immutable proof again.
      try (var ignored = mockStatic(AssessmentRules.class, call -> {
        Object value = call.callRealMethod();
        if (!(value instanceof AssessmentRules.Result result)) return value;
        var extra = new ArrayList<>(result.evidence());
        extra.add(new Evidence("ADDITIONAL_CHECK",0,Map.of()));
        return new AssessmentRules.Result(result.verdict(),extra,result.gaps(),result.reasons());
      })) {
        var refreshed = assess(app,release);
        assertThat(refreshed.assessRef()).isNotEqualTo(reader.assessRef());
        assertThat(assess(app,release)).isEqualTo(refreshed);
      }
      assertThat(assess(app,release)).isEqualTo(reader);
      outcome = ths.decide(batch,decision,"reviewer","HUMAN","fixture","fixture");
      updated = catalog.poll().revision();
      assertThat(updated.epoch()).isGreaterThan(initial.epoch());
      event = db.queryForObject("select event_id from ouf_sem.row_model_catalog_outbox where state='READY'",UUID.class);
    }
    if (phase<2) {
      csv.append(claim,claim.cursor(),phase+1,("page-"+phase).getBytes(UTF_8));
      pending = discovery.request("CLASS","Strumento",List.of("it"),AUTHOR);
      if (phase==0) tx.executeWithoutResult(status -> {
        discovery.requireActiveFrame();
        var recovery = new DiscoveryRecovery(client,discovery.recoveryPolicy(),version);
        var job = recovery.next(new String[]{OntopiaMirrorProvider.ID},false);
        assertThat(job.id()).isEqualTo(pending);
        assertThat(recovery.admit(recovery.claim(job,false),List.of(OntopiaMirrorProvider.ID),List.of())).isNotNull();
      });
      else if (migrate) db.update("update ouf_sem.discovery_request set maintenance_note='patch' where request_id=?",pending);
      // Expiry is simulated at the storage boundary, without touching the budget or checkpoint.
      db.update("update ouf_sem.discovery_request set lease_until=now() where request_id=? and state='RUNNING'",pending);
      db.update("update ouf_sem.discovery_dependency set busy_until=now() where active_request=?",pending);
    } else {
      assertThat(release.revision()).isEqualTo(updated);
      assertThat(ths.decide(batch,decision,"reviewer","HUMAN","fixture","fixture")).isEqualTo(outcome);
      assertThat(app.getBean(SemanticReadService.class).publishedTerms(List.of(vocabulary,entry)).missing()).isEmpty();
      assertThat(db.queryForObject("select count(*) from ouf_sem.ontopia_release",Integer.class)).isOne();
      if (migrate) assertThat(db.queryForObject("select maintenance_note from ouf_sem.discovery_request where request_id=?",
          String.class,pending)).isEqualTo("patch");
      csv.complete(claim);
      verify(gateway,times(2)).catalogChanged(any());
    }
  }

  private Item validate(ProposalCommandService commands,UUID revision,long version) {
    var run = commands.validate(TENANT,AUTHOR,key(),revision,version);
    assertThat(run).containsEntry("status","PASS");
    return new Item(revision,version,id(run.get("validation_run_id")));
  }

  private ReviewBatchGovernance.Decision submit(ProposalCommandService commands, ReviewBatchGovernance ths) {
    var choices = new ArrayList<ReviewBatchGovernance.Choice>();
    String ns = "https://example.test/municipal/";
    // A new municipal vocabulary needs its own entries in the same approval.
    for (String kind : List.of("VOCABULARY","CONCEPT","CLASS")) {
      Map<String,Object> definition = "CONCEPT".equals(kind) ? Map.of("vocabularyRef",ns+"VOCABULARY") : Map.of();
      var draft = new CreateArtifact(ns+kind,kind,ns,kind,"owner","authority","1.0.0",Map.of("it","Termine"),definition);
      var revision = id(commands.create(TENANT,AUTHOR,"HUMAN",key(),draft,"fixture").get("revisionId"));
      if ("VOCABULARY".equals(kind)) vocabulary = revision;
      if ("CONCEPT".equals(kind)) entry = revision;
      var add = new Review(null,null,null,"ADD",reviewContext,null,validate(commands,revision,0));
      batch = id(commands.reviewBatch(TENANT,AUTHOR,"HUMAN",key(),add,"fixture").get("reviewBatchId"));
    }
    commands.reviewBatch(TENANT,AUTHOR,"HUMAN",key(),new Review(null,null,null,"SUBMIT",reviewContext,batch,null),"fixture");
    var card = ths.card(batch);
    for (var item : JSON.valueToTree(card).path("items"))
      choices.add(new ReviewBatchGovernance.Choice(item.required("position").asInt(),
          id(item.required("revision_id").asText()),"APPROVED",null));
    return new ReviewBatchGovernance.Decision((String)card.get("target_content_hash"),choices);
  }

  private Assessment assess(WebApplicationContext app, RowModelCatalog.Release release) throws Exception {
    var view = release.view();
    var ontology = release.evaluator().table();
    var db = app.getBean(JdbcTemplate.class);
    var pins = mock(RowModelPins.class);
    var vector = read(Files.readAllBytes(Path.of("contracts/ouf.csv-reader-proofs.v1/01.json")));
    var profile = new Profile("csv",1,"table:0","a".repeat(64),"b".repeat(64));
    var catalog = view.catalog().hash().substring(7);
    when(pins.discovery(TENANT,profile,catalog)).thenReturn(
        DiscoveryFixtures.typed(view,ontology,"sha256:"+"d".repeat(64),vector.get("transport")));
    when(pins.current(TENANT)).thenReturn(view);
    var service = new DiscoveryAssessmentService(JdbcClient.create(db),app.getBean(ObjectMapper.class),
        app.getBean(ReviewBatchProperties.class),ontology,app.getBean(RdfInterchangeCodec.class));
    service.configure(app.getBean(org.springframework.transaction.PlatformTransactionManager.class),Optional.of(pins));
    var revision = db.queryForObject("""
        select revision_id from ouf_sem.semantic_publication_member where publication_set_id=? and semantic_id=?
        """,UUID.class,view.catalog().publicationSetId(),A+"focale");
    var args = JSON.createObjectNode();
    args.set("proofHash",vector.get("proofHash"));
    var target = new Target(0,A+"Strumento",List.of(A+"focale"),new Transform("INTEGER_V1",1,args));
    var request = new AssessRequest("c".repeat(64),1L,new CandidateRef(null,null,revision),target);
    var facts = new TargetProfile(0,A+"Strumento",DataType.INTEGER,3L,0L,null);
    var encoded = JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(facts);
    encoded.remove("valueClassRef");
    var context = new AssessContext(profile,catalog,A+"Strumento",hash(encoded).substring(7),facts,null,null);
    var authority = new DiscoveryAssessmentService.AuthorityGeneration("fixture",1,"e".repeat(64));
    var result = service.assess(ACTOR,authority,() -> authority,request,context);
    assertThat(result.verdict()).isEqualTo(Verdict.FIT);
    return result;
  }
}

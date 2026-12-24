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
    var historicalKey = key();
    var reused = commands.adoptAssessed(ACTOR, historicalKey, analysis, catalog.assessRef(),
        new CurrentContext(PROFILE.profileDigest(), catalogHash, ROW_CLASS), AUTHORITY, () -> AUTHORITY);
    assertThat(reused).containsEntry("requestId", null).containsEntry("candidateId", null)
        .containsEntry("status", "ACTIVE").containsEntry("origin", "PUBLISHED").containsEntry("semanticVersion", "1.0.0")
        .containsEntry("revisionId", revision.toString())
        .containsEntry("publicationSetId", published.toString());
    assertThat(commands.receipt(ACTOR.tenantId(), ACTOR.subjectId(), historicalKey))
        .containsEntry("result", reused);
    assertThat(reused).containsKeys("receiptSemantics", "runtimeAuthorityIssued", "notReleaseAcceptance");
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

  @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

  @Test void typedAndTextualReceiptsAreDistinctAndReconciled() throws Exception {
    var member = importProperty("int");
    UUID set = publish(member.revision(),key());
    var pins = org.mockito.Mockito.mock(RowModelPins.class);
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("release",set,"sha256:"+CATALOG),ontology.generation());
    var vector = json.readTree(Files.readAllBytes(java.nio.file.Path.of("contracts/ouf.csv-reader-proofs.v1/01.json")));
    var selected = DiscoveryFixtures.typed(view,ontology,"sha256:"+OntopiaSnapshot.sha256(key().getBytes(StandardCharsets.UTF_8)),
        vector.get("transport"));
    var profile = new Profile(key(),1,"table:0",PROFILE.schemaHash(),PROFILE.profileDigest());
    org.mockito.Mockito.when(pins.discovery(ACTOR.tenantId(),profile,CATALOG)).thenReturn(selected);
    org.mockito.Mockito.when(pins.current(ACTOR.tenantId())).thenReturn(view);
    var dynamic = new DiscoveryAssessmentService(db,json,new ReviewBatchProperties(true,10,
        java.time.Duration.ofHours(1),1024),ontology,rdf);
    dynamic.configure(transactions,Optional.of(pins));
    var batch = OntopiaSnapshot.sha256(key().getBytes(StandardCharsets.UTF_8));
    var candidate = new CandidateRef(null,null,member.revision());
    var receipts = new ArrayList<Assessment>();
    for (String id : List.of("IDENTITY","INTEGER_V1")) {
      boolean typed = id.equals("INTEGER_V1");
      var args = json.createObjectNode();
      if (typed) args.set("proofHash",vector.get("proofHash"));
      var request = new AssessRequest(batch,1L,candidate,new Target(0,ROW_CLASS,List.of(member.iri()),new Transform(id,1,args)));
      var type = typed ? DataType.INTEGER : DataType.STRING;
      var target = new TargetProfile(0,ROW_CLASS,type,3L,0L,null);
      var fields = new TreeMap<String,Object>(Map.of("ordinal",0,"subjectRef",ROW_CLASS,"dataType",type,
          "nonNullCount",3,"invalidCount",0));
      var context = new AssessContext(profile,CATALOG,ROW_CLASS,OntopiaSnapshot.sha256(json.writeValueAsBytes(fields)),target,null,null);
      var receipt = dynamic.assess(ACTOR,AUTHORITY,() -> AUTHORITY,request,context);
      assertThat(dynamic.assess(ACTOR,AUTHORITY,() -> AUTHORITY,request,context)).isEqualTo(receipt);
      if (typed) {
        assertThat(db.sql("select expected_revision from ouf_sem.csv_reader_practice where pin_hash=:pin")
            .param("pin",selected.pinHash()).query(Long.class).single()).isEqualTo(1L);
        var foreign = new AssessRequest(batch,2L,candidate,request.target());
        assertThatThrownBy(() -> dynamic.assess(ACTOR,AUTHORITY,() -> AUTHORITY,foreign,context)).hasMessage(STALE);
        // The revision is fixed for the whole practice: an expired receipt must give way, more than once.
        for (int round=0; round<2; round++) {
          var previous = receipt;
          db.sql("alter table ouf_sem.discovery_assessment disable trigger user").update();
          db.sql("update ouf_sem.discovery_assessment set expires_at=clock_timestamp()-interval '1 second' where analysis_id=:a")
              .param("a",batch).update();
          db.sql("alter table ouf_sem.discovery_assessment enable trigger user").update();
          Callable<Assessment> again = () -> dynamic.assess(ACTOR,AUTHORITY,() -> AUTHORITY,request,context);
          try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(again);
            var second = pool.submit(again);
            receipt = first.get(20,TimeUnit.SECONDS);
            assertThat(second.get(20,TimeUnit.SECONDS)).isEqualTo(receipt);
          }
          assertThat(receipt.assessRef()).isNotEqualTo(previous.assessRef());
          assertThat(receipt.expiresAt()).isAfter(java.time.Instant.now());
          assertThat(again.call()).isEqualTo(receipt);
        }
        // A permission changed after the verification: the same question gets a new receipt at once.
        var earlier = receipt;
        var changed = new DiscoveryAssessmentService.AuthorityGeneration(AUTHORITY.bundleId(),AUTHORITY.version()+1,
            "b".repeat(64));
        Callable<Assessment> renewed = () -> dynamic.assess(ACTOR,changed,() -> changed,request,context);
        try (var pool = Executors.newFixedThreadPool(2)) {
          var first = pool.submit(renewed);
          var second = pool.submit(renewed);
          receipt = first.get(20,TimeUnit.SECONDS);
          assertThat(second.get(20,TimeUnit.SECONDS)).isEqualTo(receipt);
        }
        assertThat(receipt.assessRef()).isNotEqualTo(earlier.assessRef());
        assertThat(renewed.call()).isEqualTo(receipt);
        assertThatThrownBy(() -> dynamic.assess(ACTOR,AUTHORITY,() -> changed,request,context)).hasMessage(STALE);
      }
      receipts.add(receipt);
    }
    assertThat(receipts.getLast().verdict()).isEqualTo(Verdict.FIT);
    assertThat(receipts.getFirst().bindingHash()).isNotEqualTo(receipts.getLast().bindingHash());
    assertThat(receipts.getFirst().assessRef()).isNotEqualTo(receipts.getLast().assessRef());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"ouf.csv-reader-proofs.v1,DATE_ISO_V1,0","ouf.csv-reader-proofs.v2,DATE_ISO_V1,0",
      "ouf.csv-reader-proofs.v2,DATE_DMY_V1,0","ouf.csv-reader-proofs.v3,DATE_DMY_V1,1"})
  void aDayInAUnionOfDatatypesGetsAReceiptThatAnEarlierRefusalNeverBlocks(String contract, String reader, int invalid) throws Exception {
    var member = importRange("[ <http://www.w3.org/2002/07/owl#unionOf> (<%1$sdate> <%1$sdateTime> <%1$stime>) ]"
        .formatted("http://www.w3.org/2001/XMLSchema#"));
    UUID set = publish(member.revision(),key());
    var pins = org.mockito.Mockito.mock(RowModelPins.class);
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("release",set,"sha256:"+CATALOG),ontology.generation());
    var transport = json.createObjectNode().put("contract",contract);
    var column = transport.putArray("columns").addObject().put("nonNullCount",120).put("columnHash","sha256:"+"e".repeat(64));
    var proof = column.putObject(reader).put("validCount",120-invalid).put("invalidCount",invalid);
    if (reader.equals("DATE_DMY_V1")) proof.put("ambiguousCount",invalid > 0 ? 0 : 120);
    if (invalid > 0) column.put("partial",true);
    String pin = "sha256:"+OntopiaSnapshot.sha256(key().getBytes(StandardCharsets.UTF_8));
    // Without the automatic rules the outcome is still the one of the earlier version, under the same pin.
    var before = DiscoveryFixtures.typed(view,ontology,pin,transport);
    var after = DiscoveryFixtures.typed(view,new TableOntology(mirror,true,Map.of()),pin,transport);
    var profile = new Profile(key(),1,"table:0",PROFILE.schemaHash(),PROFILE.profileDigest());
    org.mockito.Mockito.when(pins.current(ACTOR.tenantId())).thenReturn(view);
    var dynamic = new DiscoveryAssessmentService(db,json,new ReviewBatchProperties(true,10,
        java.time.Duration.ofHours(1),1024),ontology,rdf);
    dynamic.configure(transactions,Optional.of(pins));
    var batch = OntopiaSnapshot.sha256(key().getBytes(StandardCharsets.UTF_8));
    var args = json.createObjectNode().put("proofHash",DiscoveryFixtures.digest(before));
    var request = new AssessRequest(batch,1L,new CandidateRef(null,null,member.revision()),
        new Target(0,ROW_CLASS,List.of(member.iri()),new Transform(reader,1,args)));
    var target = new TargetProfile(0,ROW_CLASS,DataType.DATE,120L,(long)invalid,null);
    var fields = new TreeMap<String,Object>(Map.of("ordinal",0,"subjectRef",ROW_CLASS,"dataType",DataType.DATE,
        "nonNullCount",120,"invalidCount",invalid));
    var context = new AssessContext(profile,CATALOG,ROW_CLASS,OntopiaSnapshot.sha256(json.writeValueAsBytes(fields)),target,null,null);
    var receipts = new ArrayList<Assessment>();
    for (var selected : List.of(before,after,before,after)) {
      org.mockito.Mockito.when(pins.discovery(ACTOR.tenantId(),profile,CATALOG)).thenReturn(selected);
      receipts.add(dynamic.assess(ACTOR,AUTHORITY,() -> AUTHORITY,request,context));
    }
    assertThat(receipts.subList(2,4)).isEqualTo(receipts.subList(0,2));
    assertThat(receipts).extracting(Assessment::verdict).startsWith(Verdict.INSUFFICIENT_EVIDENCE,Verdict.FIT);
    assertThat(receipts.subList(0,2)).extracting(r -> db.sql("select binding->>'rules' from ouf_sem.discovery_assessment where assess_ref=:ref")
        .param("ref",r.assessRef()).query(String.class).single())
        .containsExactly("d129-assess-csv-typed-v1","d129-assess-csv-typed-v2");
    var adopter = new ProposalCommandService(db,json,null,null,governance,interchange,null,null,null,null,null,dynamic);
    adopter.assessmentTransactions(transactions);
    var current = new CurrentContext(profile.profileDigest(),CATALOG,ROW_CLASS);
    assertThat(adopter.adoptAssessed(ACTOR,key(),batch,receipts.get(1).assessRef(),current,AUTHORITY,() -> AUTHORITY))
        .containsEntry("revisionId",member.revision().toString()).containsEntry("status","ACTIVE");
    // The verified union is read only with the rules that admitted it.
    org.mockito.Mockito.when(pins.discovery(ACTOR.tenantId(),profile,CATALOG)).thenReturn(before);
    assertThatThrownBy(() -> adopter.adoptAssessed(ACTOR,key(),batch,receipts.get(1).assessRef(),current,AUTHORITY,() -> AUTHORITY))
        .hasMessage(STALE);
  }

  @Test void textInAnAddressRangeGetsAReceiptThatAnEarlierRefusalNeverBlocks() throws Exception {
    var member = importRange("<http://www.w3.org/2001/XMLSchema#anyURI>");
    UUID set = publish(member.revision(),key());
    var pins = DiscoveryFixtures.livePins();
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("release",set,"sha256:"+CATALOG),ontology.generation());
    var transport = json.createObjectNode();
    transport.putArray("columns");
    String pin = "sha256:"+OntopiaSnapshot.sha256(key().getBytes(StandardCharsets.UTF_8));
    var before = DiscoveryFixtures.typed(view,ontology,pin,transport);
    var after = DiscoveryFixtures.typed(view,new TableOntology(mirror,true,Map.of()),pin,transport);
    var profile = new Profile(key(),1,"table:0",PROFILE.schemaHash(),PROFILE.profileDigest());
    org.mockito.Mockito.when(pins.current(ACTOR.tenantId())).thenReturn(view);
    var dynamic = new DiscoveryAssessmentService(db,json,new ReviewBatchProperties(true,10,
        java.time.Duration.ofHours(1),1024),ontology,rdf);
    dynamic.configure(transactions,Optional.of(pins));
    var batch = OntopiaSnapshot.sha256(key().getBytes(StandardCharsets.UTF_8));
    var request = new AssessRequest(batch,1L,new CandidateRef(null,null,member.revision()),
        new Target(0,ROW_CLASS,List.of(member.iri()),new Transform("IDENTITY",1,json.createObjectNode())));
    var target = new TargetProfile(0,ROW_CLASS,DataType.STRING,120L,0L,null);
    var fields = new TreeMap<String,Object>(Map.of("ordinal",0,"subjectRef",ROW_CLASS,"dataType",DataType.STRING,
        "nonNullCount",120,"invalidCount",0));
    var context = new AssessContext(profile,CATALOG,ROW_CLASS,OntopiaSnapshot.sha256(json.writeValueAsBytes(fields)),target,null,null);
    var receipts = new ArrayList<Assessment>();
    for (var selected : List.of(before,after,before,after)) {
      org.mockito.Mockito.when(pins.discovery(ACTOR.tenantId(),profile,CATALOG)).thenReturn(selected);
      receipts.add(dynamic.assess(ACTOR,AUTHORITY,() -> AUTHORITY,request,context));
    }
    assertThat(receipts.subList(2,4)).isEqualTo(receipts.subList(0,2));
    assertThat(receipts).extracting(Assessment::verdict).startsWith(Verdict.INCOMPATIBLE,Verdict.FIT);
    assertThat(receipts.get(1).evidence()).extracting(Evidence::code).contains("TEXT_IN_ANY_URI");
    assertThat(receipts.subList(0,2)).extracting(r -> db.sql("select binding->>'rules' from ouf_sem.discovery_assessment where assess_ref=:ref")
        .param("ref",r.assessRef()).query(String.class).single())
        .containsExactly("d129-assess-v2","d129-assess-v8");
    var adopter = new ProposalCommandService(db,json,null,null,governance,interchange,null,null,null,null,null,dynamic);
    adopter.assessmentTransactions(transactions);
    var current = new CurrentContext(profile.profileDigest(),CATALOG,ROW_CLASS);
    assertThat(adopter.adoptAssessed(ACTOR,key(),batch,receipts.get(1).assessRef(),current,AUTHORITY,() -> AUTHORITY))
        .containsEntry("revisionId",member.revision().toString()).containsEntry("status","ACTIVE");
    // The receipt is read only with the rules that admitted it.
    org.mockito.Mockito.when(pins.discovery(ACTOR.tenantId(),profile,CATALOG)).thenReturn(before);
    assertThatThrownBy(() -> adopter.adoptAssessed(ACTOR,key(),batch,receipts.get(1).assessRef(),current,AUTHORITY,() -> AUTHORITY))
        .hasMessage(STALE);
  }

  @Test void manifestMembershipAndStableAssessmentUnderContention() throws Exception {
    var member = importProperty();
    var other = importProperty();
    assertThat(assessments.rowClasses(new RowClassesRequest(key(), PROFILE, CATALOG,
        new ProfileSummary(1L, List.of(new Column(0, "Region", DataType.STRING, 1L))), List.of()))
        .catalogHash()).isNull();
    String analysis = "a".repeat(64);
    publish(member.revision(), key());
    String iri = CLV + "Region";
    var cls = seed(ontology.csvCandidate(iri,"CLASS"), "Regione");
    var adoptedClass = commands.adopt(ACTOR,key(),cls.requestId(),cls.candidateId());
    UUID classRevision = UUID.fromString(adoptedClass.get("revisionId").toString());
    UUID set = publish(classRevision, key());
    publish(other.revision(), key());
    var pins = org.mockito.Mockito.mock(RowModelPins.class);
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("release", set, "sha256:" + CATALOG), ontology.generation());
    var selected = new RowModelPins.Selection(view, ontology, "sha256:" + "f".repeat(64));
    var profile = new Profile(key(), 1, "table:0", PROFILE.schemaHash(), PROFILE.profileDigest());
    org.mockito.Mockito.when(pins.discovery(ACTOR.tenantId(), profile, CATALOG)).thenReturn(selected);
    org.mockito.Mockito.when(pins.current(ACTOR.tenantId())).thenReturn(view);
    var dynamic = new DiscoveryAssessmentService(db, json, new ReviewBatchProperties(true, 10,
        java.time.Duration.ofHours(1), 1024), ontology, rdf);
    dynamic.configure(transactions, Optional.of(pins));
    var target = new TargetProfile(0, ROW_CLASS, DataType.STRING, 2L, 0L, null);
    var digest = OntopiaSnapshot.sha256(("{\"dataType\":\"STRING\",\"invalidCount\":0,\"nonNullCount\":2,"
        + "\"ordinal\":0,\"subjectRef\":\"" + ROW_CLASS + "\"}").getBytes(StandardCharsets.UTF_8));
    var context = new AssessContext(profile, CATALOG, ROW_CLASS, digest, target, null, null);
    var transform = new Transform("IDENTITY", 1, json.createObjectNode());
    var request = new AssessRequest(analysis, 1L, new CandidateRef(null, null, member.revision()),
        new Target(0, ROW_CLASS, List.of(member.iri()), transform));
    Callable<Assessment> work = () -> dynamic.assess(ACTOR, AUTHORITY, () -> AUTHORITY, request, context);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(work);
      var second = pool.submit(work);
      var receipt = first.get(20, TimeUnit.SECONDS);
      assertThat(receipt.verdict()).isEqualTo(Verdict.FIT);
      assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(receipt);
      assertThat(work.call()).isEqualTo(receipt);
    }
    var adopter = new ProposalCommandService(db, json, null, null, governance, interchange, null, null,
        null, null, null, dynamic);
    adopter.assessmentTransactions(transactions);
    var fit = work.call();
    var current = new CurrentContext(profile.profileDigest(), CATALOG, ROW_CLASS);
    String command = key();
    var adopted = adopter.adoptAssessed(ACTOR, command, analysis, fit.assessRef(), current, AUTHORITY, () -> AUTHORITY);
    assertThat(adopted).containsEntry("origin", "PUBLISHED").containsEntry("targetOrdinal", 0)
        .containsEntry("bindingHash", fit.bindingHash()).containsEntry("publicationSetId", set.toString()).hasSize(13);
    var reconciled = adopter.receipt(ACTOR.tenantId(), ACTOR.subjectId(), command);
    assertThat(reconciled).containsEntry("operation", "ADOPT").containsEntry("result", adopted)
        .containsEntry("historicalSnapshot", true).containsEntry("ownerStateMustBeRechecked", true);
    var stored = db.sql("""
        select result_json::text from ouf_sem.proposal_command_receipt
        where tenant_id=:tenant and principal_id=:principal and idempotency_key=:key
        """).param("tenant", ACTOR.tenantId()).param("principal", ACTOR.subjectId()).param("key", command)
        .query(String.class).single();
    assertThat(json.readTree(stored).size()).isEqualTo(16);
    assertThat(adopter.adoptAssessed(ACTOR, command, analysis, fit.assessRef(), current, AUTHORITY, () -> AUTHORITY))
        .isEqualTo(adopted);
    var changed = new AssessRequest(analysis, 1L, request.candidate(), new Target(0, ROW_CLASS,
        request.target().path(), new Transform("identity", 1, json.createObjectNode())));
    assertThatThrownBy(() -> dynamic.assess(ACTOR, AUTHORITY, () -> AUTHORITY, changed, context))
        .hasMessage("IDEMPOTENCY_KEY_REUSE");
    var foreign = new AssessRequest(analysis, 1L, new CandidateRef(null, null, other.revision()),
        new Target(0, ROW_CLASS, List.of(other.iri()), transform));
    assertThatThrownBy(() -> dynamic.assess(ACTOR, AUTHORITY, () -> AUTHORITY, foreign, context))
        .hasMessage("SEM_ASSESS_PUBLISHED_TERM_NOT_FOUND");
    var reads = new SemanticReadService(db, json, 262144);
    var exact = reads.exact(member.iri(), member.revision(), set);
    assertThat(json.valueToTree(exact).properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
        "semanticId", "semanticVersion", "revisionId", "publicationSetId", "artifactType", "status");
    assertThatThrownBy(() -> reads.exact(other.iri(), other.revision(), set)).isInstanceOf(NoSuchElementException.class);
    var published = dynamic.rowClasses(ACTOR, new RowClassesRequest(analysis, profile, CATALOG,
        new ProfileSummary(2L, List.of(new Column(0, "Region", DataType.STRING, 2L))), List.of()));
    assertThat(published.candidates()).anyMatch(c -> new PublicationRef(iri, "1.0.0", classRevision, set)
        .equals(c.publicationRef()));
    var classes = dynamic.rowClasses(ACTOR, new RowClassesRequest(analysis, profile, CATALOG,
        new ProfileSummary(2L, List.of(new Column(0, "Sede", DataType.STRING, 2L))), List.of(ROW_CLASS)));
    assertThat(classes.catalogHash()).isEqualTo(CATALOG);
    assertThat(classes.candidates()).anyMatch(c -> c.classRef().equals(ROW_CLASS) && c.publicationRef() == null);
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

  private ImportedProperty importProperty() { return importProperty("string"); }

  private ImportedProperty importProperty(String datatype) {
    return importRange("<http://www.w3.org/2001/XMLSchema#"+datatype+">");
  }

  private ImportedProperty importRange(String range) {
    String namespace = "https://example.test/imported/";
    String local = "property-" + key();
    String iri = namespace + local;
    byte[] turtle = """
        <%s> a <http://www.w3.org/2002/07/owl#DatatypeProperty> ;
          <http://www.w3.org/2000/01/rdf-schema#domain> <%s> ;
          <http://www.w3.org/2000/01/rdf-schema#range> %s .
        """.formatted(iri, ROW_CLASS, range).getBytes(StandardCharsets.UTF_8);
    var draft = interchange.importDraft(iri, "PROPERTY", namespace, local, "owner", "authority", "1.0.0",
        "text/turtle", turtle, ACTOR.subjectId());
    return new ImportedProperty(labelImportedFixture(draft), iri);
  }

  private UUID labelImportedFixture(Map<String,Object> draft) {
    var revision = (UUID) draft.get("revisionId");
    db.sql("update ouf_sem.artifact_revision set label_json = '{\"it\": \"Termine di prova\"}' where revision_id = ?")
        .param(revision).update();
    return revision;
  }

  private Map<String,Object> adopt(String analysis, Assessment receipt, String key) {
    return commands.adoptAssessed(ACTOR, key, analysis, receipt.assessRef(), CURRENT, AUTHORITY, () -> AUTHORITY);
  }

  private CandidateRef seed(String search, String localName) {
    var term = mirror.search(new Query("PROPERTY", search, List.of("it"))).stream()
        .filter(result -> result.canonicalUri().equals(CLV + localName)).findFirst().orElseThrow();
    return seed(term,search);
  }

  private CandidateRef seed(it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate term, String search) {
    UUID request = UUID.randomUUID(), candidate = UUID.randomUUID();
    DiscoveryFixtures.completed(db,frameService,request,term.artifactType(),search,SemanticDiscoveryDelegation.jobSubject(ACTOR,json));
    db.sql("""
        insert into ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,canonical_uri,source_location,
          artifact_type,provider_trust,score,normalized_payload,content_hash,media_type,content_bytes,ontology_rdf,ontology_sha256,expires_at,discovery_labels)
        values(:candidate,:request,:provider,:iri,:source,:kind,'HIGH',1,'{}',:hash,:media,:bytes,:ontology,:companion,
          clock_timestamp()+interval '1 hour',cast(:labels as jsonb))
        """).param("candidate", candidate).param("request", request).param("provider", mirror.providerId())
        .param("iri", term.canonicalUri()).param("source", term.sourceLocation()).param("hash", OntopiaSnapshot.sha256(term.content()))
        .param("media", term.mediaType()).param("bytes", term.content()).param("ontology", term.ontologyProvenance())
        .param("companion", OntopiaSnapshot.sha256(term.ontologyProvenance())).param("kind",term.artifactType())
        .param("labels",json.valueToTree(term.labels()).toString()).update();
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
        String metadata = """
            clv:coordinateSystem <http://purl.org/dc/terms/publisher> <https://example.test/ontology-owner> .
            clv:Region <http://purl.org/dc/terms/publisher> <https://example.test/ontology-owner> .
            """;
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
          org.springframework.util.FileSystemUtils.deleteRecursively(temp);
        }
      }
    }
  }
}

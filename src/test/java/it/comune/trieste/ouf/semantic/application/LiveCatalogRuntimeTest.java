package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.*;
import it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"ouf.semantic.row-model.live-catalog=true",
    "ouf.semantic.review-batch.enabled=true", "ouf.semantic.discovery-worker.enabled=false",
    "ouf.semantic.providers.catalogs=", "ouf.authorization.ths.public-origin=https://ths.example.test"})
class LiveCatalogRuntimeTest extends IsolatedDiscoveryContext {
  private static final String NS = "https://w3id.org/italia/onto/Orbite/";
  private static final String TENANT = "tenant-a", ACTOR = "mapper", ANALYSIS = "a".repeat(64);
  private static final PrincipalContext HUMAN = new PrincipalContext(ACTOR, TENANT, PrincipalContext.ActorType.HUMAN,
      "gateway", "1", "issuer", "audience", Set.of("ouf.semantic.discovery"));
  private static final DiscoveryAssessmentService.AuthorityGeneration AUTH =
      new DiscoveryAssessmentService.AuthorityGeneration("fixture", 1, "b".repeat(64));
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  @Autowired ProposalCommandService commands;
  @Autowired GovernanceService governance;
  @Autowired ReviewBatchGovernance ths;
  @Autowired DiscoveryAssessmentService discovery;
  @Autowired CandidateAdoptionService adoption;
  @Autowired SemanticReadService reads;
  @Autowired PublishedBatchSearch search;
  @Autowired ObjectMapper json;
  @TempDir Path temp;
  private static String key() { return UUID.randomUUID().toString(); }
  private static UUID id(Object value) { return UUID.fromString(value.toString()); }

  @Autowired DiscoveryService worker;

  private static RowModelRemote.Authority proofReader() {
    var reader=mock(RowModelRemote.Authority.class);
    var actor=mock(PrincipalContext.class);
    when(actor.tenantId()).thenReturn(TENANT);
    when(reader.actor()).thenReturn(actor);
    when(reader.generation()).thenReturn(AUTH);
    return reader;
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void proofSurvivesRestartAnd26HoursButNeverCertifiesMissingPagesOrCancelledJobs() throws Exception {
    absence(false);
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void absenceRequiresRenewingOnlyExpiredNegatives() throws Exception {
    absence(true);
  }

  private void absence(boolean withCandidate) throws Exception {
    var query=((com.fasterxml.jackson.databind.node.ObjectNode)CsvDiscoveryProofTest.fixture().get("completeQuery"))
        .put("tenantId",TENANT);
    var set=id(query.get("publicationSetId").asText());
    var pins=mock(RowModelPins.class);
    when(pins.live()).thenReturn(true);
    when(pins.current(TENANT)).thenReturn(new RowModelCatalog.View(new RowModelCatalog.Catalog("1",set,"sha256:"+ANALYSIS),"v"));
    var reader=proofReader();
    var body=json.writeValueAsBytes(query);
    var context=ExternalCandidateEvidenceTest.context("colore");
    var policy=JSON.createObjectNode().put("frameDigest",worker.configurationDigest())
        .put("frameGeneration",worker.requireActiveFrame()).put("publicationSetId",set.toString())
        .put("residualHash",hash(JSON.valueToTree(context)));
    policy.set("discoveryContext",JSON.valueToTree(context));
    policy.putArray("admittedProviderIds").add("ONTOPIA_MIRROR").add("catalog-a");
    var job=UUID.randomUUID();
    db.update("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject,
          provider_policy,created_at,recovery_state,next_attempt_at,attempt_count,budget_started_at,budget_deadline)
        values(?,'PROPERTY','colore','PENDING',?,cast(? as jsonb),clock_timestamp()-interval '26 hours',
          'RETRY_WAIT',clock_timestamp()+interval '10 minutes',128,clock_timestamp()-interval '26 hours',
          clock_timestamp()-interval '2 hours')
        """,job,SemanticDiscoveryDelegation.jobSubject(HUMAN,json),policy.toString());
    discovery.configure(tx.getTransactionManager(),Optional.of(pins));
    assertThatThrownBy(()->discovery.csvProof(body,reader)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    var restarted=new DiscoveryAssessmentService(org.springframework.jdbc.core.simple.JdbcClient.create(db),json,
        new ReviewBatchProperties(true,10,Duration.ofMinutes(15),100),null,null);
    restarted.configure(tx.getTransactionManager(),Optional.of(pins));
    restarted.sources(worker);
    assertThatThrownBy(()->restarted.csvProof(body,reader)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    db.update("""
        update ouf_sem.discovery_request set state='SUCCEEDED',recovery_state='ACTIVE',completed_at=clock_timestamp()
        where request_id=?
        """,job);
    db.update("""
        insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
        select request_id,'DISCOVERY_COMPLETED',created_by_subject,'DISCOVERY_REQUEST',request_id::text,
          jsonb_build_object('completedCandidateCount',cast(? as integer),
            'sourceProviderIds','["ONTOPIA_MIRROR","catalog-a"]'::jsonb)
        from ouf_sem.discovery_request where request_id=?
        """,withCandidate?1:0,job);
    if(withCandidate){
      negativeReceipts(job,restarted,body,reader);
      return;
    }
    assertThat(read(restarted.csvProof(body,reader))).isEqualTo(JSON.createObjectNode()
        .put("requestHash",hash(query)).put("complete",true));
    db.update("update ouf_sem.discovery_request set provider_policy=provider_policy-'publicationSetId' where request_id=?",job);
    assertThatThrownBy(()->restarted.csvProof(body,reader)).isInstanceOf(RowModelRemote.Stale.class);
    assertThatThrownBy(()->restarted.csvProof(json.writeValueAsBytes(query.deepCopy().put("classificationGeneration",4)),reader))
        .isInstanceOf(SecurityException.class);
    db.update("update ouf_sem.discovery_request set provider_policy=cast(? as jsonb) where request_id=?",policy.toString(),job);
    var original=pins.current(TENANT);
    var changed=new RowModelCatalog.View(new RowModelCatalog.Catalog("2",UUID.randomUUID(),"sha256:"+ANALYSIS),"v2");
    when(pins.current(TENANT)).thenReturn(original,changed,original);
    assertThatThrownBy(()->restarted.csvProof(body,reader)).isInstanceOf(RowModelRemote.Stale.class);
    for(String patch:List.of("{\"noCandidateReason\":\"SEARCH_INCOMPLETE\"}","{\"truncated\":true}",
        "{\"catalogWaits\":{\"catalog-a\":\"RETRY_WAIT\"}}","{\"remainingProviders\":[\"catalog-a\"]}")){
      db.update("update ouf_sem.discovery_request set provider_policy=cast(? as jsonb)||cast(? as jsonb) where request_id=?",
          policy.toString(),patch,job);
      var result=assertThatThrownBy(()->restarted.csvProof(body,reader));
      if(patch.contains("SEARCH_INCOMPLETE") || patch.contains("truncated"))
        result.isInstanceOf(GovernanceService.Conflict.class).hasMessage("SEARCH_INCOMPLETE");
      else result.isInstanceOf(CsvDiscoveryProof.Wait.class);
    }
    db.update("update ouf_sem.discovery_request set provider_policy=cast(? as jsonb) where request_id=?",policy.toString(),job);
    db.update("insert into ouf_sem.discovery_candidate_page_head(request_id,candidate_count) values(?,1)",job);
    assertThatThrownBy(()->restarted.csvProof(body,reader)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    db.update("update ouf_sem.discovery_request set state='CANCELLED',recovery_state='CANCELLED' where request_id=?",job);
    assertThatThrownBy(()->restarted.csvProof(body,reader)).isInstanceOf(SecurityException.class);
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void externalColumnKeepsCandidateIdentityAndRequiresHumanPublication() throws Exception {
    var row=NS+"Occultazione";
    var set=publishClass("Occultazione");
    var ontology=new TableOntology(RowModelMirror.load(temp.resolve("external"),LiveCatalogTest.TURTLE),true);
    var view=new RowModelCatalog.View(new RowModelCatalog.Catalog("v1",set,"sha256:"+ANALYSIS),ontology.generation());
    var pins=mock(RowModelPins.class);
    var selected=new RowModelPins.Selection(view,ontology,"sha256:"+"9".repeat(64));
    var profile=new Profile(key(),1,"table:0","b".repeat(64),"d".repeat(64));
    when(pins.live()).thenReturn(true);
    when(pins.discovery(TENANT,profile,ANALYSIS)).thenReturn(selected);
    when(pins.current(TENANT)).thenReturn(view);
    discovery.configure(tx.getTransactionManager(),Optional.of(pins));
    var scope=SemanticDiscoveryDelegation.jobSubject(HUMAN,json);
    var target=new TargetProfile(1,row,DataType.STRING,3L,0L,null);
    var fields=JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(target);
    fields.remove("valueClassRef");
    var context=new AssessContext(profile,ANALYSIS,row,hash(fields).substring(7),target,null,null);
    var current=new CurrentContext(profile.profileDigest(),ANALYSIS,row);
    String iri=ExternalCandidateEvidenceTest.IRI, provider=ExternalCandidateEvidenceTest.PROVIDER;
    var name=ExternalCandidateEvidenceTest.NAME;
    var rdf=ExternalCandidateEvidenceTest.RDF.replace(ExternalCandidateEvidenceTest.ROW,row);
    var digest=DiscoveryJobService.hash(rdf);
    var id=UUID.randomUUID();
    var candidate=UUID.randomUUID();
    var policy=Map.of("frameDigest",worker.configurationDigest(),"frameGeneration",worker.requireActiveFrame(),
        "discoveryContext",ExternalCandidateEvidenceTest.context("colore"),"admittedProviderIds",List.of(provider),
        "residualHash",hash(JSON.valueToTree(ExternalCandidateEvidenceTest.context("colore"))));
    db.update("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject,
          provider_policy,completed_at) values(?,'PROPERTY','colore','SUCCEEDED',?,cast(? as jsonb),clock_timestamp())
        """,id,scope,json.writeValueAsString(policy));
    db.update("""
        insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
        values(?,'DISCOVERY_COMPLETED',?,'DISCOVERY_REQUEST',?,cast(? as jsonb))
        """,id,scope,id.toString(),json.writeValueAsString(Map.of("sourceProviderIds",List.of(provider),"completedCandidateCount",1)));
    db.update("""
        insert into ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,provider_name,canonical_uri,source_location,
          artifact_type,provider_trust,score,normalized_payload,content_bytes,content_hash,media_type,
          discovery_labels,expires_at,provenance)
        values(?,?,?,?,?,?,'PROPERTY','HIGH',0.9,'{}',?,?,'text/turtle','{"it":"Colore"}',
          clock_timestamp()+interval '1 hour',cast(? as jsonb))
        """,candidate,id,provider,name,iri,iri,rdf.getBytes(java.nio.charset.StandardCharsets.UTF_8),digest,
        json.writeValueAsString(List.of(Map.of("providerId",provider,"providerName",name,"providerTrust","HIGH",
            "sourceLocation",iri,"rdfSha256",digest))));
    var request=new AssessRequest(ANALYSIS,4L,new CandidateRef(id,candidate,null),
        new Target(1,row,List.of(iri),new Transform("IDENTITY",1,JSON.createObjectNode())));
    var configured=mock(DiscoveryService.class);
    when(configured.configurationDigest()).thenReturn(worker.configurationDigest());
    when(configured.requireActiveFrame()).thenReturn(worker.requireActiveFrame());
    when(configured.admitsExternal(provider,name,"HIGH",iri)).thenReturn(true);
    assertThatThrownBy(()->adoption.adopt(id,candidate,scope,ACTOR,TENANT,null))
        .hasMessage("SEM_ASSESS_FIT_REQUIRED");
    discovery.sources(configured);
    try {
      var fit=discovery.assess(HUMAN,AUTH,()->AUTH,request,context);
      assertThat(fit.verdict()).isEqualTo(Verdict.FIT);
      assertThat(fit.evidence()).extracting(Evidence::code).contains("EXTERNAL_RELEASE_VERIFIED");
      assertThat(fit.terms().getFirst().published().publicationSetId()).isEqualTo(set);
      assertThat(fit.terms().getLast().published()).isNull();
      assertThat(fit.terms().getLast().assessRef()).isEqualTo(fit.assessRef());
      var query=((com.fasterxml.jackson.databind.node.ObjectNode)CsvDiscoveryProofTest.fixture().get("query"))
          .put("tenantId",TENANT).put("publicationSetId",set.toString()).put("requestId",id.toString())
          .put("candidateId",candidate.toString()).put("assessRef",fit.assessRef().toString()).put("bindingHash",fit.bindingHash());
      var reader=proofReader();
      var body=json.writeValueAsBytes(query);
      var proof=read(discovery.csvProof(body,reader));
      assertThat(proof.path("requestHash").asText()).isEqualTo(hash(query));
      assertThat(proof.get("assessment")).isEqualTo(json.readTree(json.writeValueAsBytes(fit)));
      assertThat(proof.get("context")).isEqualTo(json.readTree(json.writeValueAsBytes(current)));
      assertThat(proof.get("definition").asText()).isEqualTo("Colore dell'oggetto.");
      assertThat(read(discovery.csvProof(body,reader))).isEqualTo(proof);
      for(String field:List.of("tenantId","operationId","classificationGeneration","evidenceHash","requestId",
          "candidateId","assessRef","bindingHash","publicationSetId")){
        var wrong=query.deepCopy();
        switch(field){
          case "tenantId" -> wrong.put(field,"other");
          case "classificationGeneration" -> wrong.put(field,4);
          case "evidenceHash" -> wrong.put(field,"sha256:"+"0".repeat(64));
          case "bindingHash" -> wrong.put(field,"0".repeat(64));
          default -> wrong.put(field,key());
        }
        assertThatThrownBy(()->discovery.csvProof(json.writeValueAsBytes(wrong),reader))
            .as(field).isInstanceOf(SecurityException.class);
      }
      when(pins.current(TENANT)).thenReturn(new RowModelCatalog.View(
          new RowModelCatalog.Catalog("v2",UUID.randomUUID(),view.catalog().hash()),view.generation()));
      assertThatThrownBy(()->discovery.csvProof(body,reader)).isInstanceOf(RowModelRemote.Stale.class);
      when(pins.current(TENANT)).thenReturn(view);
      db.update("update ouf_sem.discovery_assessment set expires_at=clock_timestamp()-interval '1 second' where assess_ref=?",
          fit.assessRef());
      assertThatThrownBy(()->discovery.csvProof(body,reader)).isInstanceOf(SecurityException.class);
      db.update("update ouf_sem.discovery_assessment set expires_at=? where assess_ref=?",
          fit.expiresAt().atOffset(ZoneOffset.UTC),fit.assessRef());
      db.update("update ouf_sem.discovery_candidate set expires_at=clock_timestamp()-interval '1 second' where candidate_id=?",candidate);
      assertThatThrownBy(()->discovery.csvProof(body,reader)).isInstanceOfSatisfying(GovernanceService.Conflict.class,
          error->assertThat(error.reason()).isEqualTo("ASSESS_RECEIPT_EXPIRED"));
      db.update("update ouf_sem.discovery_candidate set expires_at=clock_timestamp()+interval '1 hour' where candidate_id=?",candidate);
      assertThat(db.queryForObject("select count(*) from ouf_sem.discovery_assessment where binding #>> '{request,candidate,requestId}'=?",
          Integer.class,id.toString())).isEqualTo(2);
      assertThatThrownBy(()->discovery.requireFit(fit.assessRef(),ANALYSIS,"other",current,TENANT,selected,AUTH,()->AUTH))
          .isInstanceOf(NoSuchElementException.class);
      var command=key();
      var draft=commands.adoptAssessed(HUMAN,command,ANALYSIS,fit.assessRef(),current,AUTH,()->AUTH);
      assertThat(draft).containsEntry("status","DRAFT").containsEntry("origin","DISCOVERY")
          .containsEntry("candidateId",candidate.toString()).doesNotContainKey("publicationSetId");
      assertThat(commands.adoptAssessed(HUMAN,command,ANALYSIS,fit.assessRef(),current,AUTH,()->AUTH)).isEqualTo(draft);
      assertThat(db.queryForObject("select count(*) from ouf_sem.semantic_publication_member where semantic_id=?",Integer.class,iri)).isZero();
      assertThatThrownBy(()->discovery.requireCurrentPublication(id(draft.get("revisionId")),set))
          .hasMessage("SEM_ASSESS_BINDING_STALE");
      assertThatThrownBy(()->discovery.fenceAtCommit(AUTH,()->AUTH,Instant.EPOCH)).hasMessage("SEM_ASSESS_BINDING_STALE");
    } finally {discovery.sources(worker);}
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void csvLocalMatchesStayInTheServedPublication() throws Exception {
    var first=publishClass("Primo");
    publishClass("Secondo");
    var catalog=mock(RowModelCatalog.class);
    var release=mock(RowModelCatalog.Release.class);
    when(release.view()).thenReturn(new RowModelCatalog.View(new RowModelCatalog.Catalog("1",first,"sha256:"+ANALYSIS),"v"));
    when(catalog.snapshot()).thenReturn(release);
    var factory=new org.springframework.beans.factory.support.StaticListableBeanFactory();
    factory.addBean("catalog",catalog);
    var service=spy(new DiscoveryService(org.springframework.jdbc.core.simple.JdbcClient.create(db),List.of(),
        new it.comune.trieste.ouf.semantic.domain.SafeRdfParser(),json,tx));
    doReturn(1L).when(service).requireActiveFrame();
    org.springframework.test.util.ReflectionTestUtils.setField(service,"catalogs",factory.getBeanProvider(RowModelCatalog.class));
    org.springframework.test.util.ReflectionTestUtils.setField(service,"csvProofEnabled",true);
    var local=new DiscoveryLocalCatalog(reads,id->true);
    var later=service.csvPolicy("CLASS","Secondo",ExternalCandidateEvidenceTest.context("Secondo"),local);
    assertThat(later).containsEntry("publicationSetId",first).doesNotContainKey("localMatches");
    var earlier=service.csvPolicy("CLASS","Primo",ExternalCandidateEvidenceTest.context("Primo"),local);
    assertThat((List<DiscoveryLocalCatalog.Hit>)earlier.get("localMatches"))
        .extracting(DiscoveryLocalCatalog.Hit::publicationSetId).containsExactly(first);
  }

  private UUID publishClass(String name) {
    var body = new CreateArtifact(NS+name, "CLASS", NS, name, "owner", "authority", "1.0.0",
        Map.of("it", name), Map.of());
    return publish(body);
  }

  private UUID publish(CreateArtifact body) {
    return publish(id(commands.create(TENANT, ACTOR, "HUMAN", key(), body, ANALYSIS).get("revisionId")));
  }

  private UUID publish(UUID revision) {
    var validation = commands.validate(TENANT, ACTOR, key(), revision, 0);
    var review = commands.review(TENANT, ACTOR, "HUMAN", key(), revision, 0,
        id(validation.get("validation_run_id")), ANALYSIS);
    var decision = governance.decide(id(review.get("challengeId")), "APPROVED", "reviewer", "HUMAN", "fixture", ANALYSIS);
    return id(governance.publish(revision, id(decision.get("decisionId")), key(),
        (String) review.get("targetContentHash"), ACTOR, "HUMAN", ANALYSIS).get("publicationSetId"));
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void assessRejectsPublishedRangeAndReconcilesEveryEarlierFit() throws Exception {
    var ns = NS.replace("/Orbite/", "/Discordanza/");
    for (var name : List.of("Occultazione", "Altro"))
      publish(new CreateArtifact(ns+name, "CLASS", ns, name, "owner", "authority", "1.0.0",
          Map.of("it", name), Map.of()));
    var link = ns+"osservataCon";
    var set = publish(new CreateArtifact(link, "RELATIONSHIP", ns, "osservataCon", "owner", "authority",
        "1.0.0", Map.of("it","Osservata con"), Map.of("domainRefs", List.of(ns+"Occultazione"),
        "rangeRefs", List.of(ns+"Altro"))));
    var dir = temp.resolve("link");
    RowModelMirror.load(dir, LiveCatalogTest.TURTLE.replace(NS,ns));
    var ontology = new TableOntology(new OntopiaMirrorProvider(RowModelMirror.settings(dir)));
    var pins = mock(RowModelPins.class);
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("v1", set, "sha256:"+ANALYSIS), ontology.generation());
    var selected = new RowModelPins.Selection(view, ontology, "sha256:"+"9".repeat(64));
    var profile = new Profile(key(), 1, "table:0", "b".repeat(64), "d".repeat(64));
    when(pins.live()).thenReturn(true);
    when(pins.discovery(TENANT, profile, ANALYSIS)).thenReturn(selected);
    when(pins.current(TENANT)).thenReturn(view);
    var target = new TargetProfile(0, "row", DataType.INTEGER, 3L, 0L, null);
    var fields = JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(target);
    fields.remove("valueClassRef");
    var context = new AssessContext(profile, ANALYSIS, ns+"Occultazione", hash(fields).substring(7), target, null, null);
    var scope = SemanticDiscoveryDelegation.jobSubject(HUMAN, json);
    var candidate = adoption.capture(ontology.csvCandidate(ns+"focale", "PROPERTY"), scope, Instant.now().plusSeconds(600));
    var request = new AssessRequest(ANALYSIS, 1L, candidate, new Target(0, "row",
        List.of(link, ns+"focale"), new Transform("IDENTITY", 1, JSON.createObjectNode())));
    // Reproduce a legacy issuer trusting the mirror range, keeping the real pin, rows and receipt keys.
    var codec = spy(new it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec(
        new it.comune.trieste.ouf.semantic.domain.SafeRdfParser()));
    var legacy = new DiscoveryAssessmentService(org.springframework.jdbc.core.simple.JdbcClient.create(db), json,
        new ReviewBatchProperties(true, 10, Duration.ofMinutes(15), 100), ontology, codec);
    legacy.configure(tx.getTransactionManager(), Optional.of(pins));
    doAnswer(call -> {
      var definition = call.getArgument(4, com.fasterxml.jackson.databind.node.ObjectNode.class);
      definition.putArray("rangeRefs").add(ns+"Strumento");
      return call.callRealMethod();
    }).when(codec).nativeView(eq(link), eq("RELATIONSHIP"), isNull(), isNull(), any());
    var previous = legacy.assess(HUMAN, AUTH, () -> AUTH, request, context);
    assertThat(previous.verdict()).isEqualTo(Verdict.FIT);
    assertThat(previous.terms()).hasSize(4);
    discovery.configure(tx.getTransactionManager(), Optional.of(pins));
    var rejected = discovery.assess(HUMAN, AUTH, () -> AUTH, request, context);
    assertThat(rejected.verdict()).isEqualTo(Verdict.INSUFFICIENT_EVIDENCE);
    assertThat(rejected.reasonCodes()).containsExactly("PUBLISHED_LINK_MISMATCH");
    assertThat(rejected.terms()).isEmpty();
    assertThat(discovery.assess(HUMAN, AUTH, () -> AUTH, request, context)).isEqualTo(rejected);
    var current = new CurrentContext(profile.profileDigest(), ANALYSIS, context.rowClassRef());
    for (var term : previous.terms()) {
      assertThat(legacy.requireFit(term.assessRef(), ANALYSIS, scope, current, TENANT,
          selected, AUTH, () -> AUTH).ref()).isEqualTo(term.assessRef());
      assertThatThrownBy(() -> discovery.requireFit(term.assessRef(), ANALYSIS, scope, current, TENANT,
          selected, AUTH, () -> AUTH)).hasMessage("SEM_ASSESS_BINDING_STALE");
    }
    assertThatThrownBy(() -> discovery.requireFit(rejected.assessRef(), ANALYSIS, scope, current, TENANT,
        selected, AUTH, () -> AUTH)).hasMessage("SEM_ASSESS_FIT_REQUIRED");
    assertThat(db.queryForObject("select count(*) from ouf_sem.discovery_assessment where verdict='FIT' and scope_ref=? and binding->>'pinHash'=?",
        Integer.class, scope, selected.pinHash())).isEqualTo(4);
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void conditionalReceiptReopensOnlyWithNegotiatedPin() throws Exception {
    var set = publishClass("Corpo");
    var mirror = RowModelMirror.load(temp.resolve("codes"), CodelistDiscoveryTest.LIVE_RDF);
    var ontology = new TableOntology(mirror,true);
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("v1",set,"sha256:"+ANALYSIS),ontology.generation());
    var pins = mock(RowModelPins.class);
    var profile = new Profile(key(),1,"table:0","b".repeat(64),"d".repeat(64));
    var plain = new RowModelPins.Selection(view,ontology,"sha256:"+"9".repeat(64));
    var selected = new RowModelPins.Selection(view,ontology,plain.pinHash(),null,new RowModelIndex(mirror).forV2());
    when(pins.live()).thenReturn(true);
    when(pins.current(TENANT)).thenReturn(view);
    when(pins.discovery(TENANT,profile,ANALYSIS)).thenReturn(plain,selected);
    discovery.configure(tx.getTransactionManager(),Optional.of(pins));
    var target = new TargetProfile(1,"row",DataType.STRING,3L,0L,null);
    var fields = JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(target);
    fields.remove("valueClassRef");
    var context = new AssessContext(profile,ANALYSIS,NS+"Occultazione",hash(fields).substring(7),target,null,null);
    var scope = SemanticDiscoveryDelegation.jobSubject(HUMAN,json);
    var property = NS+"osservataCon";
    var candidate = adoption.capture(ontology.csvCandidate(property,"PROPERTY"),scope,Instant.now().plusSeconds(600));
    var request = new AssessRequest(ANALYSIS,1L,candidate,new Target(1,"row",List.of(property),
        new Transform("IDENTITY",1,JSON.createObjectNode())));
    assertThat(discovery.assess(HUMAN,AUTH,()->AUTH,request,context).gaps()).containsExactly("OBJECT_RESOLUTION_REQUIRED");
    var fit = discovery.assess(HUMAN,AUTH,()->AUTH,request,context);
    assertThat(fit.verdict()).isEqualTo(Verdict.FIT);
    assertThat(fit.terms()).extracting(AssessedTerm::role).containsExactly("ROW_CLASS","COLUMN");
    assertThat(discovery.assess(HUMAN,AUTH,()->AUTH,request,context)).isEqualTo(fit);
    var renewed = discovery.assess(HUMAN,AUTH,()->AUTH,new AssessRequest(ANALYSIS,2L,candidate,request.target()),context);
    assertThat(renewed.evidence()).isEqualTo(fit.evidence());
    var current = new CurrentContext(profile.profileDigest(),ANALYSIS,context.rowClassRef());
    for (var term : fit.terms()) {
      assertThat(discovery.requireFit(term.assessRef(),ANALYSIS,scope,current,TENANT,selected,AUTH,()->AUTH).ref())
          .isEqualTo(term.assessRef());
      assertThatThrownBy(() -> discovery.requireFit(term.assessRef(),ANALYSIS,scope,current,TENANT,plain,AUTH,()->AUTH))
          .hasMessage("SEM_ASSESS_BINDING_STALE");
    }
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void twoPathsToTheSameTermAreTwoAssessments() throws Exception {
    var ns = NS.replace("/Orbite/", "/Percorsi/");
    var set = publish(new CreateArtifact(ns+"Corpo", "CLASS", ns, "Corpo", "owner", "authority", "1.0.0",
        Map.of("it", "Corpo"), Map.of()));
    var dir = temp.resolve("percorsi");
    RowModelMirror.load(dir, (LiveCatalogTest.TURTLE + """
        x:ripresaCon a owl:ObjectProperty ; rdfs:label "Ripresa con"@it ; rdfs:isDefinedBy x: ;
          rdfs:domain x:Occultazione ; rdfs:range x:Strumento ; rdfs:comment "Collega il passaggio alla ripresa."@it .
        """).replace(NS, ns));
    var ontology = new TableOntology(new OntopiaMirrorProvider(RowModelMirror.settings(dir)));
    var pins = mock(RowModelPins.class);
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("v1", set, "sha256:"+ANALYSIS), ontology.generation());
    var profile = new Profile(key(), 1, "table:0", "b".repeat(64), "d".repeat(64));
    when(pins.live()).thenReturn(true);
    when(pins.discovery(TENANT, profile, ANALYSIS))
        .thenReturn(new RowModelPins.Selection(view, ontology, "sha256:"+"9".repeat(64)));
    when(pins.current(TENANT)).thenReturn(view);
    var target = new TargetProfile(0, "row", DataType.INTEGER, 3L, 0L, null);
    var fields = JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(target);
    fields.remove("valueClassRef");
    var context = new AssessContext(profile, ANALYSIS, ns+"Occultazione", hash(fields).substring(7), target, null, null);
    var candidate = adoption.capture(ontology.csvCandidate(ns+"focale", "PROPERTY"),
        SemanticDiscoveryDelegation.jobSubject(HUMAN, json), Instant.now().plusSeconds(600));
    discovery.configure(tx.getTransactionManager(), Optional.of(pins));
    var receipts = new HashSet<UUID>();
    for (int round = 0; round < 2; round++)
      for (var link : List.of("osservataCon", "ripresaCon")) {
        var fit = discovery.assess(HUMAN, AUTH, () -> AUTH, new AssessRequest(ANALYSIS, 1L, candidate, new Target(0, "row",
            List.of(ns+link, ns+"focale"), new Transform("IDENTITY", 1, JSON.createObjectNode()))), context);
        assertThat(fit.verdict()).isEqualTo(Verdict.FIT);
        assertThat(fit.terms()).extracting(AssessedTerm::semanticId).contains(ns+link);
        receipts.add(fit.assessRef());
      }
    assertThat(receipts).hasSize(2); // One receipt per path, and a repeated request finds its own.
  }

  private static CreateArtifact term(String ns, String type, String name, Map<String,Object> definition) {
    return new CreateArtifact(ns+name, type, ns, name, "owner", "authority", "1.0.0", Map.of("it", name), definition);
  }

  private UUID classes(String ns) {
    UUID set = null;
    for (var name : List.of("Occultazione", "Strumento")) set = publish(term(ns, "CLASS", name, Map.of()));
    return set;
  }

  /** The candidate always comes from the mirror, where focale is an integer with domain Strumento. */
  private final class Column {
    final String scope = SemanticDiscoveryDelegation.jobSubject(HUMAN, json);
    final Profile profile = new Profile(key(), 1, "table:0", "b".repeat(64), "d".repeat(64));
    final CurrentContext current;
    final AssessContext context;
    final CandidateRef candidate;
    final String iri;

    final TableOntology ontology;

    Column(String ns, UUID set) throws Exception {
      this(ns, set, "focale", "Strumento", ontology(ns, "corrente", LiveCatalogTest.TURTLE));
    }

    Column(String ns, UUID set, String property, String row, TableOntology ontology) {
      this(ns, set, property, row, ontology, "8");
    }

    Column(String ns, UUID set, String property, String row, TableOntology ontology, String pin) {
      this.ontology = ontology;
      iri = ns+property;
      var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("v1", set, "sha256:"+ANALYSIS), ontology.generation());
      var pins = mock(RowModelPins.class);
      when(pins.live()).thenReturn(true);
      when(pins.current(TENANT)).thenReturn(view);
      when(pins.discovery(TENANT, profile, ANALYSIS)).thenReturn(
          new RowModelPins.Selection(view, ontology, "sha256:"+pin.repeat(64)));
      discovery.configure(tx.getTransactionManager(), Optional.of(pins));
      var target = new TargetProfile(0, "row", DataType.INTEGER, 3L, 0L, null);
      var fields = JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(target);
      fields.remove("valueClassRef");
      context = new AssessContext(profile, ANALYSIS, ns+row, hash(fields).substring(7), target, null, null);
      current = new CurrentContext(profile.profileDigest(), ANALYSIS, context.rowClassRef());
      candidate = adoption.capture(ontology.csvCandidate(iri, "PROPERTY"), scope, Instant.now().plusSeconds(600));
    }

    Assessment assess(CandidateRef ref) {
      return discovery.assess(HUMAN, AUTH, () -> AUTH, new AssessRequest(ANALYSIS, 1L, ref, new Target(0, "row",
          List.of(iri), new Transform("IDENTITY", 1, JSON.createObjectNode()))), context);
    }

    Map<String,Object> adopt(String key, UUID ref) {
      return commands.adoptAssessed(HUMAN, key, ANALYSIS, ref, current, AUTH, () -> AUTH);
    }
  }

  private TableOntology ontology(String ns, String name, String turtle) throws Exception {
    var dir = temp.resolve(ns.replaceAll("[^A-Za-z]", "")+name);
    RowModelMirror.load(dir, turtle.replace(NS, ns));
    return new TableOntology(new OntopiaMirrorProvider(RowModelMirror.settings(dir)), true);
  }

  private void deprecate(UUID revision) {
    governance.lifecycle(revision, "DEPRECATED", "reviewer", "HUMAN", "fixture", ANALYSIS);
  }

  private UUID revision(String iri) {
    return db.queryForObject("""
        select r.revision_id from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id)
        where a.semantic_id=?""", UUID.class, iri);
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void reuseFollowsPublishedColumnAcrossSetsAndReconcilesTheDestination() throws Exception {
    var ns = NS.replace("/Orbite/", "/Riuso/");
    classes(ns);
    var first = publish(term(ns, "PROPERTY", "focale", Map.of("domainRefs", List.of(ns+"Strumento"),
        "datatype", "http://www.w3.org/2001/XMLSchema#decimal")));
    var column = new Column(ns, first);
    var ref = new CandidateRef(null, null, revision(column.iri));
    var fit = column.assess(ref);
    assertThat(fit.verdict()).isEqualTo(Verdict.FIT);
    var request = new AssessRequest(ANALYSIS, 1L, ref, new Target(0, "row", List.of(column.iri),
        new Transform("IDENTITY", 1, JSON.createObjectNode())), new PreviousProof(fit.assessRef(), fit.bindingHash()));
    var same = discovery.assess(HUMAN, AUTH, () -> AUTH, request, column.context);
    assertThat(same.reuse().reusable()).isTrue();
    assertThat(same.assessRef()).isEqualTo(fit.assessRef());
    var second = publishClass("Satellite");
    var digest = "c".repeat(64);
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("v2", second, "sha256:"+digest),
        column.ontology.generation());
    var pins = mock(RowModelPins.class);
    when(pins.live()).thenReturn(true);
    when(pins.current(TENANT)).thenReturn(view);
    when(pins.discovery(TENANT, column.profile, digest)).thenReturn(
        new RowModelPins.Selection(view, column.ontology, "sha256:"+"7".repeat(64)));
    discovery.configure(tx.getTransactionManager(), Optional.of(pins));
    var context = new AssessContext(column.profile, digest, column.context.rowClassRef(),
        column.context.targetContextDigest(), column.context.targetProfile(), null, null);
    var moved = discovery.assess(HUMAN, AUTH, () -> AUTH, request, context);
    assertThat(moved.reuse().reusable()).isTrue();
    assertThat(moved.reuse().origin().publicationSetId()).isEqualTo(first);
    assertThat(moved.reuse().destination().publicationSetId()).isEqualTo(second);
    assertThat(moved.assessRef()).isNotEqualTo(fit.assessRef());
    assertThat(discovery.assess(HUMAN, AUTH, () -> AUTH, request, context)).isEqualTo(moved);
    assertThatThrownBy(() -> discovery.assess(HUMAN, AUTH, () -> AUTH, new AssessRequest(ANALYSIS, 1L,
        ref, request.target(), new PreviousProof(fit.assessRef(), "0".repeat(64))), context))
        .hasMessage("SEM_ASSESS_BINDING_STALE");
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void mirrorCandidateAlreadyPublishedNativelyIsProvenByThePublishedDefinition() throws Exception {
    var ns = NS.replace("/Orbite/", "/Nativo/");
    classes(ns);
    var set = publish(term(ns, "PROPERTY", "focale", Map.of("domainRefs", List.of(ns+"Strumento"),
        "datatype", "http://www.w3.org/2001/XMLSchema#decimal")));
    var column = new Column(ns, set);
    var fit = column.assess(column.candidate);
    assertThat(fit.verdict()).isEqualTo(Verdict.FIT);
    assertThat(column.assess(column.candidate)).isEqualTo(fit);
    // The proof cites the published range, not the integer of the mirror.
    assertThat(fit.evidence().toString()).contains("XMLSchema#decimal").doesNotContain("XMLSchema#integer");
    var revision = revision(column.iri);
    assertThat(fit.terms()).hasSize(2).allMatch(t -> t.published().publicationSetId().equals(set));
    assertThat(fit.terms().getLast().published().revisionId()).isEqualTo(revision);
    var key = key();
    var adopted = column.adopt(key, fit.assessRef());
    assertThat(adopted).containsEntry("status", "ACTIVE").containsEntry("origin", "PUBLISHED")
        .containsEntry("revisionId", revision.toString()).containsEntry("publicationSetId", set.toString());
    assertThat(column.adopt(key, fit.assessRef())).isEqualTo(adopted);
    deprecate(revision);
    for (var term : fit.terms())
      assertThatThrownBy(() -> column.adopt(key(), term.assessRef())).hasMessage("SEM_ASSESS_BINDING_STALE");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "Dominio,PROPERTY,Occultazione,integer,INSUFFICIENT_EVIDENCE,DOMAIN_NOT_ESTABLISHED",
      "SenzaDominio,PROPERTY,,integer,INSUFFICIENT_EVIDENCE,DOMAIN_EVIDENCE_MISSING",
      "Codominio,PROPERTY,Strumento,boolean,INCOMPATIBLE,RANGE_TYPE_INCOMPATIBLE",
      "Tipo,CLASS,,,INCOMPATIBLE,CANDIDATE_TYPE_INCOMPATIBLE",
      "Stato,PROPERTY,Strumento,integer,INSUFFICIENT_EVIDENCE,PUBLISHED_TERM_NOT_ACTIVE"})
  @org.springframework.transaction.annotation.Transactional
  void publishedNativeDefinitionThatFailsTheProofIsANegativeVerdict(String name, String type, String domain,
      String datatype, Verdict verdict, String reason) throws Exception {
    var ns = NS.replace("/Orbite/", "/"+name+"/");
    classes(ns);
    var definition = new HashMap<String,Object>();
    if (domain != null) definition.put("domainRefs", List.of(ns+domain));
    if (datatype != null) definition.put("datatype", "http://www.w3.org/2001/XMLSchema#"+datatype);
    var column = new Column(ns, publish(term(ns, type, "focale", definition)));
    if (name.equals("Stato")) deprecate(revision(column.iri));
    var result = column.assess(column.candidate);
    assertThat(result.verdict()).isEqualTo(verdict);
    assertThat(result.reasonCodes()).containsExactly(reason);
    assertThat(result.terms()).isEmpty();
    assertThat(column.assess(column.candidate)).isEqualTo(result);
    assertThatThrownBy(() -> column.adopt(key(), result.assessRef())).hasMessage("SEM_ASSESS_FIT_REQUIRED");
  }

  private UUID adopt(Column column) {
    return id(commands.adopt(HUMAN, key(), column.candidate.requestId(), column.candidate.candidateId()).get("revisionId"));
  }

  /** The key of every receipt saved before the rules could change under the same pin. */
  private static String savedKey(Column column) {
    return hash(JSON.valueToTree(List.of(column.scope, ANALYSIS, 1L, 0, column.candidate, "sha256:"+"8".repeat(64))));
  }

  private int receipts(Column column) {
    return db.queryForObject("select count(*) from ouf_sem.discovery_assessment where scope_ref=? and binding->'discovered'->>'iri'=?",
        Integer.class, column.scope, column.iri);
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void deprecationAfterANegativeVerdictIsANewOutcomeUnderTheSamePin() throws Exception {
    var ns = NS.replace("/Orbite/", "/Ritiro/");
    classes(ns);
    var revision = adopt(new Column(ns, UUID.randomUUID()));
    var column = new Column(ns, publish(revision), "focale", "Occultazione", ontology(ns, "stesso", LiveCatalogTest.TURTLE));
    var negative = column.assess(column.candidate);
    assertThat(negative.reasonCodes()).containsExactly("DOMAIN_NOT_ESTABLISHED");
    assertThat(column.assess(column.candidate)).isEqualTo(negative);
    assertThat(db.queryForObject("select logical_key from ouf_sem.discovery_assessment where assess_ref=?",
        String.class, negative.assessRef())).isEqualTo(savedKey(column));
    deprecate(revision);
    var inactive = column.assess(column.candidate);
    assertThat(inactive.reasonCodes()).containsExactly("PUBLISHED_TERM_NOT_ACTIVE");
    assertThat(inactive.assessRef()).isNotEqualTo(negative.assessRef());
    assertThat(column.assess(column.candidate)).isEqualTo(inactive);
    assertThat(receipts(column)).isEqualTo(2);
    for (var receipt : List.of(negative, inactive))
      assertThatThrownBy(() -> column.adopt(key(), receipt.assessRef())).hasMessage("SEM_ASSESS_FIT_REQUIRED");
  }

  private static final String UNION = LiveCatalogTest.TURTLE + """
      x:Lente a owl:Class ; rdfs:label "Lente"@it ; rdfs:isDefinedBy x: ; rdfs:subClassOf x:Strumento .
      x:Altro a owl:Class ; rdfs:label "Altro"@it ; rdfs:isDefinedBy x: .
      x:nitidezza a owl:DatatypeProperty ; rdfs:label "Nitidezza"@it ; rdfs:isDefinedBy x: ;
        rdfs:domain [ a owl:Class ; owl:unionOf (x:Occultazione x:Strumento) ] ;
        rdfs:range <http://www.w3.org/2001/XMLSchema#integer> .
      """;

  @Test @org.springframework.transaction.annotation.Transactional
  void negativeReceiptOfTheOldUnionRuleNeitherConflictsNorSurvives() throws Exception {
    var ns = NS.replace("/Orbite/", "/Regola/");
    var set = classes(ns);
    var column = new Column(ns, set, "nitidezza", "Altro", ontology(ns, "unione", UNION));
    var current = column.assess(column.candidate);
    assertThat(current.reasonCodes()).containsExactly("DOMAIN_NOT_ESTABLISHED");
    // Put back what the previous version saved for exactly this request.
    var old = UUID.randomUUID();
    assertThat(db.update("""
        update ouf_sem.discovery_assessment a set assess_ref=?,logical_key=?,binding=b,
          binding_hash=encode(public.digest(convert_to(b::text,'UTF8'),'sha256'),'hex')
        from (select assess_ref,binding||jsonb_build_object('rules','d129-assess-v2','result',jsonb_build_object(
          'verdict','INSUFFICIENT_EVIDENCE','evidence',jsonb_build_array(),
          'gaps',jsonb_build_array('DOMAIN_EXPRESSION_UNRESOLVED'),
          'reasons',jsonb_build_array('DOMAIN_EXPRESSION_UNRESOLVED'))) b
          from ouf_sem.discovery_assessment) saved where a.assess_ref=saved.assess_ref and a.assess_ref=?
        """, old, savedKey(column), current.assessRef())).isOne();
    var renewed = column.assess(column.candidate);
    assertThat(renewed.assessRef()).isNotEqualTo(old);
    assertThat(renewed.reasonCodes()).containsExactly("DOMAIN_NOT_ESTABLISHED");
    assertThat(column.assess(column.candidate)).isEqualTo(renewed);
    assertThatThrownBy(() -> column.adopt(key(), old)).hasMessage("SEM_ASSESS_FIT_REQUIRED");
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void unionSurvivesAdoptionPublicationSearchAndEveryProof() throws Exception {
    var ns = NS.replace("/Orbite/", "/Unione/");
    var ontology = ontology(ns, "unione", UNION);
    var candidate = new Column(ns, classes(ns), "nitidezza", "Lente", ontology);
    var fit = candidate.assess(candidate.candidate);
    assertThat(fit.verdict()).isEqualTo(Verdict.FIT);
    assertThat(fit.evidence()).extracting(Evidence::code).contains("ASSERTED_DOMAIN_UNION", "DOMAIN_UNION_MEMBER");
    var receipt = candidate.adopt(key(), fit.terms().getLast().assessRef());
    var revision = id(receipt.get("revisionId"));
    var set = publish(revision);
    // Published definition: no member posing as a required domain. The union is in the immutable RDF.
    assertThat(JSON.readTree(db.queryForObject("select definition_json::text from ouf_sem.artifact_revision where revision_id=?",
        String.class, revision)).path("domainRefs")).isEmpty();
    assertThat(db.queryForObject("select count(*) from ouf_sem.semantic_dependency where source_revision_id=?",
        Integer.class, revision)).isZero();
    assertThat(new String(db.queryForObject("select content_bytes from ouf_sem.revision_rdf_snapshot where revision_id=?",
        byte[].class, revision), java.nio.charset.StandardCharsets.UTF_8)).contains("owl#unionOf", ns+"Occultazione", ns+"Strumento");
    var index = new RowModelIndex(new OntopiaMirrorProvider(
        RowModelMirror.settings(temp.resolve(ns.replaceAll("[^A-Za-z]", "")+"unione")))).forV2();
    var rows = new LinkedHashMap<String,Boolean>();
    rows.put("Lente", true);
    rows.put("Strumento", true);
    rows.put("Occultazione", true);
    rows.put("Altro", false);
    PublishedHierarchyTest.live(db, ontology).run(context -> {
      int pin = 1;
      for (var row : rows.entrySet()) {
        var hits = context.getBean(PublishedBatchSearch.class).search(List.of(new PublishedBatchSearch.Intent("csv",
            "nitidezza", List.of("it"), new PublishedBatchSearch.Filter(PublishedBatchSearch.ArtifactType.PROPERTY, ns,
                ns+row.getKey(), null))), 5, ignored -> true, set).results().getFirst().hits();
        assertThat(hits).as(row.getKey()).hasSize(row.getValue() ? 1 : 0);
        var column = new Column(ns, set, "nitidezza", row.getKey(), ontology, ""+pin++);
        for (var ref : List.of(new CandidateRef(null, null, revision), column.candidate))
          assertThat(column.assess(ref).verdict() == Verdict.FIT).as("%s %s", row.getKey(), ref).isEqualTo(row.getValue());
        var verified = catchThrowable(() -> index.literal(ns+"nitidezza", new RowModelIndex.Subject(ns+row.getKey(), false), false));
        assertThat(verified == null).as("verifier %s", row.getKey()).isEqualTo(row.getValue());
      }
    });
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void differentAdoptedSnapshotStaysAConflictWithAWayOut() throws Exception {
    var ns = NS.replace("/Orbite/", "/Impronta/");
    classes(ns);
    var prior = ontology(ns, "precedente", LiveCatalogTest.TURTLE.replace("millimetri", "centimetri"));
    var captured = adoption.capture(prior.csvCandidate(ns+"focale", "PROPERTY"),
        SemanticDiscoveryDelegation.jobSubject(HUMAN, json), Instant.now().plusSeconds(600));
    var revision = id(commands.adopt(HUMAN, key(), captured.requestId(), captured.candidateId()).get("revisionId"));
    var column = new Column(ns, publish(revision));
    assertThatThrownBy(() -> column.assess(column.candidate)).hasMessage("SEM_ASSESS_BINDING_STALE")
        .extracting(e -> ((GovernanceService.Conflict) e).reason()).isEqualTo("PUBLISHED_DEFINITION_DIFFERS");
    // Repeating the same candidate cannot succeed: the published revision is the way out.
    var published = column.assess(new CandidateRef(null, null, revision));
    assertThat(published.verdict()).isEqualTo(Verdict.FIT);
    assertThat(column.adopt(key(), published.assessRef())).containsEntry("revisionId", revision.toString());
  }

  private RowModelCatalog restart() throws Exception { return restart("release", "catalog", true); }

  private RowModelCatalog restart(String release, String catalog, boolean live) throws Exception {
    var clock = Clock.systemUTC();
    return new RowModelCatalog(temp.resolve(release), temp.resolve(catalog), RowModelMirror.settings(temp.resolve("mirror")),
        new RowModelOutbox(db, tx, TENANT, "e".repeat(64), clock), null,
        new RowModelCatalogAttempts(db, tx, TENANT, clock), live ? new LiveCatalog(db, TENANT) : null);
  }

  private UUID review(String action, UUID batch, Item item) {
    return id(commands.reviewBatch(TENANT, ACTOR, "HUMAN", key(),
        new Review(null, null, null, action, ANALYSIS, batch, item), ANALYSIS).get("reviewBatchId"));
  }

  @Test void ordinaryCollectionNeedsNoAnalysisAndOnlyAdoptedAssertionsCanBeExternal() throws Exception {
    String turtle = (LiveCatalogTest.TURTLE + """
        x:modificata a owl:DatatypeProperty ; rdfs:label "Modificata"@it ; rdfs:isDefinedBy x: ;
          rdfs:domain x:Occultazione ; rdfs:range <http://www.w3.org/2001/XMLSchema#integer> .
        x:relazione a owl:ObjectProperty ; rdfs:label "Relazione"@it ; rdfs:isDefinedBy x: ;
          rdfs:domain [ a owl:Class ; owl:unionOf (x:Occultazione x:Strumento) ] ;
          rdfs:range <https://example.test/External> .
        """).replace("/Orbite/", "/Lotto/");
    var dir = temp.resolve("ordinary");
    RowModelMirror.load(dir, turtle);
    var mirror = new OntopiaMirrorProvider(RowModelMirror.settings(dir));
    var scope = SemanticDiscoveryDelegation.jobSubject(HUMAN, json);
    UUID batch = null;
    for (var term : MirrorTerms.all(mirror).filter(c -> c.canonicalUri().endsWith("/Strumento")
        || c.canonicalUri().endsWith("/modificata")
        || c.canonicalUri().endsWith("/focale") || c.canonicalUri().endsWith("/relazione")
        && c.artifactType().equals("RELATIONSHIP")).sorted(Comparator.comparing(c -> c.canonicalUri())).toList()) {
      var candidate = tx.execute(status -> adoption.capture(term, scope, Instant.now().plusSeconds(600)));
      boolean relation = term.artifactType().equals("RELATIONSHIP");
      if (relation) {
        var off = new CandidateAdoptionService(org.springframework.jdbc.core.simple.JdbcClient.create(db), json, null);
        assertThatThrownBy(() -> tx.execute(status -> off.adopt(candidate.requestId(), candidate.candidateId(), scope, ACTOR)))
            .hasMessage("CANDIDATE_REFERENCE_UNRESOLVED");
      }
      var receipt = commands.adopt(HUMAN, key(), candidate.requestId(), candidate.candidateId());
      var revision = id(receipt.get("revisionId"));
      boolean edited = term.canonicalUri().endsWith("/modificata");
      if (edited) db.update("""
          update ouf_sem.artifact_revision set definition_json=jsonb_build_object('domainRefs',jsonb_build_array(?::text)),
            row_version=row_version+1 where revision_id=? and lifecycle_status='DRAFT'
          """, term.canonicalUri().replace("/modificata","/Strumento"), revision);
      if (relation) {
        var off = new ValidationService(org.springframework.jdbc.core.simple.JdbcClient.create(db), reads, new com.fasterxml.jackson.databind.ObjectMapper());
        var ordinary = tx.execute(status -> off.validate(revision, ACTOR));
        assertThat(ordinary.get("issues").toString()).contains("VAL-002", "VAL-003");
      }
      long version = edited ? 1 : 0;
      var validation = commands.validate(TENANT, ACTOR, key(), revision, version);
      assertThat(validation).containsEntry("status", "PASS");
      if (!term.artifactType().equals("CLASS"))
        assertThat(validation.get("validator_version")).isEqualTo(edited ? "ouf-sem-validator/1.0" : "ouf-sem-validator/1.1-mirror");
      var collected = review("ADD", null, new Item(revision, version, id(validation.get("validation_run_id"))));
      if (batch == null) batch = collected;
      assertThat(collected).isEqualTo(batch);
    }
    review("SUBMIT", batch, null);
    var items = json.valueToTree(ths.card(batch)).path("items");
    assertThat(items.size()).isEqualTo(4);
    for (var item : items) {
      boolean original = !item.path("artifact_type").asText().equals("CLASS")
          && !item.path("semantic_id").asText().endsWith("/modificata");
      var single = governance.card(id(item.path("challengeId").asText()));
      assertThat(item.has("adoptionNote")).isEqualTo(original);
      assertThat(single.containsKey("adoptionNote")).isEqualTo(original);
      if (original) assertThat(item.path("adoptionNote").asText()).contains("definizione nazionale originale")
          .isEqualTo(single.get("adoptionNote"));
    }
    var nativeTerm = new CreateArtifact(NS+"Locale", "RELATIONSHIP", NS, "Locale", "owner", "authority",
        "1.0.0", Map.of("it", "Locale"), Map.of("rangeRefs", List.of("https://example.test/External"),
        "adoptionProvenance", Map.of("providerId", "ONTOPIA_MIRROR")));
    var revision = id(commands.create(TENANT, ACTOR, "HUMAN", key(), nativeTerm, ANALYSIS).get("revisionId"));
    assertThat(commands.validate(TENANT, ACTOR, key(), revision, 0).get("issues").toString())
        .contains("VAL-002", "VAL-003");
  }

  private void install(String suffix, int epoch, UUID set) throws Exception {
    var dir = temp.resolve("mirror");
    if (!Files.exists(dir)) RowModelMirror.load(dir, LiveCatalogTest.TURTLE);
    var data = JSON.createObjectNode().put("version", "v" + epoch).put("publicationSetId", set.toString());
    data.put("turtle", "").putArray("valueMaps");
    Files.writeString(temp.resolve("catalog" + suffix), canonical(data));
    Files.writeString(temp.resolve("release" + suffix), JSON.createObjectNode().put("epoch", epoch).put("catalogHash", hash(data))
        .put("mirrorManifestSha256", RowModelMirror.settings(dir).manifestSha256()).toString());
  }

  private void deliver(it.comune.trieste.ouf.semantic.ports.RowModelGateway owner, RowModelCatalog.Release release, long later) {
    new RowModelOutbox(db, tx, TENANT, "e".repeat(64), Clock.offset(Clock.systemUTC(), Duration.ofSeconds(later)))
        .deliver(owner, release.revision());
  }

  /** R-104: a missing grant at activation refused the notice of the installed release, and live mode waited for it. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"READY", "BLOCKED", "EXHAUSTED"})
  @org.springframework.transaction.annotation.Transactional
  void noticeLeftBeforeTheActivationDoesNotHoldTheLiveCatalog(String left) throws Exception {
    var set = publishClass("Attivazione" + left);
    install("", 1, set);
    install("-2", 2, set);
    restart("release", "catalog", false).poll();
    restart("release-2", "catalog-2", false).poll();
    db.update("update ouf_sem.row_model_catalog_outbox set state=?,attempts=3 where tenant_id=? and epoch=2", left, TENANT);
    var live = restart("release-2", "catalog-2", true).poll();
    assertThat(live.view().catalog().publicationSetId()).isEqualTo(set);
    var owner = mock(it.comune.trieste.ouf.semantic.ports.RowModelGateway.class);
    deliver(owner, live, 1);
    verify(owner).catalogChanged(any());
    var next = publishClass("DopoAttivazione" + left);
    assertThat(restart("release-2", "catalog-2", true).poll().view().catalog().publicationSetId()).isEqualTo(next);
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void permissionGrantedReleasesTheSameNoticeAndMakesTheNewTermSearchable() throws Exception {
    install("", 1, publishClass("Origine"));
    var replica = restart();
    replica.poll();
    publishClass("Intermedio");
    var pending = replica.poll();
    var owner = mock(it.comune.trieste.ouf.semantic.ports.RowModelGateway.class);
    doThrow(new it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable(Duration.ZERO, "HTTP_403"))
        .doNothing().when(owner).catalogChanged(any());
    deliver(owner, pending, 1);
    var set = publishClass("Astrolabio");
    assertThat(replica.poll().pins().epoch()).isEqualTo(pending.pins().epoch());
    assertThat(db.queryForObject("select last_error from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=? and state='READY'",
        String.class, TENANT, pending.pins().epoch())).isEqualTo("HTTP_403");
    deliver(owner, pending, 2000);
    deliver(owner, pending, 4000);
    var events = org.mockito.ArgumentCaptor.forClass(byte[].class);
    verify(owner, times(2)).catalogChanged(events.capture());
    assertThat(events.getAllValues().getFirst()).isEqualTo(events.getValue());
    assertThat(db.queryForObject("select state from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=?",
        String.class, TENANT, pending.pins().epoch())).isEqualTo("ACKED");
    var current = replica.poll();
    assertThat(current.pins().epoch()).isGreaterThan(pending.pins().epoch());
    assertThat(current.view().catalog().publicationSetId()).isEqualTo(set);
    assertThat(replica.poll().pins().epoch()).isEqualTo(current.pins().epoch());
    var filter = new PublishedBatchSearch.Filter(PublishedBatchSearch.ArtifactType.CLASS, NS, null, null);
    var intents = List.of(new PublishedBatchSearch.Intent("csv", PublishedBatchSearch.normalize("Astrolabio"), List.of("it"), filter));
    assertThat(search.search(intents, 5, ignored -> true, set).results().getFirst().hits())
        .extracting(PublishedBatchSearch.Hit::semanticId).contains(NS+"Astrolabio");
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void unacknowledgedNoticeHoldsNewTermsForHalfAnHourAtMost() throws Exception {
    install("", 1, publishClass("PrimoTetto"));
    restart().poll();
    var second = publishClass("SecondoTetto");
    var held = restart().poll();
    var owner = mock(it.comune.trieste.ouf.semantic.ports.RowModelGateway.class);
    doThrow(new it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable(java.time.Duration.ofHours(23)))
        .when(owner).catalogChanged(any());
    deliver(owner, held, 1);
    var third = publishClass("TerzoTetto");
    db.update("update ouf_sem.row_model_catalog_outbox set created_at=now()-interval '29 minutes' where tenant_id=?", TENANT);
    assertThat(restart().poll().view().catalog().publicationSetId()).isEqualTo(second);
    db.update("update ouf_sem.row_model_catalog_outbox set created_at=now()-interval '31 minutes' where tenant_id=?", TENANT);
    assertThat(restart().poll().view().catalog().publicationSetId()).isEqualTo(third);
  }

  @Test @org.springframework.transaction.annotation.Transactional
  void unacknowledgedNoticeHoldsNewTermsOnlyForTheFirstAttempts() throws Exception {
    install("", 1, publishClass("Primo"));
    var first = restart().poll();
    var second = publishClass("Secondo");
    var held = restart().poll();
    assertThat(held.view().catalog().publicationSetId()).isEqualTo(second);
    var third = publishClass("Terzo");
    var owner = mock(it.comune.trieste.ouf.semantic.ports.RowModelGateway.class);
    doThrow(new it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable(Duration.ZERO)).when(owner).catalogChanged(any());
    for (int i = 0; i < 5; i++) {
      assertThat(restart().poll().view()).isEqualTo(held.view());
      deliver(owner, held, i * 2000L);
    }
    verify(owner, times(5)).catalogChanged(any());
    var advanced = restart().poll();
    assertThat(advanced.view().catalog().publicationSetId()).isEqualTo(third);
    assertThat(advanced.pins().epoch()).isGreaterThan(first.pins().epoch());
    reset(owner);
    deliver(owner, advanced, 1);
    verify(owner).catalogChanged(any());
    assertThat(new RowModelOutbox(db, tx, TENANT, "e".repeat(64), Clock.systemUTC()).pending()).isZero();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(it.comune.trieste.ouf.semantic.ports.RowModelGateway.Denial.class)
  @org.springframework.transaction.annotation.Transactional
  void explicitDenialSurvivesRestart(it.comune.trieste.ouf.semantic.ports.RowModelGateway.Denial reason) throws Exception {
    install("", 1, publishClass("Origine"));
    var replica = restart();
    replica.poll();
    publishClass("Astrolabio");
    var pending = replica.poll();
    var owner = mock(it.comune.trieste.ouf.semantic.ports.RowModelGateway.class);
    doThrow(new it.comune.trieste.ouf.semantic.ports.RowModelGateway.Rejected(reason)).when(owner).catalogChanged(any());
    deliver(owner, pending, 1);
    deliver(owner, restart().poll(), 90000);
    verify(owner).catalogChanged(any());
    assertThat(db.queryForObject("select last_error from ouf_sem.row_model_catalog_outbox where tenant_id=? and epoch=? and state='BLOCKED'",
        String.class, TENANT, pending.pins().epoch())).isEqualTo("HELD_" + reason);
  }

  @Test void oneHumanDecisionThenRestartConcurrentPublicationsAndLateReplica() throws Exception {
    var initial = publishClass("Corpo");
    var dir = temp.resolve("mirror");
    RowModelMirror.load(dir, LiveCatalogTest.TURTLE);
    var data = JSON.createObjectNode().put("version", "v1").put("publicationSetId", initial.toString());
    data.put("turtle", "").putArray("valueMaps");
    Files.writeString(temp.resolve("catalog"), canonical(data));
    Files.writeString(temp.resolve("release"), JSON.createObjectNode().put("epoch", 1).put("catalogHash", hash(data))
        .put("mirrorManifestSha256", RowModelMirror.settings(dir).manifestSha256()).toString());
    var replica = restart();
    var before = replica.poll();
    assertThat(db.queryForObject("select count(*) from ouf_sem.semantic_publication_member", Integer.class)).isOne();
    var pins = mock(RowModelPins.class);
    when(pins.live()).thenReturn(true);
    discovery.configure(tx.getTransactionManager(), Optional.of(pins));
    var profile = new Profile(key(), 1, "table:0", "b".repeat(64), "d".repeat(64));
    var target = new TargetProfile(0, "row", DataType.INTEGER, 3L, 0L, null);
    var fields = JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(target);
    fields.remove("valueClassRef");
    var context = new AssessContext(profile, hash(data).substring(7), NS+"Occultazione", hash(fields).substring(7),
        target, null, null);
    var selected = new RowModelPins.Selection(before.view(), before.evaluator().table(), "sha256:"+"f".repeat(64));
    when(pins.discovery(TENANT, profile, context.catalogHash())).thenReturn(selected);
    when(pins.current(TENANT)).thenReturn(before.view());
    var scope = SemanticDiscoveryDelegation.jobSubject(HUMAN, json);
    var candidate = tx.execute(status -> adoption.capture(selected.ontology().csvCandidate(NS+"focale", "PROPERTY"),
        scope, Instant.now().plusSeconds(600)));
    var request = new AssessRequest(ANALYSIS, 1L, candidate, new Target(0, "row",
        List.of(NS+"osservataCon", NS+"focale"), new Transform("IDENTITY", 1, JSON.createObjectNode())));
    var fit = discovery.assess(HUMAN, AUTH, () -> AUTH, request, context);
    assertThat(fit.verdict()).isEqualTo(Verdict.FIT);
    assertThat(discovery.assess(HUMAN, AUTH, () -> AUTH, request, context)).isEqualTo(fit);
    assertThat(fit.terms()).hasSize(4);
    var current = new CurrentContext(profile.profileDigest(), context.catalogHash(), context.rowClassRef());
    UUID batch = null;
    for (var term : fit.terms()) {
      assertThat(term.published()).isNull();
      String key = key();
      var receipt = commands.adoptAssessed(HUMAN, key, ANALYSIS, term.assessRef(), current, AUTH, () -> AUTH);
      assertThat(commands.adoptAssessed(HUMAN, key, ANALYSIS, term.assessRef(), current, AUTH, () -> AUTH)).isEqualTo(receipt);
      assertThat(receipt).containsEntry("status", "DRAFT").containsEntry("semanticId", term.semanticId());
      var revision = id(receipt.get("revisionId"));
      var validation = commands.validate(TENANT, ACTOR, key(), revision, 0);
      var collected = review("ADD", null, new Item(revision, 0L, id(validation.get("validation_run_id"))));
      if (batch == null) batch = collected;
      assertThat(collected).isEqualTo(batch);
    }
    review("SUBMIT", batch, null);
    var card = json.valueToTree(ths.card(batch));
    var choices = new ArrayList<ReviewBatchGovernance.Choice>();
    for (var item : card.path("items")) {
      assertThat(item.at("/csvReview/definition").asText()).isNotBlank();
      assertThat(item.at("/csvReview/use").asText()).contains("CSV");
      assertThat(item.at("/csvReview/consequence").asText()).contains("altre pratiche");
      assertThat(item.at("/adoptionProvenance/providerId").asText()).isEqualTo("ONTOPIA_MIRROR");
      choices.add(new ReviewBatchGovernance.Choice(item.path("position").asInt(),
          id(item.path("revision_id").asText()), "APPROVED", null));
    }
    assertThat(choices).hasSize(4);
    var vote = new ReviewBatchGovernance.Decision(card.get("target_content_hash").asText(), choices);
    var result = ths.decide(batch, vote, "reviewer", "HUMAN", "fixture", ANALYSIS);
    assertThat(ths.decide(batch, vote, "reviewer", "HUMAN", "fixture", ANALYSIS)).isEqualTo(result);
    assertThatThrownBy(() -> commands.adoptAssessed(HUMAN, key(), ANALYSIS, fit.assessRef(), current, AUTH, () -> AUTH))
        .hasMessage("SEM_ASSESS_BINDING_STALE");
    var worker = restart();
    var after = worker.poll();
    var set = after.view().catalog().publicationSetId();
    var iris = fit.terms().stream().map(AssessedTerm::semanticId).sorted().toList();
    var confirmed = reads.releaseTerms(set, iris);
    assertThat(confirmed).hasSize(4);
    var remote = new RowModelRemote(worker, null, new RowModelNegotiation(true, List.of()), null, null);
    var query = JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(after.view());
    query.set("terms", JSON.valueToTree(iris));
    var response = remote.terms(JSON.writeValueAsBytes(query), ignored -> {}, reads);
    assertThat(response.get("terms").size()).isEqualTo(4);
    assertThat(response.at("/terms/0/publicationSetId").asText()).isEqualTo(set.toString());
    assertThat(reads.releaseTerms(initial, iris)).isEmpty();
    assertThat(Files.readString(temp.resolve("catalog"))).isEqualTo(canonical(data));
    try (var pool = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      var a = pool.submit(() -> { start.await(); return publishClass("Satellite"); });
      var b = pool.submit(() -> { start.await(); return publishClass("Pianeta"); });
      start.countDown();
      assertThat(a.get(20, TimeUnit.SECONDS)).isNotEqualTo(b.get(20, TimeUnit.SECONDS));
    }
    // Onboarding rejects a callback whose view has already been superseded.
    assertThat(worker.poll().view()).isEqualTo(after.view());
    assertThat(restart().poll().view()).isEqualTo(after.view());
    var owner = mock(it.comune.trieste.ouf.semantic.ports.RowModelGateway.class);
    var queue = new RowModelOutbox(db, tx, TENANT, "e".repeat(64), Clock.systemUTC());
    queue.deliver(owner, after.revision());
    verify(owner).catalogChanged(any());
    assertThat(queue.pending()).isZero();
    var newest = worker.poll();
    var latest = db.queryForObject("select publication_set_id from ouf_sem.semantic_publication_set where status='PUBLISHED' order by publication_no desc limit 1", UUID.class);
    assertThat(newest.view().catalog().publicationSetId()).isEqualTo(latest);
    assertThat(replica.poll().view()).isEqualTo(newest.view());
    assertThat(restart().poll().view()).isEqualTo(newest.view());
    assertThat(reads.releaseTerms(set, iris)).isEqualTo(confirmed);
    assertThatThrownBy(() -> remote.terms(JSON.writeValueAsBytes(query), ignored -> {}, reads))
        .isInstanceOf(RowModelRemote.Stale.class);
    assertThat(reads.releaseTerms(latest, iris)).hasSize(4);
    var advanced = new RowModelPins.Selection(newest.view(), newest.evaluator().table(), "sha256:"+"2".repeat(64));
    String digest = newest.view().catalog().hash().substring(7);
    when(pins.discovery(TENANT, profile, digest)).thenReturn(advanced);
    when(pins.current(TENANT)).thenReturn(newest.view());
    var renewed = new AssessContext(profile, digest, context.rowClassRef(), context.targetContextDigest(), target, null, null);
    var rechecked = discovery.assess(HUMAN, AUTH, () -> AUTH, request, renewed);
    assertThat(rechecked.terms()).hasSize(4).allMatch(t -> t.published().publicationSetId().equals(latest));
    String activeKey = key();
    var active = commands.adoptAssessed(HUMAN, activeKey, ANALYSIS, rechecked.assessRef(),
        new CurrentContext(profile.profileDigest(), digest, context.rowClassRef()), AUTH, () -> AUTH);
    assertThat(active).containsEntry("status", "ACTIVE").containsEntry("publicationSetId", latest.toString())
        .containsEntry("revisionId", confirmed.get(NS+"focale").revisionId().toString());
    assertThat(active).containsEntry("requestId", candidate.requestId().toString())
        .containsEntry("candidateId", candidate.candidateId().toString());
    assertThat(commands.receipt(TENANT, ACTOR, activeKey).get("result")).isEqualTo(active);
    var filter = new PublishedBatchSearch.Filter(PublishedBatchSearch.ArtifactType.PROPERTY, null, NS+"Strumento", null);
    var intents = List.of(new PublishedBatchSearch.Intent("csv", "focale", List.of("it"), filter));
    assertThat(search.search(intents, 5, ignored -> true, set).results().getFirst().hits().getFirst().publicationSetId())
        .isEqualTo(set);
    assertThat(search.search(intents, 5, ignored -> true, initial).results().getFirst().hits()).isEmpty();
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_live_catalog where tenant_id=?", Integer.class, TENANT))
        .isEqualTo(3);
    queue.deliver(owner, newest.revision());
    // Mixed modes: a superseded installation stops alone, and never spends the shared load incident.
    var oldFile = restart("release", "catalog", false);
    refused(oldFile);
    assertThat(restart().poll().view()).isEqualTo(newest.view());
    data.put("version", "v2").put("publicationSetId", latest.toString());
    Files.writeString(temp.resolve("catalog-2"), canonical(data));
    Files.writeString(temp.resolve("release-2"), JSON.createObjectNode().put("epoch", newest.pins().epoch() + 1)
        .put("catalogHash", hash(data)).put("mirrorManifestSha256", RowModelMirror.settings(dir).manifestSha256()).toString());
    var returned = restart("release-2", "catalog-2", false).poll();
    for (int i = 0; i < 2; i++) { refused(oldFile); refused(restart()); refused(worker); }
    assertThat(restart("release-2", "catalog-2", false).poll().view()).isEqualTo(returned.view());
  }

  private void refused(RowModelCatalog old) {
    for (int i = 0; i < 3; i++) assertThatThrownBy(old::poll).isExactlyInstanceOf(RowModelCatalog.Unavailable.class);
    assertThat(old.phase()).isEqualTo(RowModelCatalog.Phase.BLOCKED);
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_catalog_load where tenant_id=?",
        Integer.class, TENANT)).isZero();
  }
  private void negativeReceipts(UUID job,DiscoveryAssessmentService restarted,byte[] body,RowModelRemote.Authority reader)
      throws Exception {
    var candidate=UUID.randomUUID();
    var iri=ExternalCandidateEvidenceTest.IRI;
    var rdf=ExternalCandidateEvidenceTest.RDF;
    var digest=DiscoveryJobService.hash(rdf);
    db.update("""
        insert into ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,provider_name,canonical_uri,source_location,
          artifact_type,provider_trust,score,normalized_payload,content_bytes,content_hash,media_type,expires_at)
        values(?,?,'catalog-a','A',?,?,'PROPERTY','HIGH',0.9,'{}',?,?,'text/turtle',clock_timestamp()+interval '1 hour')
        """,candidate,job,iri,iri,rdf.getBytes(java.nio.charset.StandardCharsets.UTF_8),digest);
    assertThatThrownBy(()->restarted.csvProof(body,reader)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    String pin="sha256:"+"9".repeat(64);
    db.update("""
        insert into ouf_sem.row_model_pin_locator(tenant_id,source_id,profile_hash,profile_id,profile_version,practice_ref,pin_version,pin_hash)
        values(?,?,?,?,1,?,1,?)
        """,TENANT,key(),ANALYSIS,UUID.randomUUID(),UUID.randomUUID(),pin);
    var binding=json.writeValueAsString(Map.of("request",Map.of("candidate",Map.of("requestId",job,"candidateId",candidate)),
        "pinHash",pin,"context",Map.of("catalogHash",ANALYSIS),
        "discovered",Map.of("contentHash",digest,"provider","catalog-a","iri",iri)));
    for(int seconds:List.of(-1,900)){
      db.update("""
          insert into ouf_sem.discovery_assessment(assess_ref,scope_ref,analysis_id,verdict,binding,binding_hash,expires_at)
          select ?,?,?,'INCOMPATIBLE',b,encode(public.digest(convert_to(b::text,'UTF8'),'sha256'),'hex'),
            clock_timestamp()+?*interval '1 second' from (select cast(? as jsonb) b) input
          """,UUID.randomUUID(),SemanticDiscoveryDelegation.jobSubject(HUMAN,json),ANALYSIS,seconds,binding);
      if(seconds<0)assertThatThrownBy(()->restarted.csvProof(body,reader)).isInstanceOfSatisfying(GovernanceService.Conflict.class,
          e->assertThat(e.reason()).isEqualTo("ASSESS_RECEIPT_EXPIRED"));
      else assertThat(read(restarted.csvProof(body,reader)).path("complete").asBoolean()).isTrue();
    }
  }
}

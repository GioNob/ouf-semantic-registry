package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.domain.*;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** Offline service regression. The PostgreSQL test also reopens the earlier FIT receipts. */
class PublishedLinkAssessmentTest {
  private static final String NS = "https://w3id.org/italia/onto/Orbite/";
  @Test void previousProofIsOptionalAndBounded() throws Exception {
    var request = new AssessRequest("a".repeat(64), 1L, new CandidateRef(null, null, UUID.randomUUID()),
        new Target(0, "row", List.of(NS+"focale"), new Transform("IDENTITY", 1, JSON.createObjectNode())));
    var wire = JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(request);
    assertThat(wire.has("previousProof")).isFalse();
    var prior = wire.putObject("previousProof").put("assessRef", UUID.randomUUID().toString())
        .put("bindingHash", "b".repeat(64));
    assertThat(JSON.valueToTree(JSON.treeToValue(wire, AssessRequest.class)).get("previousProof")).isEqualTo(prior);
    prior.put("bindingHash", "b".repeat(65));
    assertThatThrownBy(() -> JSON.treeToValue(wire, AssessRequest.class))
        .hasRootCauseMessage("SEM_DISCOVERY_ARGUMENTS_INVALID");
  }

  private static final PreviousProof PREVIOUS = new PreviousProof(UUID.randomUUID(), "a".repeat(64));

  private static ProofBasis proof(UUID set, UUID revision, String vocabularies) {
    return new ProofBasis(set, hash(JSON.valueToTree(set)), revision, "profile", "transform", "path", vocabularies);
  }

  @Test void identicalPublicationRepeatAndRollbackKeepTheDirection() {
    var revision = UUID.randomUUID();
    var first = proof(UUID.randomUUID(), revision, "codes");
    var second = proof(UUID.randomUUID(), revision, "codes");
    assertThat(RowModelCatalog.Release.attest(PREVIOUS, first, first, null).reusable()).isTrue();
    var forward = RowModelCatalog.Release.attest(PREVIOUS, first, second, null);
    assertThat(forward.reusable()).isTrue();
    assertThat(RowModelCatalog.Release.attest(PREVIOUS, first, second, null)).isEqualTo(forward);
    var back = RowModelCatalog.Release.attest(PREVIOUS, second, first, null);
    assertThat(back.reusable()).isTrue();
    assertThat(back.origin()).isEqualTo(forward.destination());
    assertThat(back.destination()).isEqualTo(forward.origin());
    assertThat(RowModelCatalog.Release.attest(PREVIOUS, first, second, "EXPIRED").reusable()).isFalse();
  }

  @Test void onlyTheChangedPropertyRequiresReassessment() {
    var a = UUID.randomUUID();
    var b = UUID.randomUUID();
    var kept = UUID.randomUUID();
    assertThat(RowModelCatalog.Release.attest(PREVIOUS, proof(a, kept, "v"), proof(b, kept, "v"), null)
        .reusable()).isTrue();
    var changed = RowModelCatalog.Release.attest(PREVIOUS, proof(a, UUID.randomUUID(), "v"),
        proof(b, UUID.randomUUID(), "v"), null);
    assertThat(changed.reason()).isEqualTo("REVISION_CHANGED");
    assertThat(changed.reusable()).isFalse();
    assertThat(JSON.valueToTree(Assessment.reassess(changed)).size()).isOne();
    assertThat(RowModelCatalog.Release.attest(PREVIOUS, proof(a, kept, "v"),
        new ProofBasis(b,"catalog",kept,"other","transform","path","v"),null).reason()).isEqualTo("PROFILE_CHANGED");
    assertThat(RowModelCatalog.Release.attest(PREVIOUS, proof(a, kept, "v"),
        new ProofBasis(b,"catalog",kept,"profile","other","path","v"),null).reason()).isEqualTo("TRANSFORM_CHANGED");
  }

  @Test void vocabularyEditionIsComparedEvenWithTheSamePropertyRevision() {
    var a = new RowModelCatalog.View(new RowModelCatalog.Catalog("1", UUID.randomUUID(), "a"), "mirror");
    var b = new RowModelCatalog.View(new RowModelCatalog.Catalog("2", UUID.randomUUID(), "b"), "mirror");
    var term = mock(TableOntology.Term.class);
    when(term.iri()).thenReturn(NS+"property");
    when(term.vocabularies()).thenReturn(TableOntology.Vocabularies.ANY);
    var revision = UUID.randomUUID();
    java.util.function.BiFunction<RowModelCatalog.View,String,String> digest = (view, edition) -> {
      var vocabulary = new RowModelNegotiation.Vocabulary(view.catalog().hash(), view.generation(), term.iri(),
          NS+"range", NS+"scheme", edition, revision, null, null, null, null, null, null);
      return RowModelCatalog.Release.vocabularyHash(view,
          new RowModelNegotiation(true, List.of(), false, true, List.of(vocabulary)), null, term);
    };
    var before = digest.apply(a,"2025");
    assertThat(digest.apply(b,"2025")).isEqualTo(before);
    var assessment = RowModelCatalog.Release.attest(PREVIOUS, proof(a.catalog().publicationSetId(), revision, before),
        proof(b.catalog().publicationSetId(), revision, digest.apply(b,"2026")), null);
    assertThat(assessment.reason()).isEqualTo("VOCABULARY_CHANGED");
    assertThat(assessment.reusable()).isFalse();
  }

  @Test void localConceptChangeInvalidatesTheSameEdition() {
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("1", UUID.randomUUID(), "a"), "mirror");
    var index = mock(RowModelIndex.class);
    var values = mock(CodelistValues.class);
    var term = mock(TableOntology.Term.class);
    var property = NS+"property";
    var scheme = NS+"scheme";
    when(term.iri()).thenReturn(property);
    when(term.objectProperty()).thenReturn(true);
    when(term.vocabularies()).thenReturn(TableOntology.Vocabularies.ANY);
    when(index.schemes(property)).thenReturn(List.of(new RowModelIndex.Scheme(NS+"range", scheme, "label")));
    when(index.enumeration(property)).thenReturn(true);
    when(index.revision(scheme)).thenReturn(UUID.randomUUID());
    when(index.edition(property, NS+"range", scheme, "")).thenReturn("2026");
    when(index.vocabularyValues(property)).thenReturn(values);
    java.util.function.Function<String,CodelistIndexStore.Direct> direct = code -> CodelistIndexStore.direct(scheme,
        List.of(new CodelistValues.Member(NS+"concept", List.of(NS+"range"), List.of(code),
            List.of(), List.of(), List.of(), List.of())));
    when(values.scheme(scheme)).thenReturn(direct.apply("A"), direct.apply("B"));
    var before = RowModelCatalog.Release.vocabularyHash(view, null, index, term);
    assertThat(RowModelCatalog.Release.vocabularyHash(view, null, index, term)).isNotEqualTo(before);
  }

  @Test void reuseLimitCountsUtf8BytesWithoutTruncatingTheProof() throws Exception {
    var service = new DiscoveryAssessmentService(db, JSON, null, null, null);
    var basis = proof(UUID.randomUUID(), UUID.randomUUID(), "v");
    var reuse = RowModelCatalog.Release.attest(PREVIOUS, basis, basis, null);
    java.util.function.Function<String,Assessment> answer = text -> new Assessment(Verdict.FIT, PREVIOUS.assessRef(),
        PREVIOUS.bindingHash(), null, List.of(new Evidence("TEST", 0, Map.of("value", text))), List.of(),
        List.of(), List.of(), null, reuse);
    var padding = "x".repeat(MAX_REUSE_BYTES - JSON.writeValueAsBytes(answer.apply("")).length - 2);
    var exact = answer.apply(padding+"\u00e8");
    assertThat(JSON.writeValueAsBytes(exact)).hasSize(MAX_REUSE_BYTES);
    assertThat(service.bounded(exact)).isSameAs(exact);
    var over = service.bounded(answer.apply(padding+"\u00e8!"));
    assertThat(over.reuse().reason()).isEqualTo("SIZE_LIMIT");
    assertThat(over.reuse().reusable()).isFalse();
    assertThat(over.assessRef()).isNull();
  }

  // This fixture contains ASCII keys, integral numbers, arrays and strings only.
  // PostgreSQL jsonb::text orders object keys by UTF-8 length, then unsigned bytes.
  private static String jsonb(com.fasterxml.jackson.databind.JsonNode node){
    if(node.isValueNode())return node.toString();
    var items=new ArrayList<String>();
    if(node.isArray()){
      node.forEach(child->items.add(jsonb(child)));
      return "["+String.join(", ",items)+"]";
    }
    var keys=new TreeSet<>(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()));
    node.fieldNames().forEachRemaining(keys::add);
    for(String key:keys)items.add(JSON.getNodeFactory().textNode(key)+": "+jsonb(node.get(key)));
    return "{"+String.join(", ",items)+"}";
  }

  @Test @SuppressWarnings({"rawtypes","unchecked"})
  void changedReleaseCannotLookLikeAnOutstandingIncompatibility() throws Exception {
    var f=CsvDiscoveryProofTest.fixture();
    var input=JSON.writeValueAsBytes(f.get("completeQuery"));
    var query=CsvDiscoveryProof.parse(input,"t1");
    var reader=mock(RowModelRemote.Authority.class);
    when(reader.actor()).thenReturn(new PrincipalContext("reader","t1",PrincipalContext.ActorType.SERVICE,
        "gateway","1","issuer","audience",Set.of("ouf.semantic.row-model.read")));
    var pins=mock(RowModelPins.class);
    when(pins.live()).thenReturn(true);
    var original=new RowModelCatalog.View(new RowModelCatalog.Catalog("1",query.publicationSetId(),"sha256:"+"a".repeat(64)),"v");
    var changed=new RowModelCatalog.View(new RowModelCatalog.Catalog("2",UUID.randomUUID(),"sha256:"+"b".repeat(64)),"v2");
    when(pins.current("t1")).thenReturn(original,changed);
    var source=mock(javax.sql.DataSource.class);
    when(source.getConnection()).thenReturn(mock(java.sql.Connection.class));
    var service=new DiscoveryAssessmentService(db,JSON,new ReviewBatchProperties(true,10,Duration.ofMinutes(15),100),null,null);
    service.configure(new DataSourceTransactionManager(source),Optional.of(pins));
    var sources=mock(DiscoveryService.class);
    service.sources(sources);
    when(sources.configurationDigest()).thenReturn("frame");
    when(sources.requireActiveFrame()).thenReturn(7L);
    var context=JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(ExternalCandidateEvidenceTest.context("colore"));
    ((com.fasterxml.jackson.databind.node.ObjectNode)context.get("origin")).put("tenantId","t1");
    var policy=JSON.createObjectNode().put("publicationSetId",query.publicationSetId().toString())
        .put("frameDigest","frame").put("frameGeneration",7).put("residualHash",hash(context));
    policy.set("discoveryContext",context);
    policy.putArray("admittedProviderIds").add("ONTOPIA_MIRROR").add("catalog-a");
    var audit=JSON.createObjectNode().put("completedCandidateCount",1);
    audit.set("sourceProviderIds",policy.get("admittedProviderIds"));
    var job=rows("select j.request_id,j.created_by_subject");
    when(job.list()).thenReturn(List.of(new CsvDiscoveryProof.Search(UUID.randomUUID(),"scope",
        "SUCCEEDED","ACTIVE",policy,audit,1,1,0,1,0,5)));
    assertThatThrownBy(()->service.csvProof(input,reader)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    assertThatThrownBy(()->service.csvProof(input,reader)).isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test @SuppressWarnings({"rawtypes","unchecked"})
  void externalFitIsIssuedByTheServiceOnlyAfterCheckingTheRelease() throws Exception {
    var f=ExternalCandidateEvidenceTest.fixture();
    var request=JSON.treeToValue(f.get("assessment"),AssessRequest.class);
    var context=JSON.treeToValue(f.get("tableContext"),AssessContext.class);
    var profile=context.profile();
    var actor=new PrincipalContext("mapper","t1",PrincipalContext.ActorType.HUMAN,
        "gateway","1","issuer","audience",Set.of("ouf.semantic.discovery"));
    var authority=new AuthorityGeneration("fixture",1,hash(f.get("receipt")).substring(7));
    String row=context.rowClassRef(), iri=request.target().path().getLast();
    var mirror=RowModelMirror.synthetic("<"+row+"> a <urn:ns:owl:Class> .",hash(f.get("inputs")));
    var ontology=new TableOntology(mirror,true);
    var set=UUID.fromString(f.at("/inputs/catalog/publicationSetId").asText());
    var revision=UUID.fromString(f.at("/inputs/catalog/members/0/revisionId").asText());
    var view=new RowModelCatalog.View(new RowModelCatalog.Catalog("1",set,"sha256:"+context.catalogHash()),ontology.generation());
    var pins=mock(RowModelPins.class);
    when(pins.live()).thenReturn(true);
    when(pins.current("t1")).thenReturn(view);
    when(pins.discovery("t1",profile,context.catalogHash())).thenReturn(new RowModelPins.Selection(view,ontology,
        hash(f.get("metadata")),null,null,new CsvDiscoveryProfile(profile,List.of("id","c"),null)));
    var source=mock(javax.sql.DataSource.class);
    when(source.getConnection()).thenReturn(mock(java.sql.Connection.class));
    var service=new DiscoveryAssessmentService(db,JSON.copy().findAndRegisterModules(),new ReviewBatchProperties(true,10,Duration.ofMinutes(15),100),
        ontology,new RdfInterchangeCodec(new SafeRdfParser()));
    service.configure(new DataSourceTransactionManager(source),Optional.of(pins));
    var sources=mock(DiscoveryService.class);
    service.sources(sources);
    when(sources.configurationDigest()).thenReturn("frame");
    when(sources.requireActiveFrame()).thenReturn(7L);
    String provider=ExternalCandidateEvidenceTest.PROVIDER,name=ExternalCandidateEvidenceTest.NAME;
    when(sources.admitsExternal(provider,name,"HIGH",iri)).thenReturn(false,true);
    var now=Instant.parse("2026-12-30T10:05:00Z");
    when(rows("select clock_timestamp()").single()).thenReturn(now);
    String rdf=ExternalCandidateEvidenceTest.RDF;
    var candidate=new CandidateEvidence(iri,"PROPERTY",provider,iri,"text/turtle",DiscoveryJobService.hash(rdf),null);
    when(rows("select c.canonical_uri").optional()).thenReturn(Optional.of(new CandidateRow(candidate,now.plusSeconds(3600))));
    var origin=JSON.treeToValue(((com.fasterxml.jackson.databind.node.ObjectNode)f.get("receipt").deepCopy())
        .put("tenantId",actor.tenantId()),it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.MeaningOrigin.class);
    var discoveryContext=new it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context(
        null,List.of(),null,List.of("colore"),List.of("oggetto"),true,origin);
    var assertion=mock(java.sql.ResultSet.class);
    when(assertion.getString(1)).thenReturn(JSON.writeValueAsString(Map.of("frameDigest","frame","frameGeneration",7,
        "admittedProviderIds",List.of(provider),"discoveryContext",discoveryContext,
        "residualHash",hash(JSON.valueToTree(discoveryContext)))));
    when(assertion.getString(2)).thenReturn(JSON.writeValueAsString(List.of(Map.of("providerId",provider,
        "providerName",name,"providerTrust","HIGH","sourceLocation",iri,"rdfSha256",candidate.contentHash()))));
    when(assertion.getString(3)).thenReturn(name);
    when(assertion.getString(4)).thenReturn("HIGH");
    when(assertion.getBytes(5)).thenReturn(rdf.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    when(statement("select j.provider_policy").query(any(RowMapper.class))).thenAnswer(call->{
      var result=mock(JdbcClient.MappedQuerySpec.class);
      var proof=call.getArgument(0,RowMapper.class).mapRow(assertion,0);
      when(result.optional()).thenReturn(Optional.ofNullable(proof));
      return result;
    });
    var member=statement("select revision_id from ouf_sem.semantic_publication_member");
    var present=mock(JdbcClient.MappedQuerySpec.class);
    var absent=mock(JdbcClient.MappedQuerySpec.class);
    when(present.optional()).thenReturn(Optional.of(revision));
    when(absent.optional()).thenReturn(Optional.empty());
    when(member.param(eq("iri"),anyString())).thenAnswer(call->{
      doReturn(row.equals(call.getArgument(1))?present:absent).when(member).query(UUID.class);
      return member;
    });
    when(rows("select a.artifact_id,r.revision_id").list()).thenReturn(List.of(new Publication(
        UUID.fromString("00000000-0000-4000-8000-000000000044"),revision,row,"1.0.0","CLASS",set,view.generation(),null,0)));
    var digest=mock(JdbcClient.MappedQuerySpec.class);
    var hashing=statement("select encode");
    when(hashing.query(String.class)).thenReturn(digest);
    when(hashing.param(eq("payload"),anyString())).thenAnswer(call->{
      var value=JSON.readTree(call.getArgument(1,String.class));
      when(digest.single()).thenReturn(DiscoveryJobService.hash(jsonb(value)));
      return hashing;
    });
    var insert=statement("insert into ouf_sem.discovery_assessment");
    var receipt=mock(java.sql.ResultSet.class);
    when(receipt.next()).thenReturn(true);
    when(receipt.getBoolean("exact")).thenReturn(true);
    when(receipt.getObject(3,OffsetDateTime.class)).thenReturn(now.plusSeconds(900).atOffset(ZoneOffset.UTC));
    var terminal=new java.util.concurrent.atomic.AtomicReference<Binding>();
    when(insert.param(eq("payload"),anyString())).thenAnswer(call->{
      var payload=JSON.readTree(call.getArgument(1,String.class));
      var column="COLUMN".equals(payload.at("/csv/term/role").asText());
      if(column)terminal.set(JSON.treeToValue(payload,Binding.class));
      var ref=column?f.at("/adoption/assessRef").asText():"00000000-0000-4000-8000-000000000043";
      when(receipt.getObject(1,UUID.class)).thenReturn(UUID.fromString(ref));
      when(receipt.getString(2)).thenReturn(DiscoveryJobService.hash(jsonb(payload)));
      return insert;
    });
    when(statement("select assess_ref,binding_hash").query(any(ResultSetExtractor.class)))
        .thenAnswer(call->call.getArgument(0,ResultSetExtractor.class).extractData(receipt));
    var unproven=service.assess(actor,authority,()->authority,request,context);
    assertThat(unproven.gaps()).contains("CANDIDATE_RELEASE_UNPROVEN");
    assertThat(unproven.terms()).isEmpty();
    var fit=service.assess(actor,authority,()->authority,request,context);
    assertThat(fit.verdict()).isEqualTo(Verdict.FIT);
    assertThat(fit.terms().getFirst().published().revisionId()).isEqualTo(revision);
    assertThat(fit.terms().getLast().published()).isNull();
    assertThat(fit.terms().getLast().bindingHash()).isEqualTo(fit.bindingHash());
    assertThat(fit.evidence()).extracting(Evidence::code).contains("EXTERNAL_RELEASE_VERIFIED");
    var response=JSON.copy().findAndRegisterModules().valueToTree(fit);
    // 1299 includes the authenticated tenant in the durable origin and hence in both receipt hashes.
    var shared=CsvDiscoveryProofTest.fixture();
    assertThat(response).isEqualTo(shared.at("/verified/assessment"));
    var query=CsvDiscoveryProofTest.parse((com.fasterxml.jackson.databind.node.ObjectNode)shared.get("query"));
    var display=ExternalCandidateEvidence.display(candidate,rdf.getBytes(java.nio.charset.StandardCharsets.UTF_8),name);
    var mapper=JSON.copy().findAndRegisterModules();
    assertThat(read(query.verified(mapper,fit,context,request.analysisId(),display))).isEqualTo(shared.get("verified"));
    var large=new Assessment(fit.verdict(),fit.assessRef(),fit.bindingHash(),fit.expiresAt(),
        List.of(new Evidence("TEST",1,Map.of("value","\u00e8".repeat(32768)))),List.of(),List.of(),fit.terms(),fit.availability());
    assertThatThrownBy(()->query.verified(mapper,large,context,request.analysisId(),display))
        .isInstanceOf(RowModelRemote.TooLarge.class);

    var stored=rows("select binding::text, binding_hash, expires_at");
    var binding=terminal.get();
    when(stored.optional()).thenReturn(Optional.of(new Receipt(binding,fit.assessRef(),fit.bindingHash(),fit.expiresAt())));
    var reader=mock(RowModelRemote.Authority.class);
    when(reader.actor()).thenReturn(actor);
    when(reader.generation()).thenReturn(authority);
    var job=rows("select j.request_id,j.created_by_subject");
    var policy=JSON.readTree(assertion.getString(1));
    var audit=JSON.createObjectNode().put("completedCandidateCount",1);
    audit.putArray("sourceProviderIds").add(provider);
    when(job.list()).thenReturn(List.of(new CsvDiscoveryProof.Search(query.candidate().requestId(),binding.scope(),
        "SUCCEEDED","ACTIVE",policy,audit,1,1,0,0,0,5)));
    var analysis=mock(JdbcClient.MappedQuerySpec.class);
    when(statement("select analysis_id from ouf_sem.discovery_assessment").query(String.class)).thenReturn(analysis);
    when(analysis.optional()).thenReturn(Optional.of(request.analysisId()));
    var text=rows("select content_bytes,provider_name");
    when(text.optional()).thenReturn(Optional.of(display));
    var existing=rows("select assess_ref,binding_hash from ouf_sem.discovery_assessment");
    var root=fit.terms().getFirst();
    var rootFit=new Assessment(fit.verdict(),root.assessRef(),root.bindingHash(),fit.expiresAt(),
        fit.evidence(),fit.gaps(),fit.reasonCodes());
    when(existing.optional()).thenReturn(Optional.of(rootFit),Optional.of(fit));
    var input=JSON.writeValueAsBytes(shared.get("query"));
    clearInvocations(insert);
    assertThat(read(service.csvProof(input,reader))).isEqualTo(shared.get("verified"));
    var previous=JSON.writeValueAsBytes(CsvDiscoveryProofTest.onboarding().get("query"));
    assertThatThrownBy(()->service.csvProof(previous,reader)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(insert);
    verify(sources,never()).executeOne();
    for(String field:List.of("operationId","classificationGeneration","evidenceHash","requestId","candidateId",
        "assessRef","bindingHash","publicationSetId")){
      var wrong=(com.fasterxml.jackson.databind.node.ObjectNode)shared.get("query").deepCopy();
      switch(field){
        case "classificationGeneration" -> wrong.put(field,4);
        case "evidenceHash" -> wrong.put(field,"sha256:"+"0".repeat(64));
        case "bindingHash" -> wrong.put(field,"0".repeat(64));
        default -> wrong.put(field,UUID.randomUUID().toString());
      }
      assertThatThrownBy(()->service.csvProof(JSON.writeValueAsBytes(wrong),reader))
          .as(field).isInstanceOf(SecurityException.class);
    }
    var differentPin=new RowModelPins.Selection(view,ontology,"sha256:"+"0".repeat(64),null,null,
        new CsvDiscoveryProfile(profile,List.of("id","c"),null));
    var originalPin=pins.discovery("t1",profile,context.catalogHash());
    when(pins.discovery("t1",profile,context.catalogHash())).thenReturn(differentPin,originalPin);
    assertThatThrownBy(()->service.csvProof(input,reader)).isInstanceOf(RowModelRemote.Stale.class);
    var changed=new RowModelCatalog.View(
        new RowModelCatalog.Catalog("2",UUID.randomUUID(),view.catalog().hash()),view.generation());
    when(pins.current("t1")).thenReturn(changed,view,changed,view);
    assertThatThrownBy(()->service.csvProof(input,reader)).isInstanceOf(RowModelRemote.Stale.class);
    when(existing.optional()).thenReturn(Optional.of(rootFit),Optional.of(fit));
    assertThatThrownBy(()->service.csvProof(input,reader)).isInstanceOfSatisfying(GovernanceService.Conflict.class,
        error->assertThat(error.getMessage()).isEqualTo("SEM_ASSESS_BINDING_STALE"));
    when(rows("select clock_timestamp()").single()).thenReturn(fit.expiresAt(),now);
    assertThatThrownBy(()->service.csvProof(input,reader)).isInstanceOfSatisfying(GovernanceService.Conflict.class,
        error->assertThat(error.reason()).isEqualTo("ASSESS_RECEIPT_EXPIRED"));
    var current=new CurrentContext(profile.profileDigest(),context.catalogHash(),row);
    var selected=pins.discovery("t1",profile,context.catalogHash());
    when(rows("select clock_timestamp()").single()).thenReturn(fit.expiresAt(),now);
    assertThatThrownBy(()->service.requireFit(fit.assessRef(),request.analysisId(),binding.scope(),current,
        "t1",selected,authority,()->authority)).isInstanceOfSatisfying(GovernanceService.Conflict.class,
        error->assertThat(error.reason()).isEqualTo("ASSESS_RECEIPT_EXPIRED"));
    assertThatThrownBy(()->service.requireFit(fit.assessRef(),request.analysisId(),"other",current,
        "t1",selected,authority,()->authority)).hasMessage("SEM_ASSESS_BINDING_STALE");

    // An ACTIVE homonym must also be the primary provider's exact revision in this set.
    var published=UUID.fromString("00000000-0000-4000-8000-000000000056");
    var property=new Publication(UUID.randomUUID(),published,iri,"1.0.0","PROPERTY",set,
        candidate.contentHash(),candidate.contentHash(),0);
    when(absent.optional()).thenReturn(Optional.of(published));
    var publications=rows("select a.artifact_id,r.revision_id");
    var rowMember=new Publication(UUID.randomUUID(),revision,row,"1.0.0","CLASS",set,view.generation(),null,0);
    when(publications.list()).thenReturn(List.of(property),List.of(property),List.of(rowMember),List.of(property));
    var exact=mock(JdbcClient.MappedQuerySpec.class);
    when(statement("select exists(select from ouf_sem.revision_adoption").query(Boolean.class)).thenReturn(exact);
    when(exact.single()).thenReturn(false,true);
    assertThatThrownBy(()->service.assess(actor,authority,()->authority,request,context))
        .hasMessage("SEM_ASSESS_BINDING_STALE");
    var active=service.assess(actor,authority,()->authority,request,context);
    assertThat(active.verdict()).isEqualTo(Verdict.FIT);
    assertThat(active.availability().published()).isEqualTo(new PublicationRef(iri,"1.0.0",published,set));
    assertThat(active.terms().getLast().published()).isEqualTo(active.availability().published());
  }

  private final JdbcClient db = mock(JdbcClient.class);

  private JdbcClient.StatementSpec statement(String fragment) {
    var statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
    when(db.sql(contains(fragment))).thenReturn(statement);
    return statement;
  }

  @SuppressWarnings({"rawtypes","unchecked"})
  private JdbcClient.MappedQuerySpec rows(String fragment) {
    var result = mock(JdbcClient.MappedQuerySpec.class);
    when(statement(fragment).query(any(RowMapper.class))).thenReturn(result);
    return result;
  }

  @Test @SuppressWarnings({"rawtypes","unchecked"})
  void assessCannotIssueFitForADiscordantPublishedRange(@TempDir Path temp) throws Exception {
    var ontology = new TableOntology(RowModelMirror.load(temp.resolve("mirror"), LiveCatalogTest.TURTLE));
    var pins = mock(RowModelPins.class);
    var set = UUID.randomUUID();
    var revision = UUID.randomUUID();
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("v1", set, "sha256:"+"a".repeat(64)), ontology.generation());
    when(pins.live()).thenReturn(true);
    when(pins.current("tenant")).thenReturn(view);
    when(pins.discovery(eq("tenant"), any(), anyString())).thenReturn(
        new RowModelPins.Selection(view, ontology, "sha256:"+"f".repeat(64)));
    var source = mock(javax.sql.DataSource.class);
    when(source.getConnection()).thenReturn(mock(java.sql.Connection.class));
    var service = new DiscoveryAssessmentService(db, JSON, new ReviewBatchProperties(true, 10, Duration.ofMinutes(15), 100),
        ontology, new RdfInterchangeCodec(new SafeRdfParser()));
    service.configure(new DataSourceTransactionManager(source), Optional.of(pins));
    var now = Instant.now();
    when(rows("select clock_timestamp()").single()).thenReturn(now);
    var term = ontology.property(NS+"focale");
    var release = term.release();
    var candidate = new CandidateEvidence(term.iri(),term.type(),OntopiaMirrorProvider.ID,release.sourceRef(),
        "application/n-triples",release.contentHash(),release.companionHash());
    when(rows("from ouf_sem.discovery_request").optional()).thenReturn(Optional.of(new CandidateRow(candidate,now.plusSeconds(600))));
    var member = statement("select revision_id from ouf_sem.semantic_publication_member");
    var present = mock(JdbcClient.MappedQuerySpec.class);
    var absent = mock(JdbcClient.MappedQuerySpec.class);
    when(present.optional()).thenReturn(Optional.of(revision));
    when(absent.optional()).thenReturn(Optional.empty());
    when(member.param(eq("iri"),anyString())).thenAnswer(call -> {
      doReturn((NS+"osservataCon").equals(call.getArgument(1)) ? present : absent).when(member).query(UUID.class);
      return member;
    });
    when(rows("select a.artifact_id,r.revision_id").list()).thenReturn(List.of(new Publication(UUID.randomUUID(),
        revision, NS+"osservataCon", "1.0.0", "RELATIONSHIP", set, "b".repeat(64), null, 0)));
    var nativeDefinition = mock(JdbcClient.MappedQuerySpec.class);
    when(nativeDefinition.single()).thenReturn(JSON.writeValueAsString(Map.of("domainRefs",List.of(NS+"Occultazione"),
        "rangeRefs",List.of(NS+"Altro"))));
    when(statement("select definition_json").query(String.class)).thenReturn(nativeDefinition);
    var digest = mock(JdbcClient.MappedQuerySpec.class);
    when(digest.single()).thenReturn("e".repeat(64));
    when(statement("select encode").query(String.class)).thenReturn(digest);
    var insert = statement("insert into ouf_sem.discovery_assessment");
    var row = mock(java.sql.ResultSet.class);
    // Only an exact binding reuses the primary receipt without reserving a derived answer.
    when(row.next()).thenReturn(true);
    when(row.getBoolean("exact")).thenReturn(true);
    when(row.getObject(1,UUID.class)).thenReturn(UUID.randomUUID());
    when(row.getObject(3,OffsetDateTime.class)).thenReturn(now.plusSeconds(600).atOffset(ZoneOffset.UTC));
    when(statement("select assess_ref,binding_hash").query(any(ResultSetExtractor.class)))
        .thenAnswer(call -> call.getArgument(0,ResultSetExtractor.class).extractData(row));

    var actor = new PrincipalContext("mapper","tenant",PrincipalContext.ActorType.HUMAN,
        "gateway","1","issuer","audience",Set.of("ouf.semantic.discovery"));
    var authority = new AuthorityGeneration("fixture",1,"a".repeat(64));
    var profile = new Profile(UUID.randomUUID().toString(),1,"table:0","b".repeat(64),"d".repeat(64));
    var column = new TargetProfile(0,"row",DataType.INTEGER,3L,0L,null);
    var fields = JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(column);
    fields.remove("valueClassRef");
    var context = new AssessContext(profile,"a".repeat(64),NS+"Occultazione",hash(fields).substring(7),column,null,null);
    var request = new AssessRequest("a".repeat(64),1L,new CandidateRef(UUID.randomUUID(),UUID.randomUUID(),null),
        new Target(0,"row",List.of(NS+"osservataCon",NS+"focale"),new Transform("IDENTITY",1,JSON.createObjectNode())));
    var follow = new AssessRequest(request.analysisId(), 1L, request.candidate(), request.target(), PREVIOUS);
    var saved = rows("select binding::text, binding_hash, expires_at");
    var origin = proof(set, revision, "v");
    var old = new Binding("rules", "scope", ontology.generation(), authority, request, context, candidate,
        null, "digest", new AssessmentRules.Result(Verdict.FIT,List.of(),List.of(),List.of()),
        now.plusSeconds(60).toString(), "pin", new CsvBinding(new CsvTerm(term.iri(),"PROPERTY","COLUMN",null),
            null, origin));
    when(saved.optional()).thenThrow(new org.springframework.dao.QueryTimeoutException("timeout"))
        .thenReturn(Optional.of(new Receipt(old, PREVIOUS.assessRef(), PREVIOUS.bindingHash(), now.plusSeconds(60))));
    assertThatThrownBy(() -> service.assess(actor,authority,() -> authority,follow,context))
        .isInstanceOf(RowModelCatalog.Temporary.class);
    var resumed = service.assess(actor,authority,() -> authority,follow,context);
    assertThat(resumed.reuse().reason()).isEqualTo("REVISION_CHANGED");
    verify(insert,never()).update();
    var result = service.assess(actor,authority,() -> authority,request,context);
    assertThat(result.verdict()).isEqualTo(Verdict.INSUFFICIENT_EVIDENCE);
    assertThat(result.reasonCodes()).containsExactly("PUBLISHED_LINK_MISMATCH");
    assertThat(result.terms()).isEmpty();
    verify(insert).param("verdict","INSUFFICIENT_EVIDENCE");
    verify(insert,never()).param("verdict","FIT");

    var name=NS+"Occultazione";
    var projected=JSON.createObjectNode().put("contract",CsvReaderProofs.PROOFS_V1)
        .put("profileHash","sha256:"+profile.profileDigest()).put("columnCount",1);
    projected.putArray("columns").addObject().put("ordinal",0).put("reader","INTEGER_V1").put("partial",false);
    var proofs=new CsvReaderProofs(projected,hash(projected));
    var compact=new TargetProfile(0,name,DataType.INTEGER,null,null,null);
    var reduced=JSON.createObjectNode().put("ordinal",0).put("subjectRef",name).put("dataType","INTEGER");
    var reducedContext=new AssessContext(profile,context.catalogHash(),name,hash(reduced).substring(7),compact,null,null);
    var args=JSON.createObjectNode().put("proofHash",proofs.digest());
    var typed=new AssessRequest(request.analysisId(),1L,request.candidate(),
        new Target(0,name,request.target().path(),new Transform("INTEGER_V1",1,args)));
    assertThatThrownBy(()->service.assess(actor,authority,()->authority,typed,reducedContext))
        .hasMessage(CsvDiscoveryProfile.INVALID);
    when(pins.discovery(eq("tenant"), any(), anyString())).thenReturn(
        new RowModelPins.Selection(view,ontology,"sha256:"+"f".repeat(64),proofs,null,
            new CsvDiscoveryProfile(profile,List.of("focale"),proofs)));
    assertThatThrownBy(()->service.assess(actor,authority,()->authority,request,context))
        .hasMessage(CsvReaderProofs.CONTEXT);
    when(statement("insert into ouf_sem.csv_reader_practice").update()).thenReturn(1);
    var pending=mock(JdbcClient.MappedQuerySpec.class);
    when(pending.optional()).thenReturn(Optional.empty());
    var superseded=statement("select assess_ref from ouf_sem.discovery_assessment");
    doReturn(pending).when(superseded).query(UUID.class);
    var checked=service.assess(actor,authority,()->authority,typed,reducedContext);
    assertThat(checked.verdict()).isEqualTo(Verdict.INSUFFICIENT_EVIDENCE);
    assertThat(checked.reasonCodes()).containsExactly("PUBLISHED_LINK_MISMATCH");
    assertThat(checked.terms()).isEmpty();
    verify(insert,times(2)).param("verdict","INSUFFICIENT_EVIDENCE");
    verify(insert,never()).param("verdict","FIT");
    args.put("proofHash","sha256:"+"e".repeat(64));
    assertThatThrownBy(()->service.assess(actor,authority,()->authority,typed,reducedContext))
        .hasMessage(CsvReaderProofs.CONTEXT);
  }
}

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

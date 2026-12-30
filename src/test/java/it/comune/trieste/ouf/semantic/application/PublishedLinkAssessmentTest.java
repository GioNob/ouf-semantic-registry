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

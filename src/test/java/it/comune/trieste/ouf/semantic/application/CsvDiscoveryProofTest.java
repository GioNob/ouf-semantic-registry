package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogProvider;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.Test;

class CsvDiscoveryProofTest {
  static ObjectNode fixture() throws Exception {
    byte[] bytes=Files.readAllBytes(Path.of("src/test/resources/discovery/owner-proof-tenant.json"));
    assertThat(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)))
        .isEqualTo("0773f12d5507cb7d7951f4ae4fa007a73112a01c0c692cbd1d1abf5c3d05c8a8");
    return read(bytes);
  }

  // Frozen Onboarding document. Only the candidate binding changed with the tenant chain.
  static ObjectNode onboarding() throws Exception {
    byte[] bytes=Files.readAllBytes(Path.of("src/test/resources/discovery/owner-proof-proposal.json"));
    assertThat(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)))
        .isEqualTo("3ff68c61a51f8c8c5ba061d80eb4f98af4aa4483b3bf0c40bdfac54b940945da");
    return read(bytes);
  }

  static CsvDiscoveryProof parse(ObjectNode query) throws Exception {
    return CsvDiscoveryProof.parse(JSON.writeValueAsBytes(query),"t1");
  }

  @Test void bothOwnerVectorsUseTheActualRequestAndTheSharedAssessment() throws Exception {
    var f=fixture();
    var external=ExternalCandidateEvidenceTest.fixture();
    assertThat(f.at("/verified/assessment")).isEqualTo(external.get("assessmentResponse"));
    assertThat(f.at("/verified/context")).isEqualTo(external.get("adoptionContext"));
    assertThat(f.at("/verified/analysisId")).isEqualTo(external.at("/assessment/analysisId"));
    assertThat(parse((ObjectNode)f.get("query")).requestHash()).isEqualTo(f.at("/verified/requestHash").asText());
    assertThat(read(parse((ObjectNode)f.get("completeQuery")).complete())).isEqualTo(f.get("complete"));
    var a=f.at("/verified/assessment");
    var mapper=JSON.copy().findAndRegisterModules();
    var terms=List.of(mapper.treeToValue(a.get("terms"),TableDiscovery.AssessedTerm[].class));
    var fit=new TableDiscovery.Assessment(TableDiscovery.Verdict.FIT,UUID.fromString(a.get("assessRef").asText()),
        a.get("bindingHash").asText(),java.time.Instant.parse(a.get("expiresAt").asText()),
        List.of(mapper.treeToValue(a.get("evidence"),TableDiscovery.Evidence[].class)),List.of(),List.of(),terms,
        new TableDiscovery.Availability(null));
    var display=new ExternalCandidateEvidence.Display("Colore","Colore dell'oggetto.",ExternalCandidateEvidenceTest.NAME);
    assertThat(read(parse((ObjectNode)f.get("query")).verified(mapper,fit,
        mapper.treeToValue(external.get("tableContext"),TableDiscovery.AssessContext.class),
        external.at("/assessment/analysisId").asText(),display))).isEqualTo(f.get("verified"));
  }

  @Test void closedVariantsRejectCoercionDuplicatesTrailingDataAndWrongWorkloadTenant() throws Exception {
    var f=fixture();
    for(var key:List.of("query","completeQuery")){
      var q=(ObjectNode)f.get(key);
      for(var name:q.properties().stream().map(Map.Entry::getKey).toList()){
        var copy=q.deepCopy();
        copy.remove(name);
        assertThatIllegalArgumentException().isThrownBy(()->parse(copy));
      }
      for(var copy:List.of(q.deepCopy().put("contract","other"),q.deepCopy().put("state","WAIT"),
          q.deepCopy().put("classificationGeneration","3"),q.deepCopy().put("classificationGeneration",0),
          q.deepCopy().put("operationId","1-1-1-1-1"),q.deepCopy().put("evidenceHash","abc"),
          q.deepCopy().put("ordinal",1),q.deepCopy().put("state",key.equals("query")?"NO_MATCH":"CANDIDATE_AVAILABLE")))
        assertThatIllegalArgumentException().isThrownBy(()->parse(copy));
      for(String invalid:List.of(q+"{}", "{\"tenantId\":\"t1\","+q.toString().substring(1)))
        assertThatIllegalArgumentException().isThrownBy(()->CsvDiscoveryProof.parse(
            invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8),"t1"));
      assertThatThrownBy(()->parse(q.deepCopy().put("tenantId","other"))).isInstanceOf(SecurityException.class);
    }
  }

  @Test void coverageRecordsTheReleaseAndDetectsAPotentiallyHiddenLocalResult() throws Exception {
    var live=mock(LiveCatalogProvider.class);
    when(live.providerId()).thenReturn("catalog-a");
    when(live.enabled()).thenReturn(true);
    when(live.eligible(any())).thenReturn(true);
    when(live.configurationIdentity()).thenReturn("a");
    var service=spy(new DiscoveryService(null,List.of(live),null,JSON,null));
    doReturn(2L).when(service).requireActiveFrame();
    var tenantView=new RowModelCatalog.View(new RowModelCatalog.Catalog("1",UUID.randomUUID(),"sha256:"+"a".repeat(64)),"v");
    var catalog=mock(RowModelCatalog.class);
    var release=new RowModelCatalog.Release(null,tenantView,null,null);
    when(catalog.snapshot()).thenReturn(release);
    var catalogs=mock(org.springframework.beans.factory.ObjectProvider.class);
    when(catalogs.getIfAvailable()).thenReturn(catalog);
    ReflectionTestUtils.setField(service,"catalogs",catalogs);
    var reads=mock(SemanticReadService.class);
    var local=new DiscoveryLocalCatalog(reads,id->true);
    var c=ExternalCandidateEvidenceTest.context("colore");
    assertThat(service.csvPolicy("PROPERTY","colore",c,local)).doesNotContainKey("publicationSetId");
    verifyNoInteractions(catalogs);
    ReflectionTestUtils.setField(service,"csvProofEnabled",true);
    assertThat(service.csvPolicy("PROPERTY","colore",c,local))
        .containsEntry("publicationSetId",tenantView.catalog().publicationSetId()).doesNotContainKey("localTruncated");
    when(reads.search(eq("colore"),eq("ACTIVE"),eq(33),eq("PROPERTY"),isNull(),isNull(),isNull(),any(),
        eq(tenantView.catalog().publicationSetId())))
        .thenReturn(Collections.nCopies(33,Map.of("local_name","different")));
    assertThat(service.csvPolicy("PROPERTY","colore",c,local)).containsEntry("localTruncated",true);
  }

  @Test void historicalAbsenceWithoutPublicationNeedsANewAuthorizedSearch() throws Exception {
    var owner=onboarding();
    assertThat(owner.get("completeQuery")).isEqualTo(fixture().get("completeQuery"));
    var query=parse((ObjectNode)owner.get("completeQuery"));
    var policy=JSON.createObjectNode();
    policy.putArray("admittedProviderIds").add("ONTOPIA_MIRROR").add("catalog-a");
    var audit=JSON.createObjectNode().put("completedCandidateCount",0);
    audit.set("sourceProviderIds",policy.get("admittedProviderIds"));
    var job=new CsvDiscoveryProof.Search(UUID.randomUUID(),"scope","SUCCEEDED","ACTIVE",policy,audit,0,0,0,0,0,5);
    assertThatThrownBy(()->query.requireComplete(query.publicationSetId(),job)).isInstanceOf(RowModelRemote.Stale.class);
    policy.put("localOnlyReason","LIVE_TERMS_OR_CATALOG_UNAVAILABLE");
    assertThatThrownBy(()->query.requireComplete(query.publicationSetId(),job)).isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void onlyDurableCompleteCoverageProvesAbsence() throws Exception {
    var query=parse((ObjectNode)fixture().get("completeQuery"));
    var current=query.publicationSetId();
    var policy=JSON.createObjectNode().put("publicationSetId",current.toString());
    policy.putArray("admittedProviderIds").add("ONTOPIA_MIRROR").add("catalog-a");
    var audit=JSON.createObjectNode().put("completedCandidateCount",0);
    audit.set("sourceProviderIds",policy.get("admittedProviderIds"));
    var job=new CsvDiscoveryProof.Search(UUID.randomUUID(),"scope","SUCCEEDED","ACTIVE",policy,audit,0,0,0,0,0,5);
    query.requireComplete(current,job);
    policy.putObject("catalogStates").put("ONTOPIA_MIRROR","ANSWERED").put("catalog-a","WAITING");
    assertThatThrownBy(()->query.requireComplete(current,job)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    policy.remove("catalogStates");
    audit.put("completedCandidateCount",2);
    for(var incomplete:List.of(
        new CsvDiscoveryProof.Search(job.id(),"scope","SUCCEEDED","ACTIVE",policy,audit,2,1,0,0,0,5),
        new CsvDiscoveryProof.Search(job.id(),"scope","SUCCEEDED","ACTIVE",policy,audit,2,2,1,0,0,5),
        new CsvDiscoveryProof.Search(job.id(),"scope","SUCCEEDED","ACTIVE",policy,audit,2,2,0,1,0,5)))
      assertThatThrownBy(()->query.requireComplete(current,incomplete)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    audit.put("completedCandidateCount",0);
    policy.putArray("missingProviderIds").add("catalog-a");
    assertThatThrownBy(()->query.requireComplete(current,job)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    policy.remove("missingProviderIds");
    for(String flag:List.of("truncated","localTruncated","continuationRequestId","remainingProviders","localOnlyReason")){
      policy.put(flag,true);
      if(flag.equals("truncated") || flag.equals("localTruncated"))
        assertThatThrownBy(()->query.requireComplete(current,job)).isInstanceOf(GovernanceService.Conflict.class).hasMessage("SEARCH_INCOMPLETE");
      else assertThatThrownBy(()->query.requireComplete(current,job)).isInstanceOf(CsvDiscoveryProof.Wait.class);
      policy.remove(flag);
    }
    policy.putObject("catalogWaits").put("catalog-a","RETRY_WAIT");
    assertThatThrownBy(()->query.requireComplete(current,job)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    policy.remove("catalogWaits");
    policy.put("noCandidateReason","SEARCH_INCOMPLETE");
    assertThatThrownBy(()->query.requireComplete(current,job)).isInstanceOf(GovernanceService.Conflict.class).hasMessage("SEARCH_INCOMPLETE");
    policy.remove("noCandidateReason");
    for(String code:List.of("RDF_SELECTION_TRUNCATED","SPARQL_QUERY_BUDGET_EXHAUSTED")){
      policy.putObject("searchDiagnostics").putObject("catalog-a").put("code",code);
      assertThatThrownBy(()->query.requireComplete(current,job)).isInstanceOf(GovernanceService.Conflict.class).hasMessage("SEARCH_INCOMPLETE");
    }
    policy.remove("searchDiagnostics");
    audit.put("completedCandidateCount",1);
    assertThatThrownBy(()->query.requireComplete(current,job)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    audit.put("completedCandidateCount",0).putArray("sourceProviderIds").add("ONTOPIA_MIRROR");
    assertThatThrownBy(()->query.requireComplete(current,job)).isInstanceOf(CsvDiscoveryProof.Wait.class);
    assertThatThrownBy(()->query.requireComplete(current,new CsvDiscoveryProof.Search(job.id(),"scope","CANCELLED",
        "CANCELLED",policy,audit,0,0,0,0,0,5))).isInstanceOf(SecurityException.class);
    assertThatThrownBy(()->query.requireComplete(current,new CsvDiscoveryProof.Search(job.id(),"scope","PENDING",
        "RETRY_WAIT",policy,audit,0,0,0,0,0,900))).isInstanceOfSatisfying(CsvDiscoveryProof.Wait.class,
            wait->assertThat(wait.seconds).isEqualTo(900));
  }
  @Test void expiredNegativeRequiresReassessment() throws Exception {
    var query=parse((ObjectNode)fixture().get("completeQuery"));
    var current=query.publicationSetId();
    var policy=JSON.createObjectNode().put("publicationSetId",current.toString());
    policy.putArray("admittedProviderIds").add("ONTOPIA_MIRROR").add("catalog-a");
    var audit=JSON.createObjectNode().put("completedCandidateCount",1);
    audit.set("sourceProviderIds",policy.get("admittedProviderIds"));
    var job=new CsvDiscoveryProof.Search(UUID.randomUUID(),"scope","SUCCEEDED","ACTIVE",policy,audit,1,1,0,0,1,5);
    assertThatThrownBy(()->query.requireComplete(current,job)).isInstanceOfSatisfying(GovernanceService.Conflict.class,
        e->assertThat(e.reason()).isEqualTo("ASSESS_RECEIPT_EXPIRED"));
  }
}

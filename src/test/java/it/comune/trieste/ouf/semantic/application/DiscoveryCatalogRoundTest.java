package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static it.comune.trieste.ouf.semantic.application.DiscoveryRecovery.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.BoundedGatewayClient.ProviderFailure;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Candidate;
import java.time.OffsetDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Exercise the actual coordinator. SQL fencing and clocks are covered by DiscoveryWorkerFetchRecoveryTest. */
class DiscoveryCatalogRoundTest {
  private final JdbcClient.StatementSpec statement=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
  private final Set<String> admitted=new HashSet<>();
  private final ObjectMapper json=new ObjectMapper();
  private final DiscoveryRecovery machine=mock(DiscoveryRecovery.class);
  private final OffsetDateTime due=OffsetDateTime.now().plusMinutes(10);

  private record Catalog(String providerId,int denied,List<Candidate> rows) implements SemanticDiscoveryProvider,
      SemanticDiscoveryProvider.GatewayCatalog {
    public int concurrency(){return 1;}
    public Set<it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic.Route> requiredRoutes(
        it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic.Route route){return Set.of();}
    public void probe(java.time.Instant deadline){fail("No probe due");}
    public List<Candidate> search(Query query){return rows;}
    public SearchResult searchWithExclusions(Query query){
      if(rows==null)throw new ProviderFailure("PROVIDER_HTTP_503");
      return new SearchResult(rows,denied);
    }
  }

  private void run(List<SemanticDiscoveryProvider> providers) throws Exception {
    run(providers, false);
  }

  private void run(List<SemanticDiscoveryProvider> providers,boolean crash) throws Exception {
    run(providers,crash,null);
  }

  private void run(List<SemanticDiscoveryProvider> providers,boolean crash,MeaningAuthority owner) throws Exception {
    var db=mock(JdbcClient.class);
    when(db.sql(anyString())).thenReturn(statement);
    var scalar=mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(Boolean.class)).thenReturn(scalar);
    when(scalar.single()).thenReturn(true);
    var duration=mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(Long.class)).thenReturn(duration);
    when(duration.single()).thenReturn(60_000L);
    var outcome=mock(JdbcClient.MappedQuerySpec.class);
    when(statement.query(String.class)).thenReturn(outcome);
    when(outcome.optional()).thenReturn(Optional.of(json.writeValueAsString(Map.of("state","RETRY_WAIT",
        "next",due.toString(),"code","PROVIDER_HTTP_503"))));
    when(statement.query()).thenReturn(mock(JdbcClient.ResultQuerySpec.class));
    when(statement.update()).thenReturn(1);

    var worker=new DiscoveryService(db,providers,new SafeRdfParser(),json,
        new TransactionTemplate(mock(PlatformTransactionManager.class)));
    var frame=mock(DiscoveryFrame.class);
    var gate=new DiscoveryFrame.Gate(DiscoveryFrame.State.ACTIVE,0,false,true);
    when(frame.enter()).thenReturn(gate);
    when(frame.start()).thenReturn(gate);
    when(frame.digest()).thenReturn("fixture");
    ReflectionTestUtils.setField(worker,"frame",frame);
    ReflectionTestUtils.setField(worker,"machine",machine);
    var policy=new HashMap<String,Object>(Map.of("frameDigest","fixture","frameGeneration",0,"admittedProviderIds",
        worker.providers().stream().map(SemanticDiscoveryProvider::providerId).toList()));
    if(owner!=null){
      worker.meaningAuthority(owner);
      var context=ExternalCandidateEvidenceTest.context("test");
      policy.put("discoveryContext",context);
      policy.put("residualHash",RowModelJson.hash(json.valueToTree(context)));
      if(crash)policy.put("localMatches",List.of(new DiscoveryLocalCatalog.Hit(
          UUID.randomUUID(),UUID.randomUUID(),"urn:other:test",UUID.randomUUID())));
    }
    var row=new HashMap<String,Object>();
    var job=new Job(UUID.randomUUID(),"fixture",1,row);
    row.putAll(Map.of("provider_policy",json.writeValueAsString(policy),
        "checkpoint_valid",true,"requested_artifact_type","PROPERTY","intent","test"));
    when(machine.next(any(),anyBoolean())).thenReturn(job);
    if(crash){
      var root=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(policy);
      root.putArray("remainingProviders").add("b");
      var step=root.putArray("completedSteps").addObject();
      step.put("provider","a").put("invalid",0).put("bound",0).put("denied",0).put("excluded",0);
      step.putObject("namespaces");
      step.putNull("diagnostics");
      step.putArray("candidates").addObject().put("provider","a").put("name","a").put("uri","urn:test:u")
          .put("type","PROPERTY").put("source","urn:test:u").put("trust","HIGH").put("hash","test");
      row.put("provider_policy",root.toString());
      row.put("started_round",true);
      when(machine.verified(job)).thenReturn(List.of(new Open("b",1,Attempt.RESERVED,false)));
      when(machine.claim(job,true)).thenReturn(job);
    }
    when(machine.history(job)).thenReturn(new HashSet<>(crash?Set.of("a","b"):Set.of()));
    when(machine.claim(job,false)).thenReturn(job);
    when(machine.lock(job)).thenReturn(true);
    when(machine.deadline(any())).thenReturn(due);
    when(machine.admit(eq(job),anyList(),anyList(),anyBoolean())).thenAnswer(call->{
      String id=call.<List<String>>getArgument(1).getFirst();
      assertThat(admitted.add(id)).as("second admission of %s in the same round",id).isTrue();
      return new Lease(job,id,1);
    });
    assertThat(worker.executeOne()).isOne();
    assertThat(admitted).hasSize(providers.size()-(crash?1:0));
  }

  private it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogProvider live(String id){
    var p=mock(it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogProvider.class);
    when(p.providerId()).thenReturn(id);
    when(p.displayName()).thenReturn(id);
    when(p.configurationIdentity()).thenReturn(id);
    when(p.enabled()).thenReturn(true);
    when(p.concurrency()).thenReturn(1);
    when(p.eligible(any())).thenReturn(true);
    return p;
  }

  @Test void partialResidualDoesNotPublishAndRechecksOnReclaim() throws Exception {
    var a=live("a");
    var b=live("b");
    when(a.searchWithNamespaceFilter(any(),any())).thenReturn(new NamespaceFilteredDiscoveryProvider.FilteredResult(
        new SemanticDiscoveryProvider.SearchResult(List.of(term("a","u","HIGH")),0),0));
    when(b.searchWithNamespaceFilter(any(),any())).thenThrow(new ProviderFailure("PROVIDER_HTTP_503"));
    run(List.of(a,b),false,(scope,c)->MeaningAuthority.State.CURRENT);
    verify(machine,atLeastOnce()).checkpoint(any(),contains("\"remainingProviders\":[\"b\"]"));
    verify(machine).pauseRound(any(),isNull());
    verify(machine,never()).continueRound(any(),any(),anyInt());
    verify(statement,never()).param(eq("count"),anyInt());
  }

  @Test void revocationStopsTheMissingProviderAfterRestart() throws Exception {
    var a=live("a");
    var b=live("b");
    run(List.of(a,b),true,(scope,c)->MeaningAuthority.State.REVOKED);
    verify(machine).originDenied(any(),argThat(denied->denied.state==MeaningAuthority.State.REVOKED));
    verify(a,never()).searchWithNamespaceFilter(any(),any());
    verify(b,never()).searchWithNamespaceFilter(any(),any());
    verify(statement,never()).param(eq("count"),anyInt());
  }

  @Test void authorityOutageOnReclaimPreservesDelayAndPreventsSearch() throws Exception {
    var a=live("a");
    var b=live("b");
    run(List.of(a,b),true,(scope,c)->{throw new MeaningAuthority.Temporary(java.time.Duration.ofSeconds(7200));});
    verify(machine).originDenied(any(),argThat(d->d.state==MeaningAuthority.State.WAIT && d.retrySeconds==7200));
    verify(a,never()).searchWithNamespaceFilter(any(),any());
    verify(b,never()).searchWithNamespaceFilter(any(),any());
  }

  @Test void coolingMayEndDuringASiblingCallButNeverReopensTheRound() throws Exception {
    run(List.of(new Catalog("a",0,null),new Catalog("b",0,null)));
    verify(machine).pauseRound(any(),isNull());
  }

  @Test void oneCandidateAfter256DenialsIsPublished() throws Exception {
    var sources=new ArrayList<SemanticDiscoveryProvider>();
    for(int i=1;i<=5;i++)sources.add(new Catalog("source"+i,48,List.of()));
    sources.add(new Catalog("source6",16,List.of(new SemanticDiscoveryProvider.Candidate(
        "urn:test:x","urn:test:x","PROPERTY","HIGH",0.9,List.of(),List.of(),
        "<urn:test:x> a <urn:test:Property> .".getBytes(java.nio.charset.StandardCharsets.UTF_8),
        "text/turtle",null,Map.of(),"source6","source6"))));
    run(sources);
    verify(statement).param("count",1);
    verify(statement).param("denied",256);
  }


  private Candidate term(String provider,String id,String trust){
    var uri="urn:test:"+id;
    return new Candidate(uri,uri,"PROPERTY",trust,0.9,List.of(),List.of(),
        ("<"+uri+"> a <urn:test:Property> .").getBytes(java.nio.charset.StandardCharsets.UTF_8),
        "text/turtle",null,Map.of(),provider,provider);
  }

  @Test void workerKeepsBothSourcesInConfiguredOrder() throws Exception {
    run(List.of(new Catalog("z",0,List.of(term("z","u","LOW"))),
        new Catalog("a",0,List.of(term("a","u","HIGH"),term("a","v","HIGH")))));
    var payload=org.mockito.ArgumentCaptor.forClass(String.class);
    verify(statement).param(eq("b"),payload.capture());
    var terms=json.readTree(payload.getValue());
    assertThat(terms.size()).isEqualTo(2);
    assertThat(terms.at("/0/provider").asText()).isEqualTo("z");
    assertThat(terms.at("/0/provenance/0/providerTrust").asText()).isEqualTo("LOW");
    assertThat(terms.at("/0/provenance/1/providerTrust").asText()).isEqualTo("HIGH");
    assertThat(terms.at("/1/uri").asText()).isEqualTo("urn:test:v");
  }


  @Test void reservedButUnsentCatalogIsReadOnReclaimBeforePublication() throws Exception {
    run(List.of(new Catalog("a",0,null),new Catalog("b",0,List.of(term("b","v","HIGH")))),true);
    assertThat(admitted).containsExactly("b");
    verify(statement).param("count",2);
  }

  @Test void successfulSiblingDoesNotEraseResidualWork() throws Exception {
    run(List.of(new Catalog("a",0,List.of(term("a","u","HIGH"))),new Catalog("b",0,null)));
    verify(machine,atLeastOnce()).checkpoint(any(),contains("\"remainingProviders\":[\"b\"]"));
    verify(statement).param("count",1);
    verify(machine).continueRound(any(),isNull(),eq(1));
  }

  @Test void malformedExternalTextCannotEnterSharedJson() throws Exception {
    var good=term("a","u","HIGH");
    var bad=new Candidate("urn:test:v","urn:test:\0","PROPERTY","HIGH",.9,List.of(),List.of(),
        good.content(),good.mediaType(),null,Map.of("it","bad\ud800"),"a","a");
    var brokenPublisher=new Candidate("urn:test:p","urn:test:p","PROPERTY","HIGH",.9,List.of(),List.of(),
        "<urn:test:p> <http://purl.org/dc/terms/publisher> \"x\\u0000\" .".getBytes(),
        "text/turtle",null,Map.of(),"a","a");
    var brokenKey=new Candidate("urn:test:k","urn:test:k","PROPERTY","HIGH",.9,List.of(),List.of(),
        good.content(),good.mediaType(),null,Map.of("it\0","test"),"a","a");
    var brokenReason=new Candidate("urn:test:r","urn:test:r","PROPERTY","HIGH",.9,List.of("bad\ud800"),List.of(),
        good.content(),good.mediaType(),null,Map.of(),"a","a");
    run(List.of(new Catalog("a",0,List.of(good,bad,brokenKey,brokenPublisher,brokenReason)),new Catalog("b",0,List.of())));
    verify(statement).param("invalid",4);
    verify(statement).param("count",1);
  }

  private it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider mirror(){
    var mirror=mock(it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider.class);
    when(mirror.providerId()).thenReturn("ONTOPIA_MIRROR");
    when(mirror.displayName()).thenReturn("ONTOPIA_MIRROR");
    when(mirror.configurationIdentity()).thenReturn("mirror");
    when(mirror.checkpointIdentity()).thenReturn("a".repeat(64));
    when(mirror.enabled()).thenReturn(true);
    when(mirror.eligible(any())).thenReturn(true);
    return mirror;
  }

  @Test void mirrorIsConsultedButDoesNotContributeExternalCandidates() throws Exception {
    var mirror=mirror();
    var external=live("a");
    when(mirror.searchWithNamespaceFilter(any(),any())).thenReturn(new NamespaceFilteredDiscoveryProvider.FilteredResult(
        new SemanticDiscoveryProvider.SearchResult(List.of(term("ONTOPIA_MIRROR","local","HIGH")),0),0));
    when(external.searchWithNamespaceFilter(any(),any())).thenReturn(new NamespaceFilteredDiscoveryProvider.FilteredResult(
        new SemanticDiscoveryProvider.SearchResult(List.of(),0),0));
    run(List.of(mirror,external),false,(scope,c)->MeaningAuthority.State.CURRENT);
    verify(statement).param("count",0);
    verify(statement).param(eq("diagnostics"),contains("NO_CREDIBLE_CANDIDATE"));
    verify(statement).param("sources",json.writeValueAsString(List.of(mirror.providerId(),external.providerId())));
  }
  @Test void fullInventoryGroupsExternalDeclarationsWithoutTheLocalHit() throws Exception {
    var providers=new ArrayList<SemanticDiscoveryProvider>();
    for(int i=0;i<=16;i++){
      String id=i==0?"ONTOPIA_MIRROR":"catalog-"+i;
      NamespaceFilteredDiscoveryProvider provider=i==0?mirror():live(id);
      var hits=new ArrayList<Candidate>();
      for(int n=0;n<(i==0?1:16);n++)hits.add(term(id,n==0?"shared":"p"+i+"_"+n,"HIGH"));
      when(provider.searchWithNamespaceFilter(any(),any())).thenReturn(new NamespaceFilteredDiscoveryProvider.FilteredResult(
          new SemanticDiscoveryProvider.SearchResult(hits,0),0));
      providers.add(provider);
    }
    run(providers,false,(scope,c)->MeaningAuthority.State.CURRENT);
    verify(statement).param("count",241);
    var payload=org.mockito.ArgumentCaptor.forClass(String.class);
    verify(statement).param(eq("b"),payload.capture());
    assertThat(payload.getValue()).doesNotContain("ONTOPIA_MIRROR");
    assertThat(json.readTree(payload.getValue()).at("/0/provenance").size()).isEqualTo(16);
  }
}

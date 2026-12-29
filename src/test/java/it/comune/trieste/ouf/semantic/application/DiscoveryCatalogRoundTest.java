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
    var policy=Map.of("frameDigest","fixture","frameGeneration",0,"admittedProviderIds",
        worker.providers().stream().map(SemanticDiscoveryProvider::providerId).toList());
    var job=new Job(UUID.randomUUID(),"fixture",1,Map.of("provider_policy",json.writeValueAsString(policy),
        "checkpoint_valid",true,"requested_artifact_type","PROPERTY","intent","test"));
    when(machine.next(any(),anyBoolean())).thenReturn(job);
    when(machine.history(job)).thenReturn(new HashSet<>());
    when(machine.claim(job,false)).thenReturn(job);
    when(machine.lock(job)).thenReturn(true);
    when(machine.deadline(any())).thenReturn(due);
    when(machine.admit(eq(job),anyList(),anyList(),eq(true))).thenAnswer(call->{
      String id=call.<List<String>>getArgument(1).getFirst();
      assertThat(admitted.add(id)).as("second admission of %s in the same round",id).isTrue();
      return new Lease(job,id,1);
    });
    assertThat(worker.executeOne()).isOne();
    assertThat(admitted).hasSize(providers.size());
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
}

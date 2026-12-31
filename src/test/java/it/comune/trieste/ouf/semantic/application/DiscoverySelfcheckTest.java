package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogRegistry;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;

class DiscoverySelfcheckTest {
  @Test void onlyEnabledMeaningAuthorityChangesTheWorkerFrame(){
    var json=new ObjectMapper();
    var legacy=new DiscoveryService(null,List.of(),null,json,null);
    java.util.function.Function<java.util.Optional<MeaningAuthority>,DiscoveryService> worker=owner->
        new DiscoveryService(null,List.of(),null,json,null,null,ProviderCapacityProfile.defaults(),
            new LiveCatalogRegistry.Inventory(List.of()),DiscoverySourcePolicy.MIRROR_THEN_LIVE,
            DiscoveryRecoveryPolicy.defaults(),"","",false,"",owner);
    var off=worker.apply(java.util.Optional.empty());
    assertThat(off.configurationDigest()).isEqualTo(legacy.configurationDigest());
    var adapter=mock(MeaningAuthority.class);
    when(adapter.configurationIdentity()).thenReturn(List.of("first"),List.of("second"));
    var enabled=worker.apply(java.util.Optional.of(adapter));
    assertThat(org.springframework.test.util.ReflectionTestUtils.getField(enabled,"owner")).isSameAs(adapter);
    assertThat(enabled.configurationDigest()).isNotEqualTo(off.configurationDigest())
        .isNotEqualTo(worker.apply(java.util.Optional.of(adapter)).configurationDigest());
  }

  @Test void admissionIsExplicitLocalHitsWinAndDisabledPolicyKeepsItsBytes() throws Exception {
    var mirror=mock(OntopiaMirrorProvider.class);
    when(mirror.enabled()).thenReturn(true);
    when(mirror.providerId()).thenReturn(OntopiaMirrorProvider.ID);
    when(mirror.configurationIdentity()).thenReturn("mirror");
    when(mirror.eligible(any())).thenReturn(true);
    var other=mock(SemanticDiscoveryProvider.class);
    when(other.enabled()).thenReturn(true);
    when(other.providerId()).thenReturn("other");
    when(other.configurationIdentity()).thenReturn("other");
    when(other.eligible(any())).thenReturn(true);
    var json=new ObjectMapper();
    var empty=SemanticDiscoveryProvider.Context.EMPTY;
    var signed=new SemanticDiscoveryProvider.Context(null,List.of(),null,List.of("termine"),List.of(),true);
    var frame=mock(DiscoveryFrame.class);
    when(frame.producer()).thenReturn(7L);
    when(frame.digest()).thenReturn("frame");
    for(var mode:DiscoverySourcePolicy.values()){
      for(var reason:List.of(LiveCatalogRegistry.ABSENT,LiveCatalogRegistry.INVALID)){
        var service=new DiscoveryService(null,List.of(other,mirror),null,json,null,null,ProviderCapacityProfile.defaults(),
            new LiveCatalogRegistry.Inventory(List.of(),reason),mode,DiscoveryRecoveryPolicy.defaults(),"","",false,"",
            java.util.Optional.empty());
        org.springframework.test.util.ReflectionTestUtils.setField(service,"frame",frame);
        var database=mock(StartupDatabase.class);
        when(database.started()).thenReturn(true);
        var health=new DiscoveryFrameHealthIndicator(service,database);
        var proof=mock(DiscoverySelfcheck.class);
        when(proof.result()).thenReturn(new DiscoverySelfcheck.Result("WAITING","STARTUP"));
        org.springframework.test.util.ReflectionTestUtils.setField(health,"selfcheck",proof);
        var status=health.health();
        assertThat(status.getStatus().getCode()).isEqualTo("UP");
        var check=service.selfcheckPolicy(empty);
        assertThat(json.writeValueAsString(check)).isEqualTo(
            "{\"frameDigest\":\"frame\",\"frameGeneration\":7,\"admittedProviderIds\":[\"ONTOPIA_MIRROR\"]}");
        assertThatThrownBy(()->service.selfcheckPolicy(signed)).hasMessage("SEM_RESERVED_SUBJECT");
        var id=UUID.randomUUID();
        var hits=List.of(new DiscoveryLocalCatalog.Hit(id,id,"term",id));
        assertThat(service.requestPolicy(signed,hits)).containsEntry("localMatches",hits)
            .containsEntry("admittedProviderIds",List.of()).doesNotContainKey("localOnlyReason");
        if(mode==DiscoverySourcePolicy.MIRROR_ONLY){
          assertThat(service.catalogIssue()).isNull();
          assertThat(status.getDetails()).doesNotContainKey("liveCatalogs");
          assertThat(json.writeValueAsBytes(service.requestPolicy(empty,List.of()))).isEqualTo(json.writeValueAsBytes(check));
        }else{
          assertThat(service.catalogIssue()).isEqualTo(reason);
          assertThat(status.getDetails()).containsEntry("liveCatalogs",reason);
          assertThat(service.requestPolicy(signed,List.of())).containsEntry("localOnlyReason",reason)
              .containsEntry("admittedProviderIds",List.of(OntopiaMirrorProvider.ID,"other"));
        }
      }
    }
  }

  @Test void mixedPolicyAllowsAnIndependentMirrorCheck(){
    var mirror=mock(OntopiaMirrorProvider.class);
    when(mirror.enabled()).thenReturn(true);
    var env=new MockEnvironment().withProperty("ouf.semantic.providers.source-policy","MIRROR_THEN_LIVE")
        .withProperty("ouf.semantic.discovery.selfcheck.kind","CLASS")
        .withProperty("ouf.semantic.discovery.selfcheck.intent","Indirizzo")
        .withProperty("ouf.semantic.discovery.selfcheck.iri",SelfcheckInstallation.IRI)
        .withProperty("ouf.semantic.discovery.selfcheck.tenant","tenant-a");
    var check=new DiscoverySelfcheck(null,null,null,null,null,null,mirror,env);
    assertThat(check.result()).isEqualTo(new DiscoverySelfcheck.Result("WAITING","STARTUP"));
  }

  @Test void contractVectorAndDurableDelays(){
    String digest=DiscoverySelfcheck.identity(7,"a".repeat(64),"b".repeat(64),"CLASS","Indirizzo",
        "https://w3id.org/italia/onto/CLV/Address");
    assertThat(digest).isEqualTo("2fede7334551972710263cc5cb9b3584ec32f16e87a6be445310522edc097e1f");
    assertThat(DiscoveryJobService.hash("selfcheck:v1:"+digest+":1"))
        .isEqualTo("4f8f195a370ff18988fd90323f62d83dfddced3e92b35e67ebf0646e021dc0de");
    int n=1;
    for(int base:new int[]{5,15,60,300,900,900}){
      double delay=DiscoverySelfcheck.delay(n,digest);
      assertThat(delay).isBetween((double)base,Math.min(900,base*1.2));
      assertThat(DiscoverySelfcheck.delay(n++,digest)).isEqualTo(delay);
    }
    assertThat(DiscoverySelfcheck.delay(Long.MAX_VALUE,digest)).isEqualTo(900);
  }

  @Test void absentPartialAndInvalidNeverTouchQueue(){
    var env=new MockEnvironment();
    var mirror=mock(OntopiaMirrorProvider.class);
    when(mirror.enabled()).thenReturn(true);
    var jobs=mock(DiscoveryJobService.class);
    var tx=mock(TransactionTemplate.class);
    String prefix="ouf.semantic.discovery.selfcheck.";
    for(String field:new String[]{"","tenant","kind","intent","iri"}){
      switch(field){
        case "tenant" -> env.setProperty(prefix+field,"tenant-a");
        case "kind" -> env.setProperty(prefix+field,"CLASS");
        case "intent" -> env.setProperty(prefix+field,"Indirizzo");
        case "iri" -> env.setProperty(prefix+field,"https://external.example/data");
      }
      env.setProperty("ouf.semantic.providers.source-policy","MIRROR_ONLY");
      var check=new DiscoverySelfcheck(null,null,jobs,tx,null,null,mirror,env);
      check.poll();
      assertThat(check.result().cause()).isEqualTo(field.isEmpty()?"DISABLED":"CONFIG_INVALID");
    }
    verifyNoInteractions(jobs,tx);
  }
}

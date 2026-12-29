package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.time.OffsetDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;

class DiscoveryLocalCatalogTest {
  interface Live extends SemanticDiscoveryProvider, SemanticDiscoveryProvider.GatewayCatalog {}
  @Test void onlyExactVisiblePublishedTermsStopTheSearch(){
    var reads=mock(SemanticReadService.class);
    UUID id=UUID.randomUUID();
    when(reads.search("nome","ACTIVE",32,"PROPERTY",null,null,null)).thenReturn(List.of(
        Map.of("artifact_id",id,"local_name","nomeLungo"),
        Map.of("artifact_id",id,"label",Map.of("it","Nome"),"semantic_id","urn:name","revision_id",UUID.randomUUID(),
            "publication_set_id",UUID.randomUUID())));
    var local=new DiscoveryLocalCatalog(reads,id::equals);
    assertThat(local.search("PROPERTY","nome",SemanticDiscoveryProvider.Context.EMPTY))
        .extracting(DiscoveryLocalCatalog.Hit::semanticId).containsExactly("urn:name");
    assertThat(new DiscoveryLocalCatalog(reads,x->false).search("PROPERTY","nome",SemanticDiscoveryProvider.Context.EMPTY)).isEmpty();
  }

  @Test void pausedFirstCatalogDoesNotBlockNextOrMirror(){
    var mirror=mock(SemanticDiscoveryProvider.class);
    when(mirror.providerId()).thenReturn("ONTOPIA_MIRROR");
    var first=mock(Live.class);
    var second=mock(Live.class);
    when(first.providerId()).thenReturn("first");
    when(second.providerId()).thenReturn("second");
    var sources=new ArrayList<>(DiscoverySourcePolicy.MIRROR_THEN_LIVE.select(List.of(second,first,mirror)));
    assertThat(sources.removeFirst()).isSameAs(mirror);
    DiscoverySourcePolicy.afterResult(sources,mirror,false);
    var wait=new DiscoveryRecovery.Denial("RETRY_WAIT","PROVIDER_TIMEOUT",OffsetDateTime.now().plusHours(2));
    assertThat(DiscoverySourcePolicy.available(sources,id->id.equals("first")?wait:null)).isSameAs(second);
    assertThat(DiscoverySourcePolicy.available(sources,id->null)).isSameAs(first);
    DiscoverySourcePolicy.afterResult(sources,first,true);
    assertThat(sources).isEmpty();
    sources.add(first);
    DiscoverySourcePolicy.afterResult(sources,mirror,true);
    assertThat(sources).isEmpty();
  }
}

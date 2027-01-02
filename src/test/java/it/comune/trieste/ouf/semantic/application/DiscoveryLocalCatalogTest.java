package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.time.OffsetDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;

class DiscoveryLocalCatalogTest {
  interface Live extends SemanticDiscoveryProvider, SemanticDiscoveryProvider.GatewayCatalog {}
  @Test void visibleHomonymWithoutRowClassKeepsBothMirrorAndLiveForV2Only() throws Exception {
    var reads=mock(SemanticReadService.class);
    UUID id=UUID.randomUUID();
    when(reads.search("colore","ACTIVE",32,"PROPERTY",null,null,null)).thenReturn(List.of(
        Map.of("artifact_id",id,"label",Map.of("it","Colore"),"semantic_id","urn:other:colour",
            "domain","urn:other:class","revision_id",UUID.randomUUID(),"publication_set_id",UUID.randomUUID())));
    var local=new DiscoveryLocalCatalog(reads,id::equals);
    var mirror=mock(SemanticDiscoveryProvider.class);
    when(mirror.providerId()).thenReturn("ONTOPIA_MIRROR");
    when(mirror.configurationIdentity()).thenReturn("mirror");
    when(mirror.enabled()).thenReturn(true);
    when(mirror.eligible(any())).thenReturn(true);
    var live=mock(it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogProvider.class);
    when(live.providerId()).thenReturn("catalog-a");
    when(live.configurationIdentity()).thenReturn("live");
    when(live.enabled()).thenReturn(true);
    when(live.eligible(any())).thenReturn(true);
    var worker=spy(new DiscoveryService(null,List.of(live,mirror),null,RowModelJson.JSON,null));
    doReturn(2L).when(worker).requireActiveFrame();
    var v2=ExternalCandidateEvidenceTest.context("colore");
    var legacy=new SemanticDiscoveryProvider.Context(null,List.of(),null,v2.meaningTerms(),v2.classTerms(),true);
    var hits=local.search("PROPERTY","colore",legacy);
    assertThat(hits).extracting(DiscoveryLocalCatalog.Hit::artifactId).containsExactly(id);
    assertThat(worker.requestPolicy(legacy,hits)).containsEntry("localMatches",hits)
        .containsEntry("admittedProviderIds",List.of());
    assertThat(worker.csvPolicy("PROPERTY","colore",v2,local)).containsEntry("localMatches",hits)
        .containsEntry("admittedProviderIds",List.of("ONTOPIA_MIRROR","catalog-a"));
  }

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

  @Test void capacityKeepsBothLogicalIdentityAndCatalogBoundary(){
    var first=mock(Live.class);
    var second=mock(Live.class);
    when(first.providerId()).thenReturn("first");
    when(second.providerId()).thenReturn("second");
    when(first.concurrency()).thenReturn(2);
    when(second.concurrency()).thenReturn(2);
    var profile=new ProviderCapacityProfile("installation","logical","A",1,3,60,300,30);
    var changed=new ProviderCapacityProfile("installation","other","A",1,3,60,300,30);
    assertThat(profile.forProvider(first).logicalProviderId())
        .isNotEqualTo(changed.forProvider(first).logicalProviderId())
        .isNotEqualTo(profile.forProvider(second).logicalProviderId());
    assertThat(profile.forProvider(first).installationProviderInFlight()).isEqualTo(2);
    assertThat(ProviderCapacityProfile.defaults().forProvider(first).logicalProviderId()).isEqualTo("first");
  }

  @Test void fullEvidenceKeepsLegacyShapeAndNewCatalogNames(){
    var db=mock(org.springframework.jdbc.core.simple.JdbcClient.class,RETURNS_DEEP_STUBS);
    var id=UUID.randomUUID();
    var old=new LinkedHashMap<String,Object>();
    old.put("provider_id","ONTOPIA_MIRROR");
    old.put("provider_name",null);
    old.put("provider_trust","HIGH");
    old.put("match_reasons",List.of("LABEL_MATCH"));
    old.put("gaps",List.of());
    var current=new LinkedHashMap<>(old);
    current.put("provider_id","first");
    current.put("provider_name","Primo");
    when(db.sql(anyString()).param("r",id).query().listOfRows()).thenReturn(List.of(old,current));
    var worker=new DiscoveryService(db,List.of(),new it.comune.trieste.ouf.semantic.domain.SafeRdfParser(),
        new com.fasterxml.jackson.databind.ObjectMapper(),null);
    var rows=worker.candidates(id);
    assertThat(rows.getFirst()).containsOnlyKeys("provider_id","provider_trust","match_reasons","gaps");
    assertThat(rows.getLast()).containsEntry("provider_name","Primo").containsEntry("provider_trust","HIGH");
  }

  @Test void pausedFirstCatalogDoesNotBlockNextOrMirror(){
    var mirror=mock(SemanticDiscoveryProvider.class);
    when(mirror.providerId()).thenReturn("ONTOPIA_MIRROR");
    var first=mock(Live.class);
    var second=mock(Live.class);
    when(first.providerId()).thenReturn("first");
    when(second.providerId()).thenReturn("second");
    assertThat(DiscoverySourcePolicy.MIRROR_THEN_LIVE.select(List.of(second,first,mirror)))
        .containsExactly(mirror,second,first);
    when(second.order()).thenReturn(2);
    var sources=new ArrayList<>(DiscoverySourcePolicy.MIRROR_THEN_LIVE.select(List.of(second,first,mirror)));
    assertThat(sources.removeFirst()).isSameAs(mirror);
    DiscoverySourcePolicy.afterResult(sources,mirror,false);
    var wait=new DiscoveryRecovery.Denial("RETRY_WAIT","PROVIDER_TIMEOUT",OffsetDateTime.now().plusHours(2));
    assertThat(DiscoverySourcePolicy.available(sources,id->id.equals("first")?wait:null)).isSameAs(second);
    assertThat(DiscoverySourcePolicy.available(sources,id->null)).isSameAs(first);
    DiscoverySourcePolicy.afterResult(sources,sources.removeFirst(),true);
    assertThat(sources).containsExactly(second);
    DiscoverySourcePolicy.afterResult(sources,mirror,true);
    assertThat(sources).isEmpty();
  }

  @Test void identityIncludesTheTypeAndArrivalDoesNotChooseThePrimary(){
    var first=Map.<String,Object>of("provider","a","name","A","trust","LOW","source","urn:s1","hash","h1",
        "uri","urn:x","type","CLASS");
    var second=Map.<String,Object>of("provider","b","name","B","trust","HIGH","source","urn:s2","hash","h2",
        "uri","urn:x","type","CLASS");
    var other=new HashMap<>(second);
    other.put("type","PROPERTY");
    var result=DiscoveryService.mergeCandidates(List.of(second,other,first),List.of("a","b"));
    assertThat(result).hasSize(2);
    assertThat(result.getFirst()).containsEntry("provider","a").containsEntry("otherDeclarations",List.of(second));
    assertThat(result.getLast()).containsEntry("type","PROPERTY");
  }
  @Test void distinctCandidateBoundIsAppliedAfterGrouping(){
    var rows=new ArrayList<Map<String,Object>>();
    for(int i=0;i<257;i++)rows.add(Map.of("provider","a","name","A","trust","HIGH","source","s",
        "hash","h","uri","urn:"+i,"type","PROPERTY"));
    assertThatIllegalArgumentException().isThrownBy(()->DiscoveryService.mergeCandidates(rows,List.of("a")));
    rows.set(256,rows.getFirst());
    assertThat(DiscoveryService.mergeCandidates(rows,List.of("a"))).hasSize(256);
  }

  @Test void compactLabelKeepsNinetyUnicodeCharacters() throws Exception {
    var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
    var service=new DiscoveryService(null,List.of(),null,mapper,null);
    var label=new String(Character.toChars(0x20000)).repeat(90);
    Map<String,Object> page=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"compactCandidate",
        Map.of("canonical_uri","urn:x","labels",mapper.writeValueAsString(Map.of("it",label))),List.of("it"));
    assertThat(page).containsEntry("label",label).doesNotContainKey("truncatedFields");
  }
}

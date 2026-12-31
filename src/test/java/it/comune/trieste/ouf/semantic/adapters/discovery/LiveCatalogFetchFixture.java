package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.net.URI;
import java.util.List;
import java.net.URLEncoder;
import java.time.*;

/** Synthetic Gateway responses for the required description and optional ontology GETs. */
final class LiveCatalogFetchFixture {
  static final String DENIED="https://w3id.org/italia/env/onto/place/lat";
  static final String TEST_NAMESPACE="https://terms.example.test/";
  static final String REMOTE_DENIAL=TEST_NAMESPACE+"absent";
  static final String VALID="https://w3id.org/italia/onto/CLV/lat";
  private final URI base=URI.create("https://gateway.invalid");
  private final BoundedGatewayClient client=mock(BoundedGatewayClient.class);
  final LiveCatalogProvider provider;
  private BoundedGatewayClient.Response searchResponse;

  LiveCatalogFetchFixture(int maxCandidates,String... uris){
    this(maxCandidates,bindings(uris));
  }
  private static ArrayNode bindings(String[] uris){
    var rows=new ObjectMapper().createArrayNode();
    for(String uri:uris){
      var row=rows.addObject();
      row.putObject("resource").put("type","uri").put("value",uri);
      row.putObject("label").put("value","latitudine").put("xml:lang","it");
    }
    return rows;
  }
  LiveCatalogFetchFixture(int maxCandidates,ArrayNode rows){
    this(maxCandidates,rows,"first",1,"HIGH");
  }
  LiveCatalogFetchFixture(String id,int order,String trust,String... uris){
    this(1,bindings(uris),id,order,trust);
  }
  LiveCatalogFetchFixture(String id,int order,String trust,int maxCandidates,String... uris){
    this(maxCandidates,bindings(uris),id,order,trust);
  }
  private LiveCatalogFetchFixture(int maxCandidates,ArrayNode rows,String id,int order,String trust){
    var json=new ObjectMapper();
    var cfg=new LiveCatalogProperties(id,"Catalogo "+id,trust,order,"sparql-v1",base,"/search","/fetch",
        "latitudine",VALID,List.of("https://w3id.org/italia/onto/",TEST_NAMESPACE),CatalogFixture.DEFAULT,
        Duration.ofSeconds(1),Duration.ofSeconds(2),65536,8192,maxCandidates,3,2,1);
    provider=new LiveCatalogProvider(cfg,client,json,Clock.systemUTC());
    var result=json.createObjectNode();
    result.putObject("results").set("bindings",rows);
    searchResponse=new BoundedGatewayClient.Response(result.toString().getBytes(UTF_8),"application/sparql-results+json");
    when(client.postForm(eq(base),eq(base.resolve("/search")),anyString(),any(Duration.class),eq(8192),anySet(),any()))
        .thenReturn(searchResponse);
  }
  void failFirstSearch(ProviderFailurePolicy.Decision decision){
    when(client.postForm(eq(base),eq(base.resolve("/search")),anyString(),any(Duration.class),eq(8192),anySet(),any()))
        .thenThrow(new BoundedGatewayClient.ProviderFailure(decision)).thenReturn(searchResponse);
  }
  void expectSaturatedSlot(){
    when(client.postForm(eq(base),eq(base.resolve("/search")),anyString(),any(Duration.class),eq(8192),anySet(),any()))
        .thenAnswer(call->{
          call.getArgument(6,it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic.class).acquire();
          throw new AssertionError("Unexpected free slot");
        }).thenReturn(searchResponse);
  }

  void beforeFirstSearch(Runnable step){
    when(client.postForm(eq(base),eq(base.resolve("/search")),anyString(),any(Duration.class),eq(8192),anySet(),any()))
        .thenAnswer(invocation->{step.run();return searchResponse;}).thenReturn(searchResponse);
  }
  void verifySearches(int count){
    verify(client,times(count)).postForm(eq(base),eq(base.resolve("/search")),anyString(),any(Duration.class),eq(8192),anySet(),any());
  }
  void withReservations(java.util.List<String> sent){
    when(client.postForm(eq(base),any(),anyString(),any(),anyInt(),anySet(),any()))
        .thenAnswer(call->dispatch(call.getArgument(6),()->{sent.add("search");return searchResponse;}));
    when(client.get(eq(base),any(),any(),anyInt(),anySet(),any(),anyString()))
        .thenAnswer(call->dispatch(call.getArgument(5),()->{sent.add("fetch");throw new AssertionError();}));
  }
  private static BoundedGatewayClient.Response dispatch(it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic traffic,
      java.util.function.Supplier<BoundedGatewayClient.Response> send){
    var slot=traffic.acquire();
    try{return slot.dispatch(Duration.ofSeconds(2),timeout->send.get());}
    finally{slot.finish(it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic.Outcome.KNOWN_ERROR,null);}
  }
  void rejectSearch(String code){
    when(client.postForm(eq(base),eq(base.resolve("/search")),anyString(),any(Duration.class),eq(8192),anySet(),any()))
        .thenThrow(new BoundedGatewayClient.ProviderFailure(code));
  }
  void reject(String uri,String code){
    when(client.get(eq(base),eq(endpoint(uri)),any(Duration.class),eq(8192),anySet(),any(),anyString()))
        .thenThrow(new BoundedGatewayClient.ProviderFailure(code));
  }
  void describe(String uri,String rdf){
    when(client.get(eq(base),eq(endpoint(uri)),any(Duration.class),eq(8192),anySet(),any(),anyString()))
        .thenReturn(new BoundedGatewayClient.Response(rdf.getBytes(UTF_8),"text/turtle"));
  }
  void verifyFetches(String uri,int count){
    verify(client,times(count)).get(eq(base),eq(endpoint(uri)),any(Duration.class),eq(8192),anySet(),any(),anyString());
  }
  private URI endpoint(String uri){return base.resolve("/fetch?uri="+URLEncoder.encode(uri,UTF_8));}
}

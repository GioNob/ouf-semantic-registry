package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.DiscoverySourcePolicy;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.net.http.HttpHeaders;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class LiveCatalogListTest {
  private final ApplicationContextRunner context=new ApplicationContextRunner()
      .withUserConfiguration(LiveCatalogPropertiesTest.Binding.class);

  @Test void exampleBindsTwoIndependentGraphs(){
    context.withInitializer(new org.springframework.boot.test.context.ConfigDataApplicationContextInitializer())
        .withPropertyValues("spring.config.location=file:docs/live-catalogs.example.yml")
        .run(ctx->{
          var settings=ctx.getBean(LiveCatalogRegistry.Settings.class);
          assertThat(settings.catalogs()).extracting(LiveCatalogProperties::id).containsExactly("public","second");
          assertThat(settings.catalogs().getFirst().hLazy().graph()).isNotEqualTo(settings.catalogs().getLast().hLazy().graph());
        });
  }

  @Test void emptyInstallationRequiresNoGateway(){
    new ApplicationContextRunner().withUserConfiguration(LiveCatalogRegistry.class)
        .withBean(ObjectMapper.class,ObjectMapper::new).withPropertyValues("ouf.semantic.providers.catalogs=")
        .run(ctx->assertThat(ctx.getBean(LiveCatalogRegistry.Inventory.class).entries()).isEmpty());
  }

  @Test void sameTermFromIndependentCatalogsKeepsBothDeclarations(){
    context.withPropertyValues(LiveCatalogPropertiesTest.entry(0,"first",2,"HIGH"))
        .withPropertyValues(LiveCatalogPropertiesTest.entry(1,"invented",1,"LOW")).run(ctx->{
          var settings=ctx.getBean(LiveCatalogRegistry.Settings.class);
          var sources=new ArrayList<SemanticDiscoveryProvider>();
          for(var cfg:settings.catalogs()){
            var gateway=mock(BoundedGatewayClient.class);
            String iri="https://example.test/lat";
            var result="{\"results\":{\"bindings\":[{\"resource\":{\"value\":\""+iri+"\"},\"label\":{\"value\":\"latitudine\"}}]}}";
            when(gateway.postForm(any(),eq(cfg.gatewayBaseUrl().resolve(cfg.searchPath())),anyString(),any(),anyInt(),anySet(),any()))
                .thenAnswer(call->{
                  assertThat(java.net.URLDecoder.decode((String)call.getArgument(2),java.nio.charset.StandardCharsets.UTF_8))
                      .contains("FROM <"+cfg.hLazy().graph()+">");
                  return new BoundedGatewayClient.Response(result.getBytes(),"application/sparql-results+json");
                });
            when(gateway.get(any(),any(),any(),anyInt(),anySet(),any(),eq(iri)))
                .thenReturn(new BoundedGatewayClient.Response(("<"+iri+"> a <urn:property> .").getBytes(),"text/turtle"));
            sources.add(new LiveCatalogProvider(cfg,gateway,new ObjectMapper(),Clock.systemUTC()));
          }
          var ordered=DiscoverySourcePolicy.MIRROR_THEN_LIVE.select(sources);
          assertThat(ordered).extracting(SemanticDiscoveryProvider::providerId).containsExactly("invented","first");
          var results=ordered.stream().map(p->p.search(CatalogFixture.query("PROPERTY","latitudine",List.of("it"))).getFirst()).toList();
          assertThat(results).extracting(c->List.of(c.providerId(),c.providerName(),c.trust()))
              .containsExactly(List.of("invented","Catalogo invented","LOW"),List.of("first","Catalogo first","HIGH"));
          assertThat(results.getFirst().canonicalUri()).isEqualTo(results.getLast().canonicalUri());
        });
  }

  @Test void rejectsAmbiguousCatalogAndUnprovenFetch(){
    context.withPropertyValues(LiveCatalogPropertiesTest.entry(0,"one",1,"HIGH"))
        .withPropertyValues(LiveCatalogPropertiesTest.entry(1,"one",2,"LOW")).run(ctx->assertThat(ctx).hasFailed());
    var client=new BoundedGatewayClient(Duration.ofSeconds(1));
    client.expectCatalog("one","LOW");
    var headers=new HashMap<String,List<String>>();
    headers.put("X-OUF-Catalog",List.of("one"));
    headers.put("X-OUF-Authority",List.of("LOW"));
    client.verifyCatalog(HttpHeaders.of(headers,(k,v)->true),DiscoveryTraffic.Route.search);
    assertThatThrownBy(()->client.verifyCatalog(HttpHeaders.of(headers,(k,v)->true),DiscoveryTraffic.Route.fetch))
        .hasMessage("GATEWAY_ORIGIN_VIOLATION");
    headers.put("X-OUF-RDF-Scope",List.of("OUTGOING_ASSERTED_SUBJECT_TRIPLES"));
    client.verifyCatalog(HttpHeaders.of(headers,(k,v)->true),DiscoveryTraffic.Route.fetch);
    for(var field:List.of("X-OUF-Catalog","X-OUF-Authority")){
      var old=headers.put(field,List.of("wrong"));
      for(var route:DiscoveryTraffic.Route.values())
        assertThatThrownBy(()->client.verifyCatalog(HttpHeaders.of(headers,(k,v)->true),route)).hasMessage("GATEWAY_ORIGIN_VIOLATION");
      headers.put(field,old);
    }
  }

  @Test void noSiteSpecificCode() throws Exception {
    var forbidden=java.util.regex.Pattern.compile("(?i)schema[._-]?(?:gov|maggioli)|schema\\.org|daf-ontologie-vocabolari-controllati");
    for(String root:List.of("src/main/java","scripts"))try(var files=Files.walk(Path.of(root))){
      for(var file:files.filter(Files::isRegularFile).toList()){
        assertThat(file.toString()).doesNotContainPattern(forbidden);
        assertThat(Files.readString(file)).as(file.toString()).doesNotContainPattern(forbidden);
      }
    }
  }
}

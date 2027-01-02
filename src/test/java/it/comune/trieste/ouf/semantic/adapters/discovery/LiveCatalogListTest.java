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
  @Test void mixedPolicyDistinguishesMissingAndInvalidInventory(){
    var app=new ApplicationContextRunner().withUserConfiguration(LiveCatalogRegistry.class)
        .withBean(ObjectMapper.class,ObjectMapper::new)
        .withPropertyValues("ouf.semantic.providers.source-policy=MIRROR_THEN_LIVE");
    app.withPropertyValues("ouf.semantic.providers.catalogs=")
        .run(ctx->assertThat(ctx.getBean(LiveCatalogRegistry.Inventory.class).reason())
            .isEqualTo("LIVE_CATALOG_NOT_CONFIGURED"));
    app.withPropertyValues("ouf.semantic.providers.catalogs[0].order=bad")
        .run(ctx->assertThat(ctx.getBean(LiveCatalogRegistry.Inventory.class).reason())
            .isEqualTo("LIVE_CATALOG_CONFIGURATION_INVALID"));
  }

  private final ApplicationContextRunner context=new ApplicationContextRunner()
      .withUserConfiguration(LiveCatalogPropertiesTest.Binding.class);

  @Test void searchAndFetchShareOneDeadline(){
    var clock=mock(Clock.class);
    var start=Instant.now();
    when(clock.instant()).thenReturn(start);
    var gateway=mock(BoundedGatewayClient.class);
    var cfg=CatalogFixture.config(java.net.URI.create("https://gateway.invalid"),"/search","/fetch",
        Duration.ofSeconds(1),Duration.ofSeconds(2),8192,1,List.of(LiveCatalogFetchFixture.TEST_NAMESPACE));
    var catalog=new LiveCatalogProvider(cfg,gateway,new ObjectMapper(),clock);
    when(gateway.postForm(any(),any(),anyString(),any(),anyInt(),anySet(),any())).thenAnswer(call->{
      when(clock.instant()).thenReturn(start.plusSeconds(2));
      var result="{\"results\":{\"bindings\":[{\"resource\":{\"value\":\""+cfg.probeResource()
          +"\"},\"label\":{\"value\":\"latitudine\"}}]}}";
      return new BoundedGatewayClient.Response(result.getBytes(),"application/sparql-results+json");
    });
    assertThatThrownBy(()->catalog.search(CatalogFixture.query("PROPERTY",cfg.probeTerm(),List.of("it"))))
        .hasMessage("PROVIDER_TIMEOUT");
    verify(gateway,never()).get(any(),any(),any(),anyInt(),anySet(),any(),anyString());
  }

  @Test void pairwiseCatalogRequiresFixedVerifiedMetadata(){
    context.withUserConfiguration(LiveCatalogRegistry.class)
        .withBean(ObjectMapper.class,ObjectMapper::new)
        .withInitializer(new org.springframework.boot.test.context.ConfigDataApplicationContextInitializer())
        .withPropertyValues("spring.config.import=classpath:pairwise-catalog.yml")
        .run(ctx->{
          var settings=ctx.getBean(LiveCatalogRegistry.Settings.class);
          assertThat(ctx.getBean(LiveCatalogRegistry.Inventory.class).entries())
              .extracting(LiveCatalogProvider::providerId).containsExactly("public");
          var auth=org.springframework.boot.context.properties.bind.Binder.get(ctx.getEnvironment())
              .bind("ouf.semantic.providers.live.gateway-auth",GatewayOAuthProperties.class).get();
          assertThat(auth.enabled()).isTrue();
          assertThat(auth.scope()).isEqualTo("fixture.gateway.invoke");
          assertThat(settings.catalogs()).singleElement().satisfies(entry->{
            assertThat(entry.id()).isEqualTo("public");
            assertThat(entry.authority()).isEqualTo("HIGH");
            assertThat(entry.admits("https://w3id.org/italia/onto/CLV/Address")).isTrue();
            assertThat(MeaningTerms.eligible(SemanticDiscoveryProvider.Context.EMPTY,entry.maxSearchWords())).isFalse();
            assertThat(MeaningTerms.eligible(CatalogFixture.terms("Address"),entry.maxSearchWords())).isTrue();
          });
        });
  }

  @Test void exampleBindsTwoIndependentGraphs(){
    context.withInitializer(new org.springframework.boot.test.context.ConfigDataApplicationContextInitializer())
        .withPropertyValues("spring.config.location=file:docs/live-catalogs.example.yml")
        .run(ctx->{
          var settings=ctx.getBean(LiveCatalogRegistry.Settings.class);
          assertThat(settings.catalogs()).extracting(LiveCatalogProperties::id).containsExactly("public","second");
          assertThat(settings.catalogs().getFirst().hLazy().graph()).isNotEqualTo(settings.catalogs().getLast().hLazy().graph());
        });
  }

  @Test void optionalCatalogFailuresDoNotPreventStartup(@org.junit.jupiter.api.io.TempDir Path dir){
    var app=new ApplicationContextRunner().withUserConfiguration(LiveCatalogRegistry.class)
        .withBean(ObjectMapper.class,ObjectMapper::new)
        .withPropertyValues(LiveCatalogPropertiesTest.entry(0,"first",1,"HIGH"))
        .withPropertyValues("ouf.semantic.providers.live.gateway-auth.enabled=true",
            "ouf.semantic.providers.live.gateway-auth.token-endpoint=https://issuer.invalid/token",
            "ouf.semantic.providers.live.gateway-auth.client-id=fixture",
            "ouf.semantic.providers.live.gateway-auth.scope=fixture",
            "ouf.semantic.providers.live.gateway-auth.request-timeout=2s",
            "ouf.semantic.providers.live.gateway-auth.refresh-skew=1s",
            "ouf.semantic.providers.live.gateway-auth.max-response-bytes=4096",
            "ouf.semantic.providers.live.gateway-auth.client-secret-file="+dir.resolve("absent"));
    app.run(ctx->{
      var catalog=ctx.getBean(LiveCatalogRegistry.Inventory.class).entries().getFirst();
      assertThatThrownBy(()->catalog.search(CatalogFixture.query("CLASS","teatro",List.of())))
          .hasMessage("GATEWAY_CREDENTIAL_FILE_INVALID");
    });
    for(String invalid:List.of("catalogs[0].order=bad","live.origin-attestation.public-key=bad",
        "live.gateway-auth.enabled=false","live.gateway-auth.scope=","catalogs[0].gateway-base-url=https://gateway.invalid:99999",
        "live.gateway-auth.request-timeout=bad"))
      app.withPropertyValues("ouf.semantic.providers."+invalid)
          .run(ctx->assertThat(ctx.getBean(LiveCatalogRegistry.Inventory.class).entries()).isEmpty());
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
        // Scan every byte, including generated binary files. The forbidden patterns are ASCII.
        assertThat(Files.readString(file,java.nio.charset.StandardCharsets.ISO_8859_1)).as(file.toString()).doesNotContainPattern(forbidden);
      }
    }
  }
}

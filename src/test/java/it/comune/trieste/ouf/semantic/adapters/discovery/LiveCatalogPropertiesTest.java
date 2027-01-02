package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.*;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.TestConfiguration;

class LiveCatalogPropertiesTest {
  @TestConfiguration(proxyBeanMethods=false)
  @EnableConfigurationProperties(LiveCatalogRegistry.Settings.class)
  static class Binding {}

  private final ApplicationContextRunner context=new ApplicationContextRunner().withUserConfiguration(Binding.class)
      .withPropertyValues(entry(0,"first",2,"HIGH"));

  static String[] entry(int index,String id,int order,String authority){
    String prefix="ouf.semantic.providers.catalogs["+index+"].";
    return Stream.of("id="+id,"order="+order,"name=Catalogo "+id,"authority="+authority,
        "profile=sparql-v1","gateway-base-url=https://gateway.example",
        "search-path=/catalogs/"+id+"/search","fetch-path=/catalogs/"+id+"/fetch",
        "namespace-prefixes=https://example.test/","probe-resource=https://example.test/lat",
        "probe-term=latitudine","h-lazy.graph=https://example.test/"+id)
        .map(field->prefix+field).toArray(String[]::new);
  }
  private static final String PROPERTY="ouf.semantic.providers.catalogs[0].namespace-prefixes=";

  @Test void bindsBothDelimitersAndMatchesLiteralNonEmptySuffix(){
    context.withPropertyValues("ouf.semantic.providers.catalogs[0].probe-resource=https://b.example.test/v#term",PROPERTY+"https://a.example.test/è/,https://b.example.test/v#").run(ctx->{
      var cfg=ctx.getBean(LiveCatalogRegistry.Settings.class).catalogs().getFirst();
      assertThat(cfg.maxSearchWords()).isEqualTo(3);
      assertThat(cfg.minMatchedWords()).isEqualTo(2);
      assertThat(cfg.admits("https://a.example.test/è/term")).isTrue();
      String ontology="https://a.example.test/è/vocab/";
      assertThat(cfg.admitsOntology(ontology)).isTrue();
      assertThat(cfg.admits(ontology)).isFalse();
      for(String invalid:List.of(ontology+"/",ontology+"../",ontology+"?x","https://a.example.test/è/"))
        assertThat(cfg.admitsOntology(invalid)).isFalse();
      assertThat(cfg.admits("https://b.example.test/v#term")).isTrue();
      assertThat(cfg.admits("https://b.example.test/v#")).isFalse();
      assertThat(cfg.admits("https://b.example.test/v/term")).isFalse();
      assertThat(cfg.admits("https://A.example.test/è/term")).isFalse();
    });
  }

  @Test void bindsWordLimitAndThresholdOverrides(){
    context.withPropertyValues(PROPERTY+"https://example.test/",
        "ouf.semantic.providers.catalogs[0].max-search-words=3",
        "ouf.semantic.providers.catalogs[0].min-matched-words=1").run(ctx->{
      var cfg=ctx.getBean(LiveCatalogRegistry.Settings.class).catalogs().getFirst();
      assertThat(cfg.maxSearchWords()).isEqualTo(3);
      assertThat(cfg.minMatchedWords()).isOne();
    });
  }

  @Test void bindsInstallationGraphCacheQuotaAndScoring(){
    String h="ouf.semantic.providers.catalogs[0].h-lazy.";
    context.withPropertyValues(PROPERTY+"https://example.test/",
        h+"graph=https://example.test/graph",h+"profile-ttl=12h",h+"max-queries=4",
        h+"metadata-prefixes=https://example.test/metadata#",h+"accept-threshold=5.1",
        h+"local-threshold=6.0",h+"scoring.label-coverage=4.0").run(ctx->{
      var config=ctx.getBean(LiveCatalogRegistry.Settings.class).catalogs().getFirst().hLazy();
      assertThat(config.graph()).hasToString("https://example.test/graph");
      assertThat(config.profileTtl()).isEqualTo(java.time.Duration.ofHours(12));
      assertThat(config.maxQueries()).isEqualTo(4);
      assertThat(config.metadataPrefixes()).containsExactly("https://example.test/metadata#");
      assertThat(config.acceptThreshold()).isEqualTo(5.1);
      assertThat(config.localThreshold()).isEqualTo(6);
      assertThat(config.scoring().labelCoverage()).isEqualTo(4);
    });
  }

  static Stream<String> invalidSettings(){
    String prefix="https://example.test/";
    return Stream.concat(Stream.of("",prefix+","+prefix,"relative/",prefix+"missing-delimiter",
        prefix+"a".repeat(2048)+"/",prefix+"%xx/",String.join(",",
            IntStream.range(0,33).mapToObj(i->prefix+i+"/").toList())),
        List.of("<",">","\"","{","}","|","\\","^","`","\u0085").stream().map(c->prefix+c+"/"));
  }

  @Test void acceptsTheInclusiveListAndIriLengthLimits(){
    String base="https://example.test/";
    String longest=base+"a".repeat(2047-base.length())+"/";
    var values=Stream.concat(Stream.of(longest),IntStream.range(1,32).mapToObj(i->base+i+"/")).toList();
    context.withPropertyValues(PROPERTY+String.join(",",values),"ouf.semantic.providers.catalogs[0].probe-resource=https://example.test/1/term").run(ctx->
        assertThat(ctx.getBean(LiveCatalogRegistry.Settings.class).catalogs().getFirst().namespacePrefixes()).containsExactlyElementsOf(values));
  }

  @ParameterizedTest @MethodSource("invalidSettings")
  void rejectsInvalidConfigurationAtStartup(String setting){
    context.withPropertyValues(PROPERTY+setting).run(ctx->assertThat(ctx).hasFailed());
  }
  @Test void propertyLimitCountsUtf8BytesIncludingNamespace(){
    context.run(ctx->{
      var cfg=ctx.getBean(LiveCatalogRegistry.Settings.class).catalogs().getFirst();
      String iri="https://example.test/"+"\u00e8".repeat(1013)+"x";
      assertThat(iri.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(2048);
      assertThat(cfg.admits(iri)).isTrue();
      assertThat(cfg.admits(iri+"a")).isFalse();
    });
  }
}

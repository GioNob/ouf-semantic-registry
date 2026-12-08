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

class SchemaGovPropertiesTest {
  @TestConfiguration(proxyBeanMethods=false)
  @EnableConfigurationProperties(SchemaGovProperties.class)
  static class Binding {}

  private final ApplicationContextRunner context=new ApplicationContextRunner().withUserConfiguration(Binding.class);
  private static final String PROPERTY="ouf.semantic.providers.schema-gov.namespace-prefixes=";

  @Test void bindsBothDelimitersAndMatchesLiteralNonEmptySuffix(){
    context.withPropertyValues(PROPERTY+"https://a.example.test/è/,https://b.example.test/v#").run(ctx->{
      var cfg=ctx.getBean(SchemaGovProperties.class);
      assertThat(cfg.maxSearchWords()).isEqualTo(8);
      assertThat(cfg.minMatchedWords()).isEqualTo(2);
      assertThat(cfg.admits("https://a.example.test/è/term")).isTrue();
      assertThat(cfg.admits("https://b.example.test/v#term")).isTrue();
      assertThat(cfg.admits("https://b.example.test/v#")).isFalse();
      assertThat(cfg.admits("https://b.example.test/v/term")).isFalse();
      assertThat(cfg.admits("https://A.example.test/è/term")).isFalse();
    });
  }

  @Test void bindsWordLimitAndThresholdOverrides(){
    context.withPropertyValues(PROPERTY+"https://example.test/",
        "ouf.semantic.providers.schema-gov.max-search-words=3",
        "ouf.semantic.providers.schema-gov.min-matched-words=1").run(ctx->{
      var cfg=ctx.getBean(SchemaGovProperties.class);
      assertThat(cfg.maxSearchWords()).isEqualTo(3);
      assertThat(cfg.minMatchedWords()).isOne();
    });
  }

  @Test void bindsInstallationGraphCacheQuotaAndScoring(){
    String h="ouf.semantic.providers.schema-gov.h-lazy.";
    context.withPropertyValues(PROPERTY+"https://example.test/",
        h+"graph=https://example.test/graph",h+"profile-ttl=12h",h+"max-queries=4",
        h+"metadata-prefixes=https://example.test/metadata#",h+"accept-threshold=5.1",
        h+"local-threshold=6.0",h+"scoring.label-coverage=4.0").run(ctx->{
      var config=ctx.getBean(SchemaGovProperties.class).hLazy();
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
    context.withPropertyValues(PROPERTY+String.join(",",values)).run(ctx->
        assertThat(ctx.getBean(SchemaGovProperties.class).namespacePrefixes()).containsExactlyElementsOf(values));
  }

  @ParameterizedTest @MethodSource("invalidSettings")
  void rejectsInvalidConfigurationAtStartup(String setting){
    context.withPropertyValues(PROPERTY+setting).run(ctx->assertThat(ctx).hasFailed());
  }
}

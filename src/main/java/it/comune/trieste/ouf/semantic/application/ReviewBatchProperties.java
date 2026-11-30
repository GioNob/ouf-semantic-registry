package it.comune.trieste.ouf.semantic.application;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@ConfigurationProperties("ouf.semantic.review-batch")
public record ReviewBatchProperties(boolean enabled, int maxItems, Duration challengeTtl, int maxCollectingItems) {
  public ReviewBatchProperties {
    if(maxItems<2 || maxItems>100) throw new IllegalArgumentException("ouf.semantic.review-batch.max-items");
    if(challengeTtl==null || challengeTtl.compareTo(Duration.ofMinutes(15))<0 || challengeTtl.compareTo(Duration.ofHours(1))>0)
      throw new IllegalArgumentException("ouf.semantic.review-batch.challenge-ttl");
    if(maxCollectingItems<100 || maxCollectingItems>4096) throw new IllegalArgumentException("ouf.semantic.review-batch.max-collecting-items");
  }
  @Configuration(proxyBeanMethods=false)
  @EnableConfigurationProperties(ReviewBatchProperties.class)
  static class Binding {}
}

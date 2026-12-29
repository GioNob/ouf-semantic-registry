package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({LiveCatalogRegistry.Settings.class,GatewayOAuthProperties.class})
public class LiveCatalogRegistry {
  @ConfigurationProperties("ouf.semantic.providers")
  public record Settings(List<LiveCatalogProperties> catalogs){
    public Settings {
      catalogs=catalogs==null?List.of():List.copyOf(catalogs);
      var ids=new HashSet<String>();
      var paths=new HashSet<String>();
      int total=0;
      for(var entry:catalogs){
        if(!ids.add(entry.id()) || ids.size()>16 || (total+=entry.concurrency())>24
            || !paths.add(entry.searchPath()) || !paths.add(entry.fetchPath())
            || !"https".equals(entry.gatewayBaseUrl().getScheme())
            || !catalogs.getFirst().gatewayBaseUrl().equals(entry.gatewayBaseUrl()))
          throw new IllegalArgumentException("Invalid live catalog list");
      }
    }
  }

  public record Inventory(List<LiveCatalogProvider> entries){}

  @Bean
  Inventory inventory(Settings settings, GatewayOAuthProperties auth, ObjectMapper json,
      ObjectProvider<Clock> clocks, ObjectProvider<SslBundles> bundles,
      @Value("${ouf.semantic.providers.live.origin-attestation.public-key:}") String publicKey,
      @Value("${ouf.semantic.providers.live.origin-attestation.installation-id:}") String installation,
      @Value("${ouf.semantic.providers.live.origin-attestation.clock-skew-seconds:0}") int skewSeconds) {
    var providers=new ArrayList<LiveCatalogProvider>();
    for(var entry:settings.catalogs()){
      RateLimitOriginVerifier verifier=publicKey.isEmpty()?RateLimitOriginVerifier.UNATTESTED:
          new Ed25519RateLimitOriginVerifier(entry,publicKey,installation,skewSeconds,clocks.getIfAvailable(Clock::systemUTC));
      var provider=new LiveCatalogProvider(entry,json,auth,Optional.of(verifier));
      bundles.ifAvailable(provider::configureTls);
      provider.validateLocalCredentials();
      providers.add(provider);
    }
    return new Inventory(List.copyOf(providers));
  }
}

package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.boot.context.properties.bind.Binder;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class LiveCatalogRegistry {
  public static final int MAX_CATALOGS=16;
  public static final int MAX_RESULTS=16;
  private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(LiveCatalogRegistry.class);
  @ConfigurationProperties("ouf.semantic.providers")
  public record Settings(List<LiveCatalogProperties> catalogs){
    public Settings {
      catalogs=catalogs==null?List.of():List.copyOf(catalogs);
      var ids=new HashSet<String>();
      var paths=new HashSet<String>();
      int total=0;
      for(var entry:catalogs){
        if(!ids.add(entry.id()) || ids.size()>MAX_CATALOGS || (total+=entry.concurrency())>24
            || !paths.add(entry.searchPath()) || !paths.add(entry.fetchPath())
            || !"https".equals(entry.gatewayBaseUrl().getScheme())
            || !catalogs.getFirst().gatewayBaseUrl().equals(entry.gatewayBaseUrl()))
          throw new IllegalArgumentException("Invalid live catalog list");
      }
    }
  }

  public static final String ABSENT="LIVE_CATALOG_NOT_CONFIGURED";
  public static final String INVALID="LIVE_CATALOG_CONFIGURATION_INVALID";

  public record Inventory(List<LiveCatalogProvider> entries,String reason){
    public Inventory(List<LiveCatalogProvider> entries){this(entries,entries.isEmpty()?ABSENT:null);}
    public Inventory {
      entries=List.copyOf(entries);
      if(entries.isEmpty()?!(ABSENT.equals(reason)||INVALID.equals(reason)):reason!=null)
        throw new IllegalArgumentException("Invalid inventory state");
    }
  }

  @Bean
  Inventory inventory(Environment environment,ObjectMapper json,
      ObjectProvider<Clock> clocks,ObjectProvider<SslBundles> bundles) {
    // Bind inside the optional boundary. Never log binding errors or credential paths.
    boolean mixed=!"MIRROR_ONLY".equals(environment.getProperty("ouf.semantic.providers.source-policy"));
    try{
      var binder=Binder.get(environment);
      var settings=binder.bindOrCreate("ouf.semantic.providers",Settings.class);
      if(settings.catalogs().isEmpty()){
        if(mixed)log.warn(ABSENT);
        return new Inventory(List.of());
      }
      var auth=binder.bindOrCreate("ouf.semantic.providers.live.gateway-auth",GatewayOAuthProperties.class);
      // Check the contract only. File custody and transport belong to each send.
      if(mixed)ClientCredentialsTokenSource.validate(auth,false);
      String prefix="ouf.semantic.providers.live.origin-attestation.";
      return configure(settings,auth,json,clocks,bundles,environment.getProperty(prefix+"public-key",""),
          environment.getProperty(prefix+"installation-id",""),environment.getProperty(prefix+"clock-skew-seconds",Integer.class,0));
    }catch(RuntimeException invalid){
      log.warn(mixed?INVALID:"LIVE_CATALOG_CONFIGURATION_UNAVAILABLE");
      return new Inventory(List.of(),INVALID);
    }
  }

  private Inventory configure(Settings settings,GatewayOAuthProperties auth,ObjectMapper json,
      ObjectProvider<Clock> clocks,ObjectProvider<SslBundles> bundles,String publicKey,String installation,int skewSeconds){
    var providers=new ArrayList<LiveCatalogProvider>();
    for(var entry:settings.catalogs()){
      RateLimitOriginVerifier verifier=publicKey.isEmpty()?RateLimitOriginVerifier.UNATTESTED:
          new Ed25519RateLimitOriginVerifier(entry,publicKey,installation,skewSeconds,clocks.getIfAvailable(Clock::systemUTC));
      var provider=new LiveCatalogProvider(entry,json,auth,Optional.of(verifier));
      bundles.ifAvailable(provider::configureTls);
      // Token acquisition verifies custody on every send, including cached tokens.
      providers.add(provider);
    }
    return new Inventory(List.copyOf(providers));
  }
}

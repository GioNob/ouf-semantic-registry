package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;
import org.springframework.boot.ssl.SslBundles;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic.Route;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic.Origin;

public class BoundedGatewayClient {
  private static final String EXCHANGE_ID = "X-OUF-Exchange-Id";
  private final Duration connectTimeout;
  private volatile SSLContext context;
  private String catalog,authority;

  void expectCatalog(String id,String trust){
    if(catalog!=null)throw new IllegalStateException("Gateway client already bound");
    catalog=id;
    authority=trust;
  }

  void verifyCatalog(HttpHeaders headers,Route route){
    if(catalog==null)return;
    if(!headers.allValues("X-OUF-Catalog").equals(java.util.List.of(catalog))
        || !headers.allValues("X-OUF-Authority").equals(java.util.List.of(authority))
        || route==Route.fetch && !headers.allValues("X-OUF-RDF-Scope").equals(
            java.util.List.of("OUTGOING_ASSERTED_SUBJECT_TRIPLES")))
      throw new ProviderFailure("GATEWAY_ORIGIN_VIOLATION");
  }
  private final java.util.function.Supplier<String> tokenSource;
  private final RateLimitOriginVerifier originVerifier;
  public BoundedGatewayClient(Duration connectTimeout){this(connectTimeout,null);}
  public BoundedGatewayClient(Duration connectTimeout,java.util.function.Supplier<String> tokenSource){
    this(connectTimeout,tokenSource,RateLimitOriginVerifier.UNATTESTED);
  }
  BoundedGatewayClient(Duration connectTimeout,java.util.function.Supplier<String> tokenSource,RateLimitOriginVerifier originVerifier){
    this.tokenSource=tokenSource;this.originVerifier=originVerifier;
    this.connectTimeout=connectTimeout;
  }
  static void gatewayTls(SslBundles bundles, Consumer<SSLContext> install) {
    if (!bundles.getBundleNames().contains("ingresso")) return;
    // Serialize the initial snapshot with a renewal during registration.
    synchronized (install) {
      bundles.addBundleUpdateHandler("ingresso", updated -> {
        synchronized (install) { install.accept(updated.createSslContext()); }
      });
      install.accept(bundles.getBundle("ingresso").createSslContext());
    }
  }
  void configureTls(SslBundles bundles) {
    gatewayTls(bundles, updated -> context = updated);
  }
  void validateLocalCredentials() {
    if (tokenSource instanceof ClientCredentialsTokenSource oauth) oauth.validateLocal();
  }

  public Response get(URI base,URI uri,Duration timeout,int maxBytes,Set<String> mediaTypes){
    return get(base,uri,timeout,maxBytes,mediaTypes,DiscoveryTraffic.NONE,null);
  }
  Response get(URI base,URI uri,Duration timeout,int maxBytes,Set<String> mediaTypes,DiscoveryTraffic traffic,String resource){
    return send(base,request(base,uri,timeout).header("Accept",String.join(",",mediaTypes)).GET().build(),
        maxBytes,mediaTypes,traffic,Route.fetch,resource);
  }
  public Response postForm(URI base,URI uri,String form,Duration timeout,int maxBytes,Set<String> mediaTypes){
    return postForm(base,uri,form,timeout,maxBytes,mediaTypes,DiscoveryTraffic.NONE);
  }
  Response postForm(URI base,URI uri,String form,Duration timeout,int maxBytes,Set<String> mediaTypes,DiscoveryTraffic traffic){
    var req=request(base,uri,timeout).header("Accept",String.join(",",mediaTypes))
        .header("Content-Type","application/x-www-form-urlencoded; charset=UTF-8").POST(HttpRequest.BodyPublishers.ofString(form)).build();
    return send(base,req,maxBytes,mediaTypes,traffic,Route.search,null);
  }
  private static final com.fasterxml.jackson.databind.ObjectReader ERROR_BODY=
      new com.fasterxml.jackson.databind.ObjectMapper()
          .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
          .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .readerFor(com.fasterxml.jackson.databind.JsonNode.class);

  static boolean invalidIntent(byte[] body){
    try{
      com.fasterxml.jackson.databind.JsonNode error=ERROR_BODY.readValue(body);
      return error!=null && "INTENT_INVALID".equals(error.path("error").textValue());
    }catch(java.io.IOException malformed){return false;}
  }

  private Response send(URI base,HttpRequest req,int maxBytes,Set<String> mediaTypes,DiscoveryTraffic traffic,Route route,String resource){
    URI uri=req.uri();
    requireSameOrigin(base,uri);
    var outstanding=new AtomicReference<>(req.headers().firstValue(EXCHANGE_ID).orElseThrow());
    var limited=new AtomicReference<Origin>();
    var rejected=new AtomicReference<ProviderFailurePolicy.Decision>();
    var boundedBody=BoundedResponseBody.handler(maxBytes);
    var reservation=traffic.acquire();
    var outcome=DiscoveryTraffic.Outcome.UNCERTAIN;
    Duration retryAfter=null;
    try{
      var res=dispatchOnce(req,headers->{
        String exchangeId=outstanding.getAndSet(null);
        // A slow error body cannot mask an explicitly transient status or its cooldown.
        if(headers.statusCode()!=200){
          var failure=ProviderFailurePolicy.http(headers.statusCode(),
              headers.headers().firstValue("Retry-After").orElse(null),java.time.Clock.systemUTC());
          if(headers.statusCode()==429 && exchangeId!=null)limited.set(origin(req,exchangeId,headers));
          if(headers.statusCode()==422 && route==Route.search && catalog!=null)
            return BoundedResponseBody.handler(Math.min(maxBytes,4096)).apply(headers);
          if(headers.statusCode()>=400){
            rejected.set(failure);
            throw new ProviderFailure(failure);
          }
        }
        return boundedBody.apply(headers);
      },()->traffic.sent(route,resource),reservation);
      outcome=DiscoveryTraffic.Outcome.KNOWN_ERROR;
      if(res.statusCode()==422 && route==Route.search && catalog!=null && invalidIntent(res.body()))
        throw new ProviderFailure("INTENT_INVALID");
      if(res.statusCode()/100==3)throw new ProviderFailure("PROVIDER_REDIRECT_FORBIDDEN");
      if(res.statusCode()!=200)throw new ProviderFailure(ProviderFailurePolicy.http(res.statusCode(),res.headers().firstValue("retry-after").orElse(null),java.time.Clock.systemUTC()));
      verifyCatalog(res.headers(),route);
      var type=res.headers().firstValue("content-type").orElse("").split(";",2)[0].trim().toLowerCase(java.util.Locale.ROOT);
      if(!mediaTypes.contains(type))throw new ProviderFailure("PROVIDER_MEDIA_TYPE_REJECTED");
      outcome=DiscoveryTraffic.Outcome.SUCCESS;
      return new Response(res.body(),type);
    }catch(Exception e){
      var decision=rejected.get()!=null?rejected.get():ProviderFailurePolicy.exception(e);
      boolean lost=rejected.get()==null && ProviderFailurePolicy.issuerNetworkFailure(e);
      if (lost) decision=ProviderFailurePolicy.code("PROVIDER_UNAVAILABLE");
      if(decision.kind()==ProviderFailurePolicy.Kind.TRANSIENT)retryAfter=decision.retryAfter();
      if(rejected.get()!=null || decision.code().equals("PROVIDER_UNAVAILABLE") && !lost)
        outcome=DiscoveryTraffic.Outcome.KNOWN_ERROR;
      if(decision.kind()==ProviderFailurePolicy.Kind.INTERRUPTED)Thread.currentThread().interrupt();
      if(rejected.get()==null && e instanceof RuntimeException runtime)throw runtime;
      throw new ProviderFailure(decision,e);
    }finally{
      outstanding.set(null);
      try{
        Origin observed=limited.get();
        if(observed!=null)traffic.http429(route,observed);
      }finally{reservation.finish(outcome,retryAfter);}
    }
  }
  private HttpResponse<byte[]> dispatchOnce(HttpRequest request,HttpResponse.BodyHandler<byte[]> handler,
      Runnable dispatched,DiscoveryTraffic.Reservation reservation) throws Exception {
    // Isolate this HTTP/1.1 send from stale pooled connections and HTTP/2 stream retries.
    var builder=HttpClient.newBuilder().connectTimeout(connectTimeout).version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER);
    var current=context;
    if(current!=null)builder.sslContext(current);
    var http=builder.build();
    try{return BoundedResponseBody.send(http,request,handler,dispatched,reservation);}
    finally{http.shutdownNow();}
  }
  private Origin origin(HttpRequest request,String exchangeId,HttpResponse.ResponseInfo response){
    try{
      return java.util.Objects.requireNonNullElse(originVerifier.verifiedOrigin(request.method(),request.uri(),exchangeId,response),Origin.UNKNOWN);
    }
    catch(RuntimeException unverifiable){return Origin.UNKNOWN;}
  }
  static Duration remaining(long deadline){
    long nanos=deadline-System.nanoTime();
    if(nanos<1_000_000)throw new ProviderFailure("PROVIDER_TIMEOUT");
    return Duration.ofNanos(nanos);
  }
  private HttpRequest.Builder request(URI base,URI target,Duration timeout){
    requireSameOrigin(base,target); // Never obtain or disclose a token to another origin.
    var builder=HttpRequest.newBuilder(URI.create(target.toASCIIString()));
    long deadline=System.nanoTime()+timeout.toNanos();
    if(tokenSource!=null){
      String token=tokenSource instanceof ClientCredentialsTokenSource oauth?oauth.discoveryToken(deadline):tokenSource.get();
      builder.header("Authorization","Bearer "+token);
    }
    return builder.header(EXCHANGE_ID,UUID.randomUUID().toString()).timeout(remaining(deadline));
  }
  static void requireSameOrigin(URI base,URI target){if(base==null||target==null||base.getHost()==null||target.getHost()==null||base.getUserInfo()!=null||base.getFragment()!=null||target.getFragment()!=null)throw new ProviderFailure("GATEWAY_ORIGIN_VIOLATION");if(!"https".equalsIgnoreCase(base.getScheme())&&!isLoopback(base))throw new ProviderFailure("GATEWAY_HTTPS_REQUIRED");if(!base.getScheme().equalsIgnoreCase(target.getScheme())||!base.getHost().equalsIgnoreCase(target.getHost())||effectivePort(base)!=effectivePort(target)||target.getUserInfo()!=null)throw new ProviderFailure("GATEWAY_ORIGIN_VIOLATION");}
  private static boolean isLoopback(URI u){return "http".equalsIgnoreCase(u.getScheme())&&Set.of("127.0.0.1","localhost","::1").contains(u.getHost());}
  private static int effectivePort(URI u){return u.getPort()>=0?u.getPort():("https".equalsIgnoreCase(u.getScheme())?443:80);}
  public record Response(byte[] body,String mediaType){}
  public static class ProviderFailure extends RuntimeException{
    private final ProviderFailurePolicy.Decision decision;
    public ProviderFailure(String code){this(ProviderFailurePolicy.code(code),null);}
    public ProviderFailure(String code,Throwable cause){this(ProviderFailurePolicy.code(code),cause);}
    public ProviderFailure(ProviderFailurePolicy.Decision decision){this(decision,null);}
    public ProviderFailure(ProviderFailurePolicy.Decision decision,Throwable cause){super(decision.code(),cause);this.decision=decision;}
    public ProviderFailurePolicy.Decision decision(){return decision;}
  }
}


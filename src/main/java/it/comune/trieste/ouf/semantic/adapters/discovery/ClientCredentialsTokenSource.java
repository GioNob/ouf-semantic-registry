package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import static it.comune.trieste.ouf.semantic.adapters.discovery.BoundedGatewayClient.ProviderFailure;

/** Workload credentials stay in the mounted file; access tokens stay in process memory. */
final class ClientCredentialsTokenSource implements Supplier<String> {
  private final GatewayOAuthProperties cfg;
  private final ObjectMapper json;
  private final Clock clock;
  private final HttpClient http;
  private final boolean loopbackFixture;
  private final boolean exactScope;
  private String cached, cachedSelector;
  private Instant refreshAt;
  private byte[] credentialDigest;
  private final java.util.concurrent.locks.ReentrantLock refreshLock=new java.util.concurrent.locks.ReentrantLock();
  // Canonical Semantic runtime identity in the admitted installation profile.
  private static final int SEMANTIC_RUNTIME_GID=10001;

  ClientCredentialsTokenSource(GatewayOAuthProperties cfg, ObjectMapper json) {
    this(cfg,json,Clock.systemUTC(),false);
  }
  ClientCredentialsTokenSource(GatewayOAuthProperties cfg,ObjectMapper json,boolean exactScope) {
    this(cfg,json,Clock.systemUTC(),false,exactScope);
  }
  ClientCredentialsTokenSource(GatewayOAuthProperties cfg,ObjectMapper json,Clock clock,boolean loopbackFixture) {
    this(cfg,json,clock,loopbackFixture,false);
  }
  private ClientCredentialsTokenSource(GatewayOAuthProperties cfg,ObjectMapper json,Clock clock,boolean loopbackFixture,
      boolean exactScope) {
    this.exactScope=exactScope;
    this.cfg=cfg;this.json=json;this.clock=clock;this.loopbackFixture=loopbackFixture;
    this.http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER).build();
  }
  @Override public String get() {
    return get(System.nanoTime()+Duration.ofSeconds(30).toNanos());
  }
  String get(long deadline) {
    return get(deadline, false);
  }
  // HTTP status and Retry-After always apply. Transport policies remain route-specific.
  String get(long deadline, boolean classifyTransportFailures) {
    return get(deadline, classifyTransportFailures, "");
  }

  String get(long deadline, boolean classifyTransportFailures, String selector) {
    return get(deadline, classifyTransportFailures, selector, classifyTransportFailures);
  }

  String get(long deadline, boolean classifyTransportFailures, String selector, boolean durable) {
    return get(deadline,classifyTransportFailures,selector,durable,false);
  }

  String get(long deadline, boolean classifyTransportFailures, String selector, boolean durable, boolean verification) {
    return get(deadline,classifyTransportFailures,selector,durable,verification,false);
  }

  String get(long deadline, boolean classifyTransportFailures, String selector, boolean durable, boolean verification,
      boolean joint) {
    return get(deadline,classifyTransportFailures,selector,durable,verification,joint,false);
  }

  String discoveryToken(long deadline) {
    return get(deadline,true,"",true,false,false,true);
  }

  // Capture the expiry of this exact send under the cache lock. A concurrent refresh
  // must neither authorize another attempt nor turn an expired token into a refusal.
  record Issued(String value,Instant expiresAt) {
    @Override public String toString(){return "Issued[redacted]";}
  }
  Issued meaningToken(long deadline,String tenant) {
    return issued(deadline,true,"meaning:"+tenant,true,true,false,false);
  }
  boolean expired(Issued token){return !clock.instant().isBefore(token.expiresAt());}

  private String get(long deadline,boolean classifyTransportFailures,String selector,boolean durable,
      boolean verification,boolean joint,boolean discovery) {
    return issued(deadline,classifyTransportFailures,selector,durable,verification,joint,discovery).value();
  }
  private Issued issued(long deadline,boolean classifyTransportFailures,String selector,boolean durable,
      boolean verification,boolean joint,boolean discovery) {
    try {
      if(!refreshLock.tryLock(BoundedGatewayClient.remaining(deadline).toNanos(),java.util.concurrent.TimeUnit.NANOSECONDS))
        throw new ProviderFailure("PROVIDER_TIMEOUT");
    } catch(InterruptedException e){
      Thread.currentThread().interrupt();throw new ProviderFailure("PROVIDER_INTERRUPTED",e);
    }
    try {
      if (!selector.equals(cachedSelector)) clear();
      var token = refresh(deadline, classifyTransportFailures, durable, verification, joint, discovery, null);
      cachedSelector = selector;
      return new Issued(token,refreshAt.plus(cfg.refreshSkew()));
    } finally { refreshLock.unlock(); }
  }
  /** The recipient refused the cached token: ask the issuer again instead of replaying it until it expires. */
  void discard() {
    refreshLock.lock();
    try { clear(); } finally { refreshLock.unlock(); }
  }
  // No cache reads or writes on this path, even on failure. Use the same issuer client and validation.
  java.security.cert.X509Certificate probePeer(long deadline) {
    var peer = new java.security.cert.X509Certificate[1];
    refresh(deadline,true,true,false,false,false,peer);
    return peer[0];
  }

  private String refresh(long deadline,boolean classifyTransportFailures,boolean durable,boolean verification,boolean joint,
      boolean discovery,java.security.cert.X509Certificate[] probe){
    validate();
    try {
      // Custody changes and local rotation must also invalidate a cached token.
      String credential=secret();
      byte[] currentDigest=MessageDigest.getInstance("SHA-256").digest(credential.getBytes(StandardCharsets.UTF_8));
      if(probe==null && cached!=null && MessageDigest.isEqual(currentDigest,credentialDigest)
          && clock.instant().isBefore(refreshAt))return cached;
      if(probe==null) clear();
      String form="grant_type=client_credentials&client_id="+enc(cfg.clientId())
          +"&client_secret="+enc(credential)+"&scope="+enc(cfg.scope());
      Instant started=clock.instant();
      Duration remaining=BoundedGatewayClient.remaining(deadline);
      HttpRequest request=HttpRequest.newBuilder(cfg.tokenEndpoint()).timeout(remaining.compareTo(cfg.requestTimeout())<0?remaining:cfg.requestTimeout())
          .header("Accept","application/json")
          .header("Content-Type","application/x-www-form-urlencoded; charset=UTF-8")
          .POST(HttpRequest.BodyPublishers.ofString(form)).build();
      HttpResponse<byte[]> response;
      try {
        response=BoundedResponseBody.send(http,request,cfg.maxResponseBytes());
      } catch (ProviderFailure failure) {
        if ("PROVIDER_RESPONSE_TOO_LARGE".equals(failure.decision().code()))
          throw new ProviderFailure("GATEWAY_TOKEN_INVALID");
        throw failure;
      } catch (java.io.IOException | java.util.concurrent.ExecutionException failure) {
        if ((verification || durable) && ProviderFailurePolicy.issuerNetworkFailure(failure)
            || failure instanceof java.util.concurrent.ExecutionException && durable && ProviderFailurePolicy.transportLost(failure))
          throw new ProviderFailure("PROVIDER_UNAVAILABLE");
        throw failure;
      }
      if(response.statusCode()!=200){
        var decision=joint ? ProviderFailurePolicy.joint(response.statusCode(),response.headers())
            : verification ? ProviderFailurePolicy.verification(response.statusCode(),response.headers())
            : ProviderFailurePolicy.http(response.statusCode(),response.headers().firstValue("Retry-After").orElse(null),clock);
        if(decision.kind()==ProviderFailurePolicy.Kind.TRANSIENT)throw new ProviderFailure(decision);
        throw new ProviderFailure("GATEWAY_TOKEN_REJECTED");
      }
      if(!response.headers().firstValue("content-type").orElse("").split(";",2)[0].trim()
          .equalsIgnoreCase("application/json"))throw new ProviderFailure("GATEWAY_TOKEN_INVALID");
      JsonNode body=json.readTree(response.body());
      JsonNode expires=body.path("expires_in");
      String token=body.path("access_token").asText("");
      Set<String> granted=new HashSet<>(Arrays.asList(body.path("scope").asText("").split(" +")));
      if(!body.path("token_type").asText("").equalsIgnoreCase("Bearer")
          || !token.matches("[A-Za-z0-9._~+/-]{1,16384}={0,2}")
          || !expires.isIntegralNumber() || !expires.canConvertToInt()
          || expires.intValue()<=0 || expires.intValue()>86400
          || exactScope && !granted.equals(Set.of(cfg.scope()))
          || !granted.containsAll(Arrays.asList(cfg.scope().split(" +"))))
        throw new ProviderFailure("GATEWAY_TOKEN_INVALID");
      var expiry=started.plusSeconds(expires.intValue()).minus(cfg.refreshSkew());
      if(!clock.instant().isBefore(expiry))throw new ProviderFailure("GATEWAY_TOKEN_INVALID");
      if(probe!=null) {
        probe[0]=TlsPeers.peer(response);
        return token;
      }
      refreshAt=expiry;
      credentialDigest=currentDigest;cached=token;return cached;
    }catch(ProviderFailure e){if(probe==null) clear();throw e;}
    catch(InterruptedException e){if(probe==null) clear();Thread.currentThread().interrupt();throw new ProviderFailure("PROVIDER_INTERRUPTED",e);}
    catch(Exception e){
      if(probe==null) clear();
      if(classifyTransportFailures){
        var decision=discovery?ProviderFailurePolicy.exception(e):ProviderFailurePolicy.nonDiscoveryException(e);
        if((discovery && decision.kind()==ProviderFailurePolicy.Kind.INTERRUPTED) ||
            "PROVIDER_CERTIFICATE_REVOKED".equals(decision.code()))throw new ProviderFailure(decision);
        if(decision.kind()==ProviderFailurePolicy.Kind.TRANSIENT)throw new ProviderFailure(decision);
      }
      throw new ProviderFailure("GATEWAY_TOKEN_UNAVAILABLE");
    }
  }
  private void clear(){cachedSelector=null;cached=null;refreshAt=null;credentialDigest=null;}
  void validateLocal() {
    validate();
    try { secret(); }
    catch (Exception invalid) { throw new ProviderFailure("GATEWAY_CREDENTIAL_FILE_INVALID"); }
  }

  private void validate() {
    validate(cfg,loopbackFixture);
  }
  static void validate(GatewayOAuthProperties cfg,boolean loopbackFixture) {
    if(cfg==null || !cfg.enabled())throw new ProviderFailure("GATEWAY_AUTH_REQUIRED");
    URI u=cfg.tokenEndpoint();
    boolean fixture=u!=null && loopbackFixture && "http".equalsIgnoreCase(u.getScheme())
        && Set.of("127.0.0.1","localhost").contains(u.getHost());
    if(u==null || u.getHost()==null || (!"https".equalsIgnoreCase(u.getScheme()) && !fixture)
        || u.getUserInfo()!=null || u.getQuery()!=null || u.getFragment()!=null
        || u.getPath()==null || u.getPath().isEmpty() || u.getPath().equals("/")
        || cfg.clientId()==null || cfg.clientId().isBlank() || cfg.clientId().length()>256
        || cfg.clientId().chars().anyMatch(Character::isISOControl)
        || cfg.clientSecretFile()==null || cfg.clientSecretFile().toString().isBlank() || cfg.scope()==null
        || !cfg.scope().matches("[A-Za-z0-9._:-]+( [A-Za-z0-9._:-]+)*")
        || cfg.requestTimeout()==null || cfg.requestTimeout().isNegative() || cfg.requestTimeout().isZero()
        || cfg.requestTimeout().compareTo(Duration.ofSeconds(30))>0
        || cfg.refreshSkew()==null || cfg.refreshSkew().isNegative()
        || cfg.refreshSkew().compareTo(Duration.ofSeconds(60))>0
        || cfg.maxResponseBytes()<1 || cfg.maxResponseBytes()>65536)
      throw new ProviderFailure("GATEWAY_AUTH_CONFIGURATION_INVALID");
  }
  private String secret() throws Exception {
    Path file=cfg.clientSecretFile();
    if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new ProviderFailure("GATEWAY_CREDENTIAL_FILE_INVALID");
    Map<String,Object> groupCustody=null;
    Set<PosixFilePermission> permissions=null;
    try {
      permissions=Files.getPosixFilePermissions(file,LinkOption.NOFOLLOW_LINKS);
    }catch(UnsupportedOperationException ignored){ /* Non-POSIX deployment ACLs remain an installation check. */ }
    if(permissions!=null && permissions.stream().anyMatch(p->p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"))){
        // The native profile deliberately mounts root:10001 mode0440. This
        // exact read-only service-group binding is distinct from arbitrary
        // group/world-readable credentials. Owner-private legacy files remain.
        if(!permissions.equals(Set.of(PosixFilePermission.OWNER_READ,PosixFilePermission.GROUP_READ)))
          throw new ProviderFailure("GATEWAY_CREDENTIAL_FILE_INVALID");
        groupCustody=groupCustody(file);
    }
    byte[] bytes;
    try(var in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){bytes=in.readNBytes(4097);}
    if(bytes.length>4096)throw new ProviderFailure("GATEWAY_CREDENTIAL_FILE_INVALID");
    if(groupCustody!=null && !groupCustody.equals(groupCustody(file)))
      throw new ProviderFailure("GATEWAY_CREDENTIAL_FILE_INVALID");
    String value=new String(bytes,StandardCharsets.UTF_8).strip();
    if(value.isEmpty() || value.chars().anyMatch(Character::isISOControl))
      throw new ProviderFailure("GATEWAY_CREDENTIAL_FILE_INVALID");
    return value;
  }
  private static Map<String,Object> groupCustody(Path file) {
    try {
    var attrs=Files.readAttributes(file,"unix:uid,gid,mode,nlink,size,dev,ino,lastModifiedTime,ctime",LinkOption.NOFOLLOW_LINKS);
    if(((Number)attrs.get("uid")).longValue()!=0 || ((Number)attrs.get("gid")).longValue()!=SEMANTIC_RUNTIME_GID
        || (((Number)attrs.get("mode")).intValue()&07777)!=0440 || ((Number)attrs.get("nlink")).longValue()!=1
        || ((Number)attrs.get("size")).longValue()<1 || ((Number)attrs.get("size")).longValue()>4096)
      throw new ProviderFailure("GATEWAY_CREDENTIAL_FILE_INVALID");
    return attrs;
    }catch(ProviderFailure failure){throw failure;}
    catch(Exception failure){throw new ProviderFailure("GATEWAY_CREDENTIAL_FILE_INVALID");}
  }
  private static String enc(String s){return URLEncoder.encode(s,StandardCharsets.UTF_8);}
}

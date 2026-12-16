package it.comune.trieste.ouf.semantic.api;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.*;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Gateway/owner key only: MCP never receives this signing key. Read-only MAC domain. */
@Component
public class SemanticReadDelegation {
  private final ObjectMapper json;
  private final String issuer,audience,workload;
  private final byte[] key;
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private it.comune.trieste.ouf.semantic.application.RowModelPins pins;

  it.comune.trieste.ouf.semantic.application.RowModelPins pins() { return pins; }

  static final String SEARCH = "ouf.semantic.search";
  static final String BATCH = "ouf.semantic.search.batch";
  static final String CONSULTATION = "ouf.semantic.consultation.read";
  private static final String READ = "ouf.semantic.read";
  private static final String BASE = "/api/internal/v1/semantic/consultation/";
  private static final Map<String,String> PATHS = Map.of(
      SEARCH, BASE+"search", BATCH, BASE+"search-batch", CONSULTATION, BASE+"get");
  public record Receipt(int v,String purpose,String method,String path,String bodyHash,String capability,
      long iat,long exp,String issuer,String audience,String workload,String subject,String tenant,
      String acr,String roles,String scope){}
  public SemanticReadDelegation(ObjectMapper json,
      @Value("${ouf.semantic.delegation.key-file:}") String file,
      @Value("${ouf.iam.issuer:}") String issuer,@Value("${ouf.iam.audience:}") String audience,
      @Value("${ouf.semantic.delegation.workload:}") String workload) {
    this.json=json.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    this.issuer=issuer;this.audience=audience;this.workload=workload;
    try {
      String value=file.isBlank()?"":Files.readString(Path.of(file)).trim();
      if(!file.isBlank() && (!value.matches("[0-9a-fA-F]{64}")||issuer.isBlank()||audience.isBlank()||workload.isBlank()))
        throw new IllegalStateException("SEM_READ_DELEGATION_CONFIG_INVALID");
      key=value.getBytes(StandardCharsets.US_ASCII);
    } catch(java.io.IOException e){throw new IllegalStateException("SEM_READ_DELEGATION_KEY_UNAVAILABLE",e);}
  }
  public PrincipalContext verify(String proof,String path,String capability,byte[] body) {
    if(body==null || body.length>65536)throw new SecurityException("SEM_READ_RECEIPT_INVALID");
    return signed(proof,path,capability).bind(digest(body));
  }
  record SignedRead(String capability,String bodyHash,long expires,PrincipalContext principal,boolean rowModel) {
    PrincipalContext bind(String actualDigest) {
      if(expires<=Instant.now().getEpochSecond() || !bodyHash.equals(actualDigest))
        throw new SecurityException("SEM_READ_RECEIPT_INVALID");
      return principal;
    }
    ResourceContext bind(HttpServletRequest request, String actualDigest, String resourceType) {
      request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL, new TrustedPrincipal(bind(actualDigest)));
      return new ResourceContext(resourceType, null, principal.tenantId(), null, Map.of("module", "SEMANTIC"));
    }
  }
  SignedRead signed(HttpServletRequest request,String capability) {
    return signed(request.getHeader("X-OUF-Semantic-Read-Receipt"),request.getRequestURI(),capability);
  }
  private SignedRead signed(String proof,String path,String capability) {
    try {
      if(key.length!=64 || !path.equals(PATHS.get(capability))
          ||proof==null||proof.length()>16384)throw new SecurityException();
      var parts=proof.split("\\.",-1);
      if(parts.length!=2||!parts[0].matches("[A-Za-z0-9_-]+")||!parts[1].matches("[A-Za-z0-9_-]+"))throw new SecurityException();
      var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,"HmacSHA256"));
      if(!MessageDigest.isEqual(mac.doFinal(("ouf-semantic-read-owner-v1."+parts[0]).getBytes(StandardCharsets.US_ASCII)),
          Base64.getUrlDecoder().decode(parts[1])))throw new SecurityException();
      Receipt r=json.readValue(Base64.getUrlDecoder().decode(parts[0]),Receipt.class);
      long now=Instant.now().getEpochSecond();
      boolean rowModel = "semantic-row-model-read-owner".equals(r.purpose());
      if (rowModel) {
        if (pins == null || !CONSULTATION.equals(capability)) throw new SecurityException();
      } else if (!"semantic-read-owner".equals(r.purpose())) throw new SecurityException();
      if(r.v()!=1||!"POST".equals(r.method())
          ||!path.equals(r.path())||!capability.equals(r.capability())||r.iat()>now||r.exp()<=now
          ||r.exp()<=r.iat()||r.exp()-r.iat()>30||!issuer.equals(r.issuer())||!audience.equals(r.audience())
          ||!workload.equals(r.workload())||r.bodyHash()==null||!r.bodyHash().matches("[0-9a-f]{64}")
          ||!text(r.subject(),256)||!text(r.tenant(),256)||!text(r.acr(),256)||!text(r.scope(),8192))throw new SecurityException();
      var roles=new TreeSet<String>();
      if(r.roles()!=null&&!r.roles().isEmpty())for(String role:r.roles().split(" ",-1)) {
        if(!role.matches("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,127}")||!roles.add(role)||roles.size()>32)throw new SecurityException();
      }
      var scopes=new HashSet<>(Arrays.asList(r.scope().split(" +")));
      boolean permitted=switch(capability) {
        case BATCH -> scopes.contains(SEARCH);
        case CONSULTATION -> rowModel ? scopes.contains(CONSULTATION)
            : scopes.contains(READ) || (pins != null && scopes.contains(CONSULTATION));
        default -> scopes.contains(capability);
      };
      if(!permitted)throw new SecurityException();
      var principal=new PrincipalContext(r.subject(),r.tenant(),PrincipalContext.ActorType.HUMAN,r.workload(),r.acr(),
          r.issuer(),r.audience(),scopes,new PrincipalContext.IdentityClaims(roles,r.acr(),Set.of(),null));
      return new SignedRead(capability,r.bodyHash(),r.exp(),principal,rowModel);
    }catch(Exception e){throw new SecurityException("SEM_READ_RECEIPT_INVALID");}
  }
  static String digest(byte[] bytes) {
    return HexFormat.of().formatHex(sha256().digest(bytes));
  }
  static MessageDigest sha256() {
    try { return MessageDigest.getInstance("SHA-256"); }
    catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }
  static boolean matchesDispatch(JsonNode envelope,String capability,String operation) {
    return envelope!=null && capability.equals(envelope.path("CapabilityID").textValue())
        && ("capability://"+capability).equals(envelope.path("GatewayBindingRef").textValue())
        && "semantic".equals(envelope.path("Owner").textValue()) && operation.equals(envelope.path("OperationClass").textValue());
  }
  SignedRead authorize(HttpServletRequest request,byte[] raw,String capability,String resourceType) {
    if(raw.length>65536)throw new SecurityException("SEM_READ_RECEIPT_INVALID");
    var signed = signed(request,capability);
    if (pins != null && CONSULTATION.equals(capability)) {
      var resource = signed.bind(request, digest(raw), resourceType);
      requireConsultation((LocalAuthorization) request.getServletContext().getAttribute(ServletAuthorization.RUNTIME),
          ServletAuthorization.resolve(request), resource);
    } else authorize(request,signed,digest(raw),resourceType);
    return signed;
  }
  OwnerAuthorization authorize(HttpServletRequest request,SignedRead signed,String actualDigest,String resourceType) {
    var resource=signed.bind(request,actualDigest,resourceType);
    String capability=signed.capability();
    var owner=OwnerAuthorization.bind(request);
    owner.require(capability,resource);
    if(BATCH.equals(capability))owner.require(SEARCH,resource);
    return owner;
  }
  private static void requireConsultation(LocalAuthorization engine, ServletAuthorization.Context context,
      ResourceContext resource) {
    var snapshot = context.snapshot();
    var bundle = snapshot.bundle();
    var descriptor = bundle.capabilities().stream()
        .filter(c -> CONSULTATION.equals(c.capabilityId()) && "READ".equals(c.operation()))
        .filter(c -> READ.equals(c.requiredScope()) || CONSULTATION.equals(c.requiredScope()))
        .findFirst().orElseThrow(SecurityException::new);
    var principal = context.principal();
    // The SDK accepts one required scope. Adapt only this descriptor for this decision,
    // preserving the signed principal, allowed actors and every applicable grant and DENY.
    if (!principal.scopes().contains(descriptor.requiredScope())) {
      String alias = READ.equals(descriptor.requiredScope()) ? CONSULTATION : READ;
      var equivalent = new AuthorizationPolicy.CapabilityDescriptor(CONSULTATION, "READ", alias, descriptor.allowedActors());
      var grants = bundle.grants().stream().filter(g -> CONSULTATION.equals(g.capabilityId())).toList();
      bundle = new AuthorizationPolicy.PolicyBundle(bundle.bundleId(), bundle.version(), bundle.publishedAt(),
          List.of(equivalent), grants);
      snapshot = new LocalAuthorization.PolicySnapshot(bundle, snapshot.sha256(), snapshot.verifiedAt());
    }
    // The engine checks snapshot freshness again, as OwnerAuthorization does.
    if (!engine.evaluate(snapshot, principal, resource, CONSULTATION, "READ").allowed())
      throw new SecurityException("SEM_READ_RECEIPT_OR_POLICY_DENIED");
  }
  private static boolean text(String s,int max){return s!=null&&!s.isBlank()&&s.length()<=max&&s.chars().noneMatch(Character::isISOControl);}
}

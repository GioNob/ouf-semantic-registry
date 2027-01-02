package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.application.DiscoveryJobService.SELFCHECK_SUBJECT;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.semantic.application.MeaningAuthority;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.MeaningOrigin;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Gateway/owner key only: MCP never receives this signing key. Discovery-only MAC domain; publication/adoption are excluded. */
@Component
public class SemanticDiscoveryDelegation {
  static final String ROW_CLASSES = "ouf.semantic.discovery.row-classes";
  static final String ASSESS = "ouf.semantic.discovery.assess";
  static final int MAX_BODY_BYTES = 64 * 1024;
  private final ObjectMapper json;
  private final String issuer,audience,workload;
  private final byte[] key;
  private final boolean externalV2;
  public record Receipt(int v,String purpose,String method,String path,String bodyHash,String capability,
      long iat,long exp,String issuer,String audience,String workload,String subject,String tenant,
      String acr,String roles,String scope,String termsOrigin,String operationId,Long classificationGeneration,
      String searchPolicy,String evidenceHash){}
  public SemanticDiscoveryDelegation(ObjectMapper json,String file,String issuer,String audience,String workload){
    this(json,file,issuer,audience,workload,Optional.empty());
  }
  @org.springframework.beans.factory.annotation.Autowired
  public SemanticDiscoveryDelegation(ObjectMapper json,
      @Value("${ouf.semantic.discovery-delegation.key-file:}") String file,
      @Value("${ouf.iam.issuer:}") String issuer,@Value("${ouf.iam.audience:}") String audience,
      @Value("${ouf.semantic.discovery-delegation.workload:}") String workload,
      Optional<MeaningAuthority> authority) {
    this.externalV2=authority.isPresent();
    this.json=json.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
      .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    this.issuer=issuer;this.audience=audience;this.workload=workload;
    try {
      String value=file.isBlank()?"":Files.readString(Path.of(file)).trim();
      if(!file.isBlank() && (!value.matches("[0-9a-fA-F]{64}")||issuer.isBlank()||audience.isBlank()||workload.isBlank()))
        throw new IllegalStateException("SEM_DISCOVERY_DELEGATION_CONFIG_INVALID");
      key=value.getBytes(StandardCharsets.US_ASCII);
    } catch(java.io.IOException e){throw new IllegalStateException("SEM_DISCOVERY_DELEGATION_KEY_UNAVAILABLE",e);}
  }
  public static String jobSubject(PrincipalContext principal,ObjectMapper json) {
    try {
      byte[] identity=json.writeValueAsBytes(List.of(principal.issuer(),principal.tenantId(),principal.subjectId()));
      return "mcp-discovery-v1:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity));
    } catch (GeneralSecurityException | com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException("SEM_DISCOVERY_IDENTITY_INVALID",e);
    }
  }
  byte[] candidateCursorMac(byte[] binding,byte[] payload) {
    if(key.length!=64)throw new SecurityException("SEM_DISCOVERY_DELEGATION_KEY_UNAVAILABLE");
    try {
      var mac=Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key,"HmacSHA256"));
      mac.update("ouf-semantic-discovery-candidate-cursor-v1\0".getBytes(StandardCharsets.US_ASCII));
      mac.update(payload); // Fixed-size cursor frame followed by the serialized authorization binding.
      return mac.doFinal(binding);
    } catch(GeneralSecurityException e){throw new IllegalStateException("SEM_DISCOVERY_CURSOR_SIGNING_UNAVAILABLE",e);}
  }
  record Verified(PrincipalContext principal,boolean verifiedTerms,MeaningOrigin origin) {}

  private MeaningOrigin origin(JsonNode doc,Receipt r){
    var keys=List.of("operationId","classificationGeneration","searchPolicy","evidenceHash");
    if(!"MCP_ONBOARDING_METADATA_V2".equals(r.termsOrigin())){
      if(keys.stream().anyMatch(doc::has) || r.termsOrigin()!=null && !"MCP_ONBOARDING_METADATA_V1".equals(r.termsOrigin()))
        throw new SecurityException();
      return null;
    }
    if(!externalV2 || !"ouf.semantic.discovery".equals(r.capability()) || !doc.path("operationId").isTextual()
        || !doc.path("tenant").isTextual()
        || !doc.path("classificationGeneration").isIntegralNumber() || !doc.path("searchPolicy").isTextual()
        || !doc.path("evidenceHash").isTextual())throw new SecurityException();
    var id=UUID.fromString(r.operationId());
    if(!id.toString().equals(r.operationId()))throw new SecurityException();
    return new MeaningOrigin(r.termsOrigin(),id,r.classificationGeneration(),r.searchPolicy(),r.evidenceHash(),r.tenant());
  }

  public PrincipalContext verify(String proof,String path,String capability,byte[] body) {
    return verified(proof,path,capability,body).principal();
  }

  Verified verified(String proof,String path,String capability,byte[] body) {
    try {
      if(key.length!=64 || !Set.of("ouf.semantic.discovery","ouf.semantic.discovery.status","ouf.semantic.discovery.candidates",
          ROW_CLASSES, ASSESS).contains(capability)
          ||proof==null||proof.length()>16384||body.length>MAX_BODY_BYTES)throw new SecurityException();
      var parts=proof.split("\\.",-1);
      if(parts.length!=2||!parts[0].matches("[A-Za-z0-9_-]+")||!parts[1].matches("[A-Za-z0-9_-]+"))throw new SecurityException();
      var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,"HmacSHA256"));
      if(!MessageDigest.isEqual(mac.doFinal(("ouf-semantic-discovery-owner-v1."+parts[0]).getBytes(StandardCharsets.US_ASCII)),
          Base64.getUrlDecoder().decode(parts[1])))throw new SecurityException();
      var doc=json.readTree(Base64.getUrlDecoder().decode(parts[0]));
      Receipt r=json.treeToValue(doc,Receipt.class);
      var origin=origin(doc,r);
      if(SELFCHECK_SUBJECT.equals(r.subject()))
        throw new SecurityException();
      long now=Instant.now().getEpochSecond();
      if(r.v()!=1||!"semantic-discovery-owner".equals(r.purpose())||!"POST".equals(r.method())
          ||!path.equals(r.path())||!capability.equals(r.capability())||r.iat()>now||r.exp()<=now
          ||r.iat()<now-30||r.exp()<=r.iat()||r.exp()-r.iat()>30||!issuer.equals(r.issuer())||!audience.equals(r.audience())
          ||!workload.equals(r.workload())||!HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)).equals(r.bodyHash())
          ||!text(r.subject(),256)||!text(r.tenant(),256)||!text(r.acr(),256)||!text(r.scope(),8192))throw new SecurityException();
      var roles=new TreeSet<String>();
      if(r.roles()!=null&&!r.roles().isEmpty())for(String role:r.roles().split(" ",-1)) {
        if(!role.matches("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,127}")||!roles.add(role)||roles.size()>32)throw new SecurityException();
      }
      var scopes=new HashSet<>(Arrays.asList(r.scope().split(" +")));
      String scope="ouf.semantic.discovery";
      if(!scopes.contains(scope))throw new SecurityException();
      return new Verified(new PrincipalContext(r.subject(),r.tenant(),PrincipalContext.ActorType.HUMAN,r.workload(),r.acr(),
          r.issuer(),r.audience(),scopes,new PrincipalContext.IdentityClaims(roles,r.acr(),Set.of(),null)),
          origin!=null || "ouf.semantic.discovery".equals(capability) && "MCP_ONBOARDING_METADATA_V1".equals(r.termsOrigin()),origin);
    }catch(Exception e){throw new SecurityException("SEM_DISCOVERY_RECEIPT_INVALID");}
  }
  private static boolean text(String s,int max){return s!=null&&!s.isBlank()&&s.length()<=max&&s.chars().noneMatch(Character::isISOControl);}
}

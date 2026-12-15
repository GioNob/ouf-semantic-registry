package it.comune.trieste.ouf.semantic.api;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class SemanticProposalReceiptVerifierTest {
  private final ObjectMapper json=new ObjectMapper();
  private final byte[] key="ab".repeat(32).getBytes(StandardCharsets.US_ASCII);
  private final String path="/api/semantic/v1/proposal-commands/create";
  private final byte[] body=("{\"CapabilityID\":\"ouf.semantic.propose\",\"GatewayBindingRef\":\"capability://ouf.semantic.propose\","+
      "\"Owner\":\"semantic\",\"OperationClass\":\"COMMAND\",\"Identity\":{\"PrincipalID\":\"agent\",\"TenantID\":\"tenant-a\",\"ActorType\":\"AI_AGENT\"},"+
      "\"IdempotencyKey\":\"intent-1\",\"Arguments\":{\"commandKey\":\"intent-1\",\"semanticId\":\"ouf:test:Place\"}}").getBytes(StandardCharsets.UTF_8);
  private SemanticProposalReceiptVerifier verifier(){return new SemanticProposalReceiptVerifier(json,key,"https://auth.test/realms/ouf","gateway","workload",Clock.fixed(Instant.ofEpochSecond(1000),ZoneOffset.UTC));}
  private Map<String,Object> receipt()throws Exception{
    Map<String,Object> r=new LinkedHashMap<>();
    r.put("v",1);r.put("purpose","semantic-proposal-owner");r.put("method","POST");r.put("path",path);
    r.put("bodyHash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)));
    r.put("capability","ouf.semantic.propose");r.put("iat",1000);r.put("exp",1030);
    r.put("issuer","https://auth.test/realms/ouf");r.put("audience","gateway");r.put("workload","workload");
    r.put("subject","agent");r.put("tenant","tenant-a");r.put("actor","AI_AGENT");r.put("acr","1");r.put("roles","ente:staff");
    r.put("scope","mcp.connect ouf.semantic.propose");r.put("idempotencyKey","intent-1");return r;
  }
  private String sign(Map<String,Object> r)throws Exception{
    var enc=Base64.getUrlEncoder().withoutPadding();String payload=enc.encodeToString(json.writeValueAsBytes(r));
    var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,"HmacSHA256"));
    return payload+"."+enc.encodeToString(mac.doFinal(("ouf-semantic-proposal-owner-v1."+payload).getBytes(StandardCharsets.US_ASCII)));
  }
  @Test void validReceiptPreservesVerifiedActorAndRemovesOnlyStableKey()throws Exception{
    var result=verifier().verify(sign(receipt()),path,body);
    assertThat(result.principal().context().actorType().name()).isEqualTo("AI_AGENT");
    assertThat(result.principal().context().tenantId()).isEqualTo("tenant-a");
    assertThat(json.readTree(result.arguments()).has("commandKey")).isFalse();
    assertThat(result.idempotencyKey()).isEqualTo("intent-1");
  }
  @Test void tableAdoptionBindsTheCurrentContextAndRequiresHuman()throws Exception{
    String adoptPath="/api/semantic/v1/proposal-commands/adopt";
    String capability="ouf.semantic.discovery.adopt";
    var envelope=(ObjectNode)json.readTree(body);
    envelope.put("CapabilityID",capability).put("GatewayBindingRef","capability://"+capability);
    ((ObjectNode)envelope.required("Identity")).put("ActorType","HUMAN");
    String commandKey=UUID.randomUUID().toString();
    envelope.put("IdempotencyKey",commandKey);
    var arguments=envelope.putObject("Arguments").put("commandKey",commandKey).put("analysisId","c".repeat(64))
        .put("assessRef",UUID.randomUUID().toString());
    var context=envelope.putObject("TableContext").put("profileDigest","a".repeat(64)).put("catalogHash","b".repeat(64))
        .put("rowClassRef","https://w3id.org/italia/onto/School/Sede");
    byte[] raw=json.writeValueAsBytes(envelope);
    var r=receipt();
    r.put("idempotencyKey",commandKey);
    r.put("path",adoptPath);r.put("capability",capability);r.put("actor","HUMAN");r.put("scope","ouf.semantic.discovery");
    r.put("bodyHash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)));
    String signed=sign(r);
    var verified=verifier().verify(signed,adoptPath,raw);
    assertThat(verified.analysisId()).isEqualTo("c".repeat(64));
    assertThat(verified.tableContext().profileDigest()).isEqualTo("a".repeat(64));
    var delegatedArguments=json.readTree(verified.arguments());
    assertThat(delegatedArguments.size()).isEqualTo(2);
    assertThat(delegatedArguments.required("analysisId").asText()).isEqualTo("c".repeat(64));
    assertThat(delegatedArguments.required("assessRef")).isEqualTo(arguments.required("assessRef"));
    var duplicate=envelope.deepCopy();
    duplicate.set("tableContext",context);
    byte[] ambiguous=json.writeValueAsBytes(duplicate);
    r.put("bodyHash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ambiguous)));
    assertThatThrownBy(()->verifier().verify(sign(r),adoptPath,ambiguous)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    context.put("catalogHash","e".repeat(64));
    assertThatThrownBy(()->verifier().verify(signed,adoptPath,json.writeValueAsBytes(envelope)))
        .hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    arguments.put("candidateId",UUID.randomUUID().toString());
    byte[] mixed=json.writeValueAsBytes(envelope);
    r.put("bodyHash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mixed)));
    assertThatThrownBy(()->verifier().verify(sign(r),adoptPath,mixed)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    r.put("actor","SERVICE");r.put("bodyHash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)));
    assertThatThrownBy(()->verifier().verify(sign(r),adoptPath,raw)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
  }
  @Test void signatureBodyPathAndPurposeAreBound()throws Exception{
    String proof=sign(receipt());
    assertThatThrownBy(()->verifier().verify(proof+"x",path,body)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    assertThatThrownBy(()->verifier().verify(proof,path,new byte[0])).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    assertThatThrownBy(()->verifier().verify(proof,"/api/trusted-human/v1/semantic-approval-challenges/x/publish",body)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    var r=receipt();r.put("purpose","authorization-proposal-owner");String bad=sign(r);
    assertThatThrownBy(()->verifier().verify(bad,path,body)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
  }
  @Test void largeSignedProposalBudgetAppliesOnlyToValueMaps()throws Exception{
    var envelope=(ObjectNode)json.readTree(body);
    var args=(ObjectNode)envelope.required("Arguments");
    var definition=args.putObject("definition");
    var entries=definition.putArray("entries");
    for(int i=0;i<2000;i++)
      entries.addObject().put("code","a".repeat(124)+String.format(Locale.ROOT,"%04d",i)).put("concept","urn:concept:1");
    args.put("artifactType","VALUE_MAP");
    byte[] valueMap=json.writeValueAsBytes(envelope);
    var verified=verifySigned(valueMap);
    assertThat(json.readTree(verified.arguments()).at("/definition/entries").size()).isEqualTo(2000);

    args.put("artifactType","DATATYPE");
    byte[] datatype=json.writeValueAsBytes(envelope);
    assertThatThrownBy(()->verifySigned(datatype)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    args.put("artifactType","VALUE_MAP");
    entries.forEach(entry -> ((ObjectNode)entry).put("concept","urn:concept:"+"c".repeat(500)));
    byte[] allFieldsAtMaximum=json.writeValueAsBytes(envelope);
    assertThat(allFieldsAtMaximum.length).isGreaterThan(1048576);
    assertThatThrownBy(()->verifySigned(allFieldsAtMaximum)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");

  }
  @Test void signedProposalLimitsAreInclusiveAndScopedByArtifactType()throws Exception{
    var envelope=(ObjectNode)json.readTree(body);
    var args=(ObjectNode)envelope.required("Arguments");
    for(var limit:Map.of("CLASS",65536,"DATATYPE",65536,"VALUE_MAP",1048576).entrySet()){
      args.put("artifactType",limit.getKey());
      var labels=args.putObject("labels").put("it","");
      int padding=limit.getValue()-json.writeValueAsBytes(envelope).length;
      labels.put("it","x".repeat(padding));
      byte[] atLimit=json.writeValueAsBytes(envelope);
      assertThat(atLimit).hasSize(limit.getValue());
      assertThat(verifySigned(atLimit).idempotencyKey()).isEqualTo("intent-1");
      labels.put("it","x".repeat(padding+1));
      byte[] oversized=json.writeValueAsBytes(envelope);
      assertThatThrownBy(()->verifySigned(oversized)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    }
    assertThat(SemanticProposalReceiptVerifier.maxBodyBytes("/api/semantic/v1/proposal-commands/review")).isEqualTo(65536);
  }
  private SemanticProposalReceiptVerifier.Verified verifySigned(byte[] raw)throws Exception{
    var r=receipt();
    r.put("bodyHash",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)));
    return verifier().verify(sign(r),path,raw);
  }
  @Test void expiredFutureAndUnboundedLifetimeAreRejected()throws Exception{
    for(var change:List.of(Map.of("exp",1000),Map.of("iat",1001),Map.of("exp",1031))){
      var r=receipt();r.putAll(change);String proof=sign(r);
      assertThatThrownBy(()->verifier().verify(proof,path,body)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    }
  }
  @Test void identityIssuerAudienceScopeAndIntentCannotDrift()throws Exception{
    for(var change:List.of(Map.of("subject","admin"),Map.of("tenant","tenant-b"),Map.of("actor","HUMAN"),
        Map.of("issuer","other"),Map.of("audience","other"),Map.of("workload","other"),Map.of("scope","mcp.connect"),Map.of("idempotencyKey","intent-2"))){
      var r=receipt();r.putAll(change);String proof=sign(r);
      assertThatThrownBy(()->verifier().verify(proof,path,body)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    }
  }
  @Test void unknownFieldsAndDuplicateJsonAreRejected()throws Exception{
    var r=receipt();r.put("approvedBy","admin");String proof=sign(r);
    assertThatThrownBy(()->verifier().verify(proof,path,body)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
    var valid=receipt();String duplicate=new String(json.writeValueAsBytes(valid),StandardCharsets.UTF_8).replace("\"v\":1","\"v\":1,\"v\":1");
    String p=Base64.getUrlEncoder().withoutPadding().encodeToString(duplicate.getBytes(StandardCharsets.UTF_8));
    var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,"HmacSHA256"));
    String signed=p+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(("ouf-semantic-proposal-owner-v1."+p).getBytes(StandardCharsets.US_ASCII)));
    assertThatThrownBy(()->verifier().verify(signed,path,body)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
  }
  @Test void missingKeyNeverAcceptsReceipt()throws Exception{
    String proof=sign(receipt());var missing=new SemanticProposalReceiptVerifier(json,new byte[0],"issuer","audience","workload",Clock.systemUTC());
    assertThatThrownBy(()->missing.verify(proof,path,body)).hasMessage("SEM_PROPOSAL_RECEIPT_INVALID");
  }
}

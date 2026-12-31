package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class DiscoveryReplayTest {
  @Test void residualReplayRoundTripsTheGenerationWithoutFallingBackToLegacy() throws Exception {
    var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    var discovery=mock(DiscoveryService.class);
    var json=new ObjectMapper();
    var jobs=spy(new DiscoveryJobService(db,discovery,List.of(),json));
    var id=UUID.randomUUID();
    var context=ExternalCandidateEvidenceTest.context("colore");
    var key=ExternalCandidateEvidenceTest.fixture().at("/request/idempotencyKey").asText();
    var languages=List.of("it");
    var digest=DiscoveryJobService.hash(json.writeValueAsString(List.of("PROPERTY","colore",languages,context)));
    var row=Map.<String,Object>of("request_id",id,"requested_artifact_type","PROPERTY","intent","colore",
        "languages",json.writeValueAsString(languages),"request_fingerprint",digest,
        "policy",json.writeValueAsString(Map.of("discoveryContext",context,
            "requestFingerprint",Map.of("version",2,"sha256",digest))));
    when(db.sql(contains("select request_id,request_fingerprint")).param("actor","actor")
        .param("key",DiscoveryJobService.hash(key)).query().listOfRows()).thenReturn(List.of(row));
    doReturn(Map.of("requestId",id)).when(jobs).status(id,"actor");
    assertThat(jobs.request("PROPERTY","colore",languages,"actor",key,context)).containsEntry("requestId",id);
    var legacy=new Context(null,List.of(),null,context.meaningTerms(),context.classTerms(),true);
    assertThatThrownBy(()->jobs.request("PROPERTY","colore",languages,"actor",key,legacy))
        .hasMessage("SEM_DISCOVERY_IDEMPOTENCY_CONFLICT");
    verifyNoInteractions(discovery);
  }

  @Test void v32ColumnAndFullSignedIdentitySurviveDrain() throws Exception {
    var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    var discovery=mock(DiscoveryService.class);
    var json=new ObjectMapper();
    var jobs=spy(new DiscoveryJobService(db,discovery,List.of(),json));
    String key=UUID.randomUUID().toString();
    var context=new Context(null,List.of(),null,List.of("punto","di","interesse"),List.of(),true);
    var languages=List.of("it");
    String intent="punto di interesse";
    var policy=new HashMap<String,Object>();
    policy.put("discoveryContext",context);
    policy.put("admittedProviderIds",List.of("first"));
    when(discovery.requestPolicy(context,List.of())).thenReturn(policy);
    when(discovery.v32ProviderId()).thenReturn("OLD");
    var rows=new ArrayList<Map<String,Object>>();
    when(db.sql(contains("select request_id,request_fingerprint")).param("actor","actor")
        .param("key",DiscoveryJobService.hash(key)).query().listOfRows()).thenReturn(rows);
    var insert=mock(JdbcClient.StatementSpec.class,RETURNS_SELF);
    when(db.sql(contains("insert into ouf_sem.discovery_request"))).thenReturn(insert);
    @SuppressWarnings("unchecked")
    JdbcClient.MappedQuerySpec<UUID> result=mock(JdbcClient.MappedQuerySpec.class);
    when(insert.query(UUID.class)).thenReturn(result);
    var inserted=org.mockito.ArgumentCaptor.forClass(UUID.class);
    when(insert.param(eq("id"),inserted.capture())).thenReturn(insert);
    when(result.list()).thenAnswer(call->List.of(inserted.getValue()));
    doAnswer(call->Map.of("requestId",call.getArgument(0,UUID.class))).when(jobs).status(any(UUID.class),eq("actor"));
    var id=jobs.request("CLASS",intent,languages,"actor",key,context).get("requestId");
    assertThat(id).isEqualTo(inserted.getValue());
    String legacy=DiscoveryJobService.hash("[\"CLASS\",\"punto di interesse\",[\"it\"],[\"OLD\"]]");
    verify(insert).param("fingerprint",legacy);
    verify(insert).param("policy",json.writeValueAsString(policy));
    var row=new HashMap<String,Object>();
    row.put("request_id",id);
    row.put("requested_artifact_type","CLASS");
    row.put("intent",intent);
    row.put("languages",json.writeValueAsString(languages));
    row.put("request_fingerprint",legacy);
    row.put("policy",json.writeValueAsString(policy));
    rows.add(row);
    clearInvocations(discovery);
    assertThat(jobs.request("CLASS",intent,languages,"actor",key,context)).containsEntry("requestId",id);
    for(var changed:List.of(Context.EMPTY,new Context(null,List.of(),null,context.meaningTerms(),List.of()),
        new Context(null,List.of(),null,List.of("altro"),List.of(),true))){
      assertThatThrownBy(()->jobs.request("CLASS",intent,languages,"actor",key,changed))
          .hasMessage("SEM_DISCOVERY_IDEMPOTENCY_CONFLICT");
    }
    row.put("request_fingerprint","0".repeat(64));
    assertThatThrownBy(()->jobs.request("CLASS",intent,languages,"actor",key,context))
        .hasMessage("SEM_DISCOVERY_IDEMPOTENCY_CONFLICT");
    row.put("request_fingerprint",legacy);
    policy.put("requestFingerprint",Map.of("version",2,"sha256",legacy));
    row.put("policy",json.writeValueAsString(policy));
    assertThatThrownBy(()->jobs.request("CLASS",intent,languages,"actor",key,context))
        .hasMessage("SEM_DISCOVERY_IDEMPOTENCY_CONFLICT");
    verifyNoInteractions(discovery);
  }

  @Test void v55RequiresBothOriginalDigestsAndTheSameArguments() throws Exception {
    var db=mock(JdbcClient.class,RETURNS_DEEP_STUBS);
    var discovery=mock(DiscoveryService.class);
    var json=new ObjectMapper();
    var jobs=spy(new DiscoveryJobService(db,discovery,List.of(),json));
    var id=UUID.randomUUID();
    String key=UUID.randomUUID().toString();
    var context=new Context("classe",List.of("campione"));
    var languages=List.of("it");
    var ids=List.of("OLD");
    String v2=DiscoveryJobService.hash(json.writeValueAsString(List.of("CLASS","term",languages,context)));
    String legacy=DiscoveryJobService.hash(json.writeValueAsString(List.of("CLASS","term",languages,ids,context)));
    var row=new HashMap<String,Object>();
    row.put("request_id",id);
    row.put("requested_artifact_type","CLASS");
    row.put("intent","term");
    row.put("languages",json.writeValueAsString(languages));
    row.put("request_fingerprint",legacy);
    row.put("policy",json.writeValueAsString(Map.of("legacyProviderIds",ids,"discoveryContext",context,
        "requestFingerprint",Map.of("version",2,"sha256",v2))));
    when(db.sql(contains("select request_id,request_fingerprint")).param("actor","actor")
        .param("key",DiscoveryJobService.hash(key)).query().listOfRows()).thenReturn(List.of(row));
    doReturn(Map.of("requestId",id)).when(jobs).status(id,"actor");
    assertThat(jobs.request("CLASS","term",languages,"actor",key,context)).containsEntry("requestId",id);
    assertThatThrownBy(()->jobs.request("CLASS","other",languages,"actor",key,context))
        .hasMessage("SEM_DISCOVERY_IDEMPOTENCY_CONFLICT");
    row.put("request_fingerprint",v2);
    assertThatThrownBy(()->jobs.request("CLASS","term",languages,"actor",key,context))
        .hasMessage("SEM_DISCOVERY_IDEMPOTENCY_CONFLICT");
    row.put("request_fingerprint",legacy);
    row.put("policy",row.get("policy").toString().replace(v2,legacy));
    assertThatThrownBy(()->jobs.request("CLASS","term",languages,"actor",key,context))
        .hasMessage("SEM_DISCOVERY_IDEMPOTENCY_CONFLICT");
    verifyNoInteractions(discovery);
  }
}

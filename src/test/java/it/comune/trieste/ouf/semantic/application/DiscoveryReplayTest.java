package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class DiscoveryReplayTest {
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

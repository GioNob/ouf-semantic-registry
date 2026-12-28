package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;

class DiscoverySelfcheckTest {
  @Test void contractVectorAndDurableDelays(){
    String digest=DiscoverySelfcheck.identity(7,"a".repeat(64),"b".repeat(64),"CLASS","Indirizzo",
        "https://w3id.org/italia/onto/CLV/Address");
    assertThat(digest).isEqualTo("2fede7334551972710263cc5cb9b3584ec32f16e87a6be445310522edc097e1f");
    assertThat(DiscoveryJobService.hash("selfcheck:v1:"+digest+":1"))
        .isEqualTo("4f8f195a370ff18988fd90323f62d83dfddced3e92b35e67ebf0646e021dc0de");
    int n=1;
    for(int base:new int[]{5,15,60,300,900,900}){
      double delay=DiscoverySelfcheck.delay(n,digest);
      assertThat(delay).isBetween((double)base,Math.min(900,base*1.2));
      assertThat(DiscoverySelfcheck.delay(n++,digest)).isEqualTo(delay);
    }
    assertThat(DiscoverySelfcheck.delay(Long.MAX_VALUE,digest)).isEqualTo(900);
  }

  @Test void absentPartialAndInvalidNeverTouchQueue(){
    var env=new MockEnvironment();
    var mirror=mock(OntopiaMirrorProvider.class);
    when(mirror.enabled()).thenReturn(true);
    var jobs=mock(DiscoveryJobService.class);
    var tx=mock(TransactionTemplate.class);
    String prefix="ouf.semantic.discovery.selfcheck.";
    for(String field:new String[]{"","tenant","kind","intent","iri"}){
      switch(field){
        case "tenant" -> env.setProperty(prefix+field,"tenant-a");
        case "kind" -> env.setProperty(prefix+field,"CLASS");
        case "intent" -> env.setProperty(prefix+field,"Indirizzo");
        case "iri" -> env.setProperty(prefix+field,"https://external.example/data");
      }
      env.setProperty("ouf.semantic.providers.source-policy","MIRROR_ONLY");
      var check=new DiscoverySelfcheck(null,null,jobs,tx,null,null,mirror,env);
      check.poll();
      assertThat(check.result().cause()).isEqualTo(field.isEmpty()?"DISABLED":"CONFIG_INVALID");
    }
    verifyNoInteractions(jobs,tx);
  }
}

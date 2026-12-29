package it.comune.trieste.ouf.semantic.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.DiscoveryJobService;
import it.comune.trieste.ouf.semantic.application.DiscoveryService;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;

class DiscoveryTermsTest {
  @Test void nativeRequestCannotAttestItsOwnOrigin() throws Exception {
    var jobs=mock(DiscoveryJobService.class);
    var actors=mock(TrustedActorResolver.class);
    var http=new MockHttpServletRequest();
    when(actors.actor(http)).thenReturn(new TrustedActorResolver.Actor("actor","SERVICE",Set.of()));
    var api=new DiscoveryApi(mock(DiscoveryService.class),jobs,actors);
    var json=new ObjectMapper();
    var request=json.readValue("""
        {"requestedArtifactType":"CLASS","intent":"term","sampleValues":["Müller"],
         "meaningTerms":["Mu\u0308ller"],"classTerms":["persona"]}
        """,DiscoveryApi.Request.class);
    api.create(request,http);
    var context=ArgumentCaptor.forClass(Context.class);
    verify(jobs).request(eq("CLASS"),eq("term"),eq(List.of()),eq("actor"),isNull(),context.capture());
    assertThat(context.getValue().verifiedTerms()).isFalse();
    assertThat(context.getValue().meaningTerms()).containsExactly("Müller");
    assertThat(context.getValue().sampleValues()).containsExactly("Müller");
    assertThat(json.valueToTree(context.getValue()).has("verifiedTerms")).isFalse();
  }
}

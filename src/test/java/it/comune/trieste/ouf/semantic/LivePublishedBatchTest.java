package it.comune.trieste.ouf.semantic;

import static it.comune.trieste.ouf.semantic.application.PublishedBatchSearch.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.TransactionTimedOutException;

/** Reuse the signed MockMvc fixture without the registry database. */
class LivePublishedBatchTest {
  @Test void signedPinIsPreservedAndCannotFallBackToLatest(@TempDir Path temp) throws Exception {
    var fixture = new SemanticConsultationTest();
    fixture.tmp = temp;
    var http = fixture.new Batch();
    http.setup();
    var root = http.envelope();
    var set = UUID.randomUUID();
    var args = (ObjectNode) root.get("Arguments");
    args.put("publicationSetId", set.toString());
    when(http.service.search(anyList(), anyInt(), any(), eq(set)))
        .thenReturn(new Response(CONTRACT, List.of(new Result("i0", State.NONE, false, List.of()))))
        .thenThrow(new TransactionTimedOutException("timeout"))
        .thenThrow(new org.springframework.dao.DataIntegrityViolationException("permanent"));
    var body = fixture.json.writeValueAsBytes(root);
    http.expect(body, 400, null); // The disabled endpoint retains its old closed schema.
    http.productionBatchContext().withPropertyValues("ouf.semantic.row-model.live-catalog=true").run(ctx -> {
      http.http = org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(ctx).build();
      http.expect(body, 200, null);
      var paused = http.post(body, http.proof(body)).andReturn().getResponse();
      assertThat(paused.getStatus()).isEqualTo(503);
      assertThat(paused.getHeader("Retry-After")).isEqualTo("5");
      http.expect(body, 500, null);
      verify(http.service, times(3)).search(anyList(), eq(1), any(), eq(set));
      args.put("publicationSetId", "not-a-pin");
      http.expect(fixture.json.writeValueAsBytes(root), 400, null);
      verify(http.service, never()).search(anyList(), anyInt(), any());
    });
  }
}

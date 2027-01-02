package it.comune.trieste.ouf.semantic.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.application.RowModelRemote;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class CsvReaderReadinessApiTest {
  @Test void onlyAuthorizedPositiveEpochForTheRequestedCause() {
    var api = mock(RowModelApi.class);
    var remote = mock(RowModelRemote.class);
    var readiness = new CsvReaderReadinessApi(api,remote);
    var request = new MockHttpServletRequest();
    var scope = "sha256:"+"a".repeat(64);
    request.addHeader("OUF-Ready-Scope",scope);
    request.addHeader("OUF-Ready-Cause","CATALOG_UNAVAILABLE");
    assertThat(readiness.assessment(request).getStatusCode().value()).isEqualTo(400);
    verifyNoInteractions(remote);
    var authority = mock(RowModelRemote.Authority.class);
    when(api.probeAuthority(request,false)).thenReturn(authority);
    when(remote.readerEpoch(authority,false)).thenReturn(0L,8L).thenThrow(new SecurityException());
    assertThat(readiness.catalog(request).getStatusCode().value()).isEqualTo(503);
    var ok = readiness.catalog(request);
    assertThat(ok.getStatusCode().value()).isEqualTo(204);
    assertThat(ok.getHeaders().getFirst("OUF-Ready-Scope")).isEqualTo(scope);
    assertThat(ok.getHeaders().getFirst("OUF-Ready-Epoch")).isEqualTo("8");
    assertThat(readiness.catalog(request).getStatusCode().value()).isEqualTo(403);
  }
}

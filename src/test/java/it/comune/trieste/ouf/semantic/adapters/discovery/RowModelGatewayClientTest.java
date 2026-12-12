package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.net.http.HttpResponse;
import java.security.cert.CertificateExpiredException;
import java.security.cert.X509Certificate;
import java.util.Optional;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;

class RowModelGatewayClientTest {
  @Test void catalogAcknowledgementIsFinalOnlyFor200Or204() {
    HttpResponse<byte[]> response = mock(HttpResponse.class);
    when(response.headers()).thenReturn(java.net.http.HttpHeaders.of(java.util.Map.of(), (k,v) -> true));
    for (int status : new int[]{200, 204}) {
      when(response.statusCode()).thenReturn(status);
      RowModelGatewayClient.accept(response, false, false);
      assertThatThrownBy(() -> RowModelGatewayClient.accept(response, true, false))
          .isInstanceOf(RowModelGateway.Rejected.class);
    }
    when(response.statusCode()).thenReturn(202);
    assertThatThrownBy(() -> RowModelGatewayClient.accept(response, false, false))
        .isInstanceOf(RowModelGateway.Rejected.class);
    when(response.statusCode()).thenReturn(429);
    assertThatThrownBy(() -> RowModelGatewayClient.accept(response, false, false))
        .isInstanceOf(RowModelGateway.Unavailable.class);
  }

  @Test void requireTheActualLocalCertificateOfTheCallbackSession() throws Exception {
    HttpResponse<?> response = mock(HttpResponse.class);
    when(response.sslSession()).thenReturn(Optional.empty());
    assertThatThrownBy(() -> RowModelGatewayClient.requireCertificate(response))
        .isInstanceOf(RowModelGateway.Rejected.class);
    var session = mock(SSLSession.class);
    when(response.sslSession()).thenReturn(Optional.of(session));
    assertThatThrownBy(() -> RowModelGatewayClient.requireCertificate(response))
        .isInstanceOf(RowModelGateway.Rejected.class);
    var certificate = mock(X509Certificate.class);
    when(session.getLocalCertificates()).thenReturn(new X509Certificate[]{certificate});
    RowModelGatewayClient.requireCertificate(response);
    verify(certificate).checkValidity();
    doThrow(new CertificateExpiredException()).when(certificate).checkValidity();
    assertThatThrownBy(() -> RowModelGatewayClient.requireCertificate(response))
        .isInstanceOf(RowModelGateway.Rejected.class);
  }
}

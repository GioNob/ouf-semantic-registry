package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import java.security.MessageDigest;
import java.security.cert.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Model the Gateway boundary. Semantic receives an authenticated principal, never a caller PEM. */
public class TlsIdentityTest {
  private static X509Certificate certificate(String name) throws Exception {
    try (var in = TlsIdentityTest.class.getResourceAsStream("/vettori/" + name + ".pem")) {
      return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
    }
  }

  public static X509Certificate verified(String name) throws Exception {
    return verify(certificate(name), certificate("ca"), Date.from(java.time.Instant.parse("2027-01-01T00:00:00Z")));
  }

  private static X509Certificate verify(X509Certificate leaf, X509Certificate ca, Date date) throws Exception {
    var params = new PKIXParameters(Set.of(new TrustAnchor(ca, null)));
    params.setDate(date);
    params.setRevocationEnabled(false); // Offline fixture, no CRL or OCSP.
    var path = CertificateFactory.getInstance("X.509").generateCertPath(List.of(leaf));
    CertPathValidator.getInstance("PKIX").validate(path, params);
    assertThat(leaf.getExtendedKeyUsage()).contains("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2");
    return leaf;
  }

  static String identity(X509Certificate leaf) throws Exception {
    String uri = null;
    var names = leaf.getSubjectAlternativeNames();
    if (names != null) for (var name : names) {
      if (!Integer.valueOf(6).equals(name.get(0)) || !(name.get(1) instanceof String value)
          || !value.startsWith("spiffe://")) continue;
      if (uri != null || !value.matches("spiffe://[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?/ouf/[a-z0-9][a-z0-9-]{0,62}"))
        return null;
      uri = value;
    }
    var bytes = uri == null ? leaf.getEncoded() : uri.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  @Test void commonVectorsAndSavedIdentity() throws Exception {
    try (var in = getClass().getResourceAsStream("/vettori/vettori.json")) {
      var fixture = RowModelJson.JSON.readTree(in);
      assertThat(fixture.path("schema").asText()).isEqualTo("ouf.tls-identity.v1");
      var saved = identity(verified("primo"));
      assertThat(verified("rinnovato").getPublicKey()).isNotEqualTo(verified("primo").getPublicKey());
      for (var entry : fixture.required("vectors").properties()) {
        var actual = identity(verified(entry.getKey()));
        assertThat(actual).as(entry.getKey()).isEqualTo(entry.getValue().textValue());
        assertThat(saved.equals(actual)).isEqualTo(Set.of("primo", "rinnovato").contains(entry.getKey()));
      }
    }
  }

  @Test void rejectBeforeIdentity() throws Exception {
    var leaf = certificate("primo");
    assertThatThrownBy(() -> verify(leaf, certificate("altro-ruolo"), leaf.getNotAfter()))
        .isInstanceOf(CertPathValidatorException.class);
    assertThatThrownBy(() -> verify(leaf, certificate("ca"), new Date(leaf.getNotAfter().getTime()+1000)))
        .isInstanceOf(CertPathValidatorException.class);
  }
}

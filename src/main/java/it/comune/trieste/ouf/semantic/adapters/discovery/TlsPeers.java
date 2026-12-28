package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.ports.RowModelGateway.TlsProof;
import java.net.http.HttpResponse;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import javax.net.ssl.*;

final class TlsPeers {
  // Capture the default JVM anchors alongside the clients. A changed mount is not evidence.
  static X509Certificate[] anchors() {
    try {
      var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      factory.init((KeyStore) null);
      for (var manager : factory.getTrustManagers())
        if (manager instanceof X509TrustManager trust) return trust.getAcceptedIssuers();
    } catch (GeneralSecurityException | RuntimeException unavailable) {
      // Only the optional renewal proof becomes unavailable.
    }
    return new X509Certificate[0];
  }

  static X509Certificate peer(HttpResponse<?> response) throws SSLPeerUnverifiedException {
    return (X509Certificate) response.sslSession().orElseThrow().getPeerCertificates()[0];
  }

  static String fingerprint(X509Certificate certificate) throws GeneralSecurityException {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
  }

  // OUF issues leaves directly. Never infer the signer from the issuer name or chain position alone.
  private static String signer(X509Certificate leaf, X509Certificate[] anchors) throws GeneralSecurityException {
    leaf.checkValidity();
    String result = null;
    for (var ca : anchors) {
      if (ca.getBasicConstraints() < 0 || !ca.getSubjectX500Principal().equals(leaf.getIssuerX500Principal())) continue;
      try {
        leaf.verify(ca.getPublicKey());
      } catch (SignatureException | InvalidKeyException differentKey) { continue; }
      ca.checkValidity();
      String pin = fingerprint(ca);
      if (result != null && !result.equals(pin)) throw new GeneralSecurityException();
      result = pin;
    }
    if (result == null) throw new GeneralSecurityException();
    return result;
  }

  static TlsProof proof(X509Certificate iam, X509Certificate gateway, X509Certificate[] anchors)
      throws GeneralSecurityException {
    String authority = signer(iam, anchors);
    if (!authority.equals(signer(gateway, anchors))) throw new GeneralSecurityException();
    return new TlsProof(fingerprint(iam), fingerprint(gateway), authority);
  }
}

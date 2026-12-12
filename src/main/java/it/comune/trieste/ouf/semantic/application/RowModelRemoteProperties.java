package it.comune.trieste.ouf.semantic.application;

import java.net.URI;
import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("ouf.semantic.row-model.remote")
public record RowModelRemoteProperties(String tenant, String onboardingClient, Path releaseFile,
    Path catalogFile, URI attestUri, URI invalidateUri, URI tokenEndpoint, String clientId, Path clientSecretFile) {
  public RowModelRemoteProperties {
    if (tenant == null || tenant.isBlank() || onboardingClient == null || onboardingClient.isBlank()
        || clientId == null || clientId.isBlank() || clientId.equals(onboardingClient)
        || !absolute(releaseFile) || !absolute(catalogFile) || !absolute(clientSecretFile)
        || !https(attestUri) || !https(invalidateUri) || !https(tokenEndpoint)
        || tokenEndpoint.equals(attestUri) || tokenEndpoint.equals(invalidateUri)
        || attestUri.equals(invalidateUri) || !attestUri.getHost().equalsIgnoreCase(invalidateUri.getHost())
        || attestUri.getPort() != invalidateUri.getPort())
      throw new IllegalArgumentException("ROW_MODEL_REMOTE_CONFIGURATION");
  }

  private static boolean absolute(Path path) { return path != null && path.isAbsolute(); }

  private static boolean https(URI uri) {
    return uri != null && "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
        && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
        && uri.getPath().length() > 1 && uri.normalize().equals(uri);
  }
}

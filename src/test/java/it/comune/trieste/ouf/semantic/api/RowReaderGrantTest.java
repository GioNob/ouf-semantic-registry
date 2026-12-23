package it.comune.trieste.ouf.semantic.api;

import static org.junit.jupiter.api.Assertions.*;

import it.comune.trieste.ouf.authorization.AuthorizationPolicy;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.authorization.ResourceContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RowReaderGrantTest {
  private static final String CAP = RowModelApi.ARTIFACT, REF = "sha256:" + "a".repeat(64);
  private final Instant now = Instant.now();

  private Grant grant(String id, String client, String subject, String effect, String type, Map<String, String> attributes) {
    return new Grant(id, CAP, "town", subject, client, null, now.minusSeconds(1), now.plusSeconds(60),
        new GrantConstraints(effect, null, type, null, attributes, null, null, null, null, null));
  }

  private boolean allowed(String client, Grant... grants) {
    var actor = new PrincipalContext(client, "town", PrincipalContext.ActorType.SERVICE, client, "1", "issuer",
        "audience", Set.of(CAP));
    var bundle = new PolicyBundle("active", 1, now, List.of(new CapabilityDescriptor(CAP, "READ", CAP,
        Set.of(PrincipalContext.ActorType.SERVICE))), List.of(grants));
    return AuthorizationPolicy.evaluate(RowModelApi.readerGrants(bundle, actor, "digest", REF), actor,
        new ResourceContext("semantic.row-model", REF, "town", null, Map.of("module", "SEMANTIC", "digest", REF, "sourceRef", "registry")),
        CAP, "READ", now).allowed();
  }

  @Test void theStablePermissionOfTheServiceCoversEveryNewDocument() {
    var stable = Map.of("module", "SEMANTIC");
    var service = grant("stable", "reader", null, "ALLOW", "semantic.row-model", stable);
    assertTrue(allowed("reader", service));
    assertFalse(allowed("other", service));
    assertFalse(allowed("reader", grant("wide", "reader", null, "ALLOW", "semantic.row-model", Map.of())));
    assertFalse(allowed("reader", grant("type", "reader", null, "ALLOW", null, stable)));
    assertFalse(allowed("reader", service, grant("veto", "reader", null, "DENY", "semantic.row-model", Map.of("digest", REF))));
    assertFalse(allowed("reader", service, grant("source", "reader", null, "DENY", "semantic.row-model", Map.of("sourceRef", "registry"))));
    assertTrue(allowed("reader", service, grant("elsewhere", "reader", null, "DENY", "semantic.row-model", Map.of("sourceRef", "other"))));
    assertTrue(allowed("reader", grant("one", "reader", null, "ALLOW", "semantic.row-model", Map.of("digest", REF))));
    assertFalse(allowed("reader", grant("one", "reader", null, "ALLOW", "semantic.row-model",
        Map.of("digest", "sha256:" + "b".repeat(64)))));
  }
}

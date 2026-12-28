package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.shape;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.util.*;

/** D-182 grants are installation data. Never take a policy from a proposal or infer it from links. */
final class CodelistV2Identities {
  static final CodelistV2Identities NONE = new CodelistV2Identities(Map.of());
  private static final int LIMIT = 1024*1024;
  private final Map<String,ObjectNode> policies;

  private CodelistV2Identities(Map<String,ObjectNode> policies) { this.policies = Map.copyOf(policies); }

  static CodelistV2Identities load(String file) {
    if (file.isEmpty()) return NONE;
    try {
      var path = Path.of(file);
      require(path.isAbsolute() && Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS),"FILE");
      try (var stream = Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
        byte[] bytes = stream.readNBytes(LIMIT+1);
        require(bytes.length<=LIMIT,"SIZE");
        var root = read(bytes);
        require(root.size()==1 && root.path("policies").isArray(),"POLICIES");
        var grants = new HashMap<String,ObjectNode>();
        for (var item : root.get("policies")) {
          require(item.isObject() && item.size()==5,"POLICY");
          var policy = (ObjectNode)item;
          for (var key : List.of("schemeIri","predicate","source","authority","decisionRef")) {
            shape(policy.get(key),"iri");
            var uri = URI.create(policy.get(key).textValue());
            require(uri.isAbsolute() && uri.getRawUserInfo()==null,"IRI");
            if (key.equals("authority"))
              require(("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                  && uri.getHost()!=null && uri.getRawPath().isEmpty() && uri.getRawQuery()==null
                  && uri.getRawFragment()==null && !uri.getRawAuthority().endsWith(":")
                  && uri.getPort()!=0 && uri.getPort()<=65535,"AUTHORITY");
          }
          String scheme = policy.remove("schemeIri").textValue();
          policy.put("algorithm","DIRECT_UNIQUE").put("version",1);
          shape(policy,"identityPolicy");
          require(grants.putIfAbsent(scheme,policy)==null,"DUPLICATE");
        }
        return new CodelistV2Identities(grants);
      }
    } catch (IOException | RuntimeException invalid) {
      throw new IllegalArgumentException("CODELIST_IDENTITY_CONFIGURATION");
    }
  }

  ObjectNode policy(String scheme) {
    var grant = policies.get(scheme);
    return grant==null ? null : grant.deepCopy();
  }

  void check(JsonNode rule) {
    var expected = policies.get(rule.at("/target/schemeIri").asText());
    if (!Objects.equals(expected,rule.get("identityPolicy"))) throw new RowModelRemote.Stale();
  }
}

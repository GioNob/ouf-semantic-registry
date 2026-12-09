package it.comune.trieste.ouf.semantic.api;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import it.comune.trieste.ouf.authorization.LocalAuthorization;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService.AuthorityGeneration;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;

final class TableDiscoveryDelegation {
  private TableDiscoveryDelegation() {}

  static ObjectMapper strict(ObjectMapper json) {
    var mapper = json.copy()
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
            DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
    var text = mapper.coercionConfigFor(LogicalType.Textual);
    for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean))
      text.setCoercion(shape, CoercionAction.Fail);
    return mapper;
  }

  static <T> T read(ObjectMapper mapper, JsonNode node, Class<T> type) {
    if (node == null || !node.isObject()) throw invalid();
    try { return mapper.treeToValue(node, type); }
    catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw invalid(); }
  }

  static void requireCanonicalCandidateIds(JsonNode arguments) {
    var candidate = arguments == null ? null : arguments.get("candidate");
    if (candidate == null || !candidate.isObject()) throw invalid();
    for (String field : List.of("requestId", "candidateId", "termRef")) {
      if (!candidate.has(field)) continue;
      var value = candidate.get(field).textValue();
      if (value == null || !value.matches("[0-9A-Fa-f]{8}(-[0-9A-Fa-f]{4}){3}-[0-9A-Fa-f]{12}")) throw invalid();
    }
  }

  static AuthorityGeneration pinned(HttpServletRequest request) {
    return generation(ServletAuthorization.resolve(request).snapshot());
  }

  static AuthorityGeneration active(HttpServletRequest request) {
    Object runtime = request.getServletContext().getAttribute(ServletAuthorization.RUNTIME);
    if (!(runtime instanceof LocalAuthorization local)) throw new SecurityException("NO_POLICY_BUNDLE");
    return generation(local.currentSnapshot());
  }

  private static AuthorityGeneration generation(LocalAuthorization.PolicySnapshot snapshot) {
    return new AuthorityGeneration(snapshot.bundle().bundleId(), snapshot.bundle().version(), snapshot.sha256());
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("SEM_DISCOVERY_ARGUMENTS_INVALID");
  }
}

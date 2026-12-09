package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/internal/v1/semantic/discovery")
public class TableDiscoveryApi {
  private final SemanticDiscoveryDelegation delegation;
  private final DiscoveryAssessmentService assessments;
  private final ObjectMapper json;

  public TableDiscoveryApi(SemanticDiscoveryDelegation delegation, DiscoveryAssessmentService assessments, ObjectMapper json) {
    this.delegation = delegation;
    this.assessments = assessments;
    this.json = TableDiscoveryDelegation.strict(json).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  }

  @PostMapping("/row-classes")
  public RowClasses rowClasses(HttpServletRequest request) throws IOException {
    var delegated = input(request, ROW_CLASSES, "READ");
    var args = TableDiscoveryDelegation.read(json, delegated.envelope().get("Arguments"), RowClassesRequest.class);
    require(delegated.owner(), ROW_CLASSES, args.analysisId());
    return assessments.rowClasses(args);
  }

  @PostMapping("/assess")
  public Assessment assess(HttpServletRequest request) throws IOException {
    var delegated = input(request, ASSESS, "COMMAND");
    var arguments = delegated.envelope().get("Arguments");
    TableDiscoveryDelegation.requireCanonicalCandidateIds(arguments);
    var args = TableDiscoveryDelegation.read(json, arguments, AssessRequest.class);
    require(delegated.owner(), ASSESS, args.analysisId());
    assessments.requireEnabled();
    var context = TableDiscoveryDelegation.read(json, delegated.envelope().get("TableContext"), AssessContext.class);
    if (args.candidate().requestId() != null)
      require(delegated.owner(), "ouf.semantic.discovery.candidates", args.candidate().requestId().toString());
    return assessments.assess(delegated.owner().principal(), TableDiscoveryDelegation.pinned(request),
        () -> TableDiscoveryDelegation.active(request), args, context);
  }

  private record Delegated(OwnerAuthorization owner, JsonNode envelope) {}

  private Delegated input(HttpServletRequest request, String capability, String operation) throws IOException {
    if (request.getContentLengthLong() > MAX_BODY_BYTES) throw new OversizedBody();
    byte[] raw = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
    if (raw.length > MAX_BODY_BYTES) throw new OversizedBody();
    var principal = delegation.verify(request.getHeader("X-OUF-Semantic-Discovery-Receipt"),
        request.getRequestURI(), capability, raw);
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL, new TrustedPrincipal(principal));
    JsonNode envelope;
    try { envelope = json.readTree(raw); }
    catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw invalid(); }
    if (envelope == null || !envelope.isObject() ||
        !capability.equals(envelope.path("CapabilityID").textValue()) ||
        !("capability://" + capability).equals(envelope.path("GatewayBindingRef").textValue()) ||
        !"semantic".equals(envelope.path("Owner").textValue()) ||
        !operation.equals(envelope.path("OperationClass").textValue())) throw invalid();
    return new Delegated(OwnerAuthorization.bind(request), envelope);
  }

  private static void require(OwnerAuthorization owner, String capability, String resourceId) {
    owner.require(capability, new ResourceContext("semantic.DiscoveryApi", resourceId, owner.principal().tenantId(),
        null, Map.of("module", "SEMANTIC")));
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("SEM_DISCOVERY_ARGUMENTS_INVALID");
  }

  private static final class OversizedBody extends RuntimeException {}

  @ExceptionHandler(OversizedBody.class)
  public ResponseEntity<Map<String,String>> oversized() {
    return ResponseEntity.status(413).body(Map.of("code", "SEM_DISCOVERY_BODY_TOO_LARGE"));
  }

  @ExceptionHandler(SecurityException.class)
  public ResponseEntity<Map<String,String>> denied() {
    return ResponseEntity.status(403).body(Map.of("code", "SEM_DISCOVERY_RECEIPT_OR_POLICY_DENIED"));
  }
}

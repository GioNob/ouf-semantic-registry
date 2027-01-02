package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(TableDiscoveryApi.BASE_PATH)
public class TableDiscoveryApi {
  static final String BASE_PATH = "/api/internal/v1/semantic/discovery";
  static final String ROW_CLASSES_PATH = "/row-classes";
  static final String ASSESS_PATH = "/assess";
  private final SemanticDiscoveryDelegation delegation;
  private final DiscoveryAssessmentService assessments;
  private final ObjectMapper json;

  public TableDiscoveryApi(SemanticDiscoveryDelegation delegation, DiscoveryAssessmentService assessments, ObjectMapper json) {
    this.delegation = delegation;
    this.assessments = assessments;
    this.json = TableDiscoveryDelegation.strict(json).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
  }

  @PostMapping(value = ROW_CLASSES_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
  public RowClasses rowClasses(@RequestAttribute(TableDiscoveryRequestFilter.BODY) byte[] raw, HttpServletRequest request) {
    var delegated = input(raw, request, ROW_CLASSES, "READ");
    var args = TableDiscoveryDelegation.read(json, delegated.envelope().get("Arguments"), RowClassesRequest.class);
    require(request, delegated.owner(), ROW_CLASSES, args.analysisId());
    return assessments.rowClasses(delegated.owner().principal(), args);
  }

  @PostMapping(value = ASSESS_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
  public Assessment assess(@RequestAttribute(TableDiscoveryRequestFilter.BODY) byte[] raw, HttpServletRequest request) {
    var delegated = input(raw, request, ASSESS, "COMMAND");
    var arguments = delegated.envelope().get("Arguments");
    TableDiscoveryDelegation.requireCanonicalCandidateIds(arguments);
    var args = TableDiscoveryDelegation.read(json, arguments, AssessRequest.class);
    require(request, delegated.owner(), ASSESS, args.analysisId());
    assessments.requireEnabled();
    var context = TableDiscoveryDelegation.read(json, delegated.envelope().get("TableContext"), AssessContext.class);
    if (args.candidate().requestId() != null)
      require(request, delegated.owner(), "ouf.semantic.discovery.candidates", args.candidate().requestId().toString());
    return assessments.assess(delegated.owner().principal(), TableDiscoveryDelegation.pinned(request),
        () -> TableDiscoveryDelegation.active(request), args, context);
  }

  private record Delegated(OwnerAuthorization owner, JsonNode envelope) {}

  private Delegated input(byte[] raw, HttpServletRequest request, String capability, String operation) {
    var principal = delegation.verify(request.getHeader("X-OUF-Semantic-Discovery-Receipt"),
        request.getRequestURI(), capability, raw);
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL, new TrustedPrincipal(principal));
    JsonNode envelope;
    try { envelope = json.readTree(raw); }
    catch (java.io.IOException e) { throw invalid(); }
    if (envelope == null || !envelope.isObject() || envelope.has("tableContext") || envelope.has("arguments") ||
        envelope.has("TableContext") != ASSESS.equals(capability) ||
        !capability.equals(envelope.path("CapabilityID").textValue()) ||
        !("capability://" + capability).equals(envelope.path("GatewayBindingRef").textValue()) ||
        !"semantic".equals(envelope.path("Owner").textValue()) ||
        !operation.equals(envelope.path("OperationClass").textValue())) throw invalid();
    return new Delegated(OwnerAuthorization.bind(request), envelope);
  }

  private static void require(HttpServletRequest request, OwnerAuthorization owner, String capability, String resourceId) {
    TrustedActorResolver.requireOn(request, owner, capability, new ResourceContext("semantic.DiscoveryApi", resourceId, owner.principal().tenantId(),
        null, Map.of("module", "SEMANTIC")));
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("SEM_DISCOVERY_ARGUMENTS_INVALID");
  }

  @ExceptionHandler(SecurityException.class)
  public ResponseEntity<Map<String,String>> denied() {
    return ResponseEntity.status(403).body(Map.of("code", "SEM_DISCOVERY_RECEIPT_OR_POLICY_DENIED"));
  }
}

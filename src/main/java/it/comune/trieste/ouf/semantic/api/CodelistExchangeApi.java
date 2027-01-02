package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.api.RowModelApi.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.application.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/internal/v1/semantic/row-model/codelist")
@ConditionalOnProperty(name = {"ouf.semantic.row-model.enabled","ouf.semantic.row-model.remote-enabled",
    "ouf.iam.enabled","ouf.semantic.row-model.v2-enabled","ouf.semantic.row-model.codelist-v1-enabled"}, havingValue = "true")
final class CodelistExchangeApi implements RowModelDatabaseErrors {
  private final RowModelApi api;

  CodelistExchangeApi(RowModelApi api) { this.api = api; }

  @PostMapping(value = "/artifact", consumes = "application/json")
  @SemanticCapability(ARTIFACT)
  public ObjectNode artifact(HttpServletRequest request) throws IOException {
    return api.reader(request, true);
  }

  private static String single(HttpServletRequest request, String name) {
    var values = Collections.list(request.getHeaders(name));
    if (values.size() != 1) throw new IllegalArgumentException();
    return values.getFirst();
  }

  @RequestMapping(method = RequestMethod.HEAD)
  @SemanticCapability(PROBE)
  public ResponseEntity<Void> ready(HttpServletRequest request) throws IOException {
    String scope = single(request, "OUF-Ready-Scope"), cause = single(request, "OUF-Ready-Cause");
    if (!scope.matches("sha256:[0-9a-f]{64}") || !Set.of("SOURCE_UNAVAILABLE", "SOURCE_RATE_LIMITED",
        "SOURCE_OUTCOME_UNKNOWN").contains(cause) || request.getInputStream().read() != -1
        || !"no-cache".equals(single(request,"Cache-Control"))) throw new IllegalArgumentException();
    long epoch = api.ready(request, scope, cause);
    if (epoch <= 0) return ResponseEntity.status("SOURCE_RATE_LIMITED".equals(cause) ? 429 : 503)
        .header("Retry-After","5").build();
    return ResponseEntity.noContent().header("Cache-Control","no-store").header("OUF-Ready-Scope",scope)
        .header("OUF-Ready-Cause",cause).header("OUF-Ready-Profile","ouf.codelist.v1")
        .header("OUF-Ready-Epoch",Long.toString(epoch)).build();
  }

  @ExceptionHandler(RowModelRemote.PolicyUnavailable.class)
  ResponseEntity<Void> policy(HttpServletRequest request, RowModelRemote.PolicyUnavailable failure) {
    return api.policy(request,failure);
  }
  @ExceptionHandler(SecurityException.class)
  ResponseEntity<Void> denied() { return api.denied(); }
  @ExceptionHandler(RowModelRemote.UnsupportedProfile.class)
  ResponseEntity<Map<String,String>> unsupported() { return api.unsupported(); }
  @ExceptionHandler({IllegalArgumentException.class, IOException.class})
  ResponseEntity<Void> invalid(Exception refused) { return api.invalid(refused); }
  @ExceptionHandler(RowModelRemote.TooLarge.class)
  ResponseEntity<Void> tooLarge() { return api.tooLarge(); }
  @ExceptionHandler(RowModelRemote.Stale.class)
  ResponseEntity<Void> stale(RowModelRemote.Stale failure) { return api.stale(failure); }
  @ExceptionHandler(RowModelCatalog.Unavailable.class)
  ResponseEntity<Void> unavailable(RowModelCatalog.Unavailable failure) { return api.unavailable(failure); }
}

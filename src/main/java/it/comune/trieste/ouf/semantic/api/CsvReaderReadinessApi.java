package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.api.RowModelApi.READ;

import it.comune.trieste.ouf.semantic.application.RowModelRemote;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Readiness only. No issuance, mutation or authority to resume is conveyed by a HEAD. */
@RestController
@RequestMapping("/api/internal/v1/semantic/row-model")
@ConditionalOnProperty(name = {"ouf.semantic.row-model.enabled","ouf.semantic.row-model.remote-enabled",
    "ouf.iam.enabled","ouf.semantic.row-model.v2-enabled","ouf.semantic.row-model.csv-reader-proofs-v1"}, havingValue = "true")
final class CsvReaderReadinessApi {
  private final RowModelApi api;
  private final RowModelRemote remote;

  CsvReaderReadinessApi(RowModelApi api, RowModelRemote remote) {
    this.api = api;
    this.remote = remote;
  }

  @RequestMapping(path = "/catalog", method = RequestMethod.HEAD)
  @SemanticCapability(READ)
  public ResponseEntity<Void> catalog(HttpServletRequest request) {
    return probe(request, false);
  }

  @RequestMapping(path = "/assess", method = RequestMethod.HEAD)
  @SemanticCapability(READ)
  public ResponseEntity<Void> assessment(HttpServletRequest request) {
    return probe(request, true);
  }

  private ResponseEntity<Void> probe(HttpServletRequest request, boolean assessment) {
    var scopes = Collections.list(request.getHeaders("OUF-Ready-Scope"));
    var causes = Collections.list(request.getHeaders("OUF-Ready-Cause"));
    if (scopes.size() != 1 || !scopes.getFirst().matches("sha256:[0-9a-f]{64}") || causes.size() != 1
        || !causes.getFirst().matches(assessment ? "SOURCE_UNAVAILABLE" : "CATALOG_UNAVAILABLE|SOURCE_UNAVAILABLE"))
      return ResponseEntity.badRequest().build();
    try {
      long epoch = remote.readerEpoch(api.probeAuthority(request, assessment), assessment);
      if (epoch <= 0) return ResponseEntity.status(503).build();
      return ResponseEntity.noContent().header("Cache-Control","no-store")
          .header("OUF-Ready-Profile","ouf.csv-reader-proofs.v1").header("OUF-Ready-Epoch",Long.toString(epoch))
          .header("OUF-Ready-Scope",scopes.getFirst()).header("OUF-Ready-Cause",causes.getFirst()).build();
    } catch (SecurityException denied) {
      return ResponseEntity.status(403).build();
    } catch (it.comune.trieste.ouf.semantic.application.RowModelCatalog.Temporary delayed) {
      return ResponseEntity.status(503).header("Retry-After",Long.toString(delayed.retrySeconds())).build();
    } catch (RuntimeException unavailable) {
      return ResponseEntity.status(503).build();
    }
  }
}

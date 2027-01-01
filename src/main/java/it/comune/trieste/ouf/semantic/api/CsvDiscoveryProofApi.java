package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.semantic.application.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name={"ouf.semantic.csv-external-discovery-v2-enabled","ouf.semantic.row-model.enabled",
    "ouf.semantic.row-model.remote-enabled","ouf.semantic.row-model.v2-enabled","ouf.iam.enabled"},havingValue="true")
public final class CsvDiscoveryProofApi implements RowModelDatabaseErrors {
  private final RowModelApi rows;
  private final DiscoveryAssessmentService assessments;

  public CsvDiscoveryProofApi(RowModelApi rows,DiscoveryAssessmentService assessments) {
    this.rows=rows;
    this.assessments=assessments;
  }

  @PostMapping(value="/api/internal/v2/semantic/csv-discovery/proof",consumes="application/json",produces="application/json")
  @SemanticCapability(RowModelApi.READ)
  public ResponseEntity<byte[]> proof(HttpServletRequest request) throws IOException {
    var authority=rows.readAuthority(request);
    authority.require(null);
    if(request.getQueryString()!=null)throw new IllegalArgumentException();
    var body=request.getInputStream().readNBytes(CsvDiscoveryProof.LIMIT+1);
    if(body.length>CsvDiscoveryProof.LIMIT)throw new RowModelRemote.TooLarge();
    byte[] result=assessments.csvProof(body,authority);
    RowModelApi.requirePeer(request);
    authority.require(null);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON).body(result);
  }

  @ExceptionHandler({SecurityException.class,GovernanceService.Forbidden.class,RowModelGateway.Rejected.class})
  ResponseEntity<Void> denied(){return ResponseEntity.status(403).build();}
  @ExceptionHandler({IllegalArgumentException.class,IOException.class})
  ResponseEntity<Void> invalid(){return ResponseEntity.badRequest().build();}
  @ExceptionHandler(RowModelRemote.TooLarge.class)
  ResponseEntity<Void> size(){return ResponseEntity.status(413).build();}
  @ExceptionHandler({RowModelRemote.Stale.class,GovernanceService.Conflict.class,ArtifactService.Conflict.class})
  ResponseEntity<?> stale(RuntimeException failure){
    String code="DISCOVERY_RELEASE_CHANGED";
    // The commit fence can also detect loss of authority or expiry after the initial read.
    if(failure instanceof GovernanceService.Conflict conflict){
      if("ASSESS_AUTHORITY_CHANGED".equals(conflict.reason()))return denied();
      if("ASSESS_RECEIPT_EXPIRED".equals(conflict.reason()) || "SEARCH_INCOMPLETE".equals(conflict.reason()))
        code=conflict.reason();
    }
    return ResponseEntity.status(409).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON)
        .body(Map.of("code",code));
  }
  @ExceptionHandler({CsvDiscoveryProof.Wait.class,RowModelRemote.PolicyUnavailable.class,
      RowModelCatalog.Unavailable.class,RowModelGateway.Unavailable.class})
  ResponseEntity<Void> waiting(RuntimeException failure){
    long seconds=switch(failure){
      case CsvDiscoveryProof.Wait wait -> wait.seconds;
      case RowModelCatalog.Temporary unavailable -> unavailable.retrySeconds();
      case RowModelGateway.Unavailable unavailable -> unavailable.retryAfter.toSeconds()
          +(unavailable.retryAfter.getNano()>0?1:0);
      default -> 5;
    };
    return ResponseEntity.status(503).header("Retry-After",Long.toString(Math.max(1,seconds))).build();
  }
}

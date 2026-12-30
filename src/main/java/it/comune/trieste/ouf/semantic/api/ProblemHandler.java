package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.semantic.application.ArtifactService.Conflict;
import it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser.UnsafeRdf;
import it.comune.trieste.ouf.semantic.adapters.discovery.BoundedGatewayClient.ProviderFailure;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelGatewayClient.CredentialFailure;
import java.net.URI;
import java.util.NoSuchElementException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.validation.BindException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
public class ProblemHandler {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProblemHandler.class);

  @ExceptionHandler(it.comune.trieste.ouf.semantic.application.ReferenceDefinitionV1.Invalid.class)
  ResponseEntity<ProblemDetail> reference(it.comune.trieste.ouf.semantic.application.ReferenceDefinitionV1.Invalid e,
      HttpServletRequest request) {
    var result=problem(HttpStatus.valueOf(e.status()),e.getMessage(),request);
    result.getBody().setDetail(e.reason);
    return result;
  }

  @ExceptionHandler(CredentialFailure.class)
  ResponseEntity<ProblemDetail> rowCredentials(CredentialFailure failure, HttpServletRequest request) {
    log.warn("{}", failure.getMessage());
    return problem(HttpStatus.SERVICE_UNAVAILABLE, failure.getMessage(), request);
  }

  @ExceptionHandler(it.comune.trieste.ouf.semantic.application.RowModelCatalog.Updating.class)
  static ResponseEntity<java.util.Map<String,String>> updating() {
    return ResponseEntity.status(503).header("Retry-After","5").body(java.util.Map.of(
        "code","SEM_CATALOG_UPDATING","detail",it.comune.trieste.ouf.semantic.application.RowModelCatalog.Updating.MESSAGE));
  }

  @ExceptionHandler({it.comune.trieste.ouf.semantic.application.RowModelCatalog.Unavailable.class,
      it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable.class})
  ResponseEntity<Void> rowUnavailable(RuntimeException failure) {
    var response = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE);
    if (failure instanceof it.comune.trieste.ouf.semantic.application.RowModelCatalog.Temporary catalog)
      response.header("Retry-After", Long.toString(catalog.retrySeconds()));
    if (failure instanceof it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable paused)
      response.header("Retry-After", Long.toString(
          it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy.retrySeconds(paused.retryAfter)));
    return response.build();
  }
  // These conflicts have no public code. The log names only the kind.
  @ExceptionHandler({it.comune.trieste.ouf.semantic.application.RowModelRemote.Stale.class,
      it.comune.trieste.ouf.semantic.ports.RowModelGateway.Rejected.class})
  static ResponseEntity<Void> rowConflict(RuntimeException failure) {
    log.warn("semantic conflict kind={} correlationId={}", failure.getClass().getSimpleName(),
        org.slf4j.MDC.get("correlationId"));
    return ResponseEntity.status(HttpStatus.CONFLICT).build();
  }
  @ExceptionHandler(it.comune.trieste.ouf.semantic.application.RowModelRemote.TooLarge.class)
  ResponseEntity<Void> rowLimit() { return ResponseEntity.status(413).build(); }
  @ExceptionHandler(SecurityException.class)
  ResponseEntity<Void> denied() { return ResponseEntity.status(HttpStatus.FORBIDDEN).build(); }

  @ExceptionHandler(Conflict.class) ResponseEntity<ProblemDetail> conflict(Conflict e,HttpServletRequest r){logConflict(e.getMessage(),null,r);return problem(HttpStatus.CONFLICT,e.getMessage(),r);}
  @ExceptionHandler(it.comune.trieste.ouf.semantic.application.GovernanceService.Conflict.class) ResponseEntity<ProblemDetail> governanceConflict(
      it.comune.trieste.ouf.semantic.application.GovernanceService.Conflict e,HttpServletRequest r){
    logConflict(e.getMessage(),e.reason(),r);
    var response=problem(HttpStatus.CONFLICT,e.getMessage(),r);
    if(e.reason()!=null)response.getBody().setProperty("reason",e.reason());
    return response;
  }
  @ExceptionHandler(it.comune.trieste.ouf.semantic.application.ReviewBatchProblem.class)
  ResponseEntity<ProblemDetail> reviewBatch(it.comune.trieste.ouf.semantic.application.ReviewBatchProblem e,HttpServletRequest r) {
    var response=problem(e.status(),e.getMessage(),r);
    switch(e.getMessage()) {
      case "SEM_REVIEW_BATCH_CHANGED" -> response.getBody().setDetail(
          "Il gruppo è cambiato. Mancano %d voci attese e ci sono %d voci inattese. Rileggi il gruppo prima di inviarlo."
              .formatted(((java.util.List<?>)e.fields().get("missingItems")).size(),
                  ((java.util.List<?>)e.fields().get("extraItems")).size()));
      case "SEM_REVIEW_BATCH_TOO_LARGE" -> response.getBody().setDetail(
          "Le %s voci non entrano in una sola scheda. Con queste definizioni ne entrano %s."
              .formatted(e.fields().get("itemCount"),e.fields().get("fittingItemCount")));
      case "SEM_REVIEW_BATCH_UNITARY_DECISION_REQUIRED" -> response.getBody().setDetail(
          "Scegli lo stesso esito per tutte le voci del gruppo e invia di nuovo la decisione.");
      case "SEM_REVIEW_BATCH_ENUM_INCOMPLETE" -> { }
      default -> response.getBody().setDetail("The requested review batch operation could not be completed.");
    }
    e.fields().forEach(response.getBody()::setProperty);
    return response;
  }
  @ExceptionHandler(TrustedActorResolver.AuthorityChanged.class)
  ResponseEntity<ProblemDetail> authorityChanged(TrustedActorResolver.AuthorityChanged e, HttpServletRequest r) {
    return ResponseEntity.status(503).header("Retry-After","1").body(problem(HttpStatus.SERVICE_UNAVAILABLE,e.getMessage(),r).getBody());
  }
  @ExceptionHandler(Forbidden.class) ResponseEntity<ProblemDetail> forbidden(Forbidden e,HttpServletRequest r){return problem(HttpStatus.FORBIDDEN,e.getMessage(),r);}
  @ExceptionHandler(UnsafeRdf.class) ResponseEntity<ProblemDetail> unsafeRdf(UnsafeRdf e,HttpServletRequest r){return problem(HttpStatus.UNPROCESSABLE_ENTITY,e.getMessage(),r);}
  @ExceptionHandler(ProviderFailure.class) ResponseEntity<ProblemDetail> provider(ProviderFailure e,HttpServletRequest r) {
    var response=problem(HttpStatus.BAD_GATEWAY,e.getMessage(),r);
    if(e.decision().retryAfter().isZero()) return response;
    return ResponseEntity.status(response.getStatusCode()).header("Retry-After",Long.toString(e.decision().retrySeconds()))
        .body(response.getBody());
  }
  @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<ProblemDetail> bad(IllegalArgumentException e,HttpServletRequest r){return problem(HttpStatus.BAD_REQUEST,e.getMessage(),r);}
  @ExceptionHandler(NoSuchElementException.class) ResponseEntity<ProblemDetail> missing(NoSuchElementException e,HttpServletRequest r){return problem(HttpStatus.NOT_FOUND,e.getMessage(),r);}
  @ExceptionHandler(BindException.class) ResponseEntity<ProblemDetail> invalid(BindException e,HttpServletRequest r){var response=problem(HttpStatus.BAD_REQUEST,"SEM_REQUEST_INVALID",r);response.getBody().setProperty("violations",e.getBindingResult().getFieldErrors().stream().map(x->java.util.Map.of("field",x.getField(),"message",String.valueOf(x.getDefaultMessage()))).toList());return response;}
  // Stable codes and the correlation only: anything that is not a code stays out of the log.
  private static void logConflict(String code,String reason,HttpServletRequest request) {
    log.warn("semantic conflict code={} reason={} correlationId={}",logCode(code),logCode(reason),
        request.getAttribute(RequestObservabilityFilter.CORRELATION_ATTRIBUTE));
  }
  private static String logCode(String code) {
    return code==null?"-":code.matches("[A-Z][A-Z0-9_-]{0,127}")?code:"UNCODED";
  }
  static String explanation(String code) {
    return switch (code) {
      case "SEM_CAPABILITY_REQUIRED:ouf.semantic.reject" ->
          "Per rifiutare o chiedere modifiche serve il permesso ouf.semantic.reject.";
      case "SEM_REVIEW_BATCH_ENUM_INCOMPLETE", "SEMANTIC_VOCABULARY_INVALID" ->
          "Approva insieme elenco, voci e proprietà collegata. L’elenco deve avere almeno una voce.";
      case "CSV_PROFILE_PROJECTION_MISMATCH" ->
          "Il profilo riservato non corrisponde alla pratica verificata o alle sue colonne.";
      case "CSV_READER_PROOF_MISMATCH" ->
          "Il contratto, le colonne o l’impronta della prova del lettore non corrispondono al profilo.";
      case "SEM_ASSESS_TARGET_CONTEXT_MISMATCH", "CSV_READER_BINDING_MISMATCH" ->
          "Controlla la posizione della colonna, il tipo e il lettore dichiarato nella pratica.";
      case "SEM_DISCOVERY_ARGUMENTS_INVALID" ->
          "Controlla il formato del profilo e delle colonne. I conteggi devono essere completi oppure assenti.";
      case "SEM_BATCH_ARGUMENTS_INVALID" ->
          "Controlla il formato della ricerca e dei riepiloghi. Non mescolare colonne con e senza conteggi.";
      case "CSV_VOCABULARY_SUMMARY_INVALID" ->
          "Controlla la versione, la colonna e lo stato del riepilogo riservato del vocabolario.";
      default -> code;
    };
  }

  private ResponseEntity<ProblemDetail> problem(HttpStatus status,String code,HttpServletRequest request){String safe=(code==null||code.isBlank())?"SEM_INTERNAL_ERROR":code;var p=ProblemDetail.forStatusAndDetail(status,explanation(safe));p.setType(URI.create("urn:ouf:error:"+safe.replaceAll("[^A-Za-z0-9._:-]","_")));p.setProperty("code",safe);Object correlation=request.getAttribute(RequestObservabilityFilter.CORRELATION_ATTRIBUTE);if(correlation!=null)p.setProperty("correlationId",correlation);return ResponseEntity.status(status).body(p);}
}

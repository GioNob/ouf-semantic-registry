package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.semantic.application.RowModelFailure;
import java.sql.SQLException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;

interface RowModelDatabaseErrors {
  // Match the database wrapper before MVC falls through to its I/O or security cause.
  @ExceptionHandler({DataAccessException.class, TransactionException.class, SQLException.class})
  default ResponseEntity<Void> databaseFailure(Exception failure) {
    if (RowModelFailure.temporaryDatabase(failure))
      return ResponseEntity.status(503).header("Retry-After", "5").build();
    return ResponseEntity.internalServerError().build();
  }
}

@org.springframework.web.bind.annotation.RestControllerAdvice(
    assignableTypes = {TableDiscoveryApi.class, ProposalCommandApi.class})
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
    name = "ouf.semantic.row-model.live-catalog", havingValue = "true")
@org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
class LiveCatalogDatabaseErrors implements RowModelDatabaseErrors {}

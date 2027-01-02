package it.comune.trieste.ouf.semantic.application;

import java.util.Map;
import org.springframework.http.HttpStatus;

public class ReviewBatchProblem extends RuntimeException {
  private final HttpStatus status;
  private final Map<String,?> fields;

  public ReviewBatchProblem(String suffix, Map<String,?> fields) {
    super("SEM_REVIEW_BATCH_"+suffix);
    this.fields=Map.copyOf(fields);
    this.status=switch(suffix) {
      case "NOT_FOUND" -> HttpStatus.NOT_FOUND;
      case "ITEM_NOT_OWNED" -> HttpStatus.FORBIDDEN;
      case "STALE_CARD" -> HttpStatus.PRECONDITION_FAILED;
      case "TOO_LARGE" -> HttpStatus.UNPROCESSABLE_ENTITY;
      default -> HttpStatus.CONFLICT;
    };
  }
  public HttpStatus status(){return status;}
  public Map<String,?> fields(){return fields;}
}

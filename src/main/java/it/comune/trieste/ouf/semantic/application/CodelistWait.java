package it.comune.trieste.ouf.semantic.application;

import java.time.Duration;

/** The vocabulary cannot be read now. The verification keeps its place and asks again. */
final class CodelistWait extends RowModelCatalog.Temporary {
  private final Duration after;
  CodelistWait(Duration after) { this(after,null); }
  CodelistWait(Duration after, CodelistMemory.TooLarge cause) {
    this.after = after==null ? Duration.ofSeconds(5) : after;
    if (cause!=null) initCause(cause);
  }
  String code() { return getCause()==null ? "SEM_CODELIST_MEMORY_BUSY" : CodelistMemory.TOO_LARGE; }
  @Override public String getMessage() { return code(); }
  @Override public long retrySeconds() { return after.toSeconds(); }
}

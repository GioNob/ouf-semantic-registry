package it.comune.trieste.ouf.semantic.adapters.discovery;

import static org.assertj.core.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.*;

class OntopiaIndexTest {
  @Test void parallelFailuresKeepBothCauses() {
    Assumptions.assumeTrue(Runtime.getRuntime().availableProcessors() > 1);
    var kinds = new EnumMap<OntopiaSnapshot.Kind, List<OntopiaIndex.Entry>>(OntopiaSnapshot.Kind.class);
    kinds.put(OntopiaSnapshot.Kind.CLASS, broken(513, "worker"));
    kinds.put(OntopiaSnapshot.Kind.PROPERTY, broken(512, "caller"));
    var error = catchThrowable(() -> OntopiaIndex.buildCorpora(kinds));
    assertThat(error).hasMessage("caller");
    assertThat(error.getSuppressed()).singleElement().satisfies(other ->
        assertThat(other).hasStackTraceContaining("worker"));
  }

  private static List<OntopiaIndex.Entry> broken(int size, String message) {
    return new AbstractList<>() {
      @Override public int size() { return size; }
      @Override public OntopiaIndex.Entry get(int index) { throw new IllegalStateException(message); }
    };
  }
}

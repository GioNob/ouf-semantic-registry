package it.comune.trieste.ouf.semantic;

import java.io.IOException;
import java.util.TreeMap;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** Versioned SQL shipped with the application, independent of the installed history. */
public final class MigrationInventory {
  private MigrationInventory() {}

  public static java.util.NavigableMap<Integer, String> scripts() throws IOException {
    var scripts = new TreeMap<Integer, String>();
    for (var resource : new PathMatchingResourcePatternResolver().getResources("classpath*:db/migration/V*__*.sql")) {
      String name = resource.getFilename();
      int version = Integer.parseInt(name.substring(1, name.indexOf("__")));
      if (scripts.putIfAbsent(version, name) != null) throw new IllegalStateException("Duplicate migration " + version);
    }
    if (!scripts.keySet().equals(java.util.stream.IntStream.concat(java.util.stream.IntStream.rangeClosed(1, 48),
        java.util.stream.IntStream.of(50))
        .boxed().collect(java.util.stream.Collectors.toSet())))
      throw new IllegalStateException("Incomplete SQL migration inventory");
    return scripts;
  }
}

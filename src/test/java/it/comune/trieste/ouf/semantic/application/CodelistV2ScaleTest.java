package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.lang.management.ManagementFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static org.junit.jupiter.api.Assertions.*;

class CodelistV2ScaleTest {
  @EnabledIfSystemProperty(named="codelist.scale",matches="true")
  @Test void boundedSearch() throws Exception {
    var fixture = new CodelistV2SelectionTest();
    for (int n=0;n<35700;n++) {
      var c = fixture.concept(n);
      c.withArray("labels").addObject().put("kind","PREF").put("language","it").put("value","Title "+n);
      c.withArray("identifiers").addObject().put("value","ID"+n)
          .putObject("identifierType").put("predicate","urn:test:kind").put("value","id");
    }
    for (int n=0;n<100000;n++) fixture.observe(switch (n%3) {
      case 0 -> "K"+(n/3);
      case 1 -> "ID"+(n/3);
      default -> "title "+(n/3);
    },n%4+1);
    CodelistV2SelectionTest.seal(fixture.base);
    var pools = ManagementFactory.getMemoryPoolMXBeans().stream()
        .filter(p -> p.getType() == java.lang.management.MemoryType.HEAP).toList();
    pools.forEach(java.lang.management.MemoryPoolMXBean::resetPeakUsage);
    long start = System.nanoTime();
    var result = fixture.verify(fixture.base);
    long millis = (System.nanoTime()-start)/1000000;
    long peak = pools.stream().mapToLong(p -> p.getPeakUsage().getUsed()).sum();
    System.out.printf("VERIFY ms=%d heapPoolPeaksMiB=%d maxHeapMiB=%d%n", millis,peak>>20,Runtime.getRuntime().maxMemory()>>20);
    assertTrue(millis < 120000);
    assertTrue(Runtime.getRuntime().maxMemory() <= (1L<<30));
    assertEquals(100000,result.at("/receipt/distinct/matched").asInt());
    assertEquals(250000,result.at("/receipt/rows/matched").asInt());
    assertEquals(3,result.at("/published/rule/routes").size());
  }
}

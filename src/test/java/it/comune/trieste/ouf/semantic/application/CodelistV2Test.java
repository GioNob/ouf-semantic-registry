package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class CodelistV2Test {
  static final Path ROOT = Path.of("contracts/ouf.codelist.v2");
  static ObjectNode fixture(String name) throws Exception {
    var base = read(Files.readAllBytes(ROOT.resolve("index.json")));
    return base.setAll(read(Files.readAllBytes(ROOT.resolve("vectors/" + name + ".json"))));
  }

  @Test void ownerVectorsAndRejections() throws Exception {
    assertEquals("sha256:c83e330ccb2f89b12566633754bda763a2e15a928afdfd12e6d187e8eb827dbb",
        CodelistExchangeTest.sha(ROOT.resolve("manifest.json")));
    try (var schema = getClass().getResourceAsStream("/ouf.codelist.v2.schema.json")) {
      assertTrue(Arrays.equals(Files.readAllBytes(ROOT.resolve("ouf.codelist.v2.schema.json")),schema.readAllBytes()));
    }
    int cases = 0, failures = 0;
    try (var files = Files.list(ROOT.resolve("vectors"))) {
      for (var path : files.sorted().toList()) {
        var base = fixture(path.getFileName().toString().replace(".json", ""));
        var resolver = CodelistV2Resolver.checked(base);
        for (var c : base.path("cases")) {
          assertTrue(c.get("expected").equals(resolver.resolve(c.get("input"))), "case " + ++cases);
        }
        for (var reject : base.path("reject")) {
          var copy = base.deepCopy();
          var ptr = com.fasterxml.jackson.core.JsonPointer.compile(reject.get("path").asText());
          var parent = copy.at(ptr.head());
          if (parent instanceof ArrayNode a) a.set(ptr.last().getMatchingIndex(), reject.get("set"));
          else ((ObjectNode) parent).set(ptr.last().getMatchingProperty(), reject.get("set"));
          var ex = assertThrows(IllegalArgumentException.class, () -> CodelistV2Resolver.checked(copy));
          assertEquals(reject.get("error").asText(), ex.getMessage());
          failures++;
        }
      }
    }
    assertEquals(49, cases);
    assertEquals(14, failures);
  }

  @Test void blankLabelAfterNormalizationIsMissing() throws Exception {
    var resolver = CodelistV2Resolver.checked(fixture("04-label"));
    var input = fixture("04-label").at("/cases/0/input");
    ((ObjectNode)input.get(0)).put("original"," \u2003 ");
    assertEquals("FIELD_MISSING",resolver.resolve(input).path("reason").asText());
  }

  @Test void authorityIsLexical() {
    var policy = JSON.createObjectNode().put("source","urn:s").put("predicate","urn:p");
    var concept = JSON.createObjectNode().put("iri","urn:c");
    for (String key : List.of("types","branches","levels","notations","identifiers","labels","intervals")) concept.putArray(key);
    concept.putArray("identities").add(policy.deepCopy().put("iri","https://EXAMPLE.org/id"));
    assertTrue(CodelistV2Resolver.identity(CodelistV2Entries.of(List.of(concept)).getFirst(),policy.put("authority","https://EXAMPLE.org"))!=null);
    assertTrue(CodelistV2Resolver.identity(CodelistV2Entries.of(List.of(concept)).getFirst(),policy.put("authority","https://example.org"))==null);
  }

  @Test void negotiation() throws Exception {
    int count = 0;
    for (var c : JSON.readTree(Files.readAllBytes(ROOT.resolve("negotiation.json")))) {
      var m = c.get("message");
      String result = "ACCEPT";
      try {
        CodelistV2Contract.negotiate(m, m.get("stage").asText(), c.get("pinned").asText(), c.get("supportsV2").asBoolean());
      } catch (IllegalArgumentException e) { result = e.getMessage(); }
      assertEquals(c.get("expected").asText(), result);
      count++;
    }
    assertEquals(25, count);
  }
}

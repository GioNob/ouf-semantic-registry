package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import static it.comune.trieste.ouf.semantic.application.CodelistVerificationTest.*;
import java.security.MessageDigest;

class CodelistIndexTest {
  @Test void frozenManifestAndPackagedResources() throws Exception {
    var manifest = read(Files.readAllBytes(CONTRACT.resolve("manifest.json")));
    for (var entry : manifest.path("files").properties()) {
      byte[] bytes = Files.readAllBytes(CONTRACT.resolve(entry.getKey()));
      assertEquals(entry.getValue().asText(), "sha256:" + HexFormat.of().formatHex(
          MessageDigest.getInstance("SHA-256").digest(bytes)), entry.getKey());
      try (var resource = getClass().getResourceAsStream("/" + CODELIST + "/" + entry.getKey())) {
        if (resource != null) assertArrayEquals(bytes, resource.readAllBytes());
      }
    }
  }

  @Test void V20V38ExternalIndexAndPinnedDefinition() throws Exception {
    var v = vector(1);
    var index = (ObjectNode) v.get("index");
    var items = (com.fasterxml.jackson.databind.node.ArrayNode) index.get("concepts");
    for (int i = 0; i < 6000; i++) {
      ObjectNode concept = items.get(0).deepCopy();
      concept.put("iri", concept.get("iri").asText() + "-" + i);
      concept.putArray("notations").add("synthetic-" + i);
      items.add(concept);
    }
    index.put("conceptCount", items.size());
    assertTrue(canonical(index).length() > 1048576);
    var publication = CodelistIndexPublication.create(v.get("proposal"), v.get("evidence"), index,
        index.get("schemeIri").asText());
    assertTrue(canonical(publication.descriptor()).length() < 2048);
    assertEquals(hash(index), publication.descriptor().at("/definition/indexHash").asText());
    assertEquals(hash(publication.descriptor().get("definition")).substring(7),
        publication.descriptor().get("definitionSha256").asText());
    assertFalse(publication.descriptor().get("definition").has("entries"));
    index.put("complete", false);
    assertThrows(IllegalArgumentException.class, () -> new CodelistResolver(publication.rule(), index, null));
  }

  @Test void V17V37NoImplicitNegotiationOrSelection() throws Exception {
    assertFalse(new RowModelNegotiation(true, List.of()).codelistV1Enabled());
    var v = vector(1);
    var proposal = v.get("proposal");
    var entry = new RowModelNegotiation.Vocabulary("hash","generation", proposal.path("propertyIri").asText(),
        proposal.path("rangeIri").asText(), proposal.path("schemeIri").asText(), "1", UUID.randomUUID(),
        null,null,null,null,null,null);
    var config = new RowModelNegotiation(true, List.of(), false, true, List.of(entry,entry));
    var view = new RowModelCatalog.View(new RowModelCatalog.Catalog("1", UUID.randomUUID(),"hash"),"generation");
    var release = new RowModelCatalog.Release(null, view, null, null);
    var result = CodelistVerification.evaluate(v, release, config, null, () -> {});
    assertEquals("AMBIGUOUS_SCHEME", result.at("/summary/status").asText());
    assertFalse(result.has("candidate"));
  }
}

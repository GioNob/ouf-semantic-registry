package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import java.util.function.Consumer;

/** Detached v2 document. No mirror, rule or lookup service is needed to read it. */
public record CodelistV2Index(ObjectNode manifest, List<ObjectNode> pages) {
  private static final int SIZE = 256;
  record Pins(String indexRef, String revisionId, String generation, String publicationSetId,
              String schemeIri, String edition, String extractionProfileHash) {
    static Pins from(JsonNode m) {
      return new Pins(m.path("indexRef").textValue(),m.path("revisionId").textValue(),
          m.path("generation").textValue(),m.path("publicationSetId").textValue(),
          m.path("schemeIri").textValue(),m.path("edition").textValue(),m.path("extractionProfileHash").textValue());
    }
  }


  static CodelistV2Index build(Pins pins, Iterable<JsonNode> rows) {
    return build(pins,rows,false);
  }

  static CodelistV2Index build(Pins pins, Iterable<JsonNode> rows, boolean third) {
    var pages = new ArrayList<ObjectNode>();
    var iter = rows.iterator();
    while (iter.hasNext()) {
      var page = header(pins,pages.size(),third);
      var items = page.putArray("concepts");
      while (items.size()<SIZE && iter.hasNext()) items.add(iter.next());
      if (pages.size() >= 65536) throw new RowModelRemote.TooLarge();
      CodelistV2Exchange.bounded(page);
      pages.add(page);
    }
    return new CodelistV2Index(seal(pins,pages,third,concept -> {}),List.copyOf(pages));
  }

  void verify(Pins pins) {
    require(manifest.equals(seal(pins,pages,CodelistV2Contract.thirdManifest(manifest),concept -> {})), "INDEX_MANIFEST");
  }

  /** Gets one page at a time and hands over its concepts once their shape is known. They count only if this call ends. */
  static void verify(ObjectNode manifest, Iterable<ObjectNode> pages, Consumer<JsonNode> concepts) {
    require(manifest.equals(seal(Pins.from(manifest),pages,CodelistV2Contract.thirdManifest(manifest),concepts)),"INDEX_MANIFEST");
  }

  private static ObjectNode header(Pins pins, int number, boolean third) {
    return JSON.createObjectNode().put("contract",third ? "ouf.codelist.page.v3" : "ouf.codelist.page.v2").put("indexRef",pins.indexRef())
        .put("revisionId",pins.revisionId()).put("generation",pins.generation()).put("number",number);
  }

  private static ObjectNode seal(Pins pins, Iterable<ObjectNode> pages, boolean third, Consumer<JsonNode> concepts) {
    var schema = CodelistV2Contract.schemaFor(third);
    var m = JSON.<ObjectNode>valueToTree(pins).put("contract",third ? CodelistV2Contract.MANIFEST3 : "ouf.codelist.manifest.v2").put("pageSize",SIZE);
    var refs = m.putArray("pages");
    var snapshot = JSON.createObjectNode().put("schemeIri",pins.schemeIri()).put("edition",pins.edition())
        .put("revisionId",pins.revisionId());
    // The canonical first key is concepts. Feed its array a page at a time instead of
    // building a second, generation-sized Java object graph and a contiguous JSON string.
    java.security.MessageDigest digest;
    try { digest = java.security.MessageDigest.getInstance("SHA-256"); }
    catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    digest.update("{\"concepts\":[".getBytes(UTF_8));
    int count = 0;
    var anomalies = new Anomalies();
    String previous = "";
    int i = 0;
    boolean full = true;
    for (var page : pages) {
      var items = page.path("concepts");
      // Only the last page can be shorter.
      require(full && items.size()<=SIZE
          && page.equals(header(pins,i,third).set("concepts",items))
          && violation(schema,page,schema.at("/$defs/page"),"$")==null, "INDEX_PAGE");
      for (var item : items) {
        String iri = item.get("iri").textValue();
        require(previous.compareTo(iri)<0, "INDEX_ORDER");
        previous = iri;
        anomalies.add(item.get("intervals"));
        count++;
        concepts.accept(item);
      }
      full = items.size()==SIZE;
      var bytes = canonical(items).getBytes(UTF_8);
      if (i>0) digest.update((byte)',');
      digest.update(bytes,1,bytes.length-2);
      refs.addObject().put("number",i).put("conceptCount",items.size()).put("pageHash",hash(page));
      i++;
    }
    digest.update(("],"+canonical(snapshot).substring(1)).getBytes(UTF_8));
    m.put("conceptCount",count).put("snapshotHash","sha256:"+HexFormat.of().formatHex(digest.digest()));
    m.putObject("anomalies").put("emptyIntervals",anomalies.empty).put("invalidIntervals",anomalies.invalid)
        .put("multiplePositive",anomalies.multiple);
    m.put("indexHash",hash(m));
    require(violation(schema,m,schema.at("/$defs/manifest"),"$")==null,"INDEX_MANIFEST");
    CodelistV2Exchange.bounded(m);
    return m;
  }

  private static final class Anomalies {
    int empty, invalid, multiple;
    private static LocalDate date(JsonNode n) {
      if (n.isNull()) return null;
      String text = n.textValue();
      if (text.length()!=10) throw new DateTimeException("INVALID_DATE");
      return LocalDate.parse(text);
    }
    void add(JsonNode periods) {
      int positive = 0;
      for (var p : periods) {
        try {
          var start = date(p.get("from"));
          var end = date(p.get("until"));
          if (start==null || end==null || start.isBefore(end)) positive++;
          else if (start.equals(end)) empty++;
          else invalid++;
        } catch (DateTimeException badDate) { invalid++; }
      }
      if (positive>1) multiple++;
    }
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Owns the sealed tree. Never hand a shared Jackson container to a reader or a published rule. */
final class CodelistV2Projection {
  private final ObjectNode document;
  private final List<Entry> values;

  private CodelistV2Projection(ObjectNode document, List<Entry> values) {
    this.document = document;
    this.values = List.copyOf(values);
  }

  static CodelistV2Projection checked(ObjectNode input) {
    var copy = JSON.createObjectNode();
    copy.set("manifest",input.path("manifest").deepCopy());
    copy.set("pages",input.path("pages").deepCopy());
    return new CodelistV2Projection(copy,entries(copy));
  }

  // The store has already verified the full seal, including the streamed snapshot.
  static CodelistV2Projection verified(CodelistV2Index index) {
    var doc = JSON.createObjectNode();
    doc.set("manifest",index.manifest());
    var pages = doc.putArray("pages");
    var stats = new Anomalies();
    var entries = new ArrayList<Entry>();
    for (var page : index.pages()) {
      pages.add(page);
      for (var c : page.get("concepts")) entries.add(new Entry(c,stats.period(c.get("intervals"))));
    }
    return new CodelistV2Projection(doc,entries);
  }

  ObjectNode copy() { return document.deepCopy(); }
  ObjectNode manifest() { return document.get("manifest").deepCopy(); }
  ObjectNode page(int ordinal) {
    require(ordinal>=0 && ordinal<document.get("pages").size(),"INDEX_REQUEST");
    return document.get("pages").get(ordinal).deepCopy();
  }
  void compare(CodelistV2Verification search) { search.compare(manifest(),values); }
}

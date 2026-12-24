package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** One sealed vocabulary of a release. Never hand a shared Jackson container to a reader or a published rule. */
interface CodelistV2Projection {
  ObjectNode manifest();
  ObjectNode page(int ordinal);
  /** Lends the concepts to one search. A stored vocabulary is in memory only during this call. */
  void compare(CodelistV2Verification search);

  /** A document that its owner already keeps in memory. */
  record Document(ObjectNode content, List<Entry> values) implements CodelistV2Projection {
    @Override public ObjectNode manifest() { return content.get("manifest").deepCopy(); }
    @Override public ObjectNode page(int ordinal) {
      require(ordinal>=0 && ordinal<content.get("pages").size(),"INDEX_REQUEST");
      return content.get("pages").get(ordinal).deepCopy();
    }
    @Override public void compare(CodelistV2Verification search) {
      search.compare(search.prepare(manifest(),values,bytes -> {}));
    }
  }

  static CodelistV2Projection checked(ObjectNode input) {
    var copy = JSON.createObjectNode();
    copy.set("manifest",input.path("manifest").deepCopy());
    copy.set("pages",input.path("pages").deepCopy());
    return new Document(copy,entries(copy));
  }

  // The whole seal has already been verified, including the streamed snapshot.
  static CodelistV2Projection verified(CodelistV2Index index) {
    var doc = JSON.createObjectNode();
    doc.set("manifest",index.manifest());
    var entries = new CodelistV2Entries();
    var pages = doc.putArray("pages");
    for (var page : index.pages()) {
      pages.add(page);
      page.get("concepts").forEach(entries::add);
    }
    return new Document(doc,entries.values);
  }
}

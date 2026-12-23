package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

/** Read-only release port. Return every compatible sealed {manifest,pages} for the property and range.
 * An unavailable or incomplete projection must fail the call, never return a partial list. */
@FunctionalInterface
public interface CodelistV2Indexes {
  List<ObjectNode> compatible(String tenant, RowModelCatalog.View release, String propertyIri, String rangeIri);
}

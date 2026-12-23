package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;

/** Read-only release port. Return every compatible sealed {manifest,pages} for the property and range.
 * An incomplete build must fail the call, never return a partial list. */
@FunctionalInterface
public interface CodelistV2Indexes {
  List<ObjectNode> compatible(String tenant, RowModelCatalog.View release, String propertyIri, String rangeIri);

  /** The sealed vocabulary of this release as a term, or null when the release does not serve it. */
  default SemanticReadService.ReleaseTerm vocabulary(RowModelCatalog.View release, String scheme) { return null; }

  record Selection(List<CodelistV2Projection> ready, Map<String,Long> degraded) {}

  default Selection select(String tenant, RowModelCatalog.View release, String property, String range, boolean third) {
    return select(tenant,release,property,range);
  }

  default Selection select(String tenant, RowModelCatalog.View release, String property, String range) {
    return new Selection(compatible(tenant,release,property,range).stream()
        .map(CodelistV2Projection::checked).toList(),Map.of());
  }
}

package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.JsonNode;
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

  /** In-memory documents are available only in the release that produced them. */
  default CodelistV2Projection pinned(String tenant, RowModelCatalog.View view, JsonNode rule, boolean third) {
    if (!view.catalog().publicationSetId().toString().equals(rule.get("publicationSetId").asText()))
      throw new RowModelRemote.Stale();
    var target = rule.get("target");
    var choices = select(tenant,view,target.get("propertyIri").asText(),target.get("rangeIri").asText(),third);
    for (var index : choices.ready())
      if (rule.get("indexRef").equals(index.manifest().get("indexRef"))) return index;
    throw new RowModelRemote.Stale();
  }

  record Selection(List<CodelistV2Projection> ready, Map<String,Long> degraded) {}

  default Selection select(String tenant, RowModelCatalog.View release, String property, String range, boolean third) {
    return select(tenant,release,property,range);
  }

  default Selection select(String tenant, RowModelCatalog.View release, String property, String range) {
    return new Selection(compatible(tenant,release,property,range).stream()
        .map(CodelistV2Projection::checked).toList(),Map.of());
  }
}

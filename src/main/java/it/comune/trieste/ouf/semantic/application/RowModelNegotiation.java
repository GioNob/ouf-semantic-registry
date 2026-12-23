package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Validate the negotiated reader tuple and unit. Only legacy collections use installed sources. */
@ConfigurationProperties("ouf.semantic.row-model")
public record RowModelNegotiation(boolean v2Enabled, List<Source> sources, boolean csvLocalKeyEnabled,
    boolean codelistV1Enabled, List<Vocabulary> vocabularies, boolean csvReaderProofsV1,
    boolean codelistV3Enabled) {
  public RowModelNegotiation(boolean v2, List<Source> sources, boolean local, boolean codes,
      List<Vocabulary> vocabularies, boolean readers) {
    this(v2,sources,local,codes,vocabularies,readers,false);
  }
  public RowModelNegotiation(boolean v2, List<Source> sources, boolean local, boolean codes, List<Vocabulary> vocabularies) {
    this(v2, sources, local, codes, vocabularies, false);
  }

  List<Vocabulary> applicable(RowModelCatalog.View view, String property) {
    if (vocabularies == null) return List.of();
    return vocabularies.stream().filter(v -> view.catalog().hash().equals(v.catalogHash())
        && view.generation().equals(v.generation()) && property.equals(v.propertyIri())).toList();
  }

  public boolean supportsReaderProofs() { return v2Enabled; }

  public record Vocabulary(String catalogHash, String generation, String propertyIri, String rangeIri,
      String schemeIri, String edition, UUID revisionId, String branchIri, String localMapRef,
      LocalMap localMap, String levelPredicate, String fromPredicate, String untilPredicate) {}
  public record LocalMap(String authority, String schemeIri, String edition, UUID revisionId, List<Entry> entries) {}
  public record Entry(String code, String concept) {}

  public RowModelNegotiation(boolean v2Enabled, List<Source> sources, boolean csvLocalKeyEnabled) {
    this(v2Enabled, sources, csvLocalKeyEnabled, false, List.of());
  }
  @org.springframework.boot.context.properties.bind.ConstructorBinding
  public RowModelNegotiation {}

  public RowModelNegotiation(boolean v2Enabled, List<Source> sources) {
    this(v2Enabled, sources, false);
  }

  public record Source(String sourceId, UUID profileId, int profileVersion, String unitRef,
                       String schemaHash, String profileHash, List<String> contracts,
                       List<Classification> classifications, List<SharedList> sharedLists, List<GeographicPoint> points) {}
  public record SharedList(String field, String scope, String evidenceHash) {}
  public record GeographicPoint(String field, String propertyIri, String rangeIri, String evidenceHash) {}
  public record Classification(String catalogHash, String generation, String field, String propertyIri,
      String rangeIri, String valueMapRef, String branch, String level, String edition, String period,
      String descriptionField, String evidenceRef, List<String> sentinels, PairRelation relation) {}
  public record PairRelation(String pairsHash, String evidenceHash, List<Pair> values) {}
  public record Pair(String code, String description) {}

  boolean collection(String id, String hash) {
    return sources != null && sources.stream().anyMatch(s -> "collection:0".equals(s.unitRef())
        && id.equals(s.sourceId()) && hash.equals(s.profileHash()));
  }

  Source source(String sourceId, String profileHash) {
    if (!v2Enabled || sources == null || sourceId == null || sourceId.isBlank()
        || profileHash == null || !profileHash.matches("sha256:[0-9a-f]{64}")) throw new SecurityException();
    var matches = sources.stream().filter(s -> sourceId.equals(s.sourceId())
        && profileHash.equals(s.profileHash())).toList();
    if (matches.size() != 1) throw new SecurityException();
    var source = matches.getFirst();
    // The signed native unit must resolve to one rule, even when two
    // different source ids or profile digests were accidentally distributed.
    if (sources.stream().filter(s -> Objects.equals(s.profileId(), source.profileId())
        && s.profileVersion() == source.profileVersion() && Objects.equals(s.unitRef(), source.unitRef())
        && Objects.equals(s.schemaHash(), source.schemaHash())).count() != 1) throw new SecurityException();
    if (!List.of(V2, "ouf.mapping-bundle.v1", "ouf.lot-outcome.v1").equals(source.contracts())
        || source.profileId() == null || source.profileVersion() < 1
        || source.schemaHash() == null || !source.schemaHash().matches("sha256:[0-9a-f]{64}")
        || !("collection:0".equals(source.unitRef()) || "table:0".equals(source.unitRef())))
      throw new SecurityException();
    return source;
  }

  Source check(JsonNode basis) {
    var source = source(basis.at("/source/sourceId").textValue(), hash(basis.path("source")));
    var ref = basis.at("/source/unitProfileRef");
    if (!source.profileId().toString().equals(ref.path("profileId").textValue())
        || source.profileVersion() != ref.path("profileVersion").asLong()
        || !source.unitRef().equals(ref.path("unitRef").textValue())
        || !source.schemaHash().equals(ref.path("schemaHash").textValue()))
      throw new SecurityException();
    return source;
  }
}

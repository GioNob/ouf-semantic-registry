package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Installation authority. The request cannot supply branch, level, temporal validity or reader support. */
@ConfigurationProperties("ouf.semantic.row-model")
public record RowModelNegotiation(boolean v2Enabled, List<Source> sources) {
  public record Source(String sourceId, UUID profileId, int profileVersion, List<String> contracts,
                       List<Classification> classifications, List<SharedList> sharedLists, List<GeographicPoint> points) {}
  public record SharedList(String field, String scope, String evidenceHash) {}
  public record GeographicPoint(String field, String propertyIri, String rangeIri, String evidenceHash) {}
  public record Classification(String catalogHash, String generation, String field, String propertyIri,
      String rangeIri, String valueMapRef, String branch, String level, String edition, String period,
      String descriptionField, String evidenceRef, List<String> sentinels) {}

  Source source(String sourceId) {
    if (!v2Enabled || sources == null) throw new SecurityException();
    var matches = sources.stream().filter(s -> sourceId.equals(s.sourceId())).toList();
    if (matches.size() != 1) throw new SecurityException();
    var source = matches.getFirst();
    if (!List.of(V2, "ouf.mapping-bundle.v1", "ouf.lot-outcome.v1").equals(source.contracts())
        || source.profileId() == null || source.profileVersion() < 1) throw new SecurityException();
    return source;
  }

  void check(JsonNode basis) {
    var source = source(basis.at("/source/sourceId").asText());
    var ref = basis.at("/source/unitProfileRef");
    if (!source.profileId().toString().equals(ref.path("profileId").textValue())
        || source.profileVersion() != ref.path("profileVersion").asLong()) throw new SecurityException();
  }
}

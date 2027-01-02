package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.time.Instant;
import java.util.*;

/** D-129 wire types. Context records come from the verified Gateway envelope. */
public final class TableDiscovery {
  private TableDiscovery() {}

  public enum DataType {
    STRING, INTEGER, DECIMAL, BOOLEAN, DATE, DATETIME, TIME, URI, IRI, UNKNOWN;

    @com.fasterxml.jackson.annotation.JsonCreator
    public static DataType parse(String value) { return DataType.valueOf(value); }
  }
  public enum Verdict { FIT, INSUFFICIENT_EVIDENCE, INCOMPATIBLE }

  public record Profile(String profileId, Integer profileVersion, String unitRef, String schemaHash,
                        String profileDigest) {
    public Profile {
      text(profileId); text(unitRef); hash(schemaHash); hash(profileDigest);
      require(profileVersion != null && profileVersion > 0);
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Column(Integer ordinal, String name, DataType dataType, Long nonNullCount) {
    public Column {
      position(ordinal); text(name);
      require(nonNullCount == null || nonNullCount >= 0);
      require(dataType != null);
    }
    public boolean knownEmpty() { return Long.valueOf(0).equals(nonNullCount); }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record ProfileSummary(Long rowCount, List<Column> columns) {
    public ProfileSummary {
      require(rowCount == null || rowCount >= 0);
      require(columns != null && !columns.isEmpty() && columns.size() <= 512);
      var seen = new HashSet<Integer>();
      for (var column : columns)
        require(column != null && seen.add(column.ordinal()) && (rowCount == null
            ? column.nonNullCount() == null && column.dataType() == DataType.STRING
            : column.nonNullCount() != null && column.nonNullCount() <= rowCount));
      columns = List.copyOf(columns);
    }
  }

  public record RowClassesRequest(String analysisId, Profile profile, String catalogHash, ProfileSummary profileSummary,
                                  List<String> hints) {
    public RowClassesRequest {
      text(analysisId); hash(catalogHash);
      require(profile != null && profileSummary != null);
      if (hints == null) hints = List.of();
      require(hints.size() <= 8);
      hints.forEach(TableDiscovery::text);
      hints = List.copyOf(hints);
    }
  }

  public record CandidateRef(UUID requestId, UUID candidateId, UUID termRef) {
    public CandidateRef {
      require(termRef == null ? requestId != null && candidateId != null : requestId == null && candidateId == null);
    }
  }

  public record Transform(String id, Integer version, JsonNode args) {
    boolean typed() {
      // The readers added after the first contract also exist without a proof, and stay unverified there.
      if (!CsvReaderProofs.reader(id)
          || !CsvReaderProofs.CONTRACTS.get(CsvReaderProofs.PROOFS_V1).containsKey(id) && !args.has("proofHash")) {
        RowModelJson.require(!args.has("proofHash"), CsvReaderProofs.CONTEXT);
        return false;
      }
      RowModelJson.require(version == 1 && args.size() == 1
          && args.path("proofHash").asText().matches("sha256:[0-9a-f]{64}"), CsvReaderProofs.CONTEXT);
      return true;
    }

    public Transform {
      text(id);
      require(version != null && version >= 1 && args != null && args.isObject());
    }
  }

  public record Target(Integer ordinal, String subjectRef, List<String> path, Transform transform) {
    public Target {
      position(ordinal); text(subjectRef);
      require(path != null && !path.isEmpty() && path.size() <= 8 && transform != null);
      path.forEach(TableDiscovery::iri);
      path = List.copyOf(path);
    }
  }

  public record PreviousProof(UUID assessRef, String bindingHash) {
    public PreviousProof { require(assessRef != null); hash(bindingHash); }
  }

  public record AssessRequest(String analysisId, Long expectedRevision, CandidateRef candidate, Target target,
                              @JsonInclude(JsonInclude.Include.NON_NULL) PreviousProof previousProof) {
    public AssessRequest(String analysisId, Long expectedRevision, CandidateRef candidate, Target target) {
      this(analysisId, expectedRevision, candidate, target, null);
    }

    public AssessRequest {
      text(analysisId);
      require(expectedRevision != null && expectedRevision >= 0 && candidate != null && target != null);
    }
  }

  public record TargetProfile(Integer ordinal, String subjectRef, DataType dataType,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Long nonNullCount,
                              @JsonInclude(JsonInclude.Include.NON_NULL) Long invalidCount, String valueClassRef) {
    public TargetProfile {
      position(ordinal); text(subjectRef);
      if (nonNullCount != null || invalidCount != null) counts(nonNullCount, invalidCount);
      require(dataType != null);
      if (valueClassRef != null) {
        iri(valueClassRef);
        require(dataType == DataType.IRI);
      }
    }
  }

  public record AssessContext(Profile profile, String catalogHash, String rowClassRef,
                              String targetContextDigest, TargetProfile targetProfile, String groupDigest,
                              CatalogMembership catalogMembership) {
    public AssessContext {
      require(profile != null && targetProfile != null);
      hash(catalogHash); iri(rowClassRef); hash(targetContextDigest);
      if (groupDigest != null) hash(groupDigest);
    }
  }

  public record CatalogMembership(Integer version, List<String> siblings) {
    public CatalogMembership {
      require(version != null && version == 1 && siblings != null && siblings.size() <= 64);
      siblings.forEach(TableDiscovery::hash);
      siblings = List.copyOf(siblings);
    }
  }

  public record CurrentContext(String profileDigest, String catalogHash, String rowClassRef) {
    public CurrentContext {
      hash(profileDigest); hash(catalogHash); iri(rowClassRef);
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Evidence(String code, Integer ordinal, Map<String, ?> details) {}
  public record Definition(String text, String predicate, String sourceRef, String release, String fileSha256) {}
  public record PublicationRef(String semanticId, String semanticVersion, UUID revisionId, UUID publicationSetId) {}
  public record CsvTerm(String iri, String type, String role, Definition definition) {}
  public record AssessedTerm(String semanticId, String artifactType, String role,
                             @JsonInclude(JsonInclude.Include.ALWAYS) PublicationRef published,
                             UUID assessRef, String bindingHash) {}
  public record Availability(@JsonInclude(JsonInclude.Include.ALWAYS) PublicationRef published) {}
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RowClass(String classRef, Definition definition, List<Evidence> evidence, List<String> gaps,
                         PublicationRef publicationRef,
                         @com.fasterxml.jackson.annotation.JsonUnwrapped Availability availability) {
    public RowClass(String classRef, Definition definition, List<Evidence> evidence, List<String> gaps,
                    PublicationRef publicationRef) {
      this(classRef, definition, evidence, gaps, publicationRef, null);
    }
    public RowClass(String classRef, Definition definition, List<Evidence> evidence, List<String> gaps) {
      this(classRef, definition, evidence, gaps, null);
    }
  }
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record RowClasses(List<RowClass> candidates, String recommendedRef, String catalogHash) {
    public RowClasses(List<RowClass> candidates, String recommendedRef) {
      this(candidates, recommendedRef, null);
    }
  }
  public record ProofBasis(UUID publicationSetId, String catalogHash, UUID revisionId, String profileHash,
                           String transformHash, String pathHash, String vocabularyHash) {}
  public record Reuse(PreviousProof previousProof, ProofBasis origin, ProofBasis destination,
                      boolean reusable, String reason) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Assessment(Verdict verdict, UUID assessRef, String bindingHash,
                           @JsonFormat(shape = JsonFormat.Shape.STRING) Instant expiresAt,
                           List<Evidence> evidence, List<String> gaps, List<String> reasonCodes,
                           @JsonInclude(JsonInclude.Include.NON_NULL) List<AssessedTerm> terms,
                           @com.fasterxml.jackson.annotation.JsonUnwrapped Availability availability,
                           Reuse reuse) {
    public Assessment(Verdict verdict, UUID assessRef, String bindingHash, Instant expiresAt,
        List<Evidence> evidence, List<String> gaps, List<String> reasonCodes, List<AssessedTerm> terms,
        Availability availability) {
      this(verdict, assessRef, bindingHash, expiresAt, evidence, gaps, reasonCodes, terms, availability, null);
    }

    static Assessment reassess(Reuse reuse) {
      return new Assessment(null, null, null, null, null, null, null, null, null, reuse);
    }

    public Assessment(Verdict verdict, UUID assessRef, String bindingHash, Instant expiresAt,
        List<Evidence> evidence, List<String> gaps, List<String> reasonCodes) {
      this(verdict, assessRef, bindingHash, expiresAt, evidence, gaps, reasonCodes, null, null);
    }
  }

  public static void text(String value) {
    require(value != null && !value.isBlank() && value.length() <= 2048 &&
        value.chars().noneMatch(Character::isISOControl));
  }
  private static void iri(String value) {
    text(value);
    require(URI.create(value).isAbsolute());
  }
  private static void hash(String value) { require(value != null && value.matches("[0-9a-f]{64}")); }
  private static void position(Integer ordinal) { require(ordinal != null && ordinal >= 0); }
  private static void counts(Long count, Long invalid) {
    require(count != null && invalid != null && invalid >= 0 && count >= invalid);
  }
  private static void require(boolean valid) {
    if (!valid) throw new IllegalArgumentException("SEM_DISCOVERY_ARGUMENTS_INVALID");
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Two closed Onboarding projections, received with the authenticated head, never from tool arguments. */
record CsvDiscoveryProfile(Profile profile, List<String> header, CsvReaderProofs proofs) {
  static final String INVALID = "CSV_PROFILE_PROJECTION_MISMATCH";
  private static final Set<String> DECISIONS = Set.of("MISSING","REPEATED","MISSING_AND_REPEATED","COMPLETE_UNIQUE","UNKNOWN");

  // Rebuild only the public fields when reconciling against a complete model.
  static String profileHash(JsonNode source) {
    var compact=JSON.createObjectNode();
    for (String key : List.of("sourceId","mode","schemaVersion")) compact.set(key,source.required(key));
    var projection=compact.putObject("projection");
    var original=source.required("projection");
    for (String key : List.of("encoding","delimiter","quote","header")) projection.set(key,original.required(key));
    var columns=projection.putObject("columns");
    for (var field : projection.get("header"))
      columns.putObject(field.textValue()).set("type",original.path("columns").path(field.textValue()).required("type"));
    var ref=(ObjectNode)source.required("unitProfileRef").deepCopy();
    compact.set("unitProfileRef",ref.put("schemaHash",unitHash(projection)));
    return hash(compact.put("schemaHash",schemaHash(compact)));
  }

  private static String schemaHash(JsonNode source) {
    var schema=JSON.createObjectNode().put("schemaVersion",source.get("schemaVersion").textValue());
    schema.set("projection",source.get("projection"));
    return hash(schema);
  }

  private static String unitHash(JsonNode projection) {
    return hash(JSON.createArrayNode().add("TABLE").add(projection.get("delimiter")).add(projection.get("header")));
  }

  static CsvDiscoveryProfile read(ObjectNode pin, JsonNode sourceDocument, ObjectNode head, RowModelLimits limits) {
    boolean typed = head.has("typedColumns");
    var ref = pin.path("unitProfileRef");
    var source = typed ? sourceDocument.path("source") : sourceDocument;
    var projection = source.path("projection");
    var columns = projection.path("columns");
    var names = projection.path("header");
    require("PROFILE_VERIFIED".equals(pin.path("verification").textValue())
        && RowModelLocalKey.POLICY.equals(pin.path("accessPolicyRef").textValue())
        && pin.has("typedColumns")==typed && pin.path("classifications").equals(JSON.createArrayNode())
        && pin.has("extensions")==head.has("extensions"), INVALID);
    for (String key : List.of("tenant","sourceId","practiceRef","assetId","version","state","eligibleFrom",
        "generation","accessPolicyRef","catalog","contracts","extensions"))
      require(pin.path(key).equals(head.path(key)), INVALID);
    require(pin.size()==17+(typed?1:0)+(pin.has("extensions")?1:0)
        && ref.isObject() && ref.size()==4 && ref.path("schemaHash").asText().matches("sha256:[a-f0-9]{64}"), INVALID);
    for (String key : List.of("profileId","profileVersion","unitRef"))
      require(ref.path(key).equals(head.path("unitProfileRef").path(key)), INVALID);
    require(source.isObject() && source.size()==6 && "CSV".equals(source.path("mode").textValue())
        && source.path("schemaVersion").isTextual() && source.path("schemaHash").asText().matches("sha256:[a-f0-9]{64}")
        && ref.equals(source.get("unitProfileRef")) && pin.path("sourceId").equals(source.get("sourceId"))
        && hash(source).equals(pin.path("profileHash").textValue()), INVALID);
    require(projection.isObject() && projection.size()==5 && "UTF-8".equals(projection.path("encoding").textValue())
        && Set.of(",",";").contains(projection.path("delimiter").asText(""))
        && "\"".equals(projection.path("quote").textValue())
        && names.isArray() && columns.isObject() && names.size()==columns.size()
        && pin.path("columnCount").isInt() && pin.get("columnCount").intValue()==names.size(), INVALID);
    limits.checkWidth(names.size());
    require(schemaHash(source).equals(source.path("schemaHash").textValue())
        && unitHash(projection).equals(ref.get("schemaHash").textValue()), INVALID);
    var keys=pin.path("keyDecisions");
    require(keys.isArray() && keys.size()==names.size(), INVALID);
    var header=new LinkedHashSet<String>();
    for (int i=0;i<names.size();i++) {
      String name=names.get(i).textValue();
      var decision=keys.get(i);
      require(name!=null && !name.isBlank() && name.length()<=256 && header.add(name)
          && columns.path(name).equals(JSON.createObjectNode().put("type","string"))
          && decision.isObject() && decision.size()==2 && decision.path("ordinal").isInt()
          && decision.get("ordinal").intValue()==i && DECISIONS.contains(decision.path("code").asText("")), INVALID);
    }
    CsvReaderProofs proofs=null;
    if (typed) {
      require(sourceDocument.isObject() && sourceDocument.size()==3 && sourceDocument.has("readerProofs")
          && head.at("/typedColumns/contract").equals(sourceDocument.get("contract")), INVALID);
      proofs=CsvReaderProofs.reduced(pin,sourceDocument.get("readerProofs"),limits);
      require(proofs.contract().equals(sourceDocument.get("contract").textValue()), INVALID);
    }
    var profile=new Profile(ref.path("profileId").textValue(),ref.path("profileVersion").intValue(),
        ref.path("unitRef").textValue(),ref.path("schemaHash").asText().substring(7),pin.path("profileHash").asText().substring(7));
    return new CsvDiscoveryProfile(profile,List.copyOf(header),proofs);
  }

  /** Informational only. A compact summary can never substitute for a technical codelist receipt. */
  void checkSummaries(JsonNode summaries, String extension) {
    final String error="CSV_VOCABULARY_SUMMARY_INVALID";
    String expected=switch (extension) {
      case CODELIST -> "ouf.codelist.summary.v1";
      case CodelistV2Contract.PROFILE -> "ouf.codelist.summary.v2";
      case CodelistV2Contract.THIRD -> "ouf.codelist.summary.v3";
      default -> throw new IllegalArgumentException(error);
    };
    require(summaries.isArray() && summaries.size()<=header.size(),error);
    var fields=new HashSet<String>();
    for (var item : summaries) {
      String field=item.path("field").textValue(), status=item.path("status").asText("");
      boolean verified=Set.of("VERIFIED","VERIFIED_PARTIAL").contains(status);
      require(item.isObject() && item.size()==3+(item.has("reason")?1:0)+(item.has("schemeIri")?1:0)
          && expected.equals(item.path("contract").textValue()) && field!=null && header.contains(field) && fields.add(field)
          && (verified || (CODELIST.equals(extension)
              ? Set.of("NO_EVIDENCE","NO_MATCH","AMBIGUOUS_SCHEME","INCOMPATIBLE","STALE").contains(status)
              : "ABSTAINED".equals(status) || "INCOMPATIBLE".equals(status)))
          && (!item.has("reason") || !verified && Set.of("INCOMPATIBLE","INSUFFICIENT_SUPPORT","DIVERGENT_IRIS",
              "NO_EXACT_MATCH","G14_LIMIT","EVIDENCE_LIMIT").contains(item.path("reason").asText("")))
          && (!item.has("schemeIri") || ColumnMeaning.iri(item.path("schemeIri").textValue())),error);
    }
  }

  void check(ProfileSummary summary) {
    require(summary.rowCount()==null && summary.columns().size()==header.size(),INVALID);
    for (int i=0;i<header.size();i++) {
      var c=summary.columns().get(i);
      require(c.ordinal()==i && header.get(i).equals(c.name()),INVALID);
    }
  }

  void check(Target target, TargetProfile facts, String rowClass) {
    require(facts.nonNullCount()==null && target.ordinal()<header.size() && target.subjectRef().equals(rowClass)
        && (target.transform().typed() ? proofs!=null
          : facts.dataType()==DataType.STRING && "IDENTITY".equals(target.transform().id())
            && target.transform().version()==1 && target.transform().args().isEmpty()), CsvReaderProofs.CONTEXT);
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import org.springframework.jdbc.core.JdbcTemplate;

final class CodelistV2Exchange {
  private final CodelistV2Indexes indexes;
  private final JdbcTemplate db;
  final CodelistV2Identities identities;
  final boolean third;

  CodelistV2Exchange(CodelistV2Indexes indexes, JdbcTemplate db) {
    this(indexes,db,CodelistV2Identities.NONE);
  }

  CodelistV2Exchange(CodelistV2Indexes indexes, JdbcTemplate db, CodelistV2Identities identities) {
    this(indexes,db,identities,false);
  }

  CodelistV2Exchange(CodelistV2Indexes indexes, JdbcTemplate db, CodelistV2Identities identities, boolean third) {
    this.third = third;
    this.indexes = Objects.requireNonNull(indexes);
    this.db = db;
    this.identities = identities;
  }

  SemanticReadService.ReleaseTerm vocabulary(RowModelCatalog.View view, String scheme) {
    return indexes.vocabulary(view,scheme);
  }

  static void bounded(JsonNode document) {
    if (canonical(document).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > RowModelRemote.LIMIT)
      throw new RowModelRemote.TooLarge();
  }

  static boolean selected(JsonNode request) {
    return third(request) || THIRD.equals(request.path("contract").textValue())
        || PROFILE.equals(request.path("contract").textValue()) || PROFILE.equals(request.at("/extensions/0").textValue());
  }

  static JsonNode context(JsonNode request) {
    return request.has("context") ? request.get("context") : request.at("/evidence/context");
  }

  static boolean select(JsonNode request, String stage, boolean enabled) {
    return select(request,stage,enabled,false);
  }

  static boolean select(JsonNode request, String stage, boolean enabled, boolean thirdEnabled) {
    boolean second = selected(request);
    var message = JSON.createObjectNode().put("stage",stage);
    message.set("extensions",request.get("extensions"));
    negotiate(message,stage,third(request) ? THIRD : second ? PROFILE : CODELIST,enabled,thirdEnabled);
    return second;
  }

  static String attestation(JsonNode request) {
    var binding = JSON.createObjectNode();
    binding.set("proposal",request.get("proposal"));
    binding.put("evidenceHash",request.has("context") ? request.get("evidenceHash").asText() : hash(request.get("evidence")));
    return hash(binding);
  }

  static void validate(ObjectNode request, String tenant) {
    boolean third = third(request);
    select(request,"VERIFY",true,third);
    if (!(third ? THIRD : PROFILE).equals(request.path("contract").textValue())
        || third != PROPOSAL3.equals(request.at("/proposal/contract").textValue())) throw new RowModelRemote.UnsupportedProfile();
    var context = context(request);
    shape(request.get("profileId"),"uuid");
    shape(request.get("profileVersion"),"positive");
    require(request.get("profileVersion").canConvertToInt(),"CODELIST_PROFILE_VERSION");
    CodelistV2Verification.validate(request.path("proposal"),context);
    if (!tenant.equals(context.path("tenant").textValue()) || !context.get("sourceId").equals(request.get("sourceId")))
      throw new SecurityException();
    var keys = new HashSet<>(List.of("contract","extensions","sourceId","profileId","profileVersion","proposal"));
    if (request.has("practiceRef")) {
      keys.addAll(List.of("practiceRef","batchId","analysisId","expectedRevision"));
      same(request,context,"practiceRef","analysisId");
      RowModelPins.selectors(request);
    }
    if (request.has("context")) {
      keys.addAll(List.of("context","observationCount","evidenceHash"));
      shape(request.get("evidenceHash"),"hash");
      shape(request.get("observationCount"),"positive");
      proposal(request.get("observationCount").longValue() <= 100000,"CODELIST_LIMIT",ProposalRefusal.Reason.ROW_SIZE);
      if (request.has("offset")) {
        keys.addAll(List.of("offset","observations","pageHash"));
        shape(request.get("offset"),"count");
        var unsigned = request.deepCopy();
        var digest = unsigned.remove("pageHash");
        require(digest != null && hash(unsigned).equals(digest.textValue()) && request.get("offset").longValue()
            + request.path("observations").size() <= request.get("observationCount").longValue(),"CODELIST_PAGE");
        var part = JSON.createObjectNode();
        part.set("context",context);
        part.set("observations",request.get("observations"));
        observations(part,third);
      }
    } else {
      keys.add("evidence");
      proposal(request.at("/evidence/observations").size() <= 100000,"CODELIST_LIMIT",ProposalRefusal.Reason.ROW_SIZE);
      observations(request.get("evidence"),third);
    }
    require(request.size() == keys.size() && keys.stream().allMatch(request::has),"CODELIST_REQUEST");
  }

  static void verify(JsonNode request, RowModelPins.Pin pin, RowModelCatalog.View view) {
    var ctx = context(request);
    if (!pin.practice().toString().equals(ctx.path("practiceRef").asText())
        || request.has("practiceRef") != (pin.proofs() != null)
        || !strings(pin.evidenceHashes()).contains(attestation(request))) throw new SecurityException();
    if (pin.version() != ctx.get("pinVersion").longValue()
        || !view.catalog().hash().equals(ctx.get("catalogHash").textValue())
        || !CodelistEvidenceReader.generation(view).equals(ctx.get("generation").textValue()))
      throw new RowModelRemote.Stale();
  }

  CodelistV2Indexes.Selection choices(String tenant, RowModelCatalog.View view, JsonNode target) {
    var choices = indexes.select(tenant,view,target.get("propertyIri").asText(),target.get("rangeIri").asText(),third);
    var seen = new HashSet<String>();
    for (var index : choices.ready()) {
      var m = index.manifest();
      require(third==thirdManifest(m) && seen.add(m.get("indexRef").asText())
          && view.catalog().publicationSetId().toString().equals(m.get("publicationSetId").asText())
          && CodelistEvidenceReader.generation(view).equals(m.get("generation").asText()), "CODELIST_RELEASE");
    }
    return choices;
  }

  String binding(String pin, CodelistV2Indexes.Selection choices) {
    var keys = JSON.createArrayNode().add(third ? THIRD : PROFILE).add(pin);
    choices.ready().stream().map(index -> {
      var m = index.manifest();
      var policy = identities.policy(m.get("schemeIri").asText());
      var digest = m.get("indexHash").asText();
      return policy==null ? digest : hash(JSON.createArrayNode().add(digest).add(policy));
    }).sorted().forEach(keys::add);
    if (!choices.degraded().isEmpty()) keys.add(JSON.<ObjectNode>valueToTree(choices.degraded()));
    return hash(keys);
  }

  static void negative(JsonNode receipt) {
    boolean third = RECEIPT3.equals(receipt.path("contract").textValue());
    shape(receipt,"receipt",third);
    if (third) counts(receipt);
    require("INCOMPATIBLE".equals(receipt.get("status").asText())
        && receipt.at(third ? "/distinct/positive" : "/distinct/matched").longValue()==0
        && receipt.at(third ? "/rows/positive" : "/rows/matched").longValue()==0,"CODELIST_RECEIPT");
  }

  static void check(JsonNode published, JsonNode receipt, CodelistV2Identities identities) {
    boolean third = RULE3.equals(published.path("contract").textValue());
    shape(published,"published",third);
    shape(receipt,"receipt",third);
    if (third) counts(receipt);
    var rule = published.get("rule");
    // CSV v3 does not negotiate a stable-identity policy. V2 grants stay scoped to v2.
    (third ? CodelistV2Identities.NONE : identities).check(rule);
    require(!"INCOMPATIBLE".equals(receipt.get("status").asText())
        && receipt.at(third ? "/distinct/positive" : "/distinct/matched").longValue()>0 && receipt.at(third ? "/rows/positive" : "/rows/matched").longValue()>0
        && hash(rule).equals(receipt.get("ruleHash").asText())
        && hash(receipt).equals(published.at("/verification/receiptHash").asText()),"CODELIST_BINDING");
    same(published,receipt,"ruleHash");
    same(published.get("verification"),receipt,"assessmentRef");
    same(rule,receipt,"indexHash","field","generation");
  }

  private static void counts(JsonNode receipt) {
    var d = receipt.get("distinct");
    var r = receipt.get("rows");
    long a=0, b=0;
    for (String key : List.of("positive","negative","doubt","missing")) {
      long x=d.get(key).longValue(), y=r.get(key).longValue();
      require(x<=y && (x==0)==(y==0),"CODELIST_RECEIPT");
      a+=x;
      b+=y;
    }
    String status = d.get("positive").longValue()==0 ? "INCOMPATIBLE"
        : d.get("doubt").longValue()+d.get("negative").longValue()==0 ? "VERIFIED" : "VERIFIED_PARTIAL";
    require(a==d.get("total").longValue() && b==r.get("total").longValue()
        && status.equals(receipt.get("status").asText()),"CODELIST_RECEIPT");
  }

  ObjectNode index(String tenant, RowModelCatalog.View view, JsonNode request) {
    shape(request.get("indexRef"),"iri");
    shape(request.get("indexHash"),"hash");
    var number = request.path("ordinal");
    require(request.size()==4 && number.isIntegralNumber() && number.canConvertToInt()
        && number.intValue() >= -1 && number.intValue() <= 65535,"INDEX_REQUEST");
    var results = db.query("""
        select candidate::text,receipt::text,receipt_hash from ouf_sem.codelist_receipt
        where tenant_id=? and candidate->>'contract'=?
          and candidate #>> '{rule,indexRef}'=? and candidate #>> '{rule,indexHash}'=?
        order by operation limit 1
        """, (rs,i) -> {
          var published = read(rs.getBytes(1));
          var receipt = read(rs.getBytes(2));
          check(published,receipt,identities);
          require(hash(receipt).equals(rs.getString(3)), "CODELIST_RECEIPT_HASH");
          return published.get("rule");
        },tenant,third ? RULE3 : "ouf.codelist.rule.v2",request.get("indexRef").asText(),request.get("indexHash").asText());
    if (results.isEmpty()) throw new RowModelRemote.Stale();
    var rule = results.getFirst();
    for (var index : choices(tenant,view,rule.get("target")).ready()) {
      var m = index.manifest();
      if (!m.get("indexRef").equals(request.get("indexRef"))) continue;
      same(m,rule,"indexHash","snapshotHash","revisionId","edition","generation","publicationSetId");
      same(m,rule.get("target"),"schemeIri");
      int ordinal = number.intValue();
      var response = ordinal < 0 ? m : index.page(ordinal);
      bounded(response);
      return response;
    }
    throw new RowModelRemote.Stale();
  }
}

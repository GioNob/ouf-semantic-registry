package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReviewBatchPageTest {
  private final ObjectMapper json=new ObjectMapper();

  @ParameterizedTest @ValueSource(ints={10,11,4096})
  void everyPageHasOneWholeBatchDigestAndExactCoverage(int size) {
    var all=new ArrayList<Map<String,Object>>();
    for(int i=0;i<size;i++) all.add(Map.of("revisionId",new UUID(0,i),"rowVersion",0));
    var head=Map.<String,Object>of("state","COLLECTING","itemCount",size,"counts",Map.of("collected",size),"allowedActions",List.of("SUBMIT_REVIEW"));
    String version=null;
    var seen=new ArrayList<>();
    for(int offset=0;offset<size;offset+=10) {
      var page=ReviewBatchObservation.page(new HashMap<>(head),all,offset,null,json);
      if(version==null) version=(String)page.get("version");
      assertThat(version).matches("[0-9a-f]{64}");
      assertThat(page).containsEntry("version",version).containsEntry("itemCount",size).containsEntry("itemsOffset",offset);
      var rows=(List<?>)page.get("items");
      assertThat(rows).hasSize(Math.min(10,size-offset));seen.addAll(rows);
      if(offset+10<size) assertThat(page).containsEntry("nextItemsOffset",offset+10);
      else assertThat(page).doesNotContainKey("nextItemsOffset");
    }
    assertThat(seen).isEqualTo(all);
    if(size<4096) assertThat(ReviewBatchObservation.page(new HashMap<>(head),all,4095,null,json))
        .containsEntry("items",List.of()).containsEntry("version",version).doesNotContainKey("nextItemsOffset");
    var unchanged=ReviewBatchObservation.page(new HashMap<>(head),all,0,version,json);
    assertThat(unchanged).containsEntry("changed",false).doesNotContainKeys("items","counts","itemsOffset");
    all.set(size-1,Map.of("revisionId",new UUID(0,size-1),"rowVersion",1));
    assertThat(ReviewBatchObservation.page(new HashMap<>(head),all,0,null,json)).doesNotContainEntry("version",version);
  }
  @ParameterizedTest @ValueSource(strings={"max-items=1","max-items=101","challenge-ttl=PT14M59S","challenge-ttl=PT60M1S",
      "max-collecting-items=99","max-collecting-items=4097"})
  void invalidInstallationValueNamesThePropertyAtStartup(String setting) {
    String prefix="ouf.semantic.review-batch.";
    var values=new LinkedHashMap<String,String>(Map.of("max-items","100","challenge-ttl","PT60M","max-collecting-items","1024"));
    var field=setting.substring(0,setting.indexOf('='));
    values.put(field,setting.substring(setting.indexOf('=')+1));
    new org.springframework.boot.test.context.runner.ApplicationContextRunner().withUserConfiguration(ReviewBatchProperties.Binding.class)
        .withPropertyValues(values.entrySet().stream().map(e->prefix+e.getKey()+"="+e.getValue()).toArray(String[]::new))
        .run(context->assertThat(context.getStartupFailure()).hasRootCauseMessage(prefix+field));
  }
  @Test void worstCasePageIncludesGoHtmlAndLineSeparatorEscaping(org.junit.jupiter.api.TestReporter reporter) throws Exception {
    String id="ffffffff-ffff-ffff-ffff-ffffffffffff",hash="f".repeat(64);
    Map<String,Object> head=new LinkedHashMap<>();
    // Header identifiers are UUIDs (36 ASCII) or 64 hex digits (context and whole-batch version).
    // kind, state, the one allowed action and challengeStatus have finite vocabularies.
    head.put("kind","REVIEW_BATCH");head.put("state","UNDER_REVIEW");head.put("allowedActions",List.of("WAIT_HUMAN_DECISION"));
    head.put("reviewBatchId",id);head.put("reviewContextRef",hash);head.put("itemCount",4096);head.put("maxItems",100);
    // All seven counts, itemCount, remainingCount and the two offsets fit in four digits,
    // maxItems in three, pollAfterSeconds in one. Overestimate even mutually exclusive totals.
    var counts=ReviewBatchObservation.emptyCounts();
    counts.replaceAll((key,value)->4096);
    head.put("counts",counts);
    // UTC expiry is generated from the server clock. The URL is ASCII (HTTPS origin + fixed route + UUID).
    // GovernanceService enforces the 2000-character limit at startup.
    head.put("currentChallenge",Map.of("challengeId",id,"challengeStatus","DISCARDED","expiresAt","+294276-12-31T23:59:59.999999999Z",
        "reviewUrl","https://example.org/"+"x".repeat(1980)));
    head.put("pollAfterSeconds",5);
    head.put("remainingBatchId",id);head.put("remainingCount",4095);head.put("publicationSetId",id);head.put("successorBatchId",id);
    var item=new LinkedHashMap<String,Object>();
    // Row identifiers and publicationSetId are UUIDs. Position and rowVersion are bounded integers.
    // artifactType, itemState, notReadyReason and reviewFeedback.decision use closed vocabularies.
    item.put("revisionId",id);item.put("rowVersion",Long.MAX_VALUE);item.put("position",Integer.MAX_VALUE);
    item.put("currentValidationRunId",id);item.put("semanticId","&".repeat(ReviewBatchService.MAX_SEMANTIC_ID_CODE_POINTS));
    item.put("artifactType","RELATIONSHIP");
    item.put("discoveryRequestId",id);item.put("itemState","CHANGES_REQUESTED");item.put("notReadyReason","VALIDATION_NOT_CURRENT");
    item.put("reviewFeedback",Map.of("decision","CHANGES_REQUESTED","comment","&".repeat(500)));
    // Go uses at most six bytes per scalar for the IRI, 500 comment scalars and 128 version scalars.
    // A published row has publication; only a nonpublished row can have reviewFeedback.
    // Prove even the most expensive publication fits inside the feedback allowance.
    var publication=Map.of("publicationSetId",id,"semanticVersion","&".repeat(ReviewBatchService.MAX_SEMANTIC_VERSION_CODE_POINTS));
    assertThat(goBytes(json.writeValueAsString(Map.of("publication",publication)))).isLessThan(
        goBytes(json.writeValueAsString(Map.of("reviewFeedback",item.get("reviewFeedback")))));
    // Also retain the contract's stronger synthetic example containing every optional key together.
    item.put("publication",Map.of("publicationSetId",id,"semanticVersion","x".repeat(ReviewBatchService.MAX_SEMANTIC_VERSION_CODE_POINTS)));
    var page=ReviewBatchObservation.page(head,Collections.nCopies(4096,item),4080,null,json);
    byte[] encoded=json.writeValueAsBytes(page);
    int size=goBytes(new String(encoded,StandardCharsets.UTF_8));
    reporter.publishEntry("worstCaseGoBytes",Integer.toString(size));
    assertThat(size).isLessThanOrEqualTo(100*1024);
    assertThat(goBytes("<>&\u2028\u2029")).isEqualTo(30);
  }
  @Test void startupEnforcesTheLengthOfTheCompleteReviewUrl() {
    String origin="https://"+"a.".repeat(960)+"a";
    String url=new GovernanceService(null,json,null,origin).reviewUrl(new UUID(0,1)).orElseThrow();
    assertThat(url).hasSize(2000);
    assertThatIllegalArgumentException().isThrownBy(()->new GovernanceService(null,json,null,origin+"a"))
        .withMessage("SEM_THS_PUBLIC_ORIGIN_INVALID");
  }
  private static int goBytes(String encoded) {
    int bytes=encoded.getBytes(StandardCharsets.UTF_8).length;
    for(int cp:encoded.codePoints().toArray()) bytes+=switch(cp){case '<','>','&'->5;case 0x2028,0x2029->3;default->0;};
    return bytes;
  }
}

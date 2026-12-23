package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CodelistV2SelectionTest {
  final ObjectNode base, proposal, evidence, manifest;
  final ArrayNode pages, observations;

  CodelistV2SelectionTest() throws Exception {
    base = CodelistV2Test.fixture("01-lexical");
    proposal = ((ObjectNode) base.at("/published/rule")).retain("field", "target", "validity");
    proposal.put("contract","ouf.codelist.proposal.v2");
    proposal.putArray("fields").addObject().put("field","code").putArray("placeholders");
    proposal.putArray("ignoreEmpty");
    proposal.putObject("labelPolicy").putArray("languages").add("it");
    ((ObjectNode)proposal.get("labelPolicy")).putArray("kinds").add("PREF").add("ALT");
    manifest = (ObjectNode)base.path("manifest");
    pages = base.putArray("pages");
    evidence = (ObjectNode)base.path("evidence");
    observations = evidence.putArray("observations");
  }

  ObjectNode concept(int n) {
    if (n % 256 == 0) {
      var page = pages.addObject().put("contract","ouf.codelist.page.v2").put("number", n/256);
      for (String key : List.of("indexRef","revisionId","generation")) page.set(key, manifest.get(key));
      page.putArray("concepts");
    }
    var c = ((ArrayNode)pages.get(n/256).path("concepts")).addObject().put("iri","urn:test:"+(1000000+n));
    for (String key : List.of("identifiers","identities","labels")) c.putArray(key);
    c.putArray("notations").add("K"+n);
    c.putArray("types").add(proposal.at("/target/rangeIri"));
    c.putArray("branches").add(proposal.at("/target/branchIri"));
    c.putArray("levels").add(proposal.at("/target/level"));
    c.putArray("intervals").addObject().putNull("from").putNull("until");
    return c;
  }

  static void seal(ObjectNode base) {
    var m = (ObjectNode)base.get("manifest");
    var refs = m.putArray("pages");
    var snapshot = m.deepCopy().retain("schemeIri","revisionId","edition");
    var all = snapshot.putArray("concepts");
    for (var page : base.path("pages")) {
      refs.addObject().put("number", refs.size()-1).put("conceptCount", page.get("concepts").size())
          .put("pageHash", hash(page));
      page.get("concepts").forEach(all::add);
    }
    m.putObject("anomalies").put("emptyIntervals",0).put("invalidIntervals",0).put("multiplePositive",0);
    m.put("conceptCount",all.size()).put("snapshotHash",hash(snapshot)).remove("indexHash");
    m.put("indexHash",hash(m));
  }

  ArrayNode observe(String value, int frequency) {
    var input = observations.addObject().put("frequency", frequency).putArray("input");
    input.addObject().put("field","code").put("original",value);
    return input;
  }

  ObjectNode verify(ObjectNode... indexes) {
    return CodelistV2Verification.evaluate(proposal, evidence, Arrays.asList(indexes), () -> {});
  }

  @Test void oversizedEvidenceAbstainsBeforeReceipt() {
    for (int n=0;n<2100;n++) {
      var value = "K"+n+"x".repeat(1000);
      concept(n).putArray("notations").add(value);
      observe(value,1);
    }
    seal(base);
    var result = verify(base);
    CodelistV2Verification.prepareResponse(result,proposal,evidence);
    assertEquals("ABSTAINED",result.at("/summary/status").asText());
    assertEquals("EVIDENCE_LIMIT",result.at("/summary/reason").asText());
    assertFalse(result.has("published") || result.has("receipt"));
  }

  @Test void limitIncludesArtifactEnvelopeAndCountsUtf8Bytes() {
    var content = JSON.createObjectNode().put("text","è");
    var result = JSON.createObjectNode();
    result.putObject("published");
    result.putObject("summary");
    var receipt = result.putObject("receipt");
    var envelope = CodelistExchangeStore.envelope("evidence",hash(content),content);
    int padding = RowModelRemote.LIMIT - canonical(envelope).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    for (int extra=0;extra<=1;extra++) {
      content.put("text","è"+"a".repeat(padding+extra));
      receipt.put("evidenceHash",hash(content));
      var copy = result.deepCopy();
      CodelistV2Verification.prepareResponse(copy,proposal,content);
      assertEquals(extra==0,copy.has("published"));
      assertEquals(extra==0,copy.has("receipt"));
    }
  }

  @Test void sparseAndRepeatedShortHitsDoNotProveTheScheme() {
    for (int n=0;n<10;n++) {
      if (n<2) concept(n);
      observe("K"+n,n<2?10000:1);
    }
    seal(base);
    var result = verify(base);
    assertEquals("INSUFFICIENT_SUPPORT",result.at("/summary/reason").asText());
    assertFalse(result.has("published"));
    assertEquals(2,result.at("/summary/distinct/matched").asInt());
    assertEquals(20000,result.at("/summary/rows/matched").asInt());
    CodelistV2Verification.prepareResponse(result,proposal,evidence);
    var summary = result.get("summary");
    for (String group : List.of("rows","distinct")) {
      assertEquals(0,summary.at("/"+group+"/matched").asInt());
      assertEquals(summary.at("/"+group+"/total"),summary.at("/"+group+"/unmatched"));
    }
    assertEquals(proposal.get("field"),summary.get("field"));
    assertFalse(summary.get("route").asText().isBlank());
    assertEquals(9,summary.size());
    while (observations.size()>2) observations.remove(2);
    assertFalse(verify(base).has("published"));
  }

  @Test void noResolutionReturnsNegativeReceiptAndNeverPublishes() {
    concept(0);
    observe("absent",3);
    observations.addObject().put("frequency",7).putArray("input");
    seal(base);
    var result = verify(base);
    assertEquals("INCOMPATIBLE",result.at("/receipt/status").asText());
    assertEquals(7,result.at("/receipt/rows/missing").asInt());
    assertEquals(3,result.at("/summary/notFound/rows").asInt());
    CodelistV2Verification.prepareResponse(result,proposal,evidence);
    assertFalse(result.path("summary").has("notFound"));
    assertTrue(result.at("/summary/explanation").asText().contains("Valori non trovati (distinti 1, righe 3)"));
    assertFalse(result.has("published"));
  }

  @Test void comparesOtherSchemesEvenWhenProposedMatches() {
    for (int n=0;n<8;n++) { concept(n); observe("K"+n,2); }
    seal(base);
    var alt = base.deepCopy();
    ((ObjectNode)alt.get("manifest")).put("schemeIri","urn:test:other").put("indexRef","urn:test:second");
    ((ObjectNode)alt.at("/pages/0")).put("indexRef","urn:test:second");
    ((ObjectNode)alt.at("/pages/0/concepts/0")).put("iri","urn:test:0000000");
    seal(alt);
    var result = verify(base,alt);
    assertEquals("DIVERGENT_IRIS",result.at("/summary/reason").asText());
    assertFalse(result.has("published"));
    ((ArrayNode)pages.at("/0/concepts")).remove(0);
    ((ArrayNode)pages.at("/0/concepts")).remove(0);
    seal(base);
    result = verify(base,alt);
    assertTrue(result.at("/published/rule/indexHash").equals(alt.at("/manifest/indexHash")));
    assertFalse(result.at("/published/rule").has("identityPolicy"));
    assertFalse(canonical(result.get("summary")).contains("urn:"));
  }

  @Test void intersectsCoherentFieldsAndReplaysPublication() {
    ((ArrayNode)proposal.get("fields")).addObject().put("field","title").putArray("placeholders");
    for (int n=0;n<10;n++) {
      var c = concept(n);
      c.putArray("notations").add("K"+(n/2));
      c.withArray("labels").addObject().put("kind","ALT").put("language","it").put("value","Title "+n);
      observe("K"+(n/2),n+1).addObject().put("field","title").put("original","title "+n);
    }
    seal(base);
    var result = verify(base);
    assertEquals(2,result.at("/published/rule/routes").size());
    assertEquals(55,result.at("/receipt/rows/matched").asInt());
    CodelistV2Resolver.checked(result.setAll(base.deepCopy().retain("manifest","pages","evidence")));
  }

  @Test void sameFieldUnionSelectsEveryTypedIdentifierAndPreservesLexicalInput() {
    for (int n=0;n<6;n++) {
      var c = concept(n);
      c.withArray("identifiers").addObject().put("value","ID"+n)
          .putObject("identifierType").put("predicate","urn:test:type").put("value","T"+(n%2));
      observe("ID"+n,2);
      observe("K"+n,1);
    }
    observe(" K0",4);
    seal(base);
    var result = verify(base);
    assertEquals(3,result.at("/published/rule/routes").size());
    assertEquals(12,result.at("/receipt/distinct/matched").asInt());
    assertEquals(4,result.at("/receipt/rows/unmatched").asInt());
    assertEquals("VERIFIED_PARTIAL",result.at("/receipt/status").asText());
  }

  @Test void manyTuplesWithOnlyTwoShortCodesOrShortLabelsAreInsufficient() {
    ((ArrayNode)proposal.get("fields")).addObject().put("field","title").putArray("placeholders");
    for (int n=0;n<2;n++) {
      var c = concept(n);
      c.withArray("labels").addObject().put("kind","PREF").put("language","it").put("value","K"+n);
    }
    for (int n=0;n<20;n++) observe("K"+(n%2),100)
        .addObject().put("field","title").put("original","unrelated"+n);
    seal(base);
    assertEquals("INSUFFICIENT_SUPPORT",verify(base).at("/summary/reason").asText());
  }

  @Test void simpleNotationWinsEqualCoverageAndDifferentResolutionsWithinOneSchemeAbstain() {
    for (int n=0;n<6;n++) {
      var c = concept(n);
      c.withArray("labels").addObject().put("kind","PREF").put("language","it").put("value","K"+n);
      observe("K"+n,n+1);
    }
    seal(base);
    var result = verify(base);
    assertEquals(1,result.at("/published/rule/routes").size());
    assertEquals("NOTATION",result.at("/published/rule/routes/0/criterion").asText());
    ((ObjectNode)pages.at("/0/concepts/1/labels/0")).put("value","K0");
    ((ObjectNode)pages.at("/0/concepts/0/labels/0")).put("value","K1");
    seal(base);
    assertEquals("DIVERGENT_IRIS",verify(base).at("/summary/reason").asText());
  }

  @Test void rejectsReorderedDuplicateTuplesAndBrokenProjection() {
    concept(0);
    var input = observe("K0",1);
    input.addObject().put("field","other").putNull("original");
    observations.addObject().put("frequency",2).putArray("input").add(input.get(1)).add(input.get(0));
    seal(base);
    assertThrows(IllegalArgumentException.class, () -> verify(base));
    observations.remove(1);
    ((ObjectNode)manifest.get("anomalies")).put("multiplePositive",1);
    manifest.remove("indexHash");
    manifest.put("indexHash",hash(manifest));
    assertThrows(IllegalArgumentException.class, () -> verify(base));
  }

  @Test void distinctBeforeFrequencyThenRowsForEqualDistinct() {
    for (int i=0;i<6;i++) {
      concept(i).putArray("notations").add("left-"+i);
      observe("left-"+i,1);
      observe("right-"+i,100);
    }
    seal(base);
    var other = base.deepCopy();
    ((ObjectNode)other.get("manifest")).put("schemeIri","urn:test:alternate").put("indexRef","urn:test:index");
    ((ObjectNode)other.at("/pages/0")).put("indexRef","urn:test:index");
    for (int i=0;i<6;i++) ((ObjectNode)other.at("/pages/0/concepts/"+i)).putArray("notations").add("right-"+i);
    seal(other);
    assertEquals(600,verify(other,base).at("/receipt/rows/matched").asInt());
    ((ArrayNode)other.at("/pages/0/concepts")).remove(5);
    seal(other);
    assertEquals(6,verify(other,base).at("/receipt/rows/matched").asInt());
  }
}

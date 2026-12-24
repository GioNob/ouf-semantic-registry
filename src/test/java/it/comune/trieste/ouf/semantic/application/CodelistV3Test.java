package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import static it.comune.trieste.ouf.semantic.application.CodelistV2Contract.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CodelistV3Test {
  static final Path ROOT = Path.of("contracts/ouf.codelist.v3");
  static ObjectNode fixture(String name) throws Exception {
    var base = read(Files.readAllBytes(ROOT.resolve("index.json")));
    return base.setAll(read(Files.readAllBytes(ROOT.resolve("vectors/" + name + ".json"))));
  }

  @Test void ownerVectorsAndRejections() throws Exception {
    assertEquals("sha256:b10355c3b3fc49175aa1b35d0ec2e4f8e886bda39cec7be6c074a89d8e349266",
        CodelistExchangeTest.sha(ROOT.resolve("manifest.json")));
    try (var schema = getClass().getResourceAsStream("/contracts/ouf.codelist.v3.schema.json")) {
      assertTrue(Arrays.equals(Files.readAllBytes(ROOT.resolve("ouf.codelist.v3.schema.json")),schema.readAllBytes()));
    }
    int cases = 0, failures = 0;
    try (var files = Files.list(ROOT.resolve("vectors"))) {
      for (var path : files.sorted().toList()) {
        var base = fixture(path.getFileName().toString().replace(".json", ""));
        var resolver = checked(base);
        for (var c : base.path("cases")) {
          assertTrue(c.get("expected").equals(resolver.resolve(c.get("input"))), "case " + ++cases);
        }
        for (var reject : base.path("reject")) {
          var copy = base.deepCopy();
          var ptr = com.fasterxml.jackson.core.JsonPointer.compile(reject.get("path").asText());
          var parent = copy.at(ptr.head());
          if (parent instanceof ArrayNode a) a.set(ptr.last().getMatchingIndex(), reject.get("set"));
          else ((ObjectNode) parent).set(ptr.last().getMatchingProperty(), reject.get("set"));
          var ex = assertThrows(IllegalArgumentException.class, () -> checked(copy));
          assertEquals(reject.get("error").asText(), ex.getMessage());
          failures++;
        }
      }
    }
    assertEquals(53, cases);
    assertEquals(48, failures);
  }

  @Test void similarityAloneCannotSelectVocabulary() throws Exception {
    var f = new CodelistV2SelectionTest();
    f.proposal.put("contract","ouf.codelist.proposal.v3");
    f.manifest.put("contract","ouf.codelist.manifest.v3");
    f.concept(0).withArray("labels").addObject().put("kind","PREF").put("language","it").put("value","Qrwteyupiopa");
    ((ObjectNode)f.pages.get(0)).put("contract","ouf.codelist.page.v3");
    CodelistV2SelectionTest.seal(f.base);
    f.observe("Qrwteupiopa",7);
    var result = f.verify(f.base);
    assertEquals(1,result.at("/summary/distinct/positive").asInt());
    assertEquals("NO_EXACT_MATCH",result.at("/summary/reason").asText());
    assertFalse(result.has("published"));
    CodelistV2Verification.prepareResponse(result,f.proposal,f.evidence);
    closedAbstention(result.get("summary"),1,7);
    f.observe("Qrwteyupiopa",2);
    f.observe("984",3);
    f.observe(null,4);
    result = f.verify(f.base);
    assertEquals("VERIFIED_PARTIAL",result.at("/summary/status").asText());
    assertEquals(9,result.at("/receipt/rows/positive").asInt());
    assertEquals(3,result.at("/receipt/rows/negative").asInt());
    assertEquals(4,result.at("/receipt/rows/missing").asInt());
    assertEquals("ouf.codelist.rule.v3",result.at("/published/contract").asText());
  }

  @Test void tenThousandDistinctAgainstTwelveThousandEntries() throws Exception {
    var f = new CodelistV2SelectionTest();
    f.proposal.put("contract","ouf.codelist.proposal.v3");
    f.manifest.put("contract","ouf.codelist.manifest.v3");
    var random = new Random(341);
    for (int i=0;i<12000;i++) {
      var text = new StringBuilder();
      for (int k=0;k<12;k++) text.append((char)('a'+random.nextInt(26)));
      var c = f.concept(i);
      c.putArray("notations");
      c.withArray("labels").addObject().put("kind","PREF").put("language","it").put("value",text.toString());
      if (i<10000) f.observe(i==0 ? text.toString() : text.deleteCharAt(5).toString(),1);
    }
    for (var page : f.pages) ((ObjectNode)page).put("contract","ouf.codelist.page.v3");
    CodelistV2SelectionTest.seal(f.base);
    long start = System.nanoTime();
    var result = f.verify(f.base);
    long millis = (System.nanoTime()-start)/1000000;
    System.out.println("VERIFY v3 10000 x 12000 ms="+millis);
    assertTrue(millis<120000);
    assertEquals(10000,result.at("/receipt/distinct/positive").asInt());
  }

  private CodelistV3Resolver checked(ObjectNode bundle) {
    var published = bundle.path("published");
    var receipt = bundle.path("receipt");
    var evidence = bundle.path("evidence");
    shape(published,"published",true);
    shape(receipt,"receipt",true);
    var rule = published.get("rule");
    require(hash(rule).equals(published.get("ruleHash").asText()),"CODELIST_RULE_HASH");
    require(hash(receipt).equals(published.at("/verification/receiptHash").asText()),"CODELIST_RECEIPT_HASH");
    rule(rule,evidence.get("context"),bundle.get("manifest"));
    var engine = new CodelistV3Resolver(rule,entries(bundle));
    var counts = new CodelistV2Resolver.Counts();
    for (var obs : observations(evidence,true)) {
      var result = engine.apply(obs.fields()).result();
      counts.distinct.add(result,1);
      counts.rows.add(result,obs.frequency());
    }
    assertEquals(canonical(receipt),canonical(counts.receipt(evidence,rule,published.at("/verification/assessmentRef").asText())));
    return engine;
  }

  @Test void negotiation() throws Exception {
    for (var row : JSON.readTree(Files.readAllBytes(ROOT.resolve("negotiation.json")))) {
      var message = row.get("message");
      Runnable check = () -> negotiate(message,message.get("stage").asText(),row.get("pinned").asText(),
          row.get("supportsV2").asBoolean(),row.get("supportsV3").asBoolean());
      if ("ACCEPT".equals(row.get("expected").asText())) check.run();
      else assertEquals(row.get("expected").asText(),assertThrows(RowModelRemote.UnsupportedProfile.class,check::run).getMessage());
    }
  }

  @Test void sealedIndexMatchesOwnerAndBindsParents() throws Exception {
    var expected = fixture("01-lexical");
    var pins = CodelistV2Index.Pins.from(expected.get("manifest"));
    var index = CodelistV2Index.build(pins,expected.at("/pages/0/concepts"),true);
    index.verify(pins);
    assertEquals(expected.get("manifest"),index.manifest());
    assertEquals(expected.at("/pages/0"),index.pages().getFirst());
    ((ObjectNode)index.pages().getFirst().at("/concepts/0")).putArray("parents").add("urn:test:other");
    assertThrows(IllegalArgumentException.class,() -> index.verify(pins));
  }

  @Test void onlyExactProfileIsEnabled() throws Exception {
    var f = new CodelistV2ExchangeTest();
    var db = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var old = f.remote(db,null);
    f.useThird();
    var wire = JSON.writeValueAsBytes(f.request);
    assertThrows(RowModelRemote.UnsupportedProfile.class,() -> old.codelist(wire,f.tenant,ref -> fail()));
    var msg = JSON.createObjectNode();
    msg.putArray("extensions").add(THIRD);
    assertThrows(RowModelRemote.UnsupportedProfile.class,() -> old.catalogResponse(ref -> fail(),JSON.writeValueAsBytes(msg)));
    var enabled = f.remote(db,null);
    var view = (RowModelCatalog.ExchangeView)enabled.catalogResponse(ref -> {},JSON.writeValueAsBytes(msg));
    assertEquals(List.of(THIRD),view.extensions());
    msg.putArray("extensions").add(PROFILE);
    assertThrows(RowModelRemote.UnsupportedProfile.class,() -> enabled.catalogResponse(ref -> fail(),JSON.writeValueAsBytes(msg)));
    f.fixture.proposal.put("contract","ouf.codelist.proposal.v2");
    assertThrows(RowModelRemote.UnsupportedProfile.class,() -> CodelistV2Exchange.validate(f.request,f.tenant));
  }

  @Test void duplicateMissingDependenciesCannotPublish() throws Exception {
    var f = new CodelistV2ExchangeTest();
    f.useThird();
    var sample = f.fixture;
    var copy = (ObjectNode)sample.observations.get(0).deepCopy();
    copy.withArray("input").addObject().put("field","aux").putNull("original");
    sample.observations.add(copy);
    assertThrows(IllegalArgumentException.class,() -> sample.verify(sample.base));
  }

  private static CodelistV2SelectionTest third(String... labels) throws Exception {
    var f = new CodelistV2SelectionTest();
    f.proposal.put("contract","ouf.codelist.proposal.v3");
    f.manifest.put("contract","ouf.codelist.manifest.v3");
    for (int i=0;i<labels.length;i++) {
      var c = f.concept(i);
      c.withArray("notations").add("CODICE"+i);
      c.withArray("labels").addObject().put("kind","PREF").put("language","it").put("value",labels[i]);
    }
    ((ObjectNode)f.pages.get(0)).put("contract","ouf.codelist.page.v3");
    CodelistV2SelectionTest.seal(f.base);
    return f;
  }

  static String words(String stem, int n) {
    var out = new StringJoiner(" ");
    // Distinct words of letters only, all far from each other and from the labels.
    for (int i=0;i<n;i++) out.add(stem+(char)('a'+i%26)+(char)('a'+i/26)+stem);
    return out.toString();
  }

  /** The other modules resolve the same file. OUF_CODELIST_LONG_CELLS names the file to write again. */
  @Test void longCellsKeepTheColumnAndOnlyTheirOwnOutcome() throws Exception {
    String title = words("zeb",40);
    var f = third("Rosso","Blu","Verde",title);
    var cells = new LinkedHashMap<String,String>();
    cells.put("rosso","POSITIVE EXACT");
    cells.put("CODICE1","POSITIVE EXACT");
    cells.put(title,"POSITIVE EXACT");
    cells.put("tavolino","NEGATIVE NONE");
    cells.put("","NEGATIVE FIELD_MISSING");
    cells.put(" ".repeat(30),"NEGATIVE EMPTY");
    cells.put("x".repeat(513),"NEGATIVE NONE");
    cells.put("w".repeat(4096),"NEGATIVE NONE");
    cells.put(words("qua",65),"NEGATIVE NONE");
    cells.put(words("qua",450),"NEGATIVE NONE");
    cells.put(title+" "+words("qua",30),"DOUBT WEAK");
    cells.put("il ".repeat(70)+"rosso","DOUBT WEAK");
    cells.put("verde "+"il ".repeat(70)+"blu","DOUBT MULTIPLE");
    int n = 1;
    for (var cell : cells.keySet()) f.observe(cell,n++);
    var result = f.verify(f.base);
    assertEquals("VERIFIED_PARTIAL",result.at("/summary/status").asText());
    for (String group : List.of("rows","distinct")) {
      var expected = new TreeMap<String,Integer>();
      n = 1;
      for (var outcome : cells.values()) {
        int weight = "rows".equals(group) ? n++ : 1;
        expected.merge(outcome.endsWith("FIELD_MISSING") ? "missing" : outcome.split(" ")[0].toLowerCase(Locale.ROOT),weight,Integer::sum);
        expected.merge("total",weight,Integer::sum);
      }
      assertEquals(JSON.valueToTree(expected),JSON.readTree(canonical(result.at("/receipt/"+group))),group);
    }
    f.base.set("published",result.get("published"));
    f.base.set("receipt",result.get("receipt"));
    var engine = checked(f.base);
    var file = f.base.deepCopy().retain("manifest","pages","published","receipt","evidence");
    var cases = file.putArray("cases");
    var outcomes = cells.values().iterator();
    for (var observation : f.observations) {
      var value = engine.resolve(observation.get("input"));
      assertEquals(outcomes.next(),value.path("class").asText()+" "+value.path("reason").asText());
      cases.addObject().<ObjectNode>set("input",observation.get("input")).set("expected",value);
    }
    String target = System.getenv("OUF_CODELIST_LONG_CELLS");
    if (target!=null) Files.writeString(Path.of(target),canonical(file));
    var saved = read(Files.readAllBytes(Path.of("src/test/resources/codelist-v3-long-cells.json")));
    engine = checked(saved);
    for (var c : saved.get("cases")) assertEquals(canonical(c.get("expected")),canonical(engine.resolve(c.get("input"))));
    assertEquals(result.at("/published/rule"),saved.at("/published/rule"));
  }

  @Test void aVocabularyBeyondTheProjectionAbstains() throws Exception {
    var f = new CodelistV2SelectionTest();
    f.proposal.put("contract","ouf.codelist.proposal.v3");
    f.manifest.put("contract","ouf.codelist.manifest.v3");
    for (int i=0;i<=100000;i++) f.concept(i);
    for (var page : f.pages) ((ObjectNode)page).put("contract","ouf.codelist.page.v3");
    CodelistV2SelectionTest.seal(f.base);
    f.observe("K1",3);
    var result = f.verify(f.base);
    assertEquals("G14_LIMIT",result.at("/summary/reason").asText());
    assertFalse(result.has("published") || result.has("receipt"));
    CodelistV2Verification.prepareResponse(result,f.proposal,f.evidence);
    closedAbstention(result.get("summary"),1,3);
  }

  /** A regional file names four provinces, thousands of times, with a few typing errors. */
  @Test void aFewCodesThatCoverTheColumnAreWorthTheQuestion() throws Exception {
    for (int errors : List.of(0,3)) for (int others : List.of(0,700)) {
      var f = codes("GO","PN","TS","UD","RO","VI");
      for (var code : List.of("GO","PN","TS","UD")) f.observe(code,500);
      for (int i=0;i<errors;i++) f.observe("Q"+i,1);
      if (others>0) f.observe("ZZ",others);
      var result = f.verify(f.base);
      boolean proposed = others==0 || errors==0; // 4 of 5 different codes, or most of the rows
      assertEquals(proposed,result.has("published"),errors+" "+others);
      assertEquals(proposed ? "" : "INSUFFICIENT_SUPPORT",result.at("/summary/reason").asText());
      assertEquals(2000,result.at("/summary/rows/positive").asInt());
      if (proposed) assertTrue(result.at("/summary/explanation").asText().contains("Verifica che l’elenco sia quello giusto"));
    }
    var enough = codes("GO","PN","TS","UD","RO","VI");
    for (var code : List.of("GO","PN","TS","UD","RO")) enough.observe(code,1);
    assertFalse(enough.verify(enough.base).at("/summary/explanation").asText().contains("Verifica"));
  }

  private static CodelistV2SelectionTest codes(String... notations) throws Exception {
    var f = third(notations); // The same words as labels and as codes: one form for each province.
    for (int i=0;i<notations.length;i++) ((ObjectNode)f.pages.get(0).at("/concepts/"+i)).putArray("notations").add(notations[i]);
    CodelistV2SelectionTest.seal(f.base);
    return f;
  }

  /** A long cell weighs on the choice of the vocabulary exactly as any other cell without a match. */
  @Test void longCellsNeverSupportTheRule() throws Exception {
    for (int unmatched : List.of(1,2)) {
      JsonNode plain = null;
      for (String cell : List.of("tavolino ","x".repeat(600),words("qua",70),"il ".repeat(70)+"rosso ")) {
        var f = third("Rosso","Blu","Verde","Giallo","Viola","Bianco","Nero","Grigio");
        for (int i=0;i<5;i++) f.observe("K"+i,1);
        for (int i=0;i<unmatched;i++) f.observe(cell+(char)('a'+i),1000);
        var result = f.verify(f.base);
        assertEquals(unmatched==1,result.has("published"));
        assertEquals(unmatched==1 ? "" : "INSUFFICIENT_SUPPORT",result.at("/summary/reason").asText());
        assertEquals(5,result.at("/summary/rows/positive").asInt());
        assertEquals(1000*unmatched,result.at("/summary/rows/negative").asInt()+result.at("/summary/rows/doubt").asInt());
        if (plain==null) plain = result;
        assertEquals(plain.at("/published/ruleHash"),result.at("/published/ruleHash"));
      }
      // Alone they cannot even name a vocabulary.
      var f = third("Rosso");
      f.observe("il ".repeat(70)+"rosso",9);
      var result = f.verify(f.base);
      assertEquals("INCOMPATIBLE",result.at("/summary/reason").asText());
      assertFalse(result.has("published"));
      CodelistV2Verification.prepareResponse(result,f.proposal,f.evidence);
      assertEquals(9,result.at("/summary/rows/total").asInt());
      assertEquals(0,result.at("/summary/rows/positive").asInt());
    }
  }

  // The shared exchange closes the summary. Without a rule no row may look linked.
  private static void closedAbstention(com.fasterxml.jackson.databind.JsonNode summary, int distinct, int rows) {
    assertEquals(9,summary.size());
    assertTrue(summary.path("field").isTextual());
    assertFalse(summary.path("route").asText().isBlank());
    assertTrue(summary.path("explanation").asText().length()<=512);
    for (String group : List.of("distinct","rows")) {
      int total = "rows".equals(group) ? rows : distinct;
      assertEquals(total,summary.at("/"+group+"/total").asInt());
      assertEquals(total,summary.at("/"+group+"/doubt").asInt());
      assertEquals(0,summary.at("/"+group+"/positive").asInt());
    }
  }

  @Test void afterInterruptionReplayOnlyCompletedBlocks() throws Exception {
    var f = new CodelistV2ExchangeTest();
    f.useThird();
    var sample = f.fixture;
    for (int i=8;i<1025;i++) {
      sample.concept(i);
      sample.observe("K"+i,1);
    }
    f.useThird();
    var selection = new CodelistV2Indexes.Selection(List.of(CodelistV2Projection.checked(sample.base)),Map.of());
    class Saved implements CodelistV2Verification.Blocks {
      final Map<Integer,byte[]> saved = new HashMap<>();
      final Set<Integer> written = new TreeSet<>();
      byte[] progress;
      boolean interrupt = true;
      public byte[] progress() { return progress; }
      public void advance(byte[] next) {
        saved.clear();
        progress = next;
      }
      public List<ouf.codelist.v3.RowIndex.Outcome> read(String rule, int first) {
        if (!saved.containsKey(first)) return null;
        try { return Arrays.asList(JSON.readValue(saved.get(first),ouf.codelist.v3.RowIndex.Outcome[].class)); }
        catch (java.io.IOException invalid) { throw new AssertionError(invalid); }
      }
      public void save(String rule, int first, List<ouf.codelist.v3.RowIndex.Outcome> block) {
        if (interrupt && first==512) throw new java.util.concurrent.CancellationException();
        assertTrue(written.add(first));
        try { assertNull(saved.put(first,JSON.writeValueAsBytes(block))); }
        catch (java.io.IOException invalid) { throw new AssertionError(invalid); }
      }
    }
    var blocks = new Saved();
    java.util.function.Supplier<ObjectNode> verify = () -> CodelistV2Verification.evaluate(sample.proposal,
        sample.evidence,selection,CodelistV2Identities.NONE,() -> {},blocks);
    assertThrows(java.util.concurrent.CancellationException.class,verify::get);
    assertEquals(Set.of(0),blocks.saved.keySet());
    blocks.interrupt = false;
    var result = verify.get();
    // The compared rule leaves its counts, not its blocks.
    assertEquals(Set.of(0,512),blocks.written);
    assertTrue(blocks.saved.isEmpty());
    assertNotNull(blocks.progress);
    assertEquals(1025,result.at("/receipt/distinct/positive").asInt());
    assertEquals(1033,result.at("/receipt/rows/positive").asInt());
    assertEquals(sample.verify(sample.base).at("/published/ruleHash"),result.at("/published/ruleHash"));
    // A prefix left by other rules is discarded and the next attempt starts again.
    for (var stale : List.of("{\"compared\":1,\"unknown\":0}".getBytes(),
        new String(blocks.progress).replaceFirst("\"chain\":\"[^\"]*","\"chain\":\"x").getBytes(),
        new String(blocks.progress).replaceFirst("\"compared\":\\d+","\"compared\":99").getBytes())) {
      blocks.progress = stale;
      blocks.written.clear();
      assertThrows(it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable.class,verify::get);
      assertNull(blocks.progress);
      assertEquals(result.at("/published/ruleHash"),verify.get().at("/published/ruleHash"));
    }
  }
}

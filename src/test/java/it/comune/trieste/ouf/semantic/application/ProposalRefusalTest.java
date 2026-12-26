package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** The author of a proposal always learns what to correct. A defect between the modules never looks like a correction. */
public class ProposalRefusalTest {
  public static ProposalRefusal refusal(String check, ProposalRefusal.Reason reason) {
    return new ProposalRefusal(check,reason);
  }

  @BeforeAll static void setup() throws Exception {
    RowModelLocalKeyTest.setup();
  }

  private static void refused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String reason) {
    assertThatThrownBy(call).isInstanceOfSatisfying(ProposalRefusal.class,
        refusal -> assertThat(refusal.reason.name()).isEqualTo(reason));
  }

  private static void malformed(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call).isInstanceOf(IllegalArgumentException.class).isNotInstanceOf(ProposalRefusal.class);
  }

  // --- vocabularies ---

  private static ObjectNode field(ObjectNode proposal, String name) {
    var field = ((ArrayNode)proposal.get("fields")).addObject().put("field",name);
    field.putArray("placeholders");
    return field;
  }

  private static ObjectNode fixed(ObjectNode proposal, String date, String from, String until) {
    return proposal.putObject("validity").put("clock","FIXED_DATE").put("date",date).put("requireInterval",false)
        .put("from",from).put("until",until);
  }

  private static ObjectNode dated(ObjectNode proposal, String name) {
    var validity = proposal.putObject("validity").put("clock","FIELD_DATE").put("field",name).put("requireInterval",false);
    return validity.putNull("from").putNull("until");
  }

  static Map<String,Map.Entry<String,Consumer<ObjectNode>>> vocabularies() {
    var all = new LinkedHashMap<String,Map.Entry<String,Consumer<ObjectNode>>>();
    all.put("impossible date",Map.entry("CODELIST_PERIOD",p -> fixed(p,"2026-02-30",null,null)));
    all.put("impossible start",Map.entry("CODELIST_PERIOD",p -> fixed(p,"2026-02-20","2026-02-30",null)));
    all.put("reversed period",Map.entry("CODELIST_PERIOD",p -> fixed(p,"2026-02-20","2026-03-01","2026-02-01")));
    all.put("empty period",Map.entry("CODELIST_PERIOD",p -> fixed(p,"2026-02-20","2026-02-01","2026-02-01")));
    all.put("repeated column",Map.entry("INPUT_DEPENDENCY",p -> field(p,p.get("field").asText())));
    all.put("optional column not offered",Map.entry("INPUT_DEPENDENCY",
        p -> ((ArrayNode)p.get("ignoreEmpty")).add("absent")));
    all.put("optional main column",Map.entry("INPUT_DEPENDENCY",
        p -> ((ArrayNode)p.get("ignoreEmpty")).add(p.get("field"))));
    all.put("main column as date",Map.entry("INPUT_DEPENDENCY",p -> dated(p,p.get("field").asText())));
    all.put("offered column as date",Map.entry("INPUT_DEPENDENCY",p -> { field(p,"other"); dated(p,"other"); }));
    return all;
  }

  static List<Arguments> vocabularyCases() {
    var cases = new ArrayList<Arguments>();
    for (String name : vocabularies().keySet()) for (boolean third : new boolean[]{false,true})
      cases.add(Arguments.of(name,third));
    return cases;
  }

  @ParameterizedTest(name = "{0}, v3={1}")
  @MethodSource("vocabularyCases")
  void aWrongVocabularyProposalNamesWhatToCorrect(String name, boolean third) throws Exception {
    var fixture = new CodelistV2ExchangeTest();
    if (third) fixture.useThird();
    var db = mock(JdbcTemplate.class);
    var remote = fixture.remote(db,new RowModelProofs(db));
    var change = vocabularies().get(name);
    change.getValue().accept((ObjectNode)fixture.request.get("proposal"));
    for (var wire : List.of(fixture.request,fixture.page()))
      refused(() -> remote.codelist(JSON.writeValueAsBytes(wire),fixture.tenant,ref -> {}),change.getKey());
    // Known before any read of the owner and before any reservation.
    verifyNoInteractions(fixture.gateway,db);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false,true})
  void aMalformedVocabularyRequestHasNoCorrection(boolean third) throws Exception {
    List<Consumer<ObjectNode>> changes = List.of(
        r -> r.put("profileVersion",0),
        r -> r.put("extra",1),
        r -> ((ObjectNode)r.get("proposal")).remove("labelPolicy"),
        r -> ((ObjectNode)r.at("/evidence/context")).put("observedDate","2026-02-30"),
        r -> { var all = (ArrayNode)r.at("/evidence/observations"); all.add(all.get(0)); });
    for (var change : changes) {
      var fixture = new CodelistV2ExchangeTest();
      if (third) fixture.useThird();
      var db = mock(JdbcTemplate.class);
      change.accept(fixture.request);
      malformed(() -> fixture.remote(db,new RowModelProofs(db))
          .codelist(JSON.writeValueAsBytes(fixture.request),fixture.tenant,ref -> {}));
    }
    var fixture = new CodelistV2ExchangeTest();
    if (third) fixture.useThird();
    var page = fixture.page();
    page.put("pageHash",hash(page));
    malformed(() -> CodelistV2Exchange.validate(page,fixture.tenant));
  }

  @Test void aSearchBeyondItsBoundsAsksForASmallerProposal() throws Exception {
    // One more offered column than the candidates that a search compares.
    var many = new CodelistV2SelectionTest();
    many.concept(0);
    many.observe("K0",1);
    for (int i=0;i<13;i++) field(many.proposal,"other"+i);
    CodelistV2SelectionTest.seal(many.base);
    refused(() -> many.verify(many.base),"ROW_SIZE");
    // Few columns, but too many comparisons with this number of distinct rows.
    var heavy = new CodelistV2SelectionTest();
    heavy.concept(0);
    for (int i=0;i<8192;i++) heavy.observe("K"+i,1);
    for (int i=0;i<11;i++) field(heavy.proposal,"other"+i);
    CodelistV2SelectionTest.seal(heavy.base);
    refused(() -> heavy.verify(heavy.base),"ROW_SIZE");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false,true})
  void moreRowsThanTheLimitAskForASmallerProposal(boolean third) throws Exception {
    var fixture = new CodelistV2ExchangeTest();
    if (third) fixture.useThird();
    var page = fixture.page();
    page.remove("pageHash");
    page.put("observationCount",100001).put("pageHash",hash(page));
    refused(() -> CodelistV2Exchange.validate(page,fixture.tenant),"ROW_SIZE");
    var all = (ArrayNode)fixture.request.at("/evidence/observations");
    while (all.size() <= 100000) all.add(all.get(0));
    refused(() -> CodelistV2Exchange.validate(fixture.request,fixture.tenant),"ROW_SIZE");
  }

  @Test void theFirstProfileNamesAnImpossiblePeriodToo() {
    var request = CodelistExchangeTest.body("VERIFY");
    String tenant = request.at("/evidence/tenant").asText();
    CodelistEvidenceReader.validateRequest(request,tenant);
    var validity = (ObjectNode)request.at("/proposal/validity");
    validity.put("from","2026-03-01").put("until","2026-02-01");
    refused(() -> CodelistEvidenceReader.validateRequest(request,tenant),"CODELIST_PERIOD");
    validity.put("until","2026-02-30");
    refused(() -> CodelistEvidenceReader.validateRequest(request,tenant),"CODELIST_PERIOD");
  }

  // --- row model ---

  private static ObjectNode leaf(ObjectNode basis, int i) { return (ObjectNode)basis.at("/plan/leaves/"+i); }
  private static ObjectNode group(ObjectNode basis, int i) { return (ObjectNode)basis.at("/plan/groups/"+i); }

  private static ObjectNode excluded(ObjectNode basis) {
    var group = ((ArrayNode)basis.at("/plan/groups")).addObject().put("id","out").put("action","EXCLUDE").put("reason","Fuori");
    group.putArray("key");
    group.putArray("when");
    return group;
  }

  private static void when(ObjectNode group, String field, String value) {
    ((ArrayNode)group.get("when")).addObject().put("field",field).putArray("in").add(value);
  }

  private static ObjectNode node(ObjectNode basis, String id, String parent) {
    var node = ((ArrayNode)basis.at("/plan/nodes")).addObject().put("id",id).put("parent",parent).put("portion","");
    node.putArray("evidenceRefs");
    var step = node.putArray("path").addObject().put("classIri","urn:test:Classe").put("propertyIri","urn:test:collega")
        .put("direction","FORWARD");
    step.putArray("key");
    return node;
  }

  static Map<String,Map.Entry<String,Consumer<ObjectNode>>> models() {
    var all = new LinkedHashMap<String,Map.Entry<String,Consumer<ObjectNode>>>();
    all.put("column without a decision",Map.entry("LEAF_COVERAGE",b -> ((ArrayNode)b.at("/plan/leaves")).remove(1)));
    all.put("every group excluded",Map.entry("NO_RECORD_GROUP",b -> group(b,0).put("action","EXCLUDE").put("reason","Fuori")));
    all.put("excluded without a reason",Map.entry("GROUP_REASON",b -> excluded(b).put("reason"," ")));
    all.put("two residual groups",Map.entry("DUPLICATE_DEFAULT",ProposalRefusalTest::excluded));
    all.put("key outside the columns",Map.entry("RECORD_KEY",b -> group(b,0).putArray("key").add("absent")));
    all.put("condition on an unknown column",Map.entry("GROUP_CONDITION",
        b -> when(excluded(b),"absent","x")));
    all.put("condition on a key without the identity role",Map.entry("GROUP_CONDITION",b -> {
      ((ObjectNode)leaf(b,0).get("target")).put("role","PROPERTY");
      when(excluded(b),group(b,0).at("/key/0").asText(),"x");
    }));
    all.put("condition without a value",Map.entry("GROUP_CONDITION",b -> {
      String field = leaf(b,1).get("field").asText();
      var group = excluded(b);
      when(group,field,"x");
      when(group,field,"y");
    }));
    all.put("condition on an excluded column",Map.entry("EXCLUDED_CONDITION",b -> {
      leaf(b,1).put("action","EXCLUDE").put("reason","Fuori");
      when(excluded(b),leaf(b,1).get("field").asText(),"x");
    }));
    all.put("object named as a root",Map.entry("ROOT_SHADOW",b -> node(b,"record","record")));
    all.put("object without a parent",Map.entry("UNKNOWN_PARENT",b -> node(b,"a","absent")));
    all.put("objects in a cycle",Map.entry("NODE_CYCLE",b -> { node(b,"a","b"); node(b,"b","a"); }));
    all.put("object in no portion",Map.entry("NODE_PORTION",b -> node(b,"a","record").put("portion","/absent")));
    all.put("object with an unknown key",Map.entry("NODE_KEY",
        b -> ((ArrayNode)node(b,"a","record").at("/path/0/key")).add("absent")));
    all.put("object of an unknown group",Map.entry("RECORD_GROUP_REF",
        b -> ((ObjectNode)node(b,"a","record").at("/path/0")).put("recordGroup","absent")));
    all.put("column of an unknown object",Map.entry("UNKNOWN_PARENT",
        b -> ((ObjectNode)leaf(b,1).get("target")).put("node","absent")));
    all.put("column that depends on itself",Map.entry("INPUT_DEPENDENCY",
        b -> leaf(b,1).putArray("dependsOn").add(leaf(b,1).get("field"))));
    all.put("column that depends on an excluded one",Map.entry("EXCLUDED_DEPENDENCY",b -> {
      var other = ((ObjectNode)leaf(b,1)).deepCopy();
      column(b,"extra");
      ((ArrayNode)b.at("/plan/leaves")).add(other.put("field","extra").put("action","EXCLUDE").put("reason","Fuori"));
      leaf(b,1).putArray("dependsOn").add("extra");
    }));
    all.put("exclusion without a reason",Map.entry("LEAF_COVERAGE",b -> leaf(b,1).put("action","EXCLUDE").put("reason"," ")));
    all.put("list on another property",Map.entry("LIST_TARGET",
        b -> leaf(b,1).putObject("nativeList").put("kind","LIST")));
    all.put("list without its column",Map.entry("LIST_DEPENDENCY",
        b -> leaf(b,1).putObject("nativeList").put("kind","CONCEPT").put("listField","absent")));
    all.put("list not verified",Map.entry("LIST_TYPE",b -> {
      leaf(b,1).put("verdict","DOUBT").putObject("nativeList").put("kind","LIST");
    }));
    return all;
  }

  private static void column(ObjectNode basis, String name) {
    ((ArrayNode)basis.at("/source/projection/header")).add(name);
    for (String part : List.of("projection","observed")) {
      var columns = (ObjectNode)basis.at("/source/"+part+"/columns");
      columns.set(name,columns.properties().iterator().next().getValue().deepCopy());
    }
  }

  static Set<String> modelCases() { return models().keySet(); }

  @ParameterizedTest
  @MethodSource("modelCases")
  void aWrongModelNamesWhatToCorrect(String name) throws Exception {
    var basis = (ObjectNode)RowModelV2Test.vector("casi-riferimento/csv").get("model");
    basis.remove("result");
    new RowModelProfile(basis,Map.of());
    var change = models().get(name);
    change.getValue().accept(basis);
    refused(() -> new RowModelProfile(basis,Map.of()),change.getKey());
  }

  @Test void aWrongLocalKeyIsRefusedBeforeAnyReservation() throws Exception {
    Map<String,Consumer<ObjectNode>> changes = Map.of(
        "CSV_ROW_NUMBER_USAGE",b -> group(b,0).putArray("key"),
        "CSV_LOCAL_KEY_INVALID",b -> key(b).put("reason"," "),
        "CSV_LOCAL_KEY_USAGE",b -> group(b,0).put("scope","SOURCE"),
        "CSV_RECORD_PROPERTY_REQUIRED",b -> {
          for (var leaf : b.at("/plan/leaves")) if (!RowModelLocalKey.technical(leaf))
            ((ObjectNode)leaf).put("action","EXCLUDE").put("reason","Fuori");
        });
    for (var change : changes.entrySet()) {
      var basis = RowModelLocalKeyTest.basis(RowModelLocalKeyTest.vector("V1").get("revision1"));
      change.getValue().accept(basis);
      var store = mock(RowModelCsvStore.class);
      var remote = RowModelLocalKeyTest.remote(true,store,mock(RowModelGateway.class),mock(RowModelPins.class),basis);
      refused(() -> remote.assess(RowModelLocalKeyTest.command(basis,1),basis.get("tenant").asText(),ref -> {}),change.getKey());
      verifyNoInteractions(store);
    }
  }

  private static ObjectNode key(ObjectNode basis) {
    for (var leaf : basis.at("/plan/leaves")) if (RowModelLocalKey.technical(leaf)) return (ObjectNode)leaf;
    throw new AssertionError();
  }

  @Test void aModelThatTheModulesDisagreeOnHasNoCorrection() throws Exception {
    List<Consumer<ObjectNode>> changes = List.of(
        b -> ((ObjectNode)b.at("/source/projection")).put("delimiter","|"),
        b -> ((ArrayNode)b.at("/source/projection/header")).remove(0),
        b -> leaf(b,1).putArray("evidenceRefs").add("absent"),
        b -> leaf(b,1).put("valueMapRef","urn:test:absent"));
    for (var change : changes) {
      var basis = (ObjectNode)RowModelV2Test.vector("casi-riferimento/csv").get("model");
      basis.remove("result");
      change.accept(basis);
      malformed(() -> new RowModelProfile(basis,Map.of()));
    }
    malformed(() -> validate(JSON.createObjectNode().put("contract",V2),false,false));
  }
}

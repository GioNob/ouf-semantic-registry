package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.authorization.AuthorizationPolicy.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;

class RowModelV2Test {
  private static final Path ROOT = Path.of("contracts/ouf.row-model.v2");
  private static ObjectNode manifest;
  static RowModelCatalog.Release release;
  private static String generation;
  private final RowModelCatalog catalog = mock(RowModelCatalog.class);
  private final RowModelGateway owner = mock(RowModelGateway.class);

  private record Typed(ObjectNode manifest, RowModelIndex index, List<String> keys, RowModelPins.Pin pin,
      DiscoveryAssessmentService.AuthorityGeneration policy, ObjectNode binding, UUID receipt) {}

  private Typed typed(String contract, String reader, String datatype, List<String> cells) throws Exception {
    return typed(contract,reader,datatype,cells,CsvReaderProofs::sealed);
  }

  private interface Sealing { ObjectNode column(String contract, String profileHash, int ordinal, List<String> cells); }

  private static ObjectNode frequencies(List<String> cells) {
    var counts = new TreeMap<String,Integer>();
    cells.forEach(cell -> counts.merge(cell,1,Integer::sum));
    return JSON.createObjectNode().put("nullCount",0).put("distinctCount",counts.size())
        .put("frequenciesHash",hash(JSON.valueToTree(counts)));
  }

  private Typed typed(String contract, String reader, String datatype, List<String> cells, Sealing sealing) throws Exception {
    prepare("casi-riferimento/csv");
    var extended = manifest.deepCopy().put("turtle", manifest.get("turtle").asText()
        + "\n:quantita a owl:DatatypeProperty ; rdfs:domain :Modulo ; rdfs:range xsd:"+datatype+" .");
    var mirror = RowModelMirror.synthetic(extended.get("turtle").asText(), generation);
    var index = new RowModelAssessmentService(mirror, hash(extended)).second();
    var leaf = (ObjectNode)basis.at("/plan/leaves/1");
    leaf.put("reader",reader);
    ((ObjectNode)leaf.get("target")).put("propertyIri","urn:fixture:prisma:quantita");
    var keys = java.util.stream.IntStream.range(0,cells.size()).mapToObj(i -> "M"+i).toList();
    var observed = ((ObjectNode)basis.at("/source/observed")).put("rowCount",cells.size());
    var csv = new StringBuilder("sigla;titolo\n");
    for (int i = 0; i < cells.size(); i++) csv.append(keys.get(i)).append(';').append(cells.get(i)).append('\n');
    observed.put("fileHash","sha256:"+SemanticReadService.definitionSha256(csv.toString()));
    ((ObjectNode)observed.get("columns")).<ObjectNode>set("sigla",frequencies(keys)).set("titolo",frequencies(cells));
    ((ObjectNode)basis.get("catalog")).put("hash",hash(extended));
    var profileHash = hash(basis.get("source"));
    var c = sealing.column(contract,profileHash,1,cells);
    String columnHash = c.get("columnHash").asText();
    var s = JSON.createObjectNode().put("profileHash",profileHash).put("rowCount",cells.size())
        .put("contract",contract).put("fileHash",observed.get("fileHash").asText());
    s.set("unitProfileRef",basis.at("/source/unitProfileRef"));
    s.putArray("columns").add(sealing.column(contract,profileHash,0,keys)).add(c);
    if (contract.equals(UnreadableCellsTest.V3)) s.putObject("partialRule").put("minReadablePerMille",990).put("minValues",100);
    var technical = technicalPin(read(command())).put("profileHash",profileHash);
    technical.set("readerProofs",s);
    technical.putObject("typedColumns").put("contract",contract).put("proofHash",hash(s));
    var proofs = CsvReaderProofs.from(technical,RowModelLimits.CONTRACT);
    String range = CsvReaderProofs.XSD+datatype;
    var evidence = (ArrayNode)basis.get("evidence");
    String file = basis.at("/source/observed/fileHash").asText();
    ((ObjectNode)evidence.get(0)).put("detail",file);
    var receipt = UUID.fromString("11111111-2222-4333-8444-555555555555");
    evidence.addObject().put("id","csv-typed-v1").put("kind","DECLARED")
        .put("ref",contract).put("detail",proofs.digest());
    evidence.addObject().put("id","assessment-1").put("kind","DECLARED").put("ref",receipt.toString())
        .put("detail","sha256:"+"f".repeat(64));
    evidence.addObject().put("id","reader-1").put("kind","DECLARED").put("ref",range).put("detail",columnHash);
    leaf.putArray("evidenceRefs").add("file").add("csv-typed-v1").add("assessment-1").add("reader-1");
    var pin = new RowModelPins.Pin(source,"pin",UUID.randomUUID(),UUID.randomUUID(),file,1,null,proofs);
    var policy = new DiscoveryAssessmentService.AuthorityGeneration("policy",1,"a".repeat(64));
    var b = JSON.createObjectNode().put("pinHash","pin").put("mirrorGeneration",generation).put("rules",CsvReaderProofs.RULES);
    b.set("authority",JSON.valueToTree(policy));
    b.putObject("context").put("rowClassRef","urn:fixture:prisma:Modulo");
    var target = b.putObject("request").put("analysisId","a".repeat(64)).put("expectedRevision",3)
        .putObject("target").put("ordinal",1);
    target.putArray("path").add("urn:fixture:prisma:quantita");
    target.putObject("transform").put("id",reader).put("version",1).putObject("args").put("proofHash",proofs.digest());
    b.putObject("result").put("verdict","FIT").putArray("evidence").addObject().put("code","CSV_READER_PROVEN")
        .put("ordinal",1).putObject("details").put("reader",reader).put("columnHash",columnHash)
        .put("rangeIri",range).put("proofHash",proofs.digest());
    return new Typed(extended,index,keys,pin,policy,b,receipt);
  }

  @Test void reducedReceiptReconcilesOnlyAgainstTheSamePrivateProof() throws Exception {
    var cells=List.of("12","34");
    var typed=typed(CsvReaderProofs.PROOFS_V1,"INTEGER_V1","int",cells);
    var pin=typed.pin();
    var profile=new RowModelProfile(basis,Map.of("titolo",cells,"sigla",typed.keys()));
    var group=new RowModelGateway.Selectors(pin.practice(),"a".repeat(64),UUID.randomUUID(),3);
    var binding=typed.binding();
    var context=(ObjectNode)binding.get("context");
    var compactHash=CsvDiscoveryProfile.profileHash(basis.get("source"));
    context.putObject("profile").put("profileDigest",compactHash.substring(7));
    context.putObject("targetProfile").put("ordinal",1).put("dataType","INTEGER");
    var projected=pin.proofs().projection(compactHash);
    var details=(ObjectNode)binding.at("/result/evidence/0/details");
    details.remove("columnHash");
    details.put("proofHash",hash(projected));
    ((ObjectNode)binding.at("/request/target/transform/args")).put("proofHash",hash(projected));
    CsvReaderBinding.Receipts receipts=(id,digest)->binding;
    assertThat(CsvReaderBinding.bind(profile,pin,receipts,typed.policy(),generation,group)).containsOnlyKeys("titolo");
    ((ObjectNode)context.get("profile")).put("profileDigest","d".repeat(64));
    assertThatThrownBy(()->CsvReaderBinding.bind(profile,pin,receipts,typed.policy(),generation,group))
        .hasMessage(CsvReaderProofs.BINDING);
  }

  @Test void typedR1ChecksTheWholeColumnBeforeGroupSelection() throws Exception {
    var cells = List.of("-2147483648","2147483647");
    var typed = typed(CsvReaderProofs.PROOFS_V1,"INTEGER_V1","int",cells);
    var b = typed.binding();
    var pin = typed.pin();
    var proofs = pin.proofs();
    var policy = typed.policy();
    var receipt = typed.receipt();
    validate(basis,false,false);
    var profile = new RowModelProfile(basis,Map.of("titolo",cells,"sigla",typed.keys()));
    CsvReaderBinding.Receipts receipts = (id,digest) -> {
      assertThat(id).isEqualTo(receipt);
      assertThat(digest).isEqualTo("f".repeat(64));
      return b;
    };
    var group = new RowModelGateway.Selectors(pin.practice(),"a".repeat(64),UUID.randomUUID(),3);
    var selected = CsvReaderBinding.bind(profile,pin,receipts,policy,generation,group);
    b.put("rules",AssessmentRules.COLUMN_VERSION);
    assertThatThrownBy(() -> CsvReaderBinding.bind(profile,pin,receipts,policy,generation,group))
        .isInstanceOf(RowModelRemote.StaleProof.class);
    assertThat(CsvReaderBinding.bind(profile,pin,receipts,policy,generation,group,true)).isEqualTo(selected);
    // The rules for a union keep the same two requirements.
    b.put("rules","d129-assess-v7");
    assertThatThrownBy(() -> CsvReaderBinding.bind(profile,pin,receipts,policy,generation,group))
        .isInstanceOf(RowModelRemote.StaleProof.class);
    assertThat(CsvReaderBinding.bind(profile,pin,receipts,policy,generation,group,true)).isEqualTo(selected);
    b.put("rules","d129-assess-csv-typed-v2");
    assertThat(CsvReaderBinding.bind(profile,pin,receipts,policy,generation,group)).isEqualTo(selected);
    b.put("rules",CsvReaderProofs.RULES);
    for (var other : List.of(new RowModelGateway.Selectors(pin.practice(),"b".repeat(64),group.analysisId(),3),
        new RowModelGateway.Selectors(pin.practice(),group.batchId(),group.analysisId(),4)))
      assertThatThrownBy(() -> CsvReaderBinding.bind(profile,pin,receipts,policy,generation,other))
          .hasMessage(CsvReaderProofs.BINDING);
    profile.verifyReaders(proofs,selected);
    var result = new RowModelRules(typed.index(),profile,typed.manifest()).evaluate(RowModelAssessmentService.binding(basis));
    assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(result.rules()).extracting(RowModelAssessmentService.Rule::code).contains("CSV_READER_PROVEN");
    var complete = basis.deepCopy();
    complete.set("result",JSON.valueToTree(result));
    validate(complete,false,false);
    var fixture = JSON.createObjectNode().put("rulesHash",hash(complete.at("/result/rules")));
    fixture.set("model",complete);
    fixture.set("transport",proofs.transport());
    assertThat(canonical(fixture)+"\n").isEqualTo(Files.readString(Path.of("src/test/resources/discovery/typed-r1.json"),UTF_8));
    checkReceiptRevisions(b, policy, pin, (ObjectNode)proofs.transport(), group);
    var sound = b.deepCopy();
    CsvReaderBinding.Receipts saved = (id,digest) -> b;
    // The proof was true. What it was verified under has changed since, so the column is verified again.
    List<java.util.function.Consumer<ObjectNode>> changes = List.of(
        r -> r.put("rules","an-earlier-version"),
        r -> r.put("pinHash","an-earlier-pin"),
        r -> r.put("mirrorGeneration","an-earlier-mirror"),
        r -> ((ObjectNode)r.get("authority")).put("version",policy.version()-1).put("sha256","b".repeat(64)));
    for (var change : changes) {
      b.setAll(sound.deepCopy());
      change.accept(b);
      assertThatThrownBy(() -> CsvReaderBinding.bind(profile,pin,saved,policy,generation,group))
          .isInstanceOf(RowModelRemote.StaleProof.class);
      // A proof of something else stays refused, whatever has changed.
      ((ObjectNode)b.at("/request/target")).put("ordinal",0);
      assertThatThrownBy(() -> CsvReaderBinding.bind(profile,pin,saved,policy,generation,group))
          .isInstanceOf(IllegalArgumentException.class).hasMessage(CsvReaderProofs.BINDING);
    }
    b.setAll(sound.deepCopy());
    // Any permission of the set, granted to anyone, makes a new version.
    var changed = new DiscoveryAssessmentService.AuthorityGeneration(policy.bundleId(),policy.version()+1,"b".repeat(64));
    assertThatThrownBy(() -> CsvReaderBinding.bind(profile,pin,receipts,changed,generation,group))
        .isInstanceOf(RowModelRemote.StaleProof.class);
    b.set("authority",JSON.valueToTree(changed));
    assertThat(CsvReaderBinding.bind(profile,pin,receipts,changed,generation,group)).isEqualTo(selected);
    var exclude = ((ArrayNode)basis.at("/plan/groups")).addObject().put("action","EXCLUDE").put("id","excluded")
        .put("reason","Excluded by group");
    exclude.putArray("key");
    exclude.putArray("when").addObject().put("field","titolo").putArray("in").add("bad");
    var invalid = population(cells,List.of("-2147483648","bad"));
    assertThatThrownBy(() -> invalid.verifyReaders(proofs,selected)).hasMessage(CsvReaderProofs.MISMATCH);
  }

  @ParameterizedTest
  @CsvSource({"DATE_DMY_V1,22/10/1999,03/04/2026", "DATE_DMY_V1,03/04/2026,05/06/2026", "DATE_DMY_DASH_V1,22-10-1999,03-04-2026"})
  void italianDatesReachR1InTheirOwnContract(String reader, String first, String last) throws Exception {
    var cells = List.of(first,last);
    var typed = typed(CsvReaderProofs.PROOFS_V2,reader,"date",cells);
    var pin = typed.pin();
    var group = new RowModelGateway.Selectors(pin.practice(),"a".repeat(64),UUID.randomUUID(),3);
    CsvReaderBinding.Receipts receipts = (id,digest) -> typed.binding();
    validate(basis,false,false);
    var profile = new RowModelProfile(basis,Map.of("titolo",cells,"sigla",typed.keys()));
    var selected = CsvReaderBinding.bind(profile,pin,receipts,typed.policy(),generation,group);
    assertThat(selected.get("titolo").reader()).isEqualTo(reader);
    profile.verifyReaders(pin.proofs(),selected);
    var result = new RowModelRules(typed.index(),profile,typed.manifest()).evaluate(RowModelAssessmentService.binding(basis));
    assertThat(result.status()).as(result.rules().toString()).isEqualTo(RowModelAssessmentService.Status.PASS);
    // The plan names the contract of the proof.
    var marker = (ObjectNode)basis.at("/evidence/2");
    marker.put("ref",CsvReaderProofs.PROOFS_V1);
    assertThatThrownBy(() -> CsvReaderBinding.bind(new RowModelProfile(basis,Map.of()),pin,receipts,typed.policy(),generation,group))
        .hasMessage(CsvReaderProofs.MISMATCH);
  }

  // The third contract is the second with the permission, written here by hand and not by the code under test.
  private static Sealing partial(boolean value) {
    return (contract,profileHash,ordinal,cells) -> UnreadableCellsTest.seal(contract,profileHash,
        CsvReaderProofs.column(CsvReaderProofs.PROOFS_V2,ordinal,cells).put("partial",ordinal == 1 && value));
  }

  private static List<String> column(String valid, String... others) {
    var cells = new ArrayList<>(Collections.nCopies(300-others.length,valid));
    cells.addAll(List.of(others));
    return cells;
  }

  private RowModelProfile bound(Typed typed, List<String> cells) {
    validate(basis,false,false);
    var pin = typed.pin();
    var profile = new RowModelProfile(basis,Map.of("titolo",cells,"sigla",typed.keys()));
    var selected = CsvReaderBinding.bind(profile,pin,(id,digest) -> typed.binding(),typed.policy(),generation,
        new RowModelGateway.Selectors(pin.practice(),"a".repeat(64),UUID.randomUUID(),3));
    profile.verifyReaders(pin.proofs(),selected);
    return profile;
  }

  private RowModelAssessmentService.Result evaluate(Typed typed, RowModelProfile profile) {
    return new RowModelRules(typed.index(),profile,typed.manifest()).evaluate(RowModelAssessmentService.binding(basis));
  }

  @ParameterizedTest
  @CsvSource({"INTEGER_V1,integer,7,n.d.,-,non rilevato", "DATE_ISO_V1,date,1999-10-22,n.d.,2023-02-29,0000-00-00",
      "DATE_DMY_V1,date,22/10/1999,n.d.,31/02/2026,00/00/0000", "DATE_DMY_DASH_V1,date,22-10-1999,n.d.,31-02-2026,30-02-0000"})
  void aPlanWithAFewUnreadableCellsPasses(String reader, String range, String valid, String a, String b, String c) throws Exception {
    var cells = column(valid,a,b,c);
    var typed = typed(UnreadableCellsTest.V3,reader,range,cells,partial(true));
    var result = evaluate(typed,bound(typed,cells));
    assertThat(result.status()).as(result.rules().toString()).isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(result.rules()).extracting(RowModelAssessmentService.Rule::code).contains("CSV_READER_PROVEN");
  }

  @ParameterizedTest @ValueSource(strings = {CsvReaderProofs.PROOFS_V2,UnreadableCellsTest.V3})
  void withoutThePermissionTheSamePlanIsRefused(String contract) throws Exception {
    var cells = column("22/10/1999","n.d.","31/02/2026","00/00/0000");
    var typed = contract.equals(CsvReaderProofs.PROOFS_V2) ? typed(contract,"DATE_DMY_V1","date",cells)
        : typed(contract,"DATE_DMY_V1","date",cells,partial(false));
    assertThatThrownBy(() -> bound(typed,cells)).hasMessage("TARGET_VALUES_INVALID");
  }

  @Test void aForgedPermissionIsRefusedByTheCells() throws Exception {
    // The counts are those of a partial column. Only the cell tells that it is a date in another form.
    var cells = column("22/10/1999","10/1999");
    var typed = typed(UnreadableCellsTest.V3,"DATE_DMY_V1","date",cells,partial(true));
    assertThatThrownBy(() -> bound(typed,cells)).hasMessage(CsvReaderProofs.MISMATCH);
  }

  @Test void aColumnWithoutThePermissionStillConvertsEveryCell() throws Exception {
    var cells = column("22/10/1999","n.d.");
    var typed = typed(UnreadableCellsTest.V3,"DATE_DMY_V1","date",cells,partial(true));
    var profile = bound(typed,cells);
    assertThat(evaluate(typed,profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    var selection = new CsvReaderBinding.Selection(1,CsvReaderProofs.XSD+"date","titolo","DATE_DMY_V1",false);
    for (var without : List.of(Map.<String,CsvReaderBinding.Selection>of(),Map.of("titolo",selection))) {
      profile.typed = without;
      var result = evaluate(typed,profile);
      assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.BLOCKED);
      assertThat(result.rules()).extracting(RowModelAssessmentService.Rule::code).contains("TARGET_VALUES_INVALID");
    }
  }

  @Test void theIncludedRowsNeedAReadableCell() throws Exception {
    var cells = column("22/10/1999","n.d.","-","n.d.");
    var typed = typed(UnreadableCellsTest.V3,"DATE_DMY_V1","date",cells,partial(true));
    var exclude = ((ArrayNode)basis.at("/plan/groups")).addObject().put("action","EXCLUDE").put("id","excluded")
        .put("reason","Excluded by group");
    var values = exclude.putArray("when").addObject().put("field","titolo").putArray("in").add("22/10/1999");
    var result = evaluate(typed,bound(typed,cells));
    assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.BLOCKED);
    assertThat(result.rules()).extracting(RowModelAssessmentService.Rule::code).contains("VALUE_EVIDENCE_MISSING")
        .doesNotContain("TARGET_VALUES_INVALID");
    // Excluding the unreadable cells leaves an ordinary column.
    values.removeAll().add("n.d.").add("-");
    assertThat(evaluate(typed,bound(typed,cells)).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @Test void anItalianReaderNeverEntersAPracticeOfTheFirstContract() throws Exception {
    var typed = typed(CsvReaderProofs.PROOFS_V1,"DATE_DMY_V1","date",List.of("22/10/1999","03/04/2026"));
    var pin = typed.pin();
    var group = new RowModelGateway.Selectors(pin.practice(),"a".repeat(64),UUID.randomUUID(),3);
    assertThatThrownBy(() -> CsvReaderBinding.bind(new RowModelProfile(basis,Map.of()),pin,(id,digest) -> typed.binding(),
        typed.policy(),generation,group)).hasMessage(CsvReaderProofs.BINDING);
    // Not even as an ordinary reader without a proof.
    ((ObjectNode)basis.at("/plan/leaves/1")).putArray("evidenceRefs").add("file");
    ((ArrayNode)basis.get("evidence")).remove(4);
    assertThatThrownBy(() -> CsvReaderBinding.bind(new RowModelProfile(basis,Map.of()),pin,(id,digest) -> typed.binding(),
        typed.policy(),generation,group)).hasMessage(CsvReaderProofs.BINDING);
  }

  private void checkReceiptRevisions(ObjectNode original, DiscoveryAssessmentService.AuthorityGeneration policy,
      RowModelPins.Pin pin, ObjectNode transport, RowModelGateway.Selectors group) throws Exception {
    var model = basis.deepCopy();
    var copy = transport.deepCopy();
    var projection = (ObjectNode) model.at("/source/projection");
    ((ArrayNode)projection.get("header")).add("second");
    for (String section : List.of("projection", "observed")) {
      var columns = (ObjectNode) model.at("/source/" + section + "/columns");
      columns.set("second", columns.get("titolo").deepCopy());
    }
    var leaf = ((ObjectNode)model.at("/plan/leaves/1")).deepCopy().put("field","second");
    leaf.putArray("evidenceRefs").add("file").add("csv-typed-v1").add("assessment-2").add("reader-2");
    ((ArrayNode)model.at("/plan/leaves")).add(leaf);
    var ref = UUID.randomUUID();
    var evidence = (ArrayNode)model.get("evidence");
    evidence.add(((ObjectNode)evidence.get(3)).deepCopy().put("id","assessment-2").put("ref",ref.toString()));
    var column = ((ObjectNode)copy.at("/columns/1")).deepCopy().put("ordinal",2);
    var digest = hash(column);
    ((ArrayNode)copy.get("columns")).add(column.put("columnHash",digest));
    evidence.add(((ObjectNode)evidence.get(4)).deepCopy().put("id","reader-2").put("detail",digest));
    ((ObjectNode)evidence.get(2)).put("detail",hash(copy));
    var first = original.deepCopy();
    ((ObjectNode)first.at("/request/target/transform/args")).put("proofHash",hash(copy));
    ((ObjectNode)first.at("/result/evidence/0/details")).put("proofHash",hash(copy));
    var second = first.deepCopy();
    ((ObjectNode)second.at("/request/target")).put("ordinal",2);
    ((ObjectNode)second.at("/result/evidence/0")).put("ordinal",2);
    ((ObjectNode)second.at("/result/evidence/0/details")).put("columnHash",digest);
    var profile = new RowModelProfile(model, Map.of());
    var current = new RowModelPins.Pin(pin.source(),pin.digest(),pin.practice(),pin.asset(),pin.fileHash(),
        1,null,new CsvReaderProofs(copy,hash(copy)));
    CsvReaderBinding.Receipts receipts = (id,h) -> ref.equals(id) ? second : first;
    assertThat(CsvReaderBinding.bind(profile,current,receipts,policy,generation,group)).hasSize(2);
    var request = (ObjectNode)second.get("request");
    for (String invalid : List.of("4", "-1", "3.0", "\"3\"", "9223372036854775808", "null")) {
      request.set("expectedRevision", JSON.readTree(invalid));
      assertThatThrownBy(() -> CsvReaderBinding.bind(profile,current,receipts,policy,generation,group))
          .as("expectedRevision=%s",invalid).hasMessage(CsvReaderProofs.BINDING);
    }
    request.remove("expectedRevision");
    assertThatThrownBy(() -> CsvReaderBinding.bind(profile,current,receipts,policy,generation,group))
        .hasMessage(CsvReaderProofs.BINDING);
  }

  @ParameterizedTest
  @CsvSource({"false,,false", "false,1,false", "false,2,false", "false,3,false", "true,,false", "true,1,false",
      "true,2,false", "true,3,false", "true,,true", "true,1,true", "true,2,true", "true,3,true"})
  void csvAssessmentAndRedelivery(boolean codes, String readers, boolean joint) throws Exception {
    csvAssessmentAndRedelivery(codes,readers,joint,false);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.NullSource
  @org.junit.jupiter.params.provider.ValueSource(strings={"1","2","3"})
  void thirdAssessmentAndRedelivery(String readers) throws Exception {
    csvAssessmentAndRedelivery(true,readers,true,true);
  }

  private void csvAssessmentAndRedelivery(boolean codes, String version, boolean joint, boolean third) throws Exception {
    boolean readers = version != null;
    String contract = "ouf.csv-reader-proofs.v"+(readers ? version : 1);
    basis = read(Files.readAllBytes(Path.of("src/test/resources/discovery/csv-indexed.json")));
    validate(basis, false, true);
    RowModelAssessmentService.binding(basis);
    new RowModelProfile(basis, Map.of());
    var invalid = basis.deepCopy();
    ((ObjectNode)invalid.at("/source/observed/columns/finitura")).remove("nullCount");
    assertThatIllegalArgumentException().isThrownBy(() -> validate(invalid,false,true)).withMessage("CODELIST_MODEL");
    tenant = basis.get("tenant").asText();
    var leaf = (ObjectNode)basis.at("/plan/leaves/1");
    var target = (ObjectNode)leaf.get("target");
    if (!codes) {
      leaf.remove(List.of("codelist","valueMapRef"));
      leaf.put("reader","IDENTITY");
      target.put("role","PROPERTY");
      ((ObjectNode)basis.get("plan")).putArray("valueMaps");
    }
    // The sample contains only the basis. Supply a matching mirror and recompute statistics for test pages.
    var view = publishCsvCatalog(codes);
    var transport = JSON.createObjectNode().put("contract",contract).put("rowCount",24);
    var page = csvPage();
    String profile = source.profileHash();
    var request = read(command());
    request.set("basis",basis);
    var pin = technicalPin(request).put("accessPolicyRef",RowModelLocalKey.POLICY);
    if (readers) {
      ((ObjectNode)basis.at("/evidence/0")).set("detail",pin.get("fileHash"));
      request.put("batchId","b".repeat(64)).put("expectedRevision",0);
      for (String key : List.of("fileHash","profileHash","unitProfileRef")) transport.set(key,pin.get(key));
      transport.putArray("columns");
      if (version.equals("3")) transport.putObject("partialRule").put("minReadablePerMille",990).put("minValues",100);
      Sealing sealing = version.equals("3") ? partial(false) : CsvReaderProofs::sealed;
      for (String field : strings(basis.at("/source/projection/header"))) transport.withArray("columns").add(
          sealing.column(contract,profile,transport.get("columns").size(),strings(page.at("/columns/"+field))));
      pin.set("readerProofs",transport);
      pin.putObject("typedColumns").put("contract",contract).put("proofHash",hash(transport));
      ((ArrayNode)basis.get("evidence")).addObject().put("id",CsvReaderBinding.MARKER).put("kind","DECLARED")
          .put("ref",contract).put("detail",hash(transport));
    }
    var group = RowModelPins.modelSelectors(request);
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    when(db.update(anyString(),any(Object[].class))).thenReturn(1);
    var pins = spy(new RowModelPins(tenant,catalog,owner,db,java.time.Clock.systemUTC(),RowModelLimits.CONTRACT,readers,codes));
    CodelistV2Exchange exchange = null;
    if (joint) {
      var f = new CodelistV2ExchangeTest();
      if (third) f.useThird();
      request.set("extensions",f.request.get("extensions"));
      pin.set("extensions",f.owner.get("extensions"));
      pin.put("practiceState","DRAFT").put("generation",CodelistEvidenceReader.generation(view));
      var saved = jointModel(f,view,request.get("practiceRef").asText(),false);
      String attestation = CodelistV2Exchange.attestation(f.request);
      pin.putArray("evidenceHashes").add(attestation);
      var ref = leaf.at("/codelist/verification/assessmentRef").asText();
      doReturn(new RowModelPins.Membership(group,Map.of(ref,attestation))).when(pins).membership(any());
      when(store.load(eq(tenant),eq(RowModelPins.stableDigest(pin)),isNull(),eq(UUID.fromString(ref)))).thenReturn(saved);
      when(owner.verificationPinV2(eq(source.profileId()),eq(1),any(),eq(group))).thenAnswer(call -> bytes(pin));
      exchange = new CodelistV2Exchange((t,v,p,r) -> List.of(f.fixture.base),db,CodelistV2Identities.NONE,third);
    } else if (codes) {
      request.putArray("extensions").add(CODELIST);
      pin.putArray("extensions").add(CODELIST);
      pin.put("practiceState","DRAFT").put("generation",CodelistEvidenceReader.generation(view));
      pin.putArray("evidenceHashes").add(profile);
      var ref = leaf.at("/codelist/verification/assessmentRef").asText();
      doReturn(new RowModelPins.Membership(group,Map.of(ref,profile))).when(pins).membership(any());
      var saved = JSON.createObjectNode();
      saved.set("descriptor",basis.at("/plan/valueMaps/0"));
      saved.set("candidate",leaf.get("codelist"));
      saved.putObject("receipt").put("practiceRef",request.get("practiceRef").asText()).put("profileHash",profile)
          .put("sourceId",source.sourceId()).put("analysisId",request.get("analysisId").asText())
          .put("revision",basis.get("revision").asInt()).put("catalogHash",view.catalog().hash())
          .put("generation",CodelistEvidenceReader.generation(view)).putObject("rows").put("total",24);
      when(store.load(eq(tenant),eq(RowModelPins.stableDigest(pin)),isNull(),eq(UUID.fromString(ref)))).thenReturn(saved);
    }
    String digest = codes ? RowModelPins.stableDigest(pin) : hash(pin);
    when(db.queryForList(contains("pin_hash from"),eq(String.class),eq(tenant),eq(digest))).thenReturn(List.of(digest));
    if (readers || codes) when(owner.verificationPin(eq(source.profileId()),eq(1),any(),eq(group)))
        .thenAnswer(call -> bytes(pin));
    else when(owner.pin(source.profileId(),1)).thenReturn(bytes(pin));
    var config = new RowModelNegotiation(true,List.of(),false,codes,List.of(),readers);
    var service = new RowModelRemote(catalog,owner,config,store,csv,pins);
    if (joint) service.enable(exchange);
    else if (readers) rejectInvalidReaderCommands(request,pin,service,pins,codes);

    when(csv.admit(any(),any(),any(),any())).thenAnswer(call -> new RowModelCsvStore.Progress(
        RowModelCsvStore.Phase.READING,new RowModelCsvStore.Claim(call.getArgument(1,RowModelCsvStore.Review.class).scope(),
        call.getArgument(2),UUID.randomUUID(),1,java.time.Instant.MAX,new RowModelCsvStore.Cursor(0,0,0)),null,null));
    when(csv.attempt(any(),any())).thenAnswer(call -> call.getArgument(1,java.util.function.Supplier.class).get());
    when(owner.csvEvidence(any())).thenAnswer(call -> {
      var query = read(call.getArgument(0));
      assertThat(RowModelPins.modelSelectors(query)).isEqualTo(group);
      assertThat(query.has("extensions")).isEqualTo(codes);
      return bytes(page);
    });
    doAnswer(call -> {
      var delivery = new RowModelCsvStore.Delivery(call.getArgument(0),call.getArgument(1),call.getArgument(2),null);
      if (readers) when(csv.due(codes,true)).thenReturn(delivery);
      else when(csv.due(codes)).thenReturn(delivery);
      return null;
    }).when(csv).sending(any(),any(),any(),any());
    when(owner.attest(any())).thenAnswer(call -> {
      sent = read(call.getArgument(0));
      assertThat(RowModelPins.modelSelectors(sent)).isEqualTo(group);
      assertThat(sent.get("extensions")).isEqualTo(request.get("extensions"));
      return bytes(ack());
    });
    service.assess(bytes(request),tenant,id -> {});
    var first = sent;
    var restart = new RowModelRemote(catalog,owner,config,store,csv,pins);
    if (joint) restart.enable(exchange);
    restart.deliverPending(actor -> id -> {});
    verify(owner,times(2)).attest(any());
    assertThat(sent).isEqualTo(first);
    if (readers && !codes) {
      var pending = csv.due(false,true);
      var changed = first.deepCopy().put("expectedRevision",1);
      when(owner.verificationPin(eq(source.profileId()),eq(1),any(),eq(RowModelPins.modelSelectors(changed))))
          .thenReturn(bytes(pin));
      when(csv.due(false,true)).thenReturn(new RowModelCsvStore.Delivery(pending.claim(),pending.review(),bytes(changed),null));
      assertThatThrownBy(() -> service.deliverPending(actor -> id -> {})).isInstanceOf(RowModelRemote.Stale.class);
      verify(owner,times(2)).attest(any());
    }
    assertThat(sent.at("/model/result/status").asText()).as(sent.at("/model/result/rules").toString()).isEqualTo("PASS");
  }

  private RowModelCatalog.View publishCsvCatalog(boolean codes) throws Exception {
    var ttl = """
        @prefix : <https://w3id.org/italia/onto/BancoSintetico/> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
        :Campione a owl:Class .
        :identificativo a owl:DatatypeProperty ; rdfs:domain :Campione ; rdfs:range xsd:string .
        :denominazione a owl:DatatypeProperty ; rdfs:domain :Campione ; rdfs:range xsd:string .
        <http://www.w3.org/2004/02/skos/core#Concept> a owl:Class .
        :finitura rdfs:domain :Campione ;
        """ + (codes ? "a owl:ObjectProperty ; rdfs:range <http://www.w3.org/2004/02/skos/core#Concept> ."
            : "a owl:DatatypeProperty ; rdfs:range xsd:string .");
    var publication = (ObjectNode)basis.get("catalog");
    var document = publication.deepCopy().put("turtle",ttl);
    document.remove("hash");
    document.putArray("valueMaps");
    publication.put("hash",hash(document));
    var view = new RowModelCatalog.View(JSON.treeToValue(publication,RowModelCatalog.Catalog.class),generation);
    var evaluator = new RowModelAssessmentService(RowModelMirror.synthetic(ttl,generation),hash(document));
    var active = new RowModelCatalog.Release(null,view,bytes(document),evaluator);
    when(catalog.snapshot()).thenReturn(active);
    return view;
  }

  private ObjectNode csvPage() {
    var page = JSON.createObjectNode().put("offset",0).putNull("nextOffset");
    page.putArray("notRecords");
    var columns = page.putObject("columns");
    for (String field : strings(basis.at("/source/projection/header"))) {
      var values = columns.putArray(field);
      var counts = new TreeMap<String,Integer>();
      for (int i=0; i<24; i++) {
        String cell = field + (field.equals("finitura") ? i%5 : i);
        counts.merge(cell,1,Integer::sum);
        values.add(cell);
      }
      ((ObjectNode)basis.at("/source/observed/columns/"+field)).put("distinctCount",counts.size())
          .put("frequenciesHash",hash(JSON.valueToTree(counts)));
    }
    String profile = hash(basis.get("source"));
    page.put("profileHash",profile);
    source = new RowModelNegotiation.Source(basis.at("/source/sourceId").asText(),
        UUID.fromString(basis.at("/source/unitProfileRef/profileId").asText()),1,"table:0",
        basis.at("/source/unitProfileRef/schemaHash").asText(),profile,
        List.of(V2,"ouf.mapping-bundle.v1","ouf.lot-outcome.v1"),List.of(),List.of(),List.of());
    return page;
  }

  private void rejectInvalidReaderCommands(ObjectNode request, ObjectNode pin, RowModelRemote service,
      RowModelPins pins, boolean codes) {
    for (String key : List.of("batchId","expectedRevision")) {
      var partial = request.deepCopy();
      partial.remove(key);
      assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(partial),tenant,id -> {}));
    }
    for (var bad : List.of(request.deepCopy().put("expectedRevision",-1),
        request.deepCopy().put("expectedRevision",4294967296L), request.deepCopy().put("expectedRevision","0"),
        request.deepCopy().putNull("expectedRevision"), request.deepCopy().put("batchId","B".repeat(64)),
        request.deepCopy().put("analysisId",UUID.randomUUID().toString()),request.deepCopy().put("extra",1))) {
      assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(bad),tenant,id -> {}));
    }
    var disabled = new RowModelRemote(catalog,owner,
        new RowModelNegotiation(true,List.of(),false,codes,List.of()),store,csv,pins);
    assertThatIllegalArgumentException().isThrownBy(() -> disabled.assess(bytes(request),tenant,id -> {}));
    if (codes) {
      var different = request.deepCopy().put("expectedRevision",1);
      assertThatExceptionOfType(SecurityException.class).isThrownBy(() -> service.assess(bytes(different),tenant,id -> {}));
    } else {
      var marker = pin.remove("typedColumns");
      var proof = pin.remove("readerProofs");
      assertThatIllegalArgumentException().isThrownBy(() -> service.assess(bytes(request),tenant,id -> {}))
          .withMessage(CsvReaderProofs.BINDING);
      pin.set("typedColumns",marker);
      pin.set("readerProofs",proof);
    }
    verifyNoInteractions(csv);
  }

  @Test void readerSwitchPreservesHistoricalPinBytes() throws Exception {
    prepare("casi-riferimento/csv");
    var command = read(command());
    var technical = technicalPin(command);
    var original = bytes(technical);
    when(owner.pin(source.profileId(),source.profileVersion())).thenAnswer(call -> bytes(technical));
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    when(db.update(anyString(),any(Object[].class))).thenReturn(1);
    var pins = new RowModelPins(tenant,catalog,owner,db,java.time.Clock.systemUTC());
    var historical = pins.model(command,release,id -> {});
    assertThat(historical.digest()).isEqualTo(hash(read(original)));
    assertThat(bytes(technical)).isEqualTo(original);
    assertThat(historical.proofs()).isNull();
    technical.putObject("typedColumns").put("contract",CsvReaderProofs.PROOFS_V1);
    assertThatThrownBy(() -> pins.model(command,release,id -> {})).hasMessage("CSV_TYPED_NOT_NEGOTIATED");
    verify(owner,never()).attest(any());
  }

  @Test void readerBudgetIncludesOperationTimeAndOnlyTransientCauses() {
    var deadline = java.time.Instant.parse("2026-12-22T11:00:00Z");
    var claim = new RowModelCsvStore.Claim("scope","csv-reader-v1:test",UUID.randomUUID(),127,deadline,
        new RowModelCsvStore.Cursor(1,512,1024));
    assertThat(CsvReaderRecovery.exhausted(claim,deadline.minusSeconds(1))).isFalse();
    assertThat(CsvReaderRecovery.exhausted(claim,deadline)).isTrue();
    assertThat(RowModelFailure.readerRetry(new SecurityException())).isNull();
    assertThat(RowModelFailure.readerRetry(new RowModelGateway.Rejected(RowModelGateway.Denial.REVOKED))).isNull();
    assertThat(RowModelFailure.readerRetry(new RowModelGateway.Unavailable(java.time.Duration.ZERO,"PROVIDER_UNKNOWN"))
        .dependency()).isEqualTo("EVIDENCE");
    assertThat(RowModelFailure.readerRetry(new RowModelGateway.Unavailable(java.time.Duration.ZERO,"HTTP_503","PIN"))
        .dependency()).isEqualTo("PIN");
  }

  @Test void onboardingReaders() throws Exception {
    assertThat(new RowModelNegotiation(true,List.of()).csvReaderProofsV1()).isFalse();
    var root = Path.of("contracts",CsvReaderProofs.PROOFS_V1);
    var vector = read(Files.readAllBytes(root.resolve("01.json")));
    var expected = read(Files.readAllBytes(root.resolve("impronte.json")));
    var s = vector.get("transport");
    assertThat(hash(s)).isEqualTo(expected.get("proofHash").asText());
    assertThat(hash(vector.get("proofs"))).isEqualTo(expected.get("fullHash").asText());
    var pin = JSON.createObjectNode();
    for (String key : List.of("fileHash","profileHash","unitProfileRef")) pin.set(key,s.get(key));
    pin.set("readerProofs",s);
    pin.putObject("typedColumns").put("contract",CsvReaderProofs.PROOFS_V1).put("proofHash",hash(s));
    var proofs = CsvReaderProofs.from(pin, RowModelLimits.CONTRACT);
    var numbers = Arrays.asList("-7","+12",null,"42");
    proofs.verify(0,numbers);
    proofs.verify(1,List.of("2024-02-29","2023-12-31","2025-01-01"," "));
    proofs.verify(2,List.of("0012","0007","0","0099"));
    proofs.verify(3,Collections.nCopies(4,null));
    assertThatThrownBy(() -> proofs.verify(1,numbers)).hasMessage(CsvReaderProofs.MISMATCH);
    assertThatThrownBy(() -> proofs.verify(0,Arrays.asList("-7","+12",null,"bad"))).hasMessage(CsvReaderProofs.MISMATCH);
    ((ObjectNode) s.at("/columns/0/INTEGER_V1")).put("invalidCount",1);
    assertThatThrownBy(() -> CsvReaderProofs.from(pin,RowModelLimits.CONTRACT)).hasMessage(CsvReaderProofs.MISMATCH);
  }

  @BeforeEach void checkBeforeDispatch() {
    doCallRealMethod().when(owner).pin(any(), anyInt(), any(), anyBoolean());
    doCallRealMethod().when(owner).csvEvidence(any(), any());
    doCallRealMethod().when(owner).attest(any(), any());
  }
  private final RowModelProofs store = mock(RowModelProofs.class);
  private final RowModelCsvStore csv = mock(RowModelCsvStore.class);
  private final Set<String> persisted = new HashSet<>();
  private RowModelRemote remote;
  private RowModelNegotiation.Source source;
  private ObjectNode proof;
  private ObjectNode basis, expected, sent;
  private String tenant;
  private int pages;

  static ObjectNode vector(String file) throws Exception {
    return read(Files.readAllBytes(ROOT.resolve(file + ".json")));
  }

  @BeforeAll static void verifyInventoryBeforeBuildingIndex() throws Exception {
    RowModelParity.inventory();
    manifest = vector("catalogo");
    generation = vector("esempi/bundle-attesa").get("generation").asText();
    var mirror = RowModelMirror.synthetic(manifest.get("turtle").asText(), generation);
    var pin = new RowModelCatalog.Catalog(manifest.get("version").asText(),
        UUID.fromString(manifest.get("publicationSetId").asText()), hash(manifest));
    release = new RowModelCatalog.Release(null, new RowModelCatalog.View(pin, generation), bytes(manifest),
        new RowModelAssessmentService(mirror, pin.hash()));
  }

  private static byte[] bytes(JsonNode value) { return canonical(value).getBytes(UTF_8); }

  private void prepare(String name) throws Exception {
    var input = vector(name);
    basis = input.has("model") ? (ObjectNode) input.get("model") : input;
    expected = (ObjectNode) basis.remove("result");
    tenant = basis.get("tenant").asText();
    when(catalog.snapshot()).thenReturn(release);
    var sample = vector("casi-riferimento/prima").at("/model/plan/leaves/1");
    var list = sample.get("codelist");
    var policy = new RowModelNegotiation.Classification(hash(manifest), generation, sample.get("field").asText(),
        list.get("propertyIri").asText(), list.get("rangeIri").asText(), sample.get("valueMapRef").asText(),
        list.get("branch").asText(), list.get("level").asText(), list.get("edition").asText(),
        list.get("period").asText(), "/nome", list.get("evidenceRef").asText(), List.of(), null);
    var lists = vector("casi-riferimento/liste").get("model");
    var shared = new RowModelNegotiation.SharedList(lists.at("/plan/leaves/1/field").asText(),
        lists.at("/plan/leaves/1/nativeList/scope").asText(), hash(lists.at("/evidence/1")));
    source = new RowModelNegotiation.Source(basis.at("/source/sourceId").asText(),
        UUID.fromString(basis.at("/source/unitProfileRef/profileId").asText()), 1,
        basis.at("/source/unitProfileRef/unitRef").asText(), basis.at("/source/unitProfileRef/schemaHash").asText(),
        hash(basis.get("source")), List.of(V2, "ouf.mapping-bundle.v1", "ouf.lot-outcome.v1"), List.of(policy), List.of(shared), List.of());
    remote = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of(source)), store, csv);
    doCallRealMethod().when(csv).attempt(any(), any());
    // The real window of an attempt needs the real clock of the store.
    org.springframework.test.util.ReflectionTestUtils.setField(csv, "clock", java.time.Clock.systemUTC());
    when(csv.open(any(), any())).thenReturn(new RowModelCsvStore.Claim("scope", "pin", UUID.randomUUID(), 1,
        java.time.Instant.MAX, new RowModelCsvStore.Cursor(0, 0, 0)));
    when(store.save(eq(tenant), any())).thenAnswer(call -> {
      proof = call.getArgument(1, ObjectNode.class);
      assertThat(proof.has("values")).isFalse();
      persisted.add(hash(proof));
      return list.get("assessmentRef").asText();
    });
    when(store.find(eq(tenant), any())).thenAnswer(call -> {
      if (!persisted.contains(hash(call.getArgument(1, ObjectNode.class)))) throw new RowModelRemote.Stale();
      return list.get("assessmentRef").asText();
    });
    when(owner.attest(any())).thenAnswer(call -> {
      sent = read(call.getArgument(0, byte[].class));
      assertThat(sent.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
          "practiceRef", "analysisId", "expectedVersion", "model", "manifest", "generation");
      assertThat(sent.get("manifest")).isEqualTo(manifest);
      assertThat(sent.get("generation").asText()).isEqualTo(generation);
      assertThat(sent.at("/model/result").has("approval")).isFalse();
      assertThat(sent.at("/model/result/binding")).isEqualTo(expected.get("binding"));
      return bytes(ack());
    });
    if (input.at("/input/csv").isTextual()) {
      evidenceFrom(input.at("/input/csv").asText());
    }
  }

  static List<org.apache.commons.csv.CSVRecord> evidenceRows(String raw, JsonNode source) throws Exception {
    assertThat("sha256:" + SemanticReadService.definitionSha256(raw)).isEqualTo(source.at("/observed/fileHash").asText());
    String text = raw.startsWith("\ufeff") ? raw.substring(1) : raw;
    var format = org.apache.commons.csv.CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true)
        .setIgnoreEmptyLines(false).setQuote('"').setDelimiter(source.at("/projection/delimiter").asText()).get();
    try (var parser = format.parse(new java.io.StringReader(text))) {
      assertThat(parser.getHeaderNames()).isEqualTo(strings(source.at("/projection/header")));
      var records = parser.getRecords();
      assertThat(records).hasSize(source.at("/observed/rowCount").asInt())
          .allMatch(org.apache.commons.csv.CSVRecord::isConsistent);
      return records;
    }
  }

  static ObjectNode evidencePage(JsonNode basis, List<org.apache.commons.csv.CSVRecord> records, ObjectNode request) {
    assertThat(request.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
        "practiceRef", "analysisId", "expectedVersion", "profileHash", "offset", "limit");
    assertThat(request.get("analysisId")).isEqualTo(basis.get("analysisId"));
    assertThat(request.get("practiceRef").asText()).isEqualTo(UUID.fromString(request.get("practiceRef").asText()).toString());
    assertThat(request.get("expectedVersion").isIntegralNumber()).isTrue();
    assertThat(request.get("limit").asInt()).isBetween(1, RowModelLimits.CONTRACT.pageRows());
    assertThat(request.get("profileHash").textValue()).isEqualTo(hash(basis.get("source")));
    int offset = request.get("offset").asInt();
    var page = JSON.createObjectNode().put("offset", offset).put("profileHash", hash(basis.get("source")));
    var columns = page.putObject("columns");
    var row = records.get(offset).toMap();
    for (var leaf : basis.at("/plan/leaves")) if (RowModelProfile.include(leaf)) {
      String field = leaf.get("field").asText();
      String value = row.get(field);
      columns.putArray(field).add(value.isEmpty() ? null : value);
    }
    page.putArray("notRecords");
    if (offset + 1 == records.size()) page.putNull("nextOffset");
    else page.put("nextOffset", offset + 1);
    return page;
  }

  private void evidenceFrom(String text) throws Exception {
    var rows = evidenceRows(text, basis.get("source"));
    doAnswer(call -> {
      var request = read(call.getArgument(0, byte[].class));
      assertThat(request.get("offset").asInt()).isEqualTo(pages++);
      return bytes(evidencePage(basis, rows, request));
    }).when(owner).csvEvidence(any());
  }

  private ObjectNode ack() {
    var ack = JSON.createObjectNode().put("version", 4).put("state", sent.at("/model/result/status").asText())
        .put("receiptRef", UUID.randomUUID().toString());
    ack.putObject("next").put("contract", "ouf.next-step.v1").put("action", "DONE")
        .put("reasonCode", "ROW_MODEL_RECORDED").put("outcome", "SUCCEEDED").put("userMessage", "Verifica registrata.");
    return ack;
  }

  private byte[] command() {
    var request = JSON.createObjectNode().put("practiceRef", UUID.randomUUID().toString()).put("expectedVersion", 3);
    request.set("analysisId", basis.get("analysisId"));
    request.set("basis", basis);
    return bytes(request);
  }

  private ObjectNode codes() {
    var leaf = basis.at("/plan/leaves/1");
    var request = JSON.createObjectNode().put("sourceId", basis.at("/source/sourceId").asText())
        .put("profileHash", hash(basis.get("source"))).put("generation", generation)
        .put("field", leaf.get("field").asText());
    for (String key : List.of("propertyIri", "criterion", "period")) request.set(key, leaf.get("codelist").get(key));
    for (String key : List.of("analysisId", "catalog")) request.set(key, basis.get(key));
    var values = request.putArray("values");
    for (var value : basis.at("/source/projection/document/properties/tono/enum"))
      values.addObject().set("code", value);
    return request;
  }

  private ObjectNode assess() { return remote.assess(command(), tenant, id -> {}); }

  @Test void missingDraftAuthorityCannotStartPinOrCodelistResolution() throws Exception {
    prepare("casi-riferimento/esclusione");
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var pins = new RowModelPins(tenant, catalog, owner, db, java.time.Clock.systemUTC());
    var dynamic = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of()), store, csv, pins);
    RowModelRemote.Authority denied = id -> { throw new SecurityException(); };
    var command = command();
    var lookup = JSON.createObjectNode().put("sourceId", source.sourceId()).put("profileHash", source.profileHash());
    assertThatThrownBy(() -> dynamic.codelist(bytes(lookup), tenant, denied)).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> dynamic.assess(command, tenant, denied)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(owner, db, store, csv);
  }

  @Test void firstDiscoverySeedsCodelistOnlyFromCurrentPinBeforeReview() throws Exception {
    prepare("casi-riferimento/esclusione");
    var pin = technicalPin(read(command()));
    var profile = new TableDiscovery.Profile(source.profileId().toString(), source.profileVersion(), source.unitRef(),
        source.schemaHash().substring(7), source.profileHash().substring(7));
    String catalogHash = release.view().catalog().hash().substring(7);
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var pins = new RowModelPins(tenant, catalog, owner, db, java.time.Clock.systemUTC());
    var dynamic = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of()), store, csv, pins);
    var policy = source.classifications().getFirst();
    var request = JSON.createObjectNode().put("sourceId", source.sourceId()).put("profileHash", source.profileHash())
        .put("generation", generation).put("field", policy.field()).put("criterion", "NOTATION")
        .put("propertyIri", policy.propertyIri()).put("period", policy.period());
    for (String key : List.of("analysisId", "catalog")) request.set(key, basis.get(key));
    request.putArray("values").addObject().put("code", UUID.randomUUID().toString()).put("count", 1);
    RowModelRemote.Authority grant = id -> assertThat(id).isEqualTo(source.sourceId());
    assertThatThrownBy(() -> dynamic.codelist(bytes(request), tenant, grant)).isInstanceOf(SecurityException.class);
    verifyNoInteractions(owner, store, csv);

    var row = mock(java.sql.ResultSet.class);
    when(row.getObject(1, UUID.class)).thenReturn(source.profileId());
    when(row.getInt(2)).thenReturn(source.profileVersion());
    when(row.getObject(3, UUID.class)).thenReturn(UUID.fromString(pin.get("practiceRef").asText()));
    var seeded = new java.util.concurrent.atomic.AtomicBoolean();
    when(db.update(anyString(), any(Object[].class))).thenAnswer(call -> {
      assertThat(call.getArguments()).containsSequence(tenant, source.sourceId(), source.profileHash(),
          source.profileId(), source.profileVersion(), UUID.fromString(pin.get("practiceRef").asText()));
      seeded.set(true);
      return 1;
    });
    when(db.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq(tenant), eq(source.sourceId()),
        eq(source.profileHash()))).thenAnswer(call -> seeded.get()
            ? List.of(call.getArgument(1, org.springframework.jdbc.core.RowMapper.class).mapRow(row, 0)) : List.of());
    when(db.queryForList(anyString(), eq(String.class), eq(tenant), eq(hash(pin)))).thenReturn(List.of(hash(pin)));
    when(owner.pin(source.profileId(), source.profileVersion())).thenReturn(
        bytes(pin.deepCopy().put("generation", UUID.randomUUID().toString())), bytes(pin));
    assertThatThrownBy(() -> pins.discovery(tenant, profile, catalogHash)).isInstanceOf(RowModelRemote.Stale.class);
    assertThat(seeded).isFalse();
    pins.discovery(tenant, profile, catalogHash);
    assertThat(seeded).isTrue();
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    doAnswer(call -> {
      calls.incrementAndGet();
      return bytes(pin);
    }).when(owner).pin(source.profileId(), source.profileVersion());
    assertThatThrownBy(() -> dynamic.codelist(bytes(request), tenant, id -> {
      if (calls.get() == 2) throw new SecurityException();
    })).isInstanceOf(SecurityException.class);
    verifyNoInteractions(store);
    var result = dynamic.codelist(bytes(request), tenant, grant);
    assertThat(result.hasNonNull("assessmentRef")).isTrue();
    verify(owner, times(6)).pin(source.profileId(), source.profileVersion());
    verifyNoInteractions(csv);
    verify(owner, never()).csvEvidence(any());
    verify(owner, never()).attest(any());
  }

  private ObjectNode technicalPin(ObjectNode request) {
    var pin = JSON.createObjectNode().put("tenant", tenant).put("sourceId", source.sourceId())
        .put("practiceRef", request.path("practiceRef").asText()).put("assetId", UUID.randomUUID().toString())
        .put("profileHash", source.profileHash()).put("fileHash", basis.at("/source/observed/fileHash").asText())
        .put("generation", generation).put("version", 1).put("state", "ACTIVE")
        .put("eligibleFrom", java.time.Instant.EPOCH.toString());
    pin.set("unitProfileRef", basis.at("/source/unitProfileRef"));
    pin.set("catalog", basis.get("catalog"));
    pin.set("contracts", JSON.valueToTree(source.contracts()));
    pin.set("classifications", JSON.valueToTree(source.classifications()));
    pin.putArray("sharedLists");
    pin.putArray("points");
    return pin;
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void swappedSourceOrRevocationDuringPinLeavesNoLocatorOrCheckpoint(boolean swap) throws Exception {
    prepare("casi-riferimento/esclusione");
    var request = read(command());
    var pin = technicalPin(request);
    if (swap) pin.put("sourceId", UUID.randomUUID().toString());
    var resolved = new java.util.concurrent.atomic.AtomicBoolean();
    when(owner.pin(source.profileId(), source.profileVersion())).thenAnswer(call -> {
      resolved.set(true);
      return bytes(pin);
    });
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var pins = new RowModelPins(tenant, catalog, owner, db, java.time.Clock.systemUTC());
    var dynamic = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of()), store, csv, pins);
    assertThatThrownBy(() -> dynamic.assess(bytes(request), tenant, id -> {
      if (!swap && resolved.get()) throw new SecurityException();
    })).isInstanceOf(SecurityException.class);
    assertThat(resolved).isTrue();
    verifyNoInteractions(db, csv, store);
    verify(owner, never()).csvEvidence(any());
    verify(owner, never()).attest(any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"casi-riferimento/array", "casi-riferimento/array-errore", "casi-riferimento/prima",
      "casi-riferimento/rettifica", "casi-riferimento/attesa", "casi-riferimento/esclusione", "casi-riferimento/liste",
      "casi-riferimento/csv", "casi-riferimento/csv-errore", "casi-riferimento/decimali", "esempi/numero", "esempi/composizione"})
  void ownerRoundTrip(String name) throws Exception {
    prepare(name);
    if (!basis.at("/plan/valueMaps").isEmpty()) {
      assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
      var assessment = remote.codelist(bytes(codes()), tenant, id -> {});
      assertThat(canonical(assessment.at("/candidate/codelist"))).isEqualTo(canonical(basis.at("/plan/leaves/1/codelist")));
      assertThat(assessment.at("/candidate/valueMap")).isEqualTo(basis.at("/plan/valueMaps/0"));
    }
    if (name.endsWith("/liste")) {
      assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("LIST_TARGET");
      verify(owner, never()).attest(any());
      return;
    }
    var response = assess();
    assertThat(response.size()).isEqualTo(3);
    assertThat(response.has("next")).isFalse();
    assertThat(response.path("state").asText()).isEqualTo(name.endsWith("attesa")
        ? "VERIFICATO_SU_SCHEMA" : expected.get("status").asText());
    if ("SCHEMA".equals(basis.at("/source/mode").asText())) verify(owner, never()).csvEvidence(any());
    else assertThat(pages).isEqualTo(2);
    for (var rule : expected.get("rules")) if (!"PASS".equals(rule.get("status").asText()))
      assertThat(sent.at("/model/result/rules").findValuesAsText("code")).contains(rule.get("code").asText());
    if (name.startsWith("casi-riferimento/")) {
      RowModelParity.compare("v2", name.substring(name.indexOf('/') + 1), vector(name), sent.at("/model/result"));
    } else assertThat(sent.at("/model/result/rules").findValuesAsText("status")).doesNotContain("FAIL");
  }

  @ParameterizedTest
  @ValueSource(strings = {"ambigui","residui","v1","lettore","mix","dipendenza","ambito","copertura","decimale","passo","input"})
  void rejectsBadPlans(String name) throws Exception {
    prepare("esempi/no-" + name);
    if (name.equals("copertura")) remote.codelist(bytes(codes()), tenant, id -> {});
    var reason = vector("esempi/motivi").path("no-" + name + ".json").get("error").asText();
    var failure = Assertions.assertThrows(IllegalArgumentException.class, this::assess);
    assertThat(failure).as(name).isNotNull();
    if (reason.equals("SCHEMA")) assertThat(failure.getMessage()).startsWith("$");
    else assertThat(failure.getMessage()).isEqualTo(reason);
    if (name.equals("ambigui") || name.equals("residui"))
      assertThat(failure.getMessage()).isEqualTo("$.plan.leaves[1].codelist."
          + (name.equals("ambigui") ? "ambiguous" : "unmatched") + ":const");
    verify(owner, never()).attest(any());
  }

  @Test void invalidDependentNodeOrMissingColumnCannotBeApproved() throws Exception {
    prepare("casi-riferimento/csv");
    var leaves = (ArrayNode) basis.at("/plan/leaves");
    leaves.remove(1);
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("LEAF_COVERAGE");
    reset(owner, store);
    prepare("casi-riferimento/prima");
    var node = basis.at("/plan/nodes/0/path/0");
    var key = basis.at("/plan/leaves/2/field").asText();
    ((ObjectNode) node).putArray("key").add(key);
    var changed = new RowModelProfile(basis, Map.of()).leaves.get(key);
    ((ObjectNode) changed).put("action", "EXCLUDE");
    assertThatIllegalArgumentException().isThrownBy(() -> new RowModelProfile(basis, Map.of()))
        .withMessage("NODE_KEY");
    verify(owner, never()).attest(any());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void listIdentifierIsConstantOnlyForDynamicCsv(boolean enabled) throws Exception {
    prepare("casi-riferimento/liste");
    var target = (ObjectNode) basis.at("/plan/leaves/1/target");
    ((ObjectNode) basis.at("/plan/roots")).put("dataset", "http://www.w3.org/ns/dcat#Dataset");
    target.put("propertyIri", "http://purl.org/dc/terms/identifier");
    expected.set("binding", JSON.valueToTree(RowModelAssessmentService.binding(basis)));
    var request = command();
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("LIST_TARGET");
    assertThat(dynamic(dynamicPins(request), enabled).assess(request, tenant, id -> {}).path("state").asText())
        .isEqualTo("PASS");
  }

  @ParameterizedTest
  @ValueSource(strings = {"urn:ns:dcterms:identifier", "http://purl.org/dc/terms/title"})
  void changedListCannotUseFixtureOrOtherTerm(String property) throws Exception {
    prepare("casi-riferimento/liste");
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("propertyIri", property);
    ((ObjectNode) basis.at("/plan")).put("grain", "Una riga per modulo.");
    expected.set("binding", JSON.valueToTree(RowModelAssessmentService.binding(basis)));
    var request = command();
    assertThatIllegalArgumentException().isThrownBy(() ->
        dynamic(dynamicPins(request), false).assess(request, tenant, id -> {})).withMessage("LIST_TARGET");
    verify(owner, never()).csvEvidence(any());
  }

  private ObjectNode linked(String reader, String... key) throws Exception {
    prepare("casi-riferimento/decimali");
    ((ObjectNode) basis.at("/plan/leaves/1")).put("reader", reader);
    ((ObjectNode) basis.at("/plan/leaves/2")).remove("transformations");
    ((ObjectNode) basis.at("/plan/leaves/2/target")).put("node", "linked");
    var node = ((ArrayNode) basis.at("/plan/nodes")).addObject().put("id", "linked")
        .put("parent", "record").put("portion", "").put("reason", "Modulo collegato.");
    node.putArray("evidenceRefs").add("file");
    var step = node.putArray("path").addObject().put("classIri", "urn:fixture:prisma:Modulo")
        .put("direction", "FORWARD").put("propertyIri", "urn:fixture:prisma:correlato").put("optionalKey", false);
    step.set("key", JSON.valueToTree(key));
    return step;
  }

  private RowModelProfile population(List<String> codes, List<String> titles) {
    ((ObjectNode) basis.at("/source/observed")).put("rowCount", codes.size());
    var profile = new RowModelProfile(basis, Map.of());
    profile.values.put("sigla", java.util.stream.IntStream.range(0, codes.size()).mapToObj(i -> "M" + i).toList());
    profile.values.put("peso", codes);
    profile.values.put("titolo", titles);
    return profile;
  }

  private static final it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec NATIVE =
      new it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec(new it.comune.trieste.ouf.semantic.domain.SafeRdfParser());

  private static RowModelIndex.Published published(String iri, String type, String label, ObjectNode definition) {
    TermGovernanceRules.checkDefinition(type,definition);
    var model = NATIVE.nativeView(iri,type,JSON.createObjectNode().put("it",label),null,definition);
    try {
      return new RowModelIndex.Published(iri,type,UUID.randomUUID(),"1.0.0",
          new String(NATIVE.serialize(model,"application/n-triples"),UTF_8));
    } finally { model.close(); }
  }

  @Test void publishedEnumAndValueMap() throws Exception {
    linked("INTEGER_V1");
    var property = "urn:ouf:shade";
    var scheme = "urn:ouf:palette";
    var concept = "urn:ouf:amber";
    var range = org.apache.jena.vocabulary.SKOS.Concept.getURI();
    var definition = JSON.createObjectNode().put("vocabularyRef",scheme);
    definition.putArray("domainRefs").add("urn:fixture:prisma:Modulo");
    var category = published(scheme,"VOCABULARY","Tonalità",JSON.createObjectNode());
    var member = published(concept,"CONCEPT","Ambra",JSON.createObjectNode().put("vocabularyRef",scheme).put("notation","A"));
    var field = published(property,"PROPERTY","Tonalità",definition);
    var set = manifest.get("publicationSetId").asText();
    var ref = "urn:ouf:codes@"+set;
    var map = ((ArrayNode)basis.at("/plan/valueMaps")).addObject().put("valueMapRef",ref)
        .put("revisionId",UUID.randomUUID().toString()).put("targetVocabulary",scheme+"@"+set);
    var body = map.putObject("definition").put("targetVocabulary",scheme+"@"+set);
    body.putArray("entries").addObject().put("code","A").put("concept",concept);
    var digest = SemanticReadService.definitionSha256(canonical(body));
    map.put("definitionSha256",digest);
    var codes = new RowModelIndex.Published("urn:ouf:codes","VALUE_MAP",UUID.fromString(map.get("revisionId").asText()),"1.0.0",canonical(body));
    var evaluator = new RowModelAssessmentService(release.evaluator(),Map.of(),List.of(category,member,field,codes));
    var index = evaluator.second();
    assertThat(index.schemes(property)).extracting(RowModelIndex.Scheme::schemeIri).containsExactly(scheme);
    for (boolean third : List.of(false,true)) {
      var projection = evaluator.localVocabulary(release.view(),property,range,scheme,third);
      assertThat(evaluator.localVocabulary(release.view(),property,range,scheme,third)).isSameAs(projection);
      assertThat(projection.manifest().get("revisionId").textValue()).isEqualTo(category.revision().toString());
      assertThat(projection.page(0).at("/concepts/0/notations/0").asText()).isEqualTo("A");
    }
    var leaf = (ObjectNode)basis.at("/plan/leaves/2");
    leaf.put("reader","VALUE_MAP_V1").put("valueMapRef",ref);
    ((ObjectNode)leaf.get("target")).put("role","CONCEPT").put("propertyIri",property);
    var admitted = manifest.deepCopy();
    admitted.set("valueMaps",LiveCatalog.maps(UUID.fromString(set),List.of(codes)));
    var profile = population(List.of("1","2"),List.of("A","X"));
    ((ObjectNode)profile.columns.get("titolo")).putArray("enum").add("A").add("X");
    var src = (ObjectNode)basis.get("source");
    var schema = JSON.createObjectNode();
    schema.set("schemaVersion",src.get("schemaVersion"));
    schema.set("projection",src.get("projection"));
    src.put("schemaHash",hash(schema));
    var rules = new RowModelRules(index,profile,admitted);
    assertThat(rules.evaluate(RowModelAssessmentService.binding(basis)).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(rules.heldPositions()).containsExactly(1);
    assertThatThrownBy(() -> new RowModelRules(index,profile,manifest)).hasMessage("MAP_PIN");
    map.put("revisionId",UUID.randomUUID().toString());
    assertThatThrownBy(() -> new RowModelRules(index,profile,admitted)).hasMessage("MAP_PIN");
    assertThat(index.published(List.of(category,field)).forV2().schemes(property)).isEmpty();
    assertThatThrownBy(() -> index.concept(property,new RowModelIndex.Subject("urn:fixture:prisma:Modulo",false),
        false,"urn:fixture:toni:toni","urn:fixture:toni:blu")).isInstanceOf(RowModelIndex.Violation.class);
  }

  @Test void localClassIsUsableAsTheDomainOfItsNumericProperty() {
    String owner = "urn:ouf:object", property = "urn:ouf:count";
    var definition = JSON.createObjectNode().put("datatype",CsvReaderProofs.XSD+"integer");
    definition.putArray("domainRefs").add(owner);
    var index = release.evaluator().second().published(List.of(
        published(owner,"CLASS","Oggetto",JSON.createObjectNode()),
        published(property,"PROPERTY","Numero",definition))).forV2();
    index.checkClass(owner);
    assertThat(index.literal(property,new RowModelIndex.Subject(owner,false),false))
        .containsExactly(CsvReaderProofs.XSD+"integer");
    assertThatThrownBy(() -> index.published(List.of()).forV2().checkClass(owner))
        .isInstanceOf(RowModelIndex.Violation.class);
  }

  @Test void unitRequiresNumericProperty() {
    var definition = JSON.createObjectNode().put("datatype",CsvReaderProofs.XSD+"decimal");
    var unit = definition.putObject("unit").put("label","metri");
    TermGovernanceRules.checkDefinition("PROPERTY",definition);
    assertThatThrownBy(() -> TermGovernanceRules.checkDefinition("CLASS",definition)).hasMessage("SEMANTIC_UNIT_INVALID");
    unit.put("iri","relative");
    assertThatThrownBy(() -> TermGovernanceRules.checkDefinition("PROPERTY",definition)).hasMessage("SEMANTIC_UNIT_INVALID");
    unit.remove("iri");
    definition.put("datatype",CsvReaderProofs.XSD+"string");
    assertThatThrownBy(() -> TermGovernanceRules.checkDefinition("PROPERTY",definition)).hasMessage("SEMANTIC_UNIT_INVALID");
  }

  @Test void publishedNativeColumn() throws Exception {
    linked("INTEGER_V1");
    var property = "urn:ouf:amount";
    var definition = JSON.createObjectNode().put("datatype", CsvReaderProofs.XSD+"integer");
    definition.putArray("domainRefs").add("urn:fixture:prisma:Modulo");
    var revision = UUID.randomUUID();
    definition.putObject("unit").put("label","pezzi");
    var model = NATIVE.nativeView(property,"PROPERTY",null,null,definition);
    var term = ColumnIndex.project(property,revision,"1.0.0","PROPERTY",Map.of("it","Quantità"),
        model,null,Set.of(property),ignored -> List.of());
    var row = new RowModelIndex.Published(property,"PROPERTY",revision,"1.0.0",
        new String(NATIVE.serialize(model,"application/n-triples"),UTF_8));
    model.close();
    assertThat(term.meaning().unit()).containsEntry("label","pezzi");
    assertThat(term.revision()).isEqualTo(revision);
    var evaluator = new RowModelAssessmentService(release.evaluator(),Map.of(),List.of(row));
    var index = evaluator.second();
    assertThat(index.revision(property)).isEqualTo(term.revision());
    assertThat(release.evaluator().second().revision(property)).isNull();
    assertThat(new RowModelAssessmentService(evaluator,Map.of(),List.of()).second().revision(property)).isNull();
    var binding = RowModelAssessmentService.binding(basis);
    var profile = population(List.of("1","2"),List.of("A","B"));
    if (Boolean.getBoolean("measureCsv")) measureCsv(index,profile,binding);
    ((ObjectNode)basis.at("/plan/leaves/1/target")).put("propertyIri",term.iri());
    var result = new RowModelRules(index,profile,manifest).evaluate(RowModelAssessmentService.binding(basis));
    assertThat(result.rules()).filteredOn(rule -> rule.status().equals("FAIL")).isEmpty();
    if (Boolean.getBoolean("measureCsv")) measureCsv(index,profile,RowModelAssessmentService.binding(basis));
  }

  private void measureCsv(RowModelIndex index, RowModelProfile profile, RowModelAssessmentService.Binding binding) {
    long[] samples = new long[11];
    for (int i=-5; i<samples.length; i++) {
      long start = System.nanoTime();
      for (int j=0; j<2000; j++)
        if (new RowModelRules(index,profile,manifest).evaluate(binding).status()!=RowModelAssessmentService.Status.PASS)
          throw new AssertionError();
      if (i>=0) samples[i]=(System.nanoTime()-start)/2000;
    }
    Arrays.sort(samples);
    System.out.println("CSV ns/check "+Arrays.toString(samples));
  }

  private RowModelAssessmentService.Result evaluate(RowModelProfile profile) {
    return new RowModelRules(release.evaluator().second(), profile, manifest)
        .evaluate(RowModelAssessmentService.binding(basis));
  }

  @ParameterizedTest
  @CsvSource({"007,7,Uno,Uno", "7,007,Uno,Uno", "007,7,Uno,Due", "7,007,Due,Uno"})
  void repeatedNodeRegardlessOfOrderOrDescription(String a, String b, String first, String second) throws Exception {
    linked("INTEGER_V1", "peso");
    var result = evaluate(population(List.of(a, b), List.of(first, second)));
    assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.BLOCKED);
    assertThat(result.rules()).filteredOn(r -> r.status().equals("FAIL")).singleElement().satisfies(rule -> {
      assertThat(rule.code()).isEqualTo("NODE_KEY_REPEATED");
      assertThat(rule.counterexample()).isEqualTo("NODE_1_STEP_1 COLUMNS [2]");
      assertThat(rule.fields()).isEmpty();
    });
  }

  @Test void keyComparisonUsesTheLeafReader() {
    assertThat(RowModelValues.keyPart("007", "IDENTITY")).isNotEqualTo(RowModelValues.keyPart("7", "IDENTITY"));
    assertThat(RowModelValues.keyPart("bad", "INTEGER_V1")).isNull();
    assertThat(RowModelValues.keyPart("000.007", "INTEGER_GROUP_DOT_V1")).isEqualTo(java.math.BigInteger.valueOf(7));
    assertThat(RowModelValues.keyPart("A\u0300", "TEXT_NFC_TRIM_V1")).isEqualTo("\u00c0");
    assertThat(RowModelValues.keyPart("Vero", "BOOLEAN_IT_V1")).isEqualTo(RowModelValues.keyPart("1", "BOOLEAN_IT_V1"));
    assertThat(RowModelValues.keyPart("1.234,00", "DECIMAL_GROUP_DOT_COMMA_V1"))
        .isEqualTo(RowModelValues.keyPart("1,234.0", "DECIMAL_GROUP_COMMA_DOT_V1"));
    assertThat(RowModelValues.keyPart("2026-01-02T00:00Z", "DATETIME_ISO_OFFSET_V1"))
        .isEqualTo(RowModelValues.keyPart("2026-01-02T01:00+01:00", "DATETIME_ISO_OFFSET_V1"));
  }

  @Test void compositeKeyUsesEveryComponentAndOnlyIncludedRows() throws Exception {
    var step = linked("DECIMAL_COMMA_V1", "titolo", "peso");
    var codes = List.of("1,0", "1", "2", "01,00");
    var result = evaluate(population(codes, List.of("A", "B", "A", "B")));
    assertThat(result.rules()).filteredOn(r -> r.code().equals("NODE_KEY_REPEATED")).singleElement()
        .extracting(RowModelAssessmentService.Rule::counterexample).isEqualTo("NODE_1_STEP_1 COLUMNS [3, 2]");
    assertThat(evaluate(population(codes, List.of("A", "B", "A", "C"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
    var exclude = ((ArrayNode) basis.at("/plan/groups")).addObject().put("id", "skip")
        .put("action", "EXCLUDE").put("reason", "Fuori perimetro.");
    exclude.putArray("when").addObject().put("field", "titolo").putArray("in").add("B");
    step.putArray("key").add("peso");
    assertThat(evaluate(population(Arrays.asList("1", "1", "2", null), List.of("A", "B", "A", "B"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @Test void absentOptionalKeysAndResolvedGroupReferencesAreNotDuplicates() throws Exception {
    var step = linked("INTEGER_V1", "peso", "titolo").put("optionalKey", true);
    var codes = Arrays.asList("1", null, " ");
    assertThat(evaluate(population(codes, Arrays.asList("A", null, null))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
    // Half a key identifies nothing: only that row is held.
    assertThat(evaluate(population(codes, Arrays.asList("A", "B", null))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(evaluate(population(Arrays.asList("1", null), Arrays.asList(null, "B"))).rules())
        .extracting(RowModelAssessmentService.Rule::code).contains("NODE_KEY_INCOMPLETE");
    step.putArray("key").add("titolo");
    step.put("recordGroup", "all").put("optionalKey", false);
    assertThat(evaluate(population(List.of("1", "2"), List.of("M0", "M0"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
    quarantined(evaluate(population(List.of("1", "2"), List.of("M3", "M3"))), 2);
    step.remove("recordGroup");
    step.putArray("key");
    step.put("optionalKey", false);
    assertThat(evaluate(population(List.of("1", "1"), List.of("A", "A"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @ParameterizedTest
  @CsvSource({"M3,xyz", "M3,0.0000000000000000001", "M0,xyz"})
  void conversionIsReportedOnceRegardlessOfReference(String reference, String bad) throws Exception {
    linked("IDENTITY", "peso").put("recordGroup", "all");
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("propertyIri", "urn:fixture:prisma:titolo");
    ((ObjectNode) basis.at("/plan/leaves/2")).put("reader", "DECIMAL_DOT_V1");
    var result = evaluate(population(List.of(reference, "M1"), List.of("1", bad)));
    var failures = result.rules().stream().filter(r -> r.severity().equals("ERROR")).toList();
    assertThat(failures).hasSize(1);
    assertThat(failures).filteredOn(r -> r.code().equals("TARGET_VALUES_INVALID")).singleElement()
        .satisfies(r -> assertThat(r.counterexample()).startsWith("titolo [2]:"));
  }

  @Test void propertyFailureDoesNotHideInvalidValues() throws Exception {
    linked("INTEGER_V1");
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("propertyIri", "urn:fixture:prisma:unknown");
    var result = evaluate(population(List.of("1", "xyz"), List.of("A", "B")));
    assertThat(result.rules()).filteredOn(r -> r.status().equals("FAIL")).extracting(RowModelAssessmentService.Rule::code)
        .containsExactlyInAnyOrder("PROPERTY_UNRESOLVED", "TARGET_VALUES_INVALID");
  }

  @Test void repeatedKeySurvivesALaterIncompleteKey() throws Exception {
    linked("INTEGER_V1", "peso");
    var result = evaluate(population(List.of("1", "01", "1", " "), List.of("A", "B", "C", "D")));
    assertThat(result.rules()).extracting(RowModelAssessmentService.Rule::code)
        .containsOnlyOnce("NODE_KEY_REPEATED").doesNotContain("NODE_KEY_INCOMPLETE");
  }

  @Test void aRowWithoutItsLinkedKeyIsHeldAlone() throws Exception {
    linked("INTEGER_V1", "peso");
    var key = basis.at("/plan/groups/0/key/0").asText();
    assertThat(evaluate(population(Arrays.asList("1", null, "2"), List.of("A", "B", "C"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(evaluate(population(Arrays.asList(null, " "), List.of("A", "B"))).rules())
        .extracting(RowModelAssessmentService.Rule::code).contains("NODE_KEY_INCOMPLETE");
    // The complete row stands for its record even when an incomplete one comes first.
    var profile = population(Arrays.asList(null, "1", "1"), List.of("A", "B", "C"));
    profile.values.put(key, List.of("M0", "M0", "M1"));
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code).contains("NODE_KEY_REPEATED");
    // The other cells of a held row are not judged.
    ((ObjectNode) basis.at("/plan/leaves/2")).put("reader", "INTEGER_V1");
    ((ObjectNode) basis.at("/plan/leaves/2/target")).put("propertyIri", "urn:fixture:prisma:peso").put("node", "record");
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("node", "linked");
    assertThat(evaluate(population(Arrays.asList("1", null), List.of("1", "bad"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @Test void aRowWithoutItsLinkedKeyIsNotADestination() throws Exception {
    linked("INTEGER_V1", "peso");
    var node = ((ArrayNode) basis.at("/plan/nodes")).addObject().put("id", "other").put("parent", "record")
        .put("portion", "").put("reason", "Altro modulo.");
    node.putArray("evidenceRefs").add("file");
    node.putArray("path").add(basis.at("/plan/nodes/0/path/0").deepCopy());
    ((ObjectNode) node.at("/path/0")).put("recordGroup", basis.at("/plan/groups/0/id").asText())
        .putArray("key").add(stepField());
    quarantined(evaluate(population(Arrays.asList("1", "2", null), List.of("M2", "M2", "M0"))), 2);
    quarantined(evaluate(population(Arrays.asList("1", "2", null), List.of("M2", "Z", "M0"))), 2);
  }

  @Test void aHeldRowWithoutItsListDoesNotBlockTheOthers() throws Exception {
    prepare("casi-riferimento/liste");
    useListIdentifier();
    var profile = new RowModelProfile(basis, Map.of());
    profile.values.put("sigla", Arrays.asList("M0", null));
    profile.values.put("lista", Arrays.asList("A", null));
    profile.values.put("voce", List.of("X", "Y"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    profile.values.put("sigla", List.of("M0", "M1"));
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code).contains("LIST_MISSING");
  }

  @Test void convertedSpellingsOfOneKeyAreOneHeldRecord() throws Exception {
    linked("INTEGER_V1", "titolo").put("recordGroup", "all");
    for (int i : List.of(0, 2)) ((ObjectNode) basis.at("/plan/leaves/" + i)).put("reader", "TEXT_NFC_TRIM_V1");
    var profile = population(List.of("1", "2", "3"), List.of("C", "C", "A\u0300"));
    profile.values.put("sigla", List.of("A\u0300", "À", "C"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);

    // Nor does it matter when neither spelling is referenced.
    profile = population(List.of("1", "2", "3", "4"), List.of("C", "C", "D", "C"));
    profile.values.put("sigla", List.of("A\u0300", "À", "C", "D"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    profile.values.put("sigla", List.of("À", " À ", "C", "D"));
    profile.values.put(stepField(), List.of("C", "C", "D", "À"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @Test void recordKeysAreComparedAfterTheirReader() throws Exception {
    linked("INTEGER_V1", "titolo").put("recordGroup", "all");
    assertThat(evaluate(keyed("7", "07", "8", "7")).rules()).extracting(RowModelAssessmentService.Rule::code)
        .doesNotContain("QUARANTINE_RELATION");
    quarantined(evaluate(keyed("7", "07", "8", "9")), 3);
    // As numbers they are the same record: both rows are held, the others go on.
    for (int i : List.of(0, 2)) {
      ((ObjectNode) basis.at("/plan/leaves/" + i)).put("reader", "INTEGER_V1");
      ((ObjectNode) basis.at("/plan/leaves/" + i + "/target")).put("propertyIri", "urn:fixture:prisma:peso");
    }
    for (String reference : List.of("7", "007", "9"))
      quarantined(evaluate(keyed("7", "07", "8", reference)), 1);
  }

  /** Three rows that all refer to the same record. */
  private RowModelProfile keyed(String first, String second, String third, String reference) {
    var profile = population(List.of("1", "2", "3"), Collections.nCopies(3, reference));
    profile.values.put(basis.at("/plan/groups/0/key/0").asText(), List.of(first, second, third));
    return profile;
  }

  private String stepField() { return basis.at("/plan/leaves/2/field").asText(); }

  private ObjectNode splitOn(String field, String value) {
    var groups = (ArrayNode) basis.at("/plan/groups");
    var specific = ((ObjectNode) groups.get(0)).deepCopy().put("id", "other");
    specific.putArray("when").addObject().put("field", field).putArray("in").add(value);
    groups.add(specific);
    return specific;
  }

  private static void heldRows(RowModelProfile profile, int expected) {
    var checks = new RowModelV2Checks(profile);
    checks.groups();
    assertThat(checks.heldRows()).isEqualTo(expected);
  }

  @Test void theDiscriminatorIsNecessaryAcrossGroupsOnly() throws Exception {
    linked("INTEGER_V1");
    var first = (ObjectNode) basis.at("/plan/groups/0");
    var code = first.at("/key/0").asText();
    var discriminator = (ObjectNode) basis.at("/plan/leaves/1");
    var field = discriminator.get("field").asText();
    var second = splitOn(field, "2");
    var groups = List.of("1", "1", "2", "2");
    var codes = List.of("1", "2", "1", "2");
    var profile = population(groups, codes);
    profile.values.put(code, codes);
    heldRows(profile, 4);
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);

    ((ObjectNode) discriminator.get("target")).put("role", "IDENTITY");
    for (var group : List.of(first, second)) group.putArray("key").add(field).add(code);
    validate(basis);
    profile = population(groups, codes);
    profile.values.put(code, codes);
    heldRows(profile, 0);
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    profile.values.put(code, List.of("1", "2", "3", "4"));
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code).contains("KEY_NOT_MINIMAL");
    // A held row still suspends the minimality check across this population.
    profile.values.put(code, List.of("1", "2", "3", " "));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    // No continuity evidence: a single remaining group still has to justify both components.
    profile.values.put(field, Collections.nCopies(4, "1"));
    profile.values.put(code, List.of("1", "2", "3", "4"));
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code).contains("KEY_NOT_MINIMAL");
  }

  @Test void classificationUsesRawCellsAndRecordKeysUseTheirReadings() throws Exception {
    linked("INTEGER_V1");
    var first = (ObjectNode) basis.at("/plan/groups/0");
    var code = first.at("/key/0").asText();
    var field = basis.at("/plan/leaves/1/field").asText();
    var other = splitOn(field, "07");
    var cells = List.of("7", "07");
    var profile = population(cells, cells);
    profile.values.put(code, cells);
    heldRows(profile, 0);
    ((ObjectNode) basis.at("/plan/leaves/0/target")).put("role", "PROPERTY");
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("role", "IDENTITY");
    for (var group : List.of(first, other)) group.putArray("key").add(field);
    profile = population(cells, cells);
    heldRows(profile, 2);
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    profile.values.put(field, List.of("bad", "bad"));
    heldRows(profile, 0);
    invalidCells(evaluate(profile), field, "[1, 2]");
    other.put("classIri", "urn:test:other");
    heldRows(population(cells, cells), 2);
    other.put("scope", "other");
    heldRows(population(cells, cells), 0);
  }

  @Test void differentColumnsCanIdentifyTheSameRecordInTheSameScope() throws Exception {
    linked("INTEGER_V1");
    ((ObjectNode) basis.at("/plan/leaves/2/target")).put("node", "record").put("role", "IDENTITY");
    var other = splitOn(basis.at("/plan/leaves/1/field").asText(), "2");
    other.putArray("key").add(stepField());
    var groups = List.of("1", "2");
    heldRows(population(groups, List.of("x", "M0")), 2);
    // UDP stores both as text, so the reader alone never makes two objects.
    ((ObjectNode) basis.at("/plan/leaves/2")).put("reader", "TEXT_NFC_TRIM_V1");
    heldRows(population(groups, List.of("x", "M0")), 2);
  }

  @Test void removingAComponentAlsoRemovesItsReaderTag() throws Exception {
    linked("INTEGER_V1");
    var code = basis.at("/plan/groups/0/key/0").asText();
    var number = basis.at("/plan/leaves/1/field").asText();
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("role", "IDENTITY");
    ((ObjectNode) basis.at("/plan/leaves/2/target")).put("node", "record").put("role", "IDENTITY");
    var other = splitOn(number, "2");
    ((ObjectNode) basis.at("/plan/groups/0")).putArray("key").add(number).add(code);
    other.putArray("key").add(stepField()).add(code);
    var groups = List.of("1", "1", "2", "2");
    var values = List.of("1", "1", "1", "2");
    var profile = population(groups, values);
    profile.values.put(code, List.of("a", "b", "a", "b"));
    // The two leading fields are different columns. Either can be dropped on its own.
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code).contains("KEY_NOT_MINIMAL");
    other.putArray("key").add(code).add(stepField());
    var reordered = population(groups, values);
    reordered.values.put(code, List.of("a", "b", "a", "b"));
    assertThat(evaluate(reordered).rules()).extracting(RowModelAssessmentService.Rule::code).contains("KEY_NOT_MINIMAL");
    // Dropping either field now leaves the same single text key as the third group.
    splitOn(number, "3").put("id", "single").putArray("key").add(code);
    var required = population(List.of("1", "1", "2", "2", "3"), List.of("1", "1", "1", "2", "3"));
    required.values.put(code, List.of("a", "b", "a", "b", "a"));
    heldRows(required, 0);
  }

  @Test void shorteningACompositeMustNotCollideWithAnExistingSingleKey() throws Exception {
    linked("INTEGER_V1");
    var code = basis.at("/plan/groups/0/key/0").asText();
    ((ObjectNode) basis.at("/plan/leaves/2/target")).put("node", "record").put("role", "IDENTITY");
    var other = splitOn(basis.at("/plan/leaves/1/field").asText(), "2");
    other.putArray("key").add(code).add(stepField());
    var profile = population(List.of("1", "1", "2"), List.of("x", "x", "b"));
    profile.values.put(code, List.of("a", "b", "a"));
    heldRows(profile, 0);
    profile.values.put(code, List.of("a", "c", "a"));
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code).contains("KEY_NOT_MINIMAL");
  }

  @Test void repeatsAcrossGroupsCheckEveryValueAndCountLinkedKeysOnce() throws Exception {
    var step = linked("INTEGER_V1");
    step.putArray("key").add(basis.at("/plan/leaves/1/field").asText());
    var other = splitOn(stepField(), "B");
    var profile = population(List.of("1", "1"), List.of("A", "B"));
    profile.values.put(other.at("/key/0").asText(), List.of("x", "x"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    var field = step.at("/key/0").asText();
    profile.values.put(field, List.of("1", "bad"));
    invalidCells(evaluate(profile), field, "[2]");
  }

  @Test void recordGroupStillSelectsOneDestinationEvenWhenScopesAreShared() throws Exception {
    var step = linked("INTEGER_V1");
    var target = splitOn(basis.at("/plan/leaves/1/field").asText(), "2");
    step.put("recordGroup", target.get("id").asText()).put("identityScope", target.get("scope").asText())
        .putArray("key").add(stepField());
    ((ArrayNode) basis.get("evidence")).addObject().put("id", "proof").put("kind", "ATTESTED")
        .put("ref", "test").put("detail", "test");
    ((ArrayNode) basis.at("/plan/nodes/0/evidenceRefs")).add("proof");
    var groups = List.of("1", "2");
    assertThat(evaluate(population(groups, List.of("M1", "M1"))).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    quarantined(evaluate(population(groups, List.of("M0", "M0"))), 2);
    // A collision across the shared scope disqualifies both copies as destinations and origins.
    var repeated = population(List.of("1", "2", "1", "1"), List.of("x", "y", "z", "x"));
    repeated.values.put(target.at("/key/0").asText(), List.of("x", "x", "a", "b"));
    quarantined(evaluate(repeated), 2);
    repeated.values.put(stepField(), List.of("x", "y", "z", "w"));
    quarantined(evaluate(repeated), 2);
    step.put("identityScope", "other");
    assertThatIllegalArgumentException().isThrownBy(() -> population(groups, groups)).withMessage("RECORD_GROUP_IDENTITY");
    step.remove("recordGroup");
    step.put("identityScope", target.get("scope").asText()).putArray("key").add(target.at("/key/0"));
    assertThat(evaluate(population(groups, groups)).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @Test void keylessSiblingsNeedDistinctRolesIncludingIntermediateSteps() throws Exception {
    linked("INTEGER_V1");
    var nodes = (ArrayNode) basis.at("/plan/nodes");
    var sibling = ((ObjectNode) nodes.get(0)).deepCopy().put("id", "other");
    nodes.add(sibling);
    var path = (ArrayNode) sibling.get("path");
    path.add(path.get(0).<ObjectNode>deepCopy());
    ((ObjectNode) path.get(0)).put("classIri", "urn:test:other");
    assertThatThrownBy(() -> new RowModelProfile(basis, Map.of())).isInstanceOf(ProposalRefusal.class)
        .hasMessage("NODE_SCOPE");
    ((ObjectNode) path.get(0)).put("direction", "INVERSE");
    new RowModelProfile(basis, Map.of());
    ((ObjectNode) path.get(0)).put("direction", "FORWARD");
    sibling.put("parent", nodes.get(0).get("id").asText());
    new RowModelProfile(basis, Map.of());
  }

  @Test void anApiConditionStillCannotUseTheDeclaredKey() throws Exception {
    prepare("casi-riferimento/prima");
    var group = (ObjectNode) basis.at("/plan/groups/0");
    group.putArray("when").addObject().put("field", group.at("/key/0").asText()).putArray("in").add("A");
    assertThatIllegalArgumentException().isThrownBy(() -> new RowModelProfile(basis, Map.of())).withMessage("GROUP_CONDITION");
  }

  @Test void identicalKeyedPathsCannotHideAmbiguousKeylessChildren() throws Exception {
    var step = linked("INTEGER_V1");
    var nodes = (ArrayNode) basis.at("/plan/nodes");
    var node = (ObjectNode) nodes.get(0);
    var child = step.deepCopy();
    step.putArray("key").add(basis.at("/plan/groups/0/key/0"));
    ((ArrayNode) node.get("path")).add(child);
    var other = node.deepCopy().put("id", "other");
    nodes.add(other);
    assertThatThrownBy(() -> new RowModelProfile(basis, Map.of())).isInstanceOf(ProposalRefusal.class)
        .hasMessage("NODE_SCOPE");
    ((ObjectNode) other.at("/path/1")).put("direction", "INVERSE");
    new RowModelProfile(basis, Map.of());
  }

  @Test void missingDestinationsAreIndependentOfHeldRowsButIncompatibleReadersStillFail() throws Exception {
    var step = linked("INTEGER_V1");
    var field = stepField();
    var target = basis.at("/plan/groups/0/id").asText();
    step.put("recordGroup", target).putArray("key").add(field);
    var id = basis.at("/plan/groups/0/key/0").asText();
    var profile = population(List.of("1", "2"), List.of("M1", "M0"));
    profile.values.put(id, List.of("M0", " "));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    profile.values.put(id, List.of("M0", "M0"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    profile.values.put(id, Arrays.asList("M0", null));
    profile.values.put(field, Arrays.asList("M1", null));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    ((ObjectNode) basis.at("/plan/leaves/2")).put("reader", "TEXT_NFC_TRIM_V1");
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code)
        .contains("RECORD_REFERENCE_UNRESOLVED");

    ((ObjectNode) basis.at("/plan/leaves/2")).put("reader", "IDENTITY");
    var groups = (ArrayNode) basis.at("/plan/groups");
    ((ObjectNode) groups.get(0)).putArray("when").addObject().put("field", field).putArray("in").add("M1");
    assertThat(evaluate(population(List.of("1", "2"), List.of("M1", "M0"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
    groups.addObject().put("id", "skip").put("action", "EXCLUDE").put("reason", "Fuori perimetro.")
        .putArray("when");
    quarantined(evaluate(population(List.of("1", "2"), List.of("M1", "M0"))), 1);
  }

  @Test void excludingTheSecondRowBreaksAReciprocalReference() throws Exception {
    var step = linked("INTEGER_V1");
    step.put("recordGroup", basis.at("/plan/groups/0/id").asText()).putArray("key").add(stepField());
    var profile = population(List.of("1", "2"), List.of("M1", "M0"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    profile.notRecords.set(1);
    quarantined(evaluate(profile), 1);
  }

  @Test void bothEqualKeysAreHeldByTheFullEvaluation() throws Exception {
    linked("INTEGER_V1", "peso");
    var profile = population(List.of("1", "1"), List.of("A", "A"));
    profile.values.put("sigla", List.of("M0", "M0"));
    var rules = new RowModelRules(release.evaluator().second(), profile, manifest);
    var result = rules.evaluate(RowModelAssessmentService.binding(basis));
    assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(rules.heldPositions()).containsExactly(0, 1);
  }

  private void numberRows() {
    ((ObjectNode) basis.at("/plan/groups/0")).putArray("key");
    ((ObjectNode) basis.at("/plan/leaves/0/target")).put("role", "PROPERTY");
  }

  @Test void numberedCsvKeepsIdenticalRows() throws Exception {
    prepare("casi-riferimento/decimali");
    numberRows();
    RowModelJson.validate(basis);
    var profile = population(List.of("1", "1", "2"), List.of("A", "A", "B"));
    profile.values.put(profile.header.getFirst(), List.of("M0", "M0", "M1"));
    var rules = new RowModelRules(release.evaluator().second(), profile, manifest);
    var result = rules.evaluate(RowModelAssessmentService.binding(basis));
    assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(result.rules()).noneMatch(rule -> rule.code().contains("REPEATED"));
    assertThat(rules.heldPositions()).isEmpty();
  }

  @Test void twoNumberedGroupsPass() throws Exception {
    prepare("casi-riferimento/decimali");
    numberRows();
    splitOn(stepField(), "B");
    assertThat(evaluate(population(List.of("1", "2"), List.of("A", "B"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  private void refusedProfile(String reason) {
    assertThatThrownBy(() -> new RowModelProfile(basis, Map.of()))
        .isInstanceOfSatisfying(ProposalRefusal.class, e -> assertThat(e.reason.name()).isEqualTo(reason));
  }

  @Test void onlyIncludedGroupsDetermineNumbering() throws Exception {
    prepare("casi-riferimento/decimali");
    var other = splitOn(stepField(), "B");
    other.putArray("key");
    refusedProfile("CSV_ROW_NUMBER_MIXED");
    other.put("action", "EXCLUDE").remove(List.of("key", "scope", "classIri"));
    assertThat(evaluate(population(List.of("1", "2"), List.of("A", "B"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @Test void numberedRowsCannotHaveAnIdentityOrLocalScope() throws Exception {
    prepare("casi-riferimento/decimali");
    var group = (ObjectNode) basis.at("/plan/groups/0");
    group.putArray("key");
    refusedProfile("CSV_ROW_NUMBER_USAGE");
    numberRows();
    group.put("scope", "LOCAL_KEY");
    refusedProfile("CSV_ROW_NUMBER_USAGE");
  }

  @Test void numberedRowsNeedARecordProperty() throws Exception {
    prepare("casi-riferimento/decimali");
    numberRows();
    for (var leaf : basis.at("/plan/leaves")) ((ObjectNode) leaf).put("action", "EXCLUDE");
    refusedProfile("CSV_RECORD_PROPERTY_REQUIRED");
  }

  @Test void numberedRowsAllowIndependentNodeKeysButNoRecordReferences() throws Exception {
    var step = linked("INTEGER_V1");
    step.putArray("key").add(basis.at("/plan/leaves/1/field").asText());
    numberRows();
    assertThat(evaluate(population(List.of("1", "2"), List.of("A", "B"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
    step.put("recordGroup", basis.at("/plan/groups/0/id").asText());
    refusedProfile("CSV_ROW_NUMBER_USAGE");
    step.putArray("key");
    refusedProfile("CSV_ROW_NUMBER_USAGE");
  }

  @Test void sharedNumberedNodeKeepsIdenticalRows() throws Exception {
    linked("INTEGER_V1", "peso");
    numberRows();
    var profile = population(List.of("1", "1"), List.of("A", "A"));
    profile.values.put("sigla", List.of("M", "M"));
    assertShared(profile);
  }

  private void assertShared(RowModelProfile profile, Integer... held) {
    var rules = new RowModelRules(release.evaluator().second(), profile, manifest);
    var result = rules.evaluate(RowModelAssessmentService.binding(basis));
    assertThat(result.rules()).noneMatch(rule -> rule.code().equals("NODE_KEY_REPEATED"));
    Assertions.assertAll(
        () -> assertThat(result.status()).as("%s", result.rules()).isEqualTo(RowModelAssessmentService.Status.PASS),
        () -> assertThat(rules.heldPositions()).containsExactly(held));
  }

  @Test void unreadableNumberedKeyKeepsOtherContradictions() throws Exception {
    linked("INTEGER_V1", "peso");
    numberRows();
    assertShared(population(List.of("1", "1", "bad", "2"), List.of("A", "B", "C", "D")), 0, 1, 2);
  }

  @Test void aNumberedKeyThatNoRowReadsProvesNothing() throws Exception {
    linked("INTEGER_V1", "peso");
    numberRows();
    var profile = population(List.of("bad", "n.d."), List.of("A", "B"));
    var key = profile.leaves.get("peso");
    profile.typed = Map.of("peso", new CsvReaderBinding.Selection(1, "integer", "peso", key.get("reader").asText(), true));
    var rules = new RowModelRules(release.evaluator().second(), profile, manifest);
    assertThat(rules.evaluate(RowModelAssessmentService.binding(basis)).rules())
        .anyMatch(rule -> rule.code().equals("VALUE_EVIDENCE_MISSING"));
  }

  @Test void unreadableNumberedPropertyComparesAsAbsent() throws Exception {
    linked("INTEGER_V1", "sigla");
    numberRows();
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("node", "linked");
    var profile = population(List.of("bad", "", "bad", "1"), Collections.nCopies(4, "A"));
    profile.values.put("sigla", List.of("M", "M", "N", "N"));
    assertShared(profile, 2, 3);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 99999})
  void numberedCopiesConvertEachPropertyOncePerPass(int longRow) throws Exception {
    linked("INTEGER_V1", "peso");
    numberRows();
    int size = 100_000;
    var titles = new ArrayList<>(Collections.nCopies(size, "a b"));
    titles.set(longRow, "a" + " ".repeat(size) + "b");
    var profile = population(Collections.nCopies(size, "1"), titles);
    var step = new TextNode("SPACES_V1") {
      int conversions;
      @Override public String asText() {
        conversions++;
        return super.asText();
      }
    };
    ((ObjectNode) profile.leaves.get("titolo")).putArray("transformations").add(step);
    Assertions.assertTimeout(java.time.Duration.ofSeconds(30), () -> assertShared(profile));
    assertThat(step.conversions).isEqualTo(2 * size);
  }

  @Test void aTransformationTrimsTheEdgesFirst() throws Exception {
    linked("INTEGER_V1", "peso");
    numberRows();
    var profile = population(List.of("1", "1", "2", "2"), List.of("a ", "A", " b", "B"));
    ((ObjectNode) profile.leaves.get("titolo")).putArray("transformations").add("UPPER_ASCII_V1");
    assertShared(profile);
  }

  @ParameterizedTest
  @CsvSource({"A,B", ",B", "A,'A '"})
  void sharedNumberedNodeHoldsEveryCopyOfOnlyTheConflict(String first, String other) throws Exception {
    linked("INTEGER_V1", "peso");
    numberRows();
    assertShared(population(List.of("1", "2", "01", "1"), Arrays.asList(first, "X", first, other)), 0, 2, 3);
  }

  @Test void sharedNumberedNodeIgnoresIncompleteRowsAndIntermediateKeys() throws Exception {
    var step = linked("INTEGER_V1", "peso");
    numberRows();
    var last = step.deepCopy();
    last.putArray("key").add("sigla");
    ((ArrayNode) basis.at("/plan/nodes/0/path")).add(last);
    var profile = population(List.of("1", "1", ""), List.of("A", "B", "C"));
    profile.values.put("sigla", List.of("X", "Y", "X"));
    assertShared(profile, 2);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "DATE_DMY_V1|01/01/2026|' 01/01/2026 '",
      "DECIMAL_COMMA_V1|01,20|1,2",
      "DATE_DMY_V1|bad|",
      "IDENTITY|' a   b '|A B"
  })
  void sharedNumberedNodeReadsPublishedValues(String reader, String a, String b) throws Exception {
    linked("INTEGER_V1", "peso");
    numberRows();
    var profile = population(List.of("1", "1"), Arrays.asList(a, b));
    var leaf = (ObjectNode) profile.leaves.get("titolo");
    leaf.put("reader", reader);
    if (reader.equals("IDENTITY")) leaf.putArray("transformations").add("SPACES_V1").add("UPPER_ASCII_V1");
    assertSharedPositions(profile);
  }

  @ParameterizedTest
  @ValueSource(strings = {"codelist", "nativeList", "valueMapRef"})
  void sharedNumberedNodeReadsExactListCellsAndDependencies(String kind) throws Exception {
    linked("INTEGER_V1", "peso");
    numberRows();
    var profile = population(List.of("1", "1", "2", "2", "3", "3"), List.of("A", "A ", "B", "B", "C", "C"));
    profile.values.put("sigla", List.of("a", "a", "b", "b ", "c", "c"));
    var leaf = (ObjectNode) profile.leaves.get("titolo");
    leaf.put("reader", "TEXT_NFC_TRIM_V1").putArray("dependsOn").add("sigla");
    if (kind.equals("valueMapRef")) leaf.put(kind, "map");
    else leaf.putObject(kind);
    assertSharedPositions(profile, 0, 1, 2, 3);
  }

  @Test void sharedNumberedNodeReadsEachConstructorInput() throws Exception {
    linked("INTEGER_V1", "peso");
    numberRows();
    var profile = population(List.of("1", "1", "2", "2"), List.of("1,0", "01", "2", "2"));
    profile.values.put("sigla", List.of("1", "01", "3", "4"));
    var leaf = (ObjectNode) profile.leaves.get("titolo");
    var inputs = leaf.putObject("constructor").put("constructorId", "POINT_FROM_LAT_LON_V1").putArray("inputs");
    inputs.addObject().put("role", "lat").put("fieldName", "titolo").put("reader", "DECIMAL_COMMA_V1");
    inputs.addObject().put("role", "lon").put("fieldName", "sigla").put("reader", "DECIMAL_DOT_V1");
    assertSharedPositions(profile, 2, 3);
  }

  private void assertSharedPositions(RowModelProfile profile, Integer... held) {
    var checks = new RowModelV2Checks(profile);
    checks.groups(new RowModelValues(null, profile, manifest));
    var step = profile.nodes.get("linked").at("/path/0");
    checks.checkKey("linked", step, strings(step.get("key")), () -> fail("NODE_KEY_REPEATED"));
    assertThat(checks.heldPositions()).containsExactly(held);
  }

  @Test void aRepeatedRecordKeyDoesNotRepeatItsLinkedNode() throws Exception {
    linked("INTEGER_V1", "peso");
    var profile = population(List.of("1", "1", "2"), List.of("A", "A", "B"));
    profile.values.put(basis.at("/plan/groups/0/key/0").asText(), List.of("M0", "M0", "M1"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    // Different records still cannot share the node.
    profile.values.put(basis.at("/plan/groups/0/key/0").asText(), List.of("M0", "M1", "M2"));
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code).contains("NODE_KEY_REPEATED");
  }

  private static void quarantined(RowModelAssessmentService.Result result, int occurrences) {
    assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    assertThat(result.rules()).filteredOn(rule -> rule.severity().equals("WARNING"))
        .containsExactly(new RowModelAssessmentService.Rule("QUARANTINE_RELATION", "FAIL", "WARNING",
            "SEMANTIC", "VALUES", List.of(), null, "heldRelations=" + occurrences, null));
  }

  @Test void theOwnerReceivesOnlyAnAggregateWarningOnAPassingModel() throws Exception {
    linked("DECIMAL_DOT_V1","titolo").put("recordGroup","all");
    expected.set("binding", JSON.valueToTree(RowModelAssessmentService.binding(basis)));
    assertThat(assess().path("state").asText()).isEqualTo("PASS");
    var result = sent.at("/model/result");
    assertThat(result.toString()).doesNotContain("luce", "ombra", "M01", "M02");
    assertThat(result.at("/rules").findValuesAsText("counterexample")).containsExactly("heldRelations=2");
    assertThat(result.at("/rules").findValuesAsText("code")).containsOnlyOnce("QUARANTINE_RELATION");
  }

  @Test void missingAndAmbiguousLinksCountOnlyAdmittedOrigins() throws Exception {
    linked("INTEGER_V1", "titolo").put("recordGroup", "all");
    var profile = population(List.of("1","2","3","4","5","6"), List.of("X","X","A","A","secret","C"));
    profile.values.put("sigla", List.of("A","A","B","C","D","E"));
    var rules = new RowModelRules(release.evaluator().second(),profile,manifest);
    quarantined(rules.evaluate(RowModelAssessmentService.binding(basis)), 3);
    assertThat(rules.heldPositions()).containsExactly(0,1);
  }

  @Test void aHeldRowDoesNotSubtractFromTheRelationCount() throws Exception {
    var step = linked("INTEGER_V1");
    step.put("recordGroup", basis.at("/plan/groups/0/id").asText()).putArray("key").add(stepField());
    var profile = population(List.of("1", "2", "3", "4"), List.of("Z1", "Z2", "Z3", "Z4"));
    profile.values.put(basis.at("/plan/groups/0/key/0").asText(), Arrays.asList("M0", "M1", "M2", null));
    quarantined(evaluate(profile), 3);
  }

  // Onboarding represents a short or long row as empty cells.
  @Test void anUnreadableRowIsHeldEvenWithAnExcludedDefaultGroup() throws Exception {
    var step = linked("INTEGER_V1");
    step.put("recordGroup", basis.at("/plan/groups/0/id").asText()).putArray("key").add(stepField());
    var groups = (ArrayNode) basis.at("/plan/groups");
    ((ObjectNode) groups.get(0)).putArray("when").addObject().put("field", stepField()).putArray("in").add("M1");
    groups.addObject().put("id", "skip").put("action", "EXCLUDE").put("reason", "Fuori perimetro.").putArray("when");
    var profile = population(Arrays.asList("1", null), Arrays.asList("M1", null));
    profile.values.put(basis.at("/plan/groups/0/key/0").asText(), Arrays.asList("M0", null));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @ParameterizedTest
  @CsvSource({"bad,1,1", "1,bad,2"})
  void bothOccurrencesOfARecordKeyAreConverted(String first, String second, int row) throws Exception {
    linked("INTEGER_V1");
    var profile = population(List.of(first, second), List.of("A", "B"));
    profile.values.put(basis.at("/plan/groups/0/key/0").asText(), List.of("A", "A"));
    invalidCells(evaluate(profile), basis.at("/plan/leaves/1/field").asText(), "[" + row + "]");
  }

  @Test void mixedCsvChecksOnlyCompleteGroupedRows() throws Exception {
    linked("INTEGER_V1");
    var group = (ObjectNode) basis.at("/plan/groups/0");
    group.putArray("when").addObject().put("field", stepField()).putArray("in").add("A");
    var numbers = new ArrayList<>(Collections.nCopies(301, "1"));
    var labels = new ArrayList<>(Collections.nCopies(301, "A"));
    assertThat(evaluate(population(numbers, labels)).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    // Onboarding represents short/long rows and repeated headers as empty cells.
    for (int i = 0; i < 3; i++) {
      numbers.set(i, null);
      labels.set(i, null);
    }
    numbers.set(3, "bad");
    numbers.set(4, "bad");
    var profile = population(numbers, labels);
    var field = group.at("/key/0").asText();
    var keys = new ArrayList<>(profile.values.get(field));
    Collections.fill(keys.subList(0, 4), null);
    keys.set(4, " ");
    Collections.fill(keys.subList(5, 8), "D");
    profile.values.put(field, keys);
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    labels.set(8, "B");
    numbers.set(8, "bad");
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    Collections.fill(labels, "B");
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code).contains("GROUP_GAP");
  }

  @ParameterizedTest
  @CsvSource({"0,1,2", "0,2,1", "1,0,2", "1,2,0", "2,0,1", "2,1,0"})
  void linkedOwnersIgnoreOnlyIdenticalPairs(int a, int b, int c) throws Exception {
    var step = linked("INTEGER_V1");
    step.putArray("key").add(basis.at("/plan/leaves/1/field"));
    var code = splitOn(stepField(), "B").at("/key/0").asText();
    var order = List.of(a, b, c);
    var profile = population(order.stream().map(List.of("1", "2", "2")::get).toList(),
        order.stream().map(List.of("A", "B", "A")::get).toList());
    profile.values.put(code, order.stream().map(List.of("x", "x", "y")::get).toList());
    assertThat(evaluate(profile).rules()).filteredOn(r -> r.status().equals("FAIL"))
        .extracting(RowModelAssessmentService.Rule::code).containsExactly("NODE_KEY_REPEATED");
    profile = population(List.of("1", "1"), List.of("A", "B"));
    profile.values.put(code, List.of("x", "x"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @ParameterizedTest
  @CsvSource({"true", "false"})
  void minimalityFollowsColumnsAcrossPermutations(boolean reverse) throws Exception {
    linked("INTEGER_V1");
    var groups = (ArrayNode) basis.at("/plan/groups");
    var first = (ObjectNode) groups.get(0);
    var code = first.at("/key/0").asText();
    var second = splitOn(basis.at("/plan/leaves/1/field").asText(), "2");
    ((ObjectNode) basis.at("/plan/leaves/2/target")).put("node", "record").put("role", "IDENTITY");
    first.putArray("key").add(code).add(stepField());
    second.putArray("key").add(stepField()).add(code);
    if (reverse) groups.add(groups.remove(0));
    var profile = population(List.of("1", "1", "2", "2"), Collections.nCopies(4, "a"));
    profile.values.put(code, List.of("1", "2", "3", "4"));
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code).contains("KEY_NOT_MINIMAL");
  }

  @Test void minimalityPausesOnlyInTheAffectedScope() throws Exception {
    linked("INTEGER_V1");
    var field = basis.at("/plan/leaves/1/field").asText();
    var code = splitOn(field, "2").at("/key/0").asText();
    var third = splitOn(field, "3").put("id", "third").put("scope", "T");
    third.putArray("key").add(code).add(stepField());
    ((ObjectNode) basis.at("/plan/leaves/2/target")).put("node", "record").put("role", "IDENTITY");
    var profile = population(List.of("1", "2", "3", "3", "3"), Collections.nCopies(5, "a"));
    profile.values.put(code, List.of("7", "7", "1", "2", " "));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    profile = population(List.of("1", "2", "3", "3"), Collections.nCopies(4, "a"));
    profile.values.put(code, List.of("7", "7", "1", "2"));
    assertThat(evaluate(profile).rules()).filteredOn(r -> r.code().equals("KEY_NOT_MINIMAL"))
        .extracting(RowModelAssessmentService.Rule::counterexample).containsExactly("third");
  }

  @Test void implicitAndExplicitDestinationHaveTheSameParentRole() throws Exception {
    var step = linked("INTEGER_V1");
    var child = step.deepCopy();
    var group = basis.at("/plan/groups/0");
    step.put("recordGroup", group.get("id").asText()).put("identityScope", group.get("scope").asText())
        .putArray("key").add(group.at("/key/0"));
    ((ArrayNode) basis.get("evidence")).addObject().put("id", "proof").put("kind", "ATTESTED")
        .put("ref", "test").put("detail", "test");
    var nodes = (ArrayNode) basis.at("/plan/nodes");
    ((ArrayNode) nodes.at("/0/evidenceRefs")).add("proof");
    ((ArrayNode) nodes.at("/0/path")).add(child);
    var other = ((ObjectNode) nodes.get(0)).deepCopy().put("id", "other");
    ((ObjectNode) other.at("/path/0")).remove("identityScope");
    nodes.add(other);
    assertThatThrownBy(() -> new RowModelProfile(basis, Map.of())).isInstanceOf(ProposalRefusal.class)
        .hasMessage("NODE_SCOPE");
    ((ObjectNode) other.at("/path/1")).put("direction", "INVERSE");
    assertThat(evaluate(population(List.of("1", "2"), List.of("a", "b"))).status())
        .isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @Test void collisionScalingAcrossOneHundredGroups() throws Exception {
    linked("INTEGER_V1");
    var first = (ObjectNode) basis.at("/plan/groups/0");
    var code = first.at("/key/0").asText();
    ((ObjectNode) basis.at("/plan/leaves/0")).put("reader", "INTEGER_V1");
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("role", "IDENTITY");
    first.putArray("key").add(code).add(basis.at("/plan/leaves/1/field"));
    for (int i = 1; i < 100; i++) splitOn(stepField(), Integer.toString(i)).put("id", "g" + i);
    var bean = java.lang.management.ManagementFactory.getThreadMXBean();
    java.util.function.LongSupplier allocatedBytes = bean instanceof com.sun.management.ThreadMXBean metrics
        && metrics.isThreadAllocatedMemorySupported() && metrics.isThreadAllocatedMemoryEnabled()
        ? metrics::getCurrentThreadAllocatedBytes : () -> -1;
    for (int size : List.of(6250, 12500, 25000, 50000, 100000)) {
      var rows = java.util.stream.IntStream.range(0, size).boxed().toList();
      var groups = rows.stream().map(i -> Integer.toString(i * 100 / size)).toList();
      var ids = rows.stream().map(i -> i < size - 500 ? i : i - size + 500).toList();
      long ordinary = 0;
      for (int factor : List.of(1, 31)) {
        var profile = population(ids.stream().map(i -> Integer.toString(factor * (rows.size() - i))).toList(), groups);
        profile.values.put(code, ids.stream().map(Object::toString).toList());
        long bytes = allocatedBytes.getAsLong();
        long start = System.nanoTime();
        heldRows(profile, 1000);
        long ms = (System.nanoTime() - start) / 1_000_000;
        long allocated = bytes < 0 ? -1 : allocatedBytes.getAsLong() - bytes;
        System.out.printf("rows=%d factor=%d ms=%d allocatedBytes=%d%n", size, factor, ms, allocated);
        if (factor == 1) ordinary = ms;
        else assertThat(ms).isLessThan(8 * ordinary + 1000);
      }
    }
  }

  @Test void fiveHundredCrossGroupPairsHoldExactlyOneThousandRows() throws Exception {
    linked("INTEGER_V1");
    var second = splitOn(stepField(), "B");
    var groups = new ArrayList<>(Collections.nCopies(100_000, "A"));
    Collections.fill(groups.subList(50_000, groups.size()), "B");
    var codes = java.util.stream.IntStream.range(0, groups.size()).mapToObj(Integer::toString).toList();
    var profile = population(codes, groups);
    var field = second.at("/key/0").asText();
    var keys = new ArrayList<>(profile.values.get(field));
    for (int i = 0; i < 500; i++) keys.set(99_999 - i, keys.get(i));
    profile.values.put(field, keys);
    heldRows(profile, 1_000);
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @Test void compareLargeCsvWithAndWithoutHeldRows() throws Exception {
    linked("INTEGER_V1", "peso");
    var codes = java.util.stream.IntStream.range(0, 100_000).mapToObj(Integer::toString).toList();
    var clean = population(codes, Collections.nCopies(100_000, "A"));
    var mixed = population(new ArrayList<>(codes), Collections.nCopies(100_000, "A"));
    var field = basis.at("/plan/groups/0/key/0").asText();
    var keys = new ArrayList<>(mixed.values.get(field));
    // One thousand held rows: without their key, with a repeated key, without the linked key.
    for (int i = 0; i < 1000; i++)
      if (i < 800) keys.set(i * 100, i < 400 ? null : "D" + i / 2);
      else mixed.values.get("peso").set(i * 100, null);
    mixed.values.put(field, keys);
    for (int round = 0; round < 4; round++) {
      for (var profile : round % 2 == 0 ? List.of(clean, mixed) : List.of(mixed, clean)) {
        long start = System.nanoTime();
        var result = evaluate(profile);
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.PASS);
        if (round > 0) System.out.printf("rows=100000 held=%d ms=%d%n", profile == clean ? 0 : 1000, millis);
      }
    }
  }

  @Test void apiRecordKeyMustStillMatchTheDeclaredKey() throws Exception {
    prepare("casi-riferimento/prima");
    var key = (ArrayNode) basis.at("/plan/groups/0/key");
    var component = key.get(0);
    key.removeAll();
    assertThatIllegalArgumentException().isThrownBy(() -> new RowModelProfile(basis, Map.of()))
        .withMessage("DECLARED_KEY_ORDER");
    key.add(component).add(component);
    assertThatIllegalArgumentException().isThrownBy(() -> validate(basis)).withMessageContaining("uniqueItems");
  }

  @Test void referenceResolvesEvenWhenOnlyTheConvertedSpellingMatches() throws Exception {
    linked("INTEGER_V1", "titolo").put("recordGroup", "all");
    for (int i : List.of(0, 2)) ((ObjectNode) basis.at("/plan/leaves/" + i)).put("reader", "TEXT_NFC_TRIM_V1");
    var profile = population(List.of("1", "2"), List.of("C", " A\u0300\u00a0"));
    profile.values.put("sigla", List.of("À", "C"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @ParameterizedTest
  @ValueSource(strings = {"DECIMAL_DOT_V1", "DECIMAL_COMMA_V1", "DECIMAL_GROUP_DOT_COMMA_V1",
      "DECIMAL_GROUP_COMMA_DOT_V1"})
  void invalidValuesAreReportedBeforeKeyComparison(String reader) throws Exception {
    var step = linked(reader, "peso");
    String fraction = reader.endsWith("COMMA_V1") ? "," : ".";
    String bad = "0" + fraction + "0".repeat(18) + "1";
    var profile = population(List.of(bad, "1", bad + "0"), List.of("A", "B", "C"));
    invalidCells(evaluate(profile), "peso", "[1, 3]");
    profile.values.put("peso", List.of("2", "1", bad));
    invalidCells(evaluate(profile), "peso", "[3]");
    step.putArray("key");
    invalidCells(evaluate(profile), "peso", "[3]");
  }

  private static void invalidCells(RowModelAssessmentService.Result result, String field, String rows) {
    assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.BLOCKED);
    assertThat(result.rules()).filteredOn(r -> r.status().equals("FAIL")).singleElement().satisfies(rule -> {
      assertThat(rule.code()).isEqualTo("TARGET_VALUES_INVALID");
      assertThat(rule.fields()).containsExactly(field);
      assertThat(rule.counterexample()).isEqualTo(field + " " + rows + ": Valore non convertibile.");
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"GEOJSON_V1", "WKT_V1"})
  void geometryReadersAreNotExecutableLotLeaves(String reader) throws Exception {
    linked(reader);
    assertThat(evaluate(population(List.of("{}", "POINT (0 0)"), List.of("A", "B"))).rules())
        .extracting(RowModelAssessmentService.Rule::code).contains("TRANSFORM_UNSUPPORTED");
  }

  @ParameterizedTest
  @ValueSource(strings = {"VALUE_MAP_V1", "VALUE_MAP_V2"})
  void publishedCodesAreTrimmedButNeverGuessed(String reader) throws Exception {
    linked("INTEGER_V1");
    var sample = vector("casi-riferimento/prima").at("/model/plan");
    ((ArrayNode) basis.at("/plan/valueMaps")).add(sample.at("/valueMaps/0"));
    var leaf = (ObjectNode) basis.at("/plan/leaves/2");
    leaf.put("reader", reader).set("valueMapRef", sample.at("/leaves/1/valueMapRef"));
    ((ObjectNode) leaf.get("target")).put("role", "CONCEPT").put("propertyIri", "urn:fixture:prisma:tono");
    if (reader.equals("VALUE_MAP_V2")) {
      var list = (ObjectNode) sample.at("/leaves/1/codelist");
      leaf.set("codelist", list.put("evidenceRef", "file"));
    }
    var profile = population(List.of("1", "2"), List.of("\u00a0B ", "R"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    profile.values.put("titolo", List.of("b", "R"));
    assertThat(evaluate(profile).rules()).filteredOn(r -> r.status().equals("FAIL")).singleElement().satisfies(rule -> {
      assertThat(rule.code()).isEqualTo("VALUE_COVERAGE");
      assertThat(rule.fields()).containsExactly("titolo");
      assertThat(rule.counterexample()).contains("[1]");
    });
  }

  @Test void invalidDestinationOrReferenceIsNotAMissingMatch() throws Exception {
    linked("INTEGER_V1", "titolo").put("recordGroup", "all");
    for (int i : List.of(0, 2)) {
      ((ObjectNode) basis.at("/plan/leaves/" + i)).put("reader", "DECIMAL_DOT_V1");
      ((ObjectNode) basis.at("/plan/leaves/" + i + "/target")).put("propertyIri", "urn:fixture:prisma:peso");
    }
    var profile = population(List.of("1", "2"), List.of("2", "1"));
    profile.values.put("sigla", List.of("invalid", "2"));
    invalidCells(evaluate(profile), "sigla", "[1]");
    profile.values.put("sigla", List.of("1", "2"));
    profile.values.put("titolo", List.of("2", "invalid"));
    invalidCells(evaluate(profile), "titolo", "[2]");
    profile.values.put("titolo", List.of("2", "1"));
    profile.values.put("sigla", List.of("invalid", "invalid"));
    invalidCells(evaluate(profile), "sigla", "[1, 2]");
  }

  private void pointPlan() throws Exception {
    linked("IDENTITY");
    var point = (ObjectNode) basis.at("/plan/leaves/1");
    point.putArray("dependsOn").add("titolo");
    var constructor = point.putObject("constructor").put("constructorId", "POINT_FROM_LAT_LON_V1");
    constructor.putObject("params");
    var inputs = constructor.putArray("inputs");
    inputs.addObject().put("role", "lat").put("fieldName", "peso").put("reader", "DECIMAL_DOT_V1");
    inputs.addObject().put("role", "lon").put("fieldName", "titolo").put("reader", "DECIMAL_COMMA_V1");
  }

  @Test void pointRequiresBothCoordinatesOnlyOnIncludedRows() throws Exception {
    pointPlan();
    var lat = List.of("45", " ");
    var lon = List.of("13", " ");
    var profile = population(lat, lon);
    profile.pointRanges.put("peso", "http://www.w3.org/2001/XMLSchema#decimal");
    var result = evaluate(profile);
    assertThat(result.status()).isEqualTo(RowModelAssessmentService.Status.BLOCKED);
    assertThat(result.rules()).extracting(RowModelAssessmentService.Rule::code).containsOnlyOnce("POINT_INCOMPLETE");
    var exclude = ((ArrayNode) basis.at("/plan/groups")).addObject().put("id", "skip")
        .put("action", "EXCLUDE").put("reason", "Fuori perimetro.");
    exclude.putArray("when").addObject().put("field", "titolo").putArray("in").add(" ");
    profile = population(lat, lon);
    profile.pointRanges.put("peso", "http://www.w3.org/2001/XMLSchema#decimal");
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
  }

  @Test void pointErrorsSurviveInvalidInputAndUnprovenRange() throws Exception {
    pointPlan();
    var profile = population(List.of("91", "bad", "92"), List.of("13", " ", "13"));
    assertThat(evaluate(profile).rules()).filteredOn(r -> r.status().equals("FAIL"))
        .extracting(RowModelAssessmentService.Rule::code)
        .containsExactlyInAnyOrder("POINT_COORDINATE", "POINT_INCOMPLETE", "TARGET_VALUES_INVALID");
  }

  @Test void constructorInputsUseTheirOwnReaderAndReportTheInputColumn() throws Exception {
    pointPlan();
    var profile = population(List.of("90", "-90"), List.of("-180,0", "180"));
    profile.pointRanges.put("peso", "http://www.w3.org/2001/XMLSchema#decimal");
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    profile.values.put("titolo", List.of("0,0000000000000000001", "0.1"));
    invalidCells(evaluate(profile), "titolo", "[1, 2]");
  }

  @Test void duplicateAcrossSavedAndFreshPagesBlocksAfterRestart() throws Exception {
    linked("INTEGER_V1", "peso");
    String raw = "sigla;peso;titolo\nM01;007;Uno\nM02;7;Due\n";
    String file = "sha256:" + SemanticReadService.definitionSha256(raw);
    ((ObjectNode) basis.at("/source/observed")).put("fileHash", file);
    ((ObjectNode) basis.at("/evidence/0")).put("detail", file);
    var rows = evidenceRows(raw, basis.get("source"));
    for (String field : strings(basis.at("/source/projection/header"))) {
      var counts = JSON.createObjectNode();
      for (var row : rows) counts.put(row.get(field), 1);
      ((ObjectNode) basis.at("/source/observed/columns").get(field)).put("frequenciesHash", hash(counts));
    }
    expected.set("binding", JSON.valueToTree(RowModelAssessmentService.binding(basis)));
    var request = command();
    var pins = dynamicPins(request);
    var saved = new java.util.concurrent.atomic.AtomicReference<byte[]>();
    doAnswer(call -> {
      saved.set(call.getArgument(3));
      return null;
    }).when(csv).append(any(), any(), eq(1L), any());
    var delay = java.time.Duration.ofHours(2);
    when(csv.pause(any(), eq(delay))).thenReturn(delay);
    var offsets = new ArrayList<Integer>();
    doAnswer(call -> {
      var page = read(call.getArgument(0, byte[].class));
      offsets.add(page.get("offset").asInt());
      if (offsets.size() == 2) throw new RowModelGateway.Unavailable(delay);
      return bytes(evidencePage(basis, rows, page));
    }).when(owner).csvEvidence(any());
    assertThatThrownBy(() -> dynamic(pins, false).assess(request, tenant, id -> {}))
        .isInstanceOf(RowModelGateway.Unavailable.class);
    verify(owner, never()).attest(any());
    var cursor = new RowModelCsvStore.Cursor(1, 1, saved.get().length);
    doAnswer(call -> new RowModelCsvStore.Progress(RowModelCsvStore.Phase.READING,
        new RowModelCsvStore.Claim(call.getArgument(1, RowModelCsvStore.Review.class).scope(),
            call.getArgument(2), UUID.randomUUID(), 2, java.time.Instant.MAX, cursor), null, null))
        .when(csv).admit(any(), any(), any(), any());
    when(csv.load(any(), eq(0))).thenReturn(saved.get());
    var response = dynamic(pins, true).assess(request, tenant, id -> {});
    assertThat(offsets).containsExactly(0, 1, 1);
    assertThat(response.path("state").asText()).isEqualTo("BLOCKED");
    assertThat(sent.at("/model/result/rules").findValuesAsText("code")).containsOnlyOnce("NODE_KEY_REPEATED");
  }

  @ParameterizedTest @ValueSource(ints = {10_000,10_001,100_000})
  void everyRowUpToTheLastKey(int rows) throws Exception {
    linked("INTEGER_V1", "peso");
    var codes = java.util.stream.IntStream.range(0, rows).mapToObj(Integer::toString)
        .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    var profile = population(codes, Collections.nCopies(codes.size(), "A"));
    assertThat(evaluate(profile).status()).isEqualTo(RowModelAssessmentService.Status.PASS);
    codes.set(rows-1, "000");
    assertThat(evaluate(profile).rules()).extracting(RowModelAssessmentService.Rule::code)
        .containsOnlyOnce("NODE_KEY_REPEATED");
  }

  /** The lease of a verification is 30 seconds and the last step, after the last page, does not renew it. */
  @Test @org.junit.jupiter.api.Timeout(30) void aLargeFileIsVerifiedInBoundedPages() throws Exception {
    prepare("casi-riferimento/csv");
    int rows = 100_000;
    var columns = new LinkedHashMap<String,List<String>>();
    columns.put("sigla", java.util.stream.IntStream.range(0, rows).mapToObj(i -> "M" + i).toList());
    columns.put("titolo", java.util.stream.IntStream.range(0, rows).mapToObj(i -> "Titolo " + i % 7).toList());
    var observed = ((ObjectNode) basis.at("/source/observed")).put("rowCount", rows);
    columns.forEach((name, cells) -> ((ObjectNode) observed.get("columns")).set(name, frequencies(cells)));
    var profileHash = hash(basis.get("source"));
    var large = new RowModelNegotiation.Source(source.sourceId(), source.profileId(), 1, source.unitRef(),
        source.schemaHash(), profileHash, source.contracts(), List.of(), List.of(), List.of());
    remote = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of(large)), store, csv);
    doAnswer(call -> {
      var asked = read(call.getArgument(0, byte[].class));
      int offset = asked.get("offset").asInt(), end = Math.min(offset + asked.get("limit").asInt(), rows);
      pages++;
      var page = JSON.createObjectNode().put("profileHash", profileHash).put("offset", offset);
      page.putArray("notRecords");
      if (end == rows) page.putNull("nextOffset");
      else page.put("nextOffset", end);
      page.set("columns", JSON.valueToTree(columns.entrySet().stream()
          .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().subList(offset, end)))));
      return bytes(page);
    }).when(owner).csvEvidence(any());
    doAnswer(call -> {
      sent = read(call.getArgument(0, byte[].class));
      return bytes(ack());
    }).when(owner).attest(any());
    assertThat(assess().get("state").asText()).as("%s", sent).isEqualTo("PASS");
    assertThat(pages).isEqualTo(13);
  }

  @Test void groupOverlapNoUsableKeysAndUnmotivatedExclusionFail() throws Exception {
    prepare("casi-riferimento/csv");
    var groups = (ArrayNode) basis.at("/plan/groups");
    var first = (ObjectNode) groups.get(0);
    var id = first.at("/key/0").asText();
    var other = basis.at("/plan/leaves/1/field").asText();
    var profile = new RowModelProfile(basis, Map.of());
    profile.values.put(other, List.of("x", "y"));
    for (String value : List.of("x", " ")) {
      profile.values.put(id, List.of("x", value));
      new RowModelV2Checks(profile).groups();
    }
    profile.values.put(id, Arrays.asList(null, " "));
    assertThatThrownBy(new RowModelV2Checks(profile)::groups)
        .isInstanceOfSatisfying(RowModelIndex.Violation.class,
            e -> assertThat(e.code).isEqualTo("KEY_COMPLETENESS_UNIQUENESS"));
    var specific = first.deepCopy().put("id", "first");
    specific.putArray("when").addObject().put("field", other).putArray("in").add("x");
    groups.add(specific);
    groups.add(specific.deepCopy().put("id", "second"));
    var overlap = new RowModelProfile(basis, Map.of());
    overlap.values.put(other, List.of("x", "y"));
    overlap.values.put(id, List.of("a", "b"));
    assertThatThrownBy(new RowModelV2Checks(overlap)::groups).isInstanceOfSatisfying(RowModelIndex.Violation.class,
        e -> assertThat(e.code).isEqualTo("GROUP_OVERLAP"));
    groups.remove(2);
    var excluded = (ObjectNode) groups.get(1);
    excluded.put("action", "EXCLUDE");
    excluded.remove(List.of("key", "scope", "classIri"));
    validate(basis);
    excluded.remove("reason");
    assertThatIllegalArgumentException().isThrownBy(() -> validate(basis));
    verify(owner, never()).attest(any());
  }

  @Test void noEvidenceAndNoPartialSuccess() throws Exception {
    prepare("casi-riferimento/csv");
    doReturn(new byte[0]).when(owner).csvEvidence(any());
    assertThat(assess().get("state").asText()).isEqualTo("BLOCKED");
    assertThat(sent.at("/model/result/rules").findValuesAsText("code")).contains("VALUE_EVIDENCE_MISSING");
    var bad = ack();
    ((ObjectNode) bad.get("next")).put("action", "POLL");
    doReturn(bytes(bad)).when(owner).attest(any());
    assertThatThrownBy(this::assess).isInstanceOf(RowModelGateway.Rejected.class);
    bad.remove("next");
    doReturn(bytes(bad)).when(owner).attest(any());
    assertThatThrownBy(this::assess).isInstanceOf(RowModelGateway.Rejected.class);
  }

  @Test void noPartialMapOrCrossGenerationProof() throws Exception {
    prepare("casi-riferimento/prima");
    var request = codes();
    ((ArrayNode) request.get("values")).addObject().put("code", " Z ");
    var result = remote.codelist(bytes(request), tenant, id -> {});
    assertThat(result.get("candidate").isNull()).isTrue();
    assertThat(result.get("matched").asLong()).isEqualTo(2);
    assertThat(result.get("unmatched").asLong()).isOne();
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
    assertThatThrownBy(() -> remote.codelist(bytes(request.put("generation", "old")), tenant, id -> {}))
        .isInstanceOf(RowModelRemote.Stale.class);
    var pair = codes().put("criterion", "PAIR");
    for (var value : pair.get("values")) ((ObjectNode) value).put("count", 2).put("description", "other");
    var mismatch = remote.codelist(bytes(pair), tenant, id -> {});
    assertThat(mismatch.get("ambiguous").asLong()).isEqualTo(2);
    assertThat(mismatch.get("unmatched").asLong()).isEqualTo(2);
    assertThat(mismatch.get("candidate").isNull()).isTrue();
    verifyNoInteractions(owner);
  }

  @Test void changedGenerationStopsBeforeAttestingEvenWhenTheCatalogIsUnchanged() throws Exception {
    prepare("casi-riferimento/array");
    var other = new RowModelCatalog.Release(null, new RowModelCatalog.View(release.view().catalog(), "next"),
        release.manifest(), release.evaluator());
    when(catalog.snapshot()).thenReturn(release, other);
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
    verifyNoInteractions(owner);
  }

  @Test void weightedDistinctAndPairProofsUseEveryRow() throws Exception {
    prepare("casi-riferimento/prima");
    var request = codes();
    ((ObjectNode) request.at("/values/0")).put("count", 2);
    assertThatIllegalArgumentException().isThrownBy(() -> remote.codelist(bytes(request), tenant, id -> {}));
    ((ObjectNode) request.at("/values/1")).put("count", 5);
    var result = remote.codelist(bytes(request), tenant, id -> {});
    assertThat(result.at("/candidate/codelist/rows/matched").asLong()).isEqualTo(7L);
    assertThat(result.at("/candidate/codelist/basis").asText()).isEqualTo("DISTINCT");
    ((ObjectNode) request.at("/values/1")).put("code", "0R");
    assertThat(remote.codelist(bytes(request), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"missing", "null", "false", "[null]", "[\"0\"]", "[-1]", "[2]", "[1,0]", "[0,0]", "[4294967296]"})
  void malformedExclusionsNeverAttest(String raw) throws Exception {
    prepare("casi-riferimento/csv");
    var page = JSON.createObjectNode().put("profileHash", hash(basis.get("source"))).put("offset", 0).putNull("nextOffset");
    var columns = page.putObject("columns");
    columns.putArray("sigla").add("M01").add("M02");
    columns.putArray("titolo").add("Luce").add("Ombra");
    if (!raw.equals("missing")) page.set("notRecords", JSON.readTree(raw));
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("CSV_PAGE");
    verify(owner, never()).attest(any());
  }

  @Test void wrongCsvOffsetOrFrequenciesNeverAttest() throws Exception {
    prepare("casi-riferimento/csv");
    var page = JSON.createObjectNode().put("profileHash", hash(basis.get("source"))).put("offset", 1).putNull("nextOffset");
    page.putArray("notRecords").add(1);
    var cols = page.putObject("columns");
    cols.putArray("sigla").add("M01").add("M02");
    cols.putArray("titolo").add("Luce").add("changed");
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("CSV_PAGE");
    doReturn(bytes(page.put("offset", 0))).when(owner).csvEvidence(any());
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("CSV_FREQUENCIES");
    verify(owner, never()).attest(any());
  }

  @Test void policyRevocationBetweenPagesStopsBeforeAttestation() throws Exception {
    prepare("casi-riferimento/liste");
    useListIdentifier();
    var request = command();
    assertThatThrownBy(() -> dynamic(dynamicPins(request), true).assess(request, tenant, id -> {
      if (pages > 0) throw new SecurityException();
    })).isInstanceOf(SecurityException.class);
    assertThat(pages).isOne();
    verify(owner, never()).attest(any());
  }

  @Test void realSourceIsTheOnlyV2GrantAndUnitPinIsIndependentOfProjection() throws Exception {
    prepare("casi-riferimento/prima");
    var grants = new ArrayList<String>();
    remote.codelist(bytes(codes()), tenant, grants::add);
    remote.assess(command(), tenant, grants::add);
    assertThat(grants).hasSize(5).containsOnly(source.sourceId());
    var wrong = codes().put("profileHash", hash(manifest));
    assertThatThrownBy(() -> remote.codelist(bytes(wrong), tenant, grants::add)).isInstanceOf(SecurityException.class);
    ((ObjectNode) basis.at("/source/unitProfileRef")).put("schemaHash", hash(manifest));
    assertThatThrownBy(this::assess).isInstanceOf(SecurityException.class);
    var updated = new RowModelNegotiation.Source(source.sourceId(), source.profileId(), 1, source.unitRef(),
        hash(manifest), hash(basis.get("source")), source.contracts(), List.of(), List.of(), List.of());
    assertThat(new RowModelNegotiation(true, List.of(updated)).check(basis)).isEqualTo(updated);
    ((ObjectNode) basis.get("source")).put("sourceId", "foreign");
    assertThatThrownBy(this::assess).isInstanceOf(SecurityException.class);
    verify(owner, times(1)).attest(any());
  }

  private ObjectNode jointModel(CodelistV2ExchangeTest f, RowModelCatalog.View view, String practice, boolean api) {
    var leaf = (ObjectNode)basis.at("/plan/leaves/1");
    var fixture = f.fixture;
    var proposal = fixture.proposal;
    var field = leaf.get("field").asText();
    proposal.put("field",field);
    ((ObjectNode)proposal.at("/fields/0")).put("field",field);
    if (!api) {
      fixture.observations.removeAll();
      for (int i=0;i<5;i++) {
        ((ObjectNode)fixture.pages.at("/0/concepts/"+i)).putArray("notations").add(field+i);
        fixture.observe(field+i,i==4 ? 4 : 5);
      }
    }
    for (var obs : fixture.observations) ((ObjectNode)obs.at("/input/0")).put("field",field);
    var target = (ObjectNode)proposal.get("target");
    for (String name : List.of("node","propertyIri")) target.set(name,leaf.get("target").get(name));
    target.set("rangeIri",leaf.at(api ? "/codelist/rangeIri" : "/codelist/rule/rangeIri"));
    var gen = CodelistEvidenceReader.generation(view);
    fixture.manifest.put("generation",gen).set("publicationSetId",basis.at("/catalog/publicationSetId"));
    ((ObjectNode)fixture.pages.get(0)).put("generation",gen);
    for (var concept : fixture.pages.at("/0/concepts"))
      ((ObjectNode)concept).putArray("types").add(target.get("rangeIri"));
    CodelistV2SelectionTest.seal(fixture.base);
    var context = (ObjectNode)fixture.evidence.get("context");
    context.put("generation",gen).put("catalogHash",view.catalog().hash()).put("practiceRef",practice)
        .put("basis",api ? "FIRST_API_LOT" : "CSV_FILE")
        .put("tenant",tenant).put("sourceId",source.sourceId()).put("profileHash",source.profileHash());
    for (String k : List.of("analysisId","revision")) context.set(k,basis.get(k));
    var verified = fixture.verify(fixture.base);
    var published = (ObjectNode)verified.get("published");
    var rule = published.get("rule");
    leaf.set("codelist",published.deepCopy().set("evidenceRef",context.get("evidenceRef")));
    leaf.set("valueMapRef",rule.get("valueMapRef"));
    var map = (ObjectNode)basis.at("/plan/valueMaps/0");
    for (String k : List.of("revisionId","valueMapRef")) map.set(k,rule.get(k));
    map.put("targetVocabulary",target.get("schemeIri").asText()+"@"+rule.get("publicationSetId").asText());
    var definition = map.putObject("definition").put("kind","INDEX_REF");
    definition.set("targetVocabulary",map.get("targetVocabulary"));
    for (String k : List.of("indexRef","indexHash")) definition.set(k,rule.get(k));
    map.put("definitionSha256",hash(definition).substring(7));

    return verified;
  }

  @Test void wholeModelWithSecondProfile() throws Exception {
    prepare("casi-riferimento/prima");
    var f = new CodelistV2ExchangeTest();
    var pin = f.owner;
    var fixture = f.fixture;
    var verified = jointModel(f,release.view(),pin.get("practiceRef").asText(),true);
    var target = fixture.proposal.get("target");
    var gen = CodelistEvidenceReader.generation(release.view());
    pin.remove(List.of("assetId","fileHash"));
    pin.put("tenant",tenant).put("generation",gen).put("sourceId",source.sourceId()).put("profileHash",source.profileHash());
    pin.set("catalog",basis.get("catalog"));
    pin.set("unitProfileRef",basis.at("/source/unitProfileRef"));
    String attestation = CodelistV2Exchange.attestation(f.request);
    pin.putArray("evidenceHashes").add(attestation);
    doAnswer(call -> bytes(pin)).when(owner).verificationPinV2(any(),eq(1),any(),isNull());
    doAnswer(call -> {
      sent = read(call.getArgument(0,byte[].class));
      return bytes(ack());
    }).when(owner).attest(any());
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    when(db.update(anyString(),any(Object[].class))).thenReturn(1);
    var membership = new RowModelPins.Membership(null,Map.of("ref",attestation));
    when(db.query(contains("select attestation"),org.mockito.ArgumentMatchers
        .<org.springframework.jdbc.core.RowMapper<RowModelPins.Membership>>any(),any(Object[].class)))
        .thenReturn(List.of(membership));
    when(store.load(eq(tenant),eq(RowModelPins.stableDigest(pin)),isNull(),any())).thenReturn(verified);
    remote = new RowModelRemote(catalog,owner,new RowModelNegotiation(true,List.of(source),false,true,List.of()),
        store,csv,new RowModelPins(tenant,catalog,owner,db,java.time.Clock.systemUTC()));
    var exchange = new CodelistV2Exchange((t,v,p,r) -> List.of(fixture.base),db);
    remote.enable(exchange);
    var request = read(command());
    request.set("practiceRef",pin.get("practiceRef"));
    request.putArray("extensions").add(CodelistV2Contract.PROFILE);
    var response = remote.assess(bytes(request),tenant,id -> {});
    assertThat(response.path("state").asText()).isEqualTo("VERIFICATO_SU_SCHEMA");
    assertThat(response.size()).isEqualTo(3);
    assertThat(sent.get("extensions").equals(request.get("extensions"))).isTrue();
    assertThat(sent.at("/model/plan").equals(basis.get("plan"))).isTrue();
    assertThat(sent.at("/model/result/binding").equals(JSON.valueToTree(RowModelAssessmentService.binding(basis)))).isTrue();
    verify(store).requireBinding(eq(tenant),any(),eq(exchange.binding(RowModelPins.stableDigest(pin),
        exchange.choices(tenant,release.view(),target))));
    ((ObjectNode)request.at("/basis/plan/leaves/1/codelist")).put("evidenceRef","urn:wrong");
    assertThatIllegalArgumentException().isThrownBy(() -> remote.assess(bytes(request),tenant,id -> {}));
    request.putArray("extensions").add(CODELIST);
    assertThatIllegalArgumentException().isThrownBy(() -> remote.assess(bytes(request),tenant,id -> {}));
    verify(owner).attest(any());
    request.putArray("extensions").add(CodelistV2Contract.PROFILE);
    request.set("basis",basis);
    doReturn(new byte[]{'{'}).when(owner).attest(any());
    assertThatThrownBy(() -> remote.assess(bytes(request),tenant,id -> {})).isInstanceOf(RowModelGateway.Unavailable.class);
  }

  private ObjectNode pairRequest() {
    var pair = codes().put("criterion", "PAIR");
    ((ObjectNode) pair.at("/values/0")).put("description", "Blu");
    ((ObjectNode) pair.at("/values/1")).put("description", "Rosso");
    return pair;
  }

  @Test void schemaPairMustResolveAttestedRelationWithEveryEnumCode() throws Exception {
    prepare("casi-riferimento/prima");
    var request = pairRequest();
    assertThat(remote.codelist(bytes(request), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThat(proof.at("/coverage/rejected/0/reason").asText()).isEqualTo("PAIR_UNPROVEN");
    var evidence = ((ArrayNode) basis.get("evidence")).addObject().put("kind", "ATTESTED")
        .put("id", "pair").put("ref", "synthetic:pair").put("detail", "Relazione completa.");
    var leaf = (ObjectNode) basis.at("/plan/leaves/1");
    leaf.putArray("dependsOn").add("/nome");
    ((ArrayNode) leaf.get("evidenceRefs")).add("pair");
    var pairs = List.of(new RowModelNegotiation.Pair("R", "Rosso"), new RowModelNegotiation.Pair("B", "Blu"));
    var relation = new RowModelNegotiation.PairRelation(hash(request.get("values")), hash(evidence), pairs);
    var p = source.classifications().getFirst();
    var policy = new RowModelNegotiation.Classification(p.catalogHash(), generation, p.field(), p.propertyIri(),
        p.rangeIri(), p.valueMapRef(), p.branch(), p.level(), p.edition(), p.period(), "/nome", "pair", List.of(), relation);
    var configured = new RowModelNegotiation.Source(source.sourceId(), source.profileId(), 1, source.unitRef(),
        source.schemaHash(), source.profileHash(), source.contracts(), List.of(policy), List.of(), List.of());
    var invalid = JSON.<ObjectNode>valueToTree(configured);
    ((ObjectNode) invalid.at("/classifications/0/relation")).put("pairsHash", source.profileHash());
    var badPin = new RowModelNegotiation(true, List.of(JSON.treeToValue(invalid, RowModelNegotiation.Source.class)));
    var divergent = new RowModelRemote(catalog, owner, badPin, store, csv);
    assertThat(divergent.codelist(bytes(request), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThat(proof.at("/coverage/rejected/0/reason").asText()).isEqualTo("PAIR_UNPROVEN");
    // The conformance manifest has only notations. The owner mirror also provides approved labels.
    var mirror = RowModelMirror.synthetic(manifest.path("turtle").asText() + """
        v:blu skos:prefLabel "Blu" .
        v:rosso skos:prefLabel "Rosso" .
        """, generation);
    var labels = new RowModelAssessmentService(mirror, hash(manifest));
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(null, release.view(), bytes(manifest), labels));
    remote = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of(configured)), store, csv);
    var incomplete = pairRequest();
    ((ArrayNode) incomplete.get("values")).remove(1);
    assertThat(remote.codelist(bytes(incomplete), tenant, id -> {}).get("candidate").isNull()).isTrue();
    var candidate = remote.codelist(bytes(request), tenant, id -> {}).at("/candidate/codelist");
    assertThat(candidate.path("descriptionField").asText()).isEqualTo("/nome");
    assertThat(candidate.has("rows")).isFalse();
    leaf.set("codelist", candidate);
    expected.set("binding", JSON.valueToTree(RowModelAssessmentService.binding(basis)));
    assertThat(assess().path("state").asText()).isEqualTo("VERIFICATO_SU_SCHEMA");
    evidence.put("ref", "synthetic:foreign");
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("PAIR_UNPROVEN");
    leaf.putArray("dependsOn");
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("INPUT_DEPENDENCY");
    verify(owner, never()).csvEvidence(any());
    verify(owner, times(1)).attest(any());
  }

  @Test void filePairMustBeOnTheSameRowEvenWhenBothColumnHistogramsMatch() throws Exception {
    prepare("casi-riferimento/csv");
    var file = (ObjectNode) basis.at("/source/observed");
    file.put("fileHash", "sha256:" + SemanticReadService.definitionSha256("sigla;titolo\nM01;B\nM02;R\n"));
    ((ObjectNode) file.at("/columns/titolo")).put("frequenciesHash", hash(JSON.createObjectNode().put("B", 1).put("R", 1)));
    var p = source.classifications().getFirst();
    var policy = new RowModelNegotiation.Classification(p.catalogHash(), generation, "titolo", p.propertyIri(),
        p.rangeIri(), p.valueMapRef(), p.branch(), p.level(), p.edition(), p.period(), "sigla", "file", List.of(), null);
    var profileHash = hash(basis.get("source"));
    var configured = new RowModelNegotiation.Source(source.sourceId(), source.profileId(), 1, source.unitRef(),
        source.schemaHash(), profileHash, source.contracts(), List.of(policy), List.of(), List.of());
    var mirror = RowModelMirror.synthetic(manifest.path("turtle").asText() + """
        v:blu skos:prefLabel "M01" .
        v:rosso skos:prefLabel "M02" .
        """, generation);
    var labels = new RowModelAssessmentService(mirror, hash(manifest));
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(null, release.view(), bytes(manifest), labels));
    remote = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of(configured)), store, csv);
    var request = JSON.createObjectNode().put("sourceId", source.sourceId()).put("profileHash", profileHash)
        .put("generation", generation).put("field", "titolo").put("criterion", "PAIR")
        .put("propertyIri", p.propertyIri()).put("period", p.period());
    for (String key : List.of("analysisId", "catalog")) request.set(key, basis.get(key));
    var values = request.putArray("values");
    values.addObject().put("code", "R").put("description", "M02").put("count", 1);
    values.addObject().put("code", "B").put("description", "M01").put("count", 1);
    var candidate = remote.codelist(bytes(request), tenant, id -> {}).get("candidate");
    assertThat(candidate.at("/codelist/rows/matched").asInt()).isEqualTo(2);
    var leaf = (ObjectNode) basis.at("/plan/leaves/1");
    leaf.put("reader", "VALUE_MAP_V2").put("valueMapRef", p.valueMapRef());
    leaf.set("codelist", candidate.get("codelist"));
    leaf.putArray("dependsOn").add("sigla");
    ((ObjectNode) leaf.get("target")).put("role", "CONCEPT").put("propertyIri", p.propertyIri());
    ((ArrayNode) basis.at("/plan/valueMaps")).add(candidate.get("valueMap"));
    expected.set("binding", JSON.valueToTree(RowModelAssessmentService.binding(basis)));
    var page = JSON.createObjectNode().put("profileHash", profileHash).put("offset", 0).putNull("nextOffset");
    page.putArray("notRecords");
    var columns = page.putObject("columns");
    columns.putArray("sigla").add("M01").add("M02");
    columns.putArray("titolo").add("B").add("R");
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThat(assess().path("state").asText()).isEqualTo("PASS");
    columns.putArray("sigla").add("M02").add("M01");
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
    verify(owner, times(1)).attest(any());
  }

  @Test void integrationPairsUseTheClosedTenMembersAndCanonicalDigest() throws Exception {
    prepare("casi-riferimento/prima");
    var request = codes().put("criterion", "PAIR");
    request.putArray("values").addObject().put("code", "02").put("description", "Verde");
    ((ArrayNode) request.get("values")).addObject().put("code", "01").put("description", "Blu");
    assertThat(request.size()).isEqualTo(10);
    assertThat(remote.codelist(bytes(request), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThat(proof.path("valuesHash").asText())
        .isEqualTo("sha256:9c4c6d30c4765857b96a84abf2e4464101bb728748b55cd52d28908d2efdb27d");
    request.put("descriptionField", "/nome");
    assertThatIllegalArgumentException().isThrownBy(() -> remote.codelist(bytes(request), tenant, id -> {}));
    verifyNoInteractions(owner);
  }

  @Test void incompatiblePairsHaveOneDistinctAndBothFrequencies() throws Exception {
    prepare("casi-riferimento/prima");
    var request = pairRequest();
    ((ObjectNode) request.at("/values/0")).put("count", 3);
    ((ObjectNode) request.at("/values/1")).put("code", "B").put("count", 5);
    var result = remote.codelist(bytes(request), tenant, id -> {});
    assertThat(result.get("candidate").isNull()).isTrue();
    assertThat(result.path("unmatched").asLong()).isOne();
    assertThat(result.path("ambiguous").asLong()).isOne();
    assertThat(proof.at("/rows/ambiguous").asLong()).isEqualTo(8);
    assertThat(proof.at("/rows/unmatched").asLong()).isEqualTo(8);
    assertThat(proof.path("distinctHash").asText()).isEqualTo(hash(JSON.createArrayNode().add("B")));
    assertThat(proof.has("values")).isFalse();
    var review = codes();
    review.putArray("values").addObject().put("code", "Z").put("count", 1);
    remote.codelist(bytes(review), tenant, id -> {});
    assertThat(proof.get("distinctHash")).isEqualTo(vector("esempi/esito").findValue("distinctHash"));
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.Stale.class);
    verifyNoInteractions(owner);
  }

  private RowModelPins dynamicPins(byte[] request) {
    var pins = mock(RowModelPins.class);
    var pin = new RowModelPins.Pin(source, "pin", UUID.fromString(read(request).get("practiceRef").asText()),
        UUID.randomUUID(), basis.at("/source/observed/fileHash").asText());
    when(pins.pageSize(anyLong(), anyInt())).thenReturn(512);
    when(pins.model(any(), any(), any())).thenReturn(pin);
    when(csv.admit(any(), any(), any(), any())).thenAnswer(call -> {
      var claim = new RowModelCsvStore.Claim(call.getArgument(1, RowModelCsvStore.Review.class).scope(),
          call.getArgument(2), UUID.randomUUID(), 1, java.time.Instant.MAX, new RowModelCsvStore.Cursor(0, 0, 0));
      return new RowModelCsvStore.Progress(RowModelCsvStore.Phase.READING, claim, null, null);
    });
    return pins;
  }

  private RowModelRemote dynamic(RowModelPins pins, boolean enabled) {
    return new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of(), enabled), store, csv, pins);
  }

  @ParameterizedTest
  @CsvSource({
      "installed,false,anyTitle,CLASS_UNRESOLVED",
      "dynamic,false,anyTitle,PASS",
      "dynamic,false,fileTitle,PASS",
      "dynamic,true,fileTitle,PASS",
      "dynamic,true,titolo,DOMAIN_NOT_ESTABLISHED",
      "dynamic,false,fileNumber,RANGE_TYPE_INCOMPATIBLE",
      "dynamic,false,fileLiteral,PASS",
      "dynamic,false,filePlain,PASS",
      "dynamic,true,missing,PROPERTY_UNRESOLVED"
  })
  void datasetMetadata(String route, boolean enabled, String property, String outcome) throws Exception {
    prepare("casi-riferimento/csv");
    var extended = manifest.deepCopy().put("turtle", manifest.get("turtle").asText() + """
        :anyTitle a owl:DatatypeProperty ; rdfs:domain owl:Thing ; rdfs:range xsd:string .
        :fileTitle a owl:DatatypeProperty ; rdfs:domain <http://www.w3.org/ns/dcat#Dataset> ; rdfs:range xsd:string .
        :fileNumber a owl:DatatypeProperty ; rdfs:domain <http://www.w3.org/ns/dcat#Dataset> ; rdfs:range xsd:integer .
        :fileLiteral a owl:DatatypeProperty ; rdfs:domain <http://www.w3.org/ns/dcat#Dataset> ; rdfs:range rdfs:Literal .
        :filePlain a owl:DatatypeProperty ; rdfs:domain <http://www.w3.org/ns/dcat#Dataset> ; rdfs:range <http://www.w3.org/1999/02/22-rdf-syntax-ns#PlainLiteral> .
        """);
    var mirror = RowModelMirror.synthetic(extended.get("turtle").asText(), generation);
    var original = release.view().catalog();
    var pin = new RowModelCatalog.Catalog(original.version(), original.publicationSetId(), hash(extended));
    var evaluator = new RowModelAssessmentService(mirror, pin.hash());
    when(catalog.snapshot()).thenReturn(new RowModelCatalog.Release(null, new RowModelCatalog.View(pin, generation),
        bytes(extended), evaluator));
    basis.set("catalog", JSON.valueToTree(pin));
    ((ObjectNode) basis.at("/plan/roots")).put("dataset", "http://www.w3.org/ns/dcat#Dataset");
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("node", "dataset").put("role", "METADATA")
        .put("propertyIri", "urn:fixture:prisma:" + property);
    var request = command();
    var service = route.equals("installed") ? remote : dynamic(dynamicPins(request), enabled);
    doAnswer(call -> {
      sent = read(call.getArgument(0, byte[].class));
      assertThat(sent.get("manifest")).isEqualTo(extended);
      return bytes(ack());
    }).when(owner).attest(any());
    var response = service.assess(request, tenant, id -> {});
    assertThat(sent.at("/model/result/binding")).isEqualTo(JSON.valueToTree(RowModelAssessmentService.binding(basis)));
    var codes = sent.at("/model/result/rules").findValuesAsText("code");
    if (outcome.equals("PASS")) {
      assertThat(response.path("state").asText()).isEqualTo("PASS");
      assertThat(codes).contains("DATASET_CLASS", "TERMINAL_RANGE");
    } else {
      assertThat(response.path("state").asText()).isEqualTo("BLOCKED");
      assertThat(codes).contains(outcome);
      if (!outcome.equals("CLASS_UNRESOLVED")) assertThat(codes).doesNotContain("CLASS_UNRESOLVED");
    }
  }

  @ParameterizedTest
  @CsvSource({
      "csv,false", "csv,true", "csv-errore,false", "csv-errore,true", "decimali,false", "decimali,true",
      "esclusione,false", "esclusione,true", "liste,false", "liste,true"
  })
  void historicalCsvSurvivesOptionChange(String name, boolean enabled) throws Exception {
    lostReceipt(name, enabled, !enabled, false);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void lostReceiptIsRedeliveredBySemanticAloneUnlessRevoked(boolean revoked) throws Exception {
    lostReceipt("esclusione", false, false, revoked);
  }

  private void lostReceipt(String name, boolean enabled, boolean resumed, boolean revoked) throws Exception {
    prepare("casi-riferimento/" + name);
    if ("liste".equals(name)) useListIdentifier();
    var request = command();
    var pins = dynamicPins(request);
    var pending = new java.util.concurrent.atomic.AtomicReference<RowModelCsvStore.Delivery>();
    doAnswer(call -> {
      pending.set(new RowModelCsvStore.Delivery(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3)));
      return null;
    }).when(csv).sending(any(), any(), any(), any());
    var delay = java.time.Duration.ofHours(5);
    when(csv.pause(any(), eq(delay))).thenReturn(delay);
    var receipts = new HashMap<String,byte[]>();
    doAnswer(call -> {
      var body = call.getArgument(0, byte[].class);
      assertThat(body).isEqualTo(pending.get().body());
      sent = read(body);
      assertThat(sent.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder(
          "practiceRef", "analysisId", "expectedVersion", "model", "manifest", "generation");
      var previous = receipts.putIfAbsent(hash(sent), bytes(ack()));
      if (previous == null) throw new RowModelGateway.Unavailable(delay);
      return previous;
    }).when(owner).attest(any());
    var first = dynamic(pins, enabled);
    assertThatThrownBy(() -> first.assess(request, tenant, id -> {})).isInstanceOf(RowModelGateway.Unavailable.class);
    if ("liste".equals(name)) assertThat(sent.at("/model/result/status").asText()).isEqualTo("PASS");
    else RowModelParity.compare("v2", name, vector("casi-riferimento/" + name), sent.at("/model/result"));
    var saved = pending.get();
    verify(csv).pause(saved.claim(), delay);
    var restart = dynamic(pins, resumed);
    when(csv.due(false)).thenReturn(saved);
    if (revoked) {
      assertThatThrownBy(() -> restart.deliverPending(actor -> id -> { throw new SecurityException(); }))
          .isInstanceOf(SecurityException.class);
      verify(owner).attest(any());
      verify(csv, never()).acknowledge(any(), any(), any());
    } else {
      restart.deliverPending(actor -> id -> assertThat(id).isEqualTo(source.sourceId()));
      verify(owner, times(2)).attest(any());
      var response = read(receipts.values().iterator().next());
      response.remove("next");
      verify(csv).acknowledge(saved.claim(), saved.review(), canonical(response));
    }
    assertThat(receipts).hasSize(1);
    verify(owner, times(2)).csvEvidence(any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"page", "dispatch", "receipt"})
  void draftRevocationStopsTheNextEffect(String stage) throws Exception {
    prepare("casi-riferimento/esclusione");
    var request = command();
    var pins = mock(RowModelPins.class);
    var pin = new RowModelPins.Pin(source, "pin", UUID.fromString(read(request).get("practiceRef").asText()),
        UUID.randomUUID(), basis.at("/source/observed/fileHash").asText());
    when(pins.pageSize(anyLong(), anyInt())).thenReturn(512);
    when(pins.model(any(), any(), any())).thenReturn(pin);
    when(csv.admit(any(), any(), any(), any())).thenAnswer(call -> {
      var claim = new RowModelCsvStore.Claim(call.getArgument(1, RowModelCsvStore.Review.class).scope(),
          call.getArgument(2), UUID.randomUUID(), 1, java.time.Instant.MAX, new RowModelCsvStore.Cursor(0, 0, 0));
      return new RowModelCsvStore.Progress(RowModelCsvStore.Phase.READING, claim, null, null);
    });
    var dispatch = new java.util.concurrent.atomic.AtomicBoolean();
    doAnswer(call -> { dispatch.set(true); return null; }).when(csv).beforeSend(any(), any());
    var dynamic = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of()), store, csv, pins);
    assertThatThrownBy(() -> dynamic.assess(request, tenant, id -> {
      assertThat(id).isEqualTo(source.sourceId());
      if (stage.equals("page") && pages > 0 || stage.equals("dispatch") && dispatch.get()
          || stage.equals("receipt") && sent != null) throw new SecurityException();
    })).isInstanceOf(SecurityException.class);
    verify(owner, times(stage.equals("page") ? 1 : 2)).csvEvidence(any());
    verify(owner, times(stage.equals("receipt") ? 1 : 0)).attest(any());
    verify(csv, never()).acknowledge(any(), any(), any());
  }

  static final class AssessmentHttp {
    private final LocalAuthorization runtime;
    private final TrustedPrincipal principal;
    private final RowModelRemoteProperties settings;
    private final Grant draft;

    AssessmentHttp(String tenant) throws Exception {
      var scopeName = "ouf.semantic.row-model.assess";
      runtime = TestAuthorization.runtime("owner", "SERVICE", Set.of(scopeName));
      var base = runtime.currentSnapshot().bundle();
      var grant = base.grants().getFirst();
      draft = new Grant("csv-draft-v2:" + UUID.nameUUIDFromBytes(tenant.getBytes(UTF_8)) + ":assess",
          scopeName, tenant, null, "owner", null, grant.validFrom(), grant.validUntil(),
          new GrantConstraints("ALLOW", null, "semantic.row-model", null,
              Map.of("sourceMode", "CSV", "sourceState", "DRAFT"), null, null, null, null, null));
      TestAuthorization.install(runtime, new PolicyBundle(base.bundleId(), base.version() + 1,
          base.publishedAt(), base.capabilities(), List.of(draft)));
      principal = new TrustedPrincipal(new PrincipalContext("owner", tenant, PrincipalContext.ActorType.SERVICE,
          "owner", "acr", "issuer", "audience", Set.of(scopeName)));
      settings = mock(RowModelRemoteProperties.class);
      when(settings.tenant()).thenReturn(tenant);
      when(settings.onboardingClient()).thenReturn("owner");
    }

    /** A later policy. The grant of somebody else always changes. */
    void policy(boolean granted, boolean denied) throws Exception {
      var base = runtime.currentSnapshot().bundle();
      var other = new Grant("other-" + base.version(), draft.capabilityId(), draft.tenantId(), null, "somebody", null,
          draft.validFrom(), draft.validUntil(), draft.constraints());
      var grants = new ArrayList<>(List.of(other));
      if (granted) grants.add(draft);
      if (denied) grants.add(new Grant("deny", draft.capabilityId(), draft.tenantId(), null, "owner", null,
          draft.validFrom(), draft.validUntil(), new GrantConstraints("DENY", null, "semantic.row-model", null,
              Map.of(), null, null, null, null, null)));
      TestAuthorization.install(runtime, new PolicyBundle(base.bundleId(), base.version() + 1,
          base.publishedAt(), base.capabilities(), grants));
    }

    PrincipalContext actor() { return principal.context(); }

    RowModelRemote.Authority worker(PrincipalContext actor) {
      var live = it.comune.trieste.ouf.semantic.api.RowModelApi.deliveryAuthority(runtime, settings, actor);
      return new RowModelRemote.Authority() {
        @Override public void require(String id) { live.require(id); }
        @Override public void requireDraft(String id) { live.requireDraft(id); }
        @Override public PrincipalContext actor() { return actor; }
      };
    }

    org.springframework.mock.web.MockHttpServletResponse post(RowModelRemote remote, byte[] command) throws Exception {
      var api = new it.comune.trieste.ouf.semantic.api.RowModelApi(remote, settings,
          new RowModelNegotiation(true, List.of()), null);
      var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(api)
          .setMessageConverters(new MappingJackson2HttpMessageConverter()).build();
      return post(mvc, command);
    }

    org.springframework.mock.web.MockHttpServletResponse post(
        org.springframework.test.web.servlet.MockMvc mvc, byte[] command) throws Exception {
      mvc.getDispatcherServlet().getServletContext().setAttribute(ServletAuthorization.RUNTIME, runtime);
      return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
          .post("/api/internal/v1/semantic/row-model/assess").secure(true).principal(principal)
          .requestAttr("jakarta.servlet.request.X509Certificate",
              new java.security.cert.X509Certificate[]{mock(java.security.cert.X509Certificate.class)})
          .contentType("application/json").content(command)).andReturn().getResponse();
    }
  }

  @Test void assessmentPinRefreshUsesTheOwnersDurableBudgetBeforeTakingTheLease() throws Exception {
    prepare("casi-riferimento/esclusione");
    var pins = new RowModelPins(tenant, catalog, owner, mock(org.springframework.jdbc.core.JdbcTemplate.class),
        java.time.Clock.systemUTC());
    var dynamic = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of()), store, csv, pins);
    doThrow(new RowModelGateway.Rejected()).when(owner).pin(any(), anyInt(), any(), eq(false));
    doThrow(new RowModelGateway.Unavailable(java.time.Duration.ZERO)).when(owner).pin(any(), anyInt(), any(), eq(true));
    var request = command();
    var http = new AssessmentHttp(tenant);
    var paused = http.post(dynamic, request);
    assertThat(paused.getStatus()).isEqualTo(503);
    assertThat(paused.getHeader("Retry-After")).isEqualTo("0");
    doThrow(new RowModelGateway.Rejected()).when(owner).pin(any(), anyInt(), any(), eq(true));
    assertThat(http.post(dynamic, request).getStatus()).isEqualTo(409);
    verifyNoInteractions(csv);
  }

  @ParameterizedTest
  @ValueSource(strings = {"full", "crash", "advanced", "catalog"})
  void admissionNeverCommitsAnUnpairedReservation(String event) throws Exception {
    prepare("casi-riferimento/esclusione");
    var request = command();
    var pins = mock(RowModelPins.class);
    var pin = new RowModelPins.Pin(source, "pin", UUID.fromString(read(request).get("practiceRef").asText()),
        UUID.randomUUID(), basis.at("/source/observed/fileHash").asText());
    when(pins.pageSize(anyLong(), anyInt())).thenReturn(512);
    when(pins.model(any(), any(), any())).thenReturn(pin);
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
    var durable = new RowModelCsvStore(db, new org.springframework.transaction.support.TransactionTemplate(manager),
        new javax.crypto.spec.SecretKeySpec(new byte[32], "AES"), java.time.Clock.systemUTC());
    var dynamic = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of()), store, durable, pins);
    var writes = new ArrayList<String>();
    when(db.update(anyString(), any(Object[].class))).thenAnswer(call -> {
      String sql = call.getArgument(0);
      if (sql.contains("insert into ouf_sem.row_model_csv_checkpoint")) writes.add("checkpoint");
      if (sql.contains("insert into ouf_sem.row_model_csv_review")) writes.add("review");
      return 1;
    });
    when(db.queryForObject(contains("count(*)"), eq(Integer.class), any())).thenReturn(0);
    if (!event.equals("advanced"))
      when(db.queryForList(contains("for share"), eq(Long.class), eq(tenant), eq("pin"))).thenReturn(List.of(1L));
    if (event.equals("catalog")) {
      doAnswer(call -> {
        if (writes.contains("checkpoint")) {
          assertThat(writes).containsExactlyInAnyOrder("review", "checkpoint");
          throw new RowModelCatalog.Temporary();
        }
        return release;
      }).when(catalog).snapshot();
      assertThatThrownBy(() -> dynamic.assess(request, tenant, id -> {})).isInstanceOf(RowModelGateway.Unavailable.class);
      verify(db).update(contains("state='PAUSED'"), any(Object[].class));
    } else if (event.equals("advanced")) {
      doNothing().doThrow(new RowModelRemote.Stale()).when(pins).requireHead("pin");
      assertThatThrownBy(() -> dynamic.assess(request, tenant, id -> {})).isInstanceOf(RowModelRemote.Stale.class);
      assertThat(writes).isEmpty();
    } else {
      var cmd = read(request);
      var practice = hash(JSON.createArrayNode().add(tenant).add(cmd.get("practiceRef")));
      var scope = hash(JSON.createArrayNode().add(practice).add(cmd.get("expectedVersion")));
      var head = new RowModelCsvStore.Review(practice, cmd.get("expectedVersion").asLong(), basis.get("revision").asLong(),
          hash(basis), scope, pin.digest(), hash(JSON.createArrayNode().add(source.profileHash()).add(cmd.get("analysisId"))
              .add(pin.asset().toString()).add(pin.fileHash())));
      when(db.query(contains("order by expected_version"), any(org.springframework.jdbc.core.RowMapper.class),
          eq(practice))).thenReturn(List.of(head));
      var receipt = JSON.createObjectNode().put("version", 4).put("state", "PASS")
          .put("receiptRef", UUID.randomUUID().toString());
      var readReceipt = new java.util.concurrent.atomic.AtomicBoolean();
      when(db.queryForList(contains("receipt::text"), eq(String.class), eq(scope))).thenAnswer(call -> {
        readReceipt.set(true);
        return List.of(canonical(receipt));
      });
      when(db.queryForObject(contains("count(*)"), eq(Integer.class), any())).thenReturn(32);
      if (event.equals("crash")) {
        when(db.queryForObject(contains("count(*)"), eq(Integer.class), any())).thenReturn(0);
        doAnswer(call -> {
          if (readReceipt.get() || !writes.isEmpty()) throw new AssertionError("replica stopped");
          return release;
        }).when(catalog).snapshot();
        assertThatThrownBy(() -> dynamic.assess(request, tenant, id -> {})).isInstanceOf(AssertionError.class)
            .hasMessage("replica stopped");
      } else assertThat(dynamic.assess(request, tenant, id -> {})).isEqualTo(receipt);
      assertThat(writes).isEmpty();
      verify(db, never()).queryForObject(contains("count(*)"), eq(Integer.class), any());
    }
    verify(owner, never()).csvEvidence(any());
    verify(owner, never()).attest(any());
  }

  @Test void transientCatalogFailureAfterFirstPagePausesTheDynamicReview() throws Exception {
    prepare("casi-riferimento/esclusione");
    var request = command();
    var pins = mock(RowModelPins.class);
    var pin = new RowModelPins.Pin(source, "pin", UUID.fromString(read(request).get("practiceRef").asText()),
        UUID.randomUUID(), basis.at("/source/observed/fileHash").asText());
    when(pins.pageSize(anyLong(), anyInt())).thenReturn(512);
    when(pins.model(any(), any(), any())).thenReturn(pin);
    var claim = new RowModelCsvStore.Claim("scope", "intent", UUID.randomUUID(), 1,
        java.time.Instant.MAX, new RowModelCsvStore.Cursor(0, 0, 0));
    when(csv.admit(any(), any(), any(), any())).thenReturn(
        new RowModelCsvStore.Progress(RowModelCsvStore.Phase.READING, claim, null, null));
    var delay = java.time.Duration.ofSeconds(6);
    when(csv.pause(eq(claim), any())).thenReturn(delay);
    doAnswer(call -> {
      doThrow(new RowModelCatalog.Temporary()).when(catalog).snapshot();
      return null;
    }).when(csv).append(any(), any(), anyLong(), any());
    var dynamic = new RowModelRemote(catalog, owner, new RowModelNegotiation(true, List.of()), store, csv, pins);
    assertThatThrownBy(() -> dynamic.assess(request, tenant, id -> {}))
        .isInstanceOfSatisfying(RowModelGateway.Unavailable.class, failure -> assertThat(failure.retryAfter).isEqualTo(delay));
    verify(csv).pause(eq(claim), any());
    verify(owner, never()).attest(any());
  }

  @Test void interruptedShortPageResumesAtPersistedOffsetAfterFreshGrant() throws Exception {
    prepare("casi-riferimento/csv");
    var command = command();
    String pin = hash(basis.get("source"));
    var first = JSON.createObjectNode().put("offset", 0).put("profileHash", pin).put("nextOffset", 1);
    first.putArray("notRecords").add(0);
    var columns = first.putObject("columns");
    columns.putArray("sigla").add("M01");
    columns.putArray("titolo").add("Luce");
    var second = JSON.createObjectNode().put("offset", 1).put("profileHash", pin).putNull("nextOffset");
    second.putArray("notRecords");
    columns = second.putObject("columns");
    columns.putArray("sigla").add("M02");
    columns.putArray("titolo").add("Ombra");
    var delay = java.time.Duration.ofHours(5);
    doReturn(bytes(first)).doThrow(new RowModelGateway.Unavailable(delay)).doReturn(bytes(second))
        .when(owner).csvEvidence(any());
    when(csv.pause(any(), eq(delay))).thenReturn(delay);
    assertThatThrownBy(() -> remote.assess(command, tenant, id -> {})).isInstanceOf(RowModelGateway.Unavailable.class);
    verify(csv).append(any(), eq(new RowModelCsvStore.Cursor(0, 0, 0)), eq(1L), eq(bytes(first)));
    verify(owner, never()).attest(any());
    assertThatThrownBy(() -> remote.assess(command, tenant, id -> { throw new SecurityException(); }))
        .isInstanceOf(SecurityException.class);
    verify(csv, never()).load(any(), anyInt());
    var resume = new RowModelCsvStore.Claim("scope", "pin", UUID.randomUUID(), 2, java.time.Instant.MAX,
        new RowModelCsvStore.Cursor(1, 1, bytes(first).length));
    when(csv.open(any(), any())).thenReturn(resume);
    when(csv.load(resume, 0)).thenReturn(bytes(first));
    assertThat(remote.assess(command, tenant, id -> assertThat(id).isEqualTo(source.sourceId()))
        .path("state").asText()).isEqualTo("PASS");
    var requests = org.mockito.ArgumentCaptor.forClass(byte[].class);
    verify(owner, times(3)).csvEvidence(requests.capture());
    assertThat(requests.getAllValues().stream().map(body -> read(body).path("offset").asInt()).toList())
        .containsExactly(0, 1, 1);
    verify(csv).complete(resume);
    verify(owner).attest(any());
  }

  @Test void noOversizeOrTruncatedPrefixCanPass() throws Exception {
    prepare("casi-riferimento/csv");
    doReturn(new byte[RowModelRemote.LIMIT + 1]).when(owner).csvEvidence(any());
    assertThatThrownBy(this::assess).isInstanceOf(RowModelRemote.TooLarge.class);
    verify(owner, never()).attest(any());
    var page = JSON.createObjectNode().put("profileHash", hash(basis.get("source"))).put("offset", 0).putNull("nextOffset");
    page.putArray("notRecords");
    var columns = page.putObject("columns");
    columns.putArray("sigla").add("M01");
    columns.putArray("titolo").add("Luce");
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThat(assess().path("state").asText()).isEqualTo("BLOCKED");
    assertThat(sent.at("/model/result/rules").findValuesAsText("code")).contains("VALUE_EVIDENCE_MISSING");
    columns.putArray("excluded").add("extra");
    doReturn(bytes(page)).when(owner).csvEvidence(any());
    assertThatIllegalArgumentException().isThrownBy(this::assess).withMessage("CSV_COLUMNS");
    verify(owner, times(1)).attest(any());
  }

  @Test void typedColumnNeedsItsAlternativeInEveryDeclaredRange() throws Exception {
    prepare("casi-riferimento/csv");
    var cells = List.of("2024-02-29","2026-12-24");
    var leaf = (ObjectNode)basis.at("/plan/leaves/1");
    leaf.put("reader","DATE_ISO_V1");
    ((ObjectNode)leaf.get("target")).put("propertyIri","urn:fixture:prisma:brillio");
    ((ObjectNode)basis.at("/source/observed/columns/titolo"))
        .put("frequenciesHash",hash(JSON.valueToTree(Map.of(cells.getFirst(),1,cells.getLast(),1))));
    ((ObjectNode)basis.at("/source/observed/columns/sigla"))
        .put("frequenciesHash",hash(JSON.valueToTree(Map.of("M0",1,"M1",1))));
    var selection = new CsvReaderBinding.Selection(1,CsvReaderProofs.XSD+"date","titolo","DATE_ISO_V1",false);
    var expected = new LinkedHashMap<String,Boolean>();
    expected.put("xsd:date",true);
    expected.put("[ owl:unionOf (xsd:dateTime xsd:date xsd:time) ]",true);
    expected.put("xsd:date, [ owl:unionOf (xsd:dateTime xsd:date) ]",true);
    expected.put("xsd:dateTime",false);
    expected.put("[ owl:unionOf (xsd:dateTime xsd:time) ]",false);
    expected.put("[ owl:unionOf (xsd:date :Modulo) ]",false);
    expected.put("xsd:date, xsd:dateTime",false);
    for (var range : expected.entrySet()) {
      var mirror = RowModelMirror.synthetic(manifest.get("turtle").asText()
          + "\n:brillio a owl:DatatypeProperty ; rdfs:domain :Modulo ; rdfs:range " + range.getKey() + " .", generation);
      var profile = new RowModelProfile(basis,Map.of("titolo",cells,"sigla",List.of("M0","M1")));
      profile.typed = Map.of("titolo",selection);
      var rules = new RowModelRules(new RowModelIndex(mirror).forV2(Map.of()),profile,manifest)
          .evaluate(RowModelAssessmentService.binding(basis)).rules();
      assertThat(rules.stream().anyMatch(r -> r.code().equals("CSV_READER_PROVEN"))).as(range.getKey()).isEqualTo(range.getValue());
      assertThat(rules.stream().anyMatch(r -> r.code().equals("CSV_READER_BINDING_MISMATCH"))).as(range.getKey()).isEqualTo(!range.getValue());
    }
  }

  @Test void textFitsAnAddressOnlyWithTheAutomaticRules() throws Exception {
    prepare("casi-riferimento/csv");
    // An address without a scheme and a phrase: neither is converted, and no reader can tell them apart.
    var cells = List.of("info@example.test","solo per posta");
    var leaf = (ObjectNode)basis.at("/plan/leaves/1");
    leaf.put("reader","IDENTITY");
    ((ObjectNode)leaf.get("target")).put("propertyIri","urn:fixture:prisma:brillio");
    ((ObjectNode)basis.at("/source/observed/columns/titolo"))
        .put("frequenciesHash",hash(JSON.valueToTree(Map.of(cells.getFirst(),1,cells.getLast(),1))));
    ((ObjectNode)basis.at("/source/observed/columns/sigla"))
        .put("frequenciesHash",hash(JSON.valueToTree(Map.of("M0",1,"M1",1))));
    var expected = new LinkedHashMap<String,Boolean>();
    expected.put("xsd:anyURI",true);
    expected.put("[ owl:unionOf (xsd:anyURI xsd:date) ]",true);
    expected.put("xsd:anyURI, xsd:date",false);
    expected.put("xsd:date",false);
    for (var range : expected.entrySet()) {
      var mirror = RowModelMirror.synthetic(manifest.get("turtle").asText()
          + "\n:brillio a owl:DatatypeProperty ; rdfs:domain :Modulo ; rdfs:range " + range.getKey() + " .", generation);
      for (boolean automatic : List.of(true,false)) {
        var profile = new RowModelProfile(basis,Map.of("titolo",cells,"sigla",List.of("M0","M1")));
        var index = new RowModelIndex(mirror);
        var rules = new RowModelRules(automatic ? index.forV2(Map.of()) : index.forV2(),profile,manifest)
            .evaluate(RowModelAssessmentService.binding(basis)).rules();
        assertThat(rules.stream().noneMatch(r -> Set.of("RANGE_TYPE_INCOMPATIBLE","RANGE_UNRESOLVED").contains(r.code())))
            .as(range.getKey()+" "+automatic+" "+rules).isEqualTo(automatic && range.getValue());
      }
    }
  }

  @Test void unionAllowsSubclassButConflictingOrDeprecatedTypesFail() {
    var mirror = RowModelMirror.synthetic(manifest.path("turtle").asText() + """
        :Special a owl:Class ; rdfs:subClassOf :Modulo .
        :Other a owl:Class ; owl:disjointWith :Modulo .
        :Broken a owl:Class ; rdfs:subClassOf :Other, :Modulo .
        :Old a owl:Class ; owl:deprecated true .
        :link a owl:ObjectProperty ; rdfs:domain [ owl:unionOf (:Modulo :Punto) ] ; rdfs:range :Ente .
        """, generation);
    var index = new RowModelIndex(mirror).forV2();
    String base = "urn:fixture:prisma:";
    index.step(base + "link", base + "Special", base + "Ente", false);
    assertThatThrownBy(() -> index.step(base + "link", base + "Broken", base + "Ente", false))
        .isInstanceOf(RowModelIndex.Violation.class);
    assertThatThrownBy(() -> index.checkClass(base + "Old")).isInstanceOf(RowModelIndex.Violation.class);
    assertThatThrownBy(() -> index.step(base + "link", base + "Other", base + "Ente", false))
        .isInstanceOf(RowModelIndex.Violation.class);
  }

  @Test void switchAndSourceVersionFenceAllCallbacks() throws Exception {
    prepare("casi-riferimento/prima");
    var off = new RowModelRemote(catalog, owner);
    assertThatThrownBy(() -> off.assess(command(), tenant, id -> {})).isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> off.codelist(bytes(codes()), tenant, id -> {})).isInstanceOf(SecurityException.class);
    ((ObjectNode) basis.at("/source/unitProfileRef")).put("profileVersion", 2);
    assertThatThrownBy(this::assess).isInstanceOf(SecurityException.class);
    verifyNoInteractions(owner, store, catalog);
  }

  @Test void disabledCsvDoesNotReadAnyPage() throws Exception {
    prepare("casi-riferimento/csv");
    var off = new RowModelRemote(catalog, owner);
    assertThatThrownBy(() -> off.assess(command(), tenant, id -> {})).isInstanceOf(SecurityException.class);
    verifyNoInteractions(owner, store, catalog);
  }

  @Test void frozenClassificationCannotBeEditedAfterTheProposal() throws Exception {
    prepare("casi-riferimento/prima");
    var request = codes();
    var candidate = remote.codelist(bytes(request), tenant, id -> {}).at("/candidate/codelist");
    var leaf = (ObjectNode) basis.at("/plan/leaves/1");
    assertThat(canonical(candidate)).isEqualTo(canonical(leaf.get("codelist")));
    for (String member : List.of("rangeIri", "codelistRef", "branch", "level", "edition", "sentinels")) {
      var changed = (ObjectNode) candidate.deepCopy();
      if (member.equals("sentinels")) changed.putArray(member).add("R");
      else changed.put(member, "urn:fixture:changed");
      leaf.set("codelist", changed);
      assertThatIllegalArgumentException().as(member).isThrownBy(this::assess).withMessage("CODELIST_PROOF");
    }
    leaf.set("codelist", candidate);
    var otherPeriod = codes().put("period", "unknown");
    assertThat(remote.codelist(bytes(otherPeriod), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThatThrownBy(() -> remote.codelist(bytes(codes().put("propertyIri", "urn:fixture:changed")), tenant, id -> {}))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> remote.codelist(bytes(codes().put("profileHash", source.schemaHash())), tenant, id -> {}))
        .isInstanceOf(SecurityException.class);
    assertThatThrownBy(() -> remote.codelist(bytes(codes().put("profileHash", hash(JSON.valueToTree(source)))), tenant, id -> {}))
        .isInstanceOf(SecurityException.class);
    verifyNoInteractions(owner);
  }

  @Test void independentEnumsAreNotAnAttestedPair() throws Exception {
    prepare("casi-riferimento/prima");
    var src = (ObjectNode) basis.get("source");
    ((ObjectNode) src.at("/projection/document/properties/nome")).putArray("enum").add("Blu").add("Rosso");
    var schema = JSON.createObjectNode();
    schema.set("schemaVersion", src.get("schemaVersion"));
    schema.set("projection", src.get("projection"));
    src.put("schemaHash", hash(schema));
    var policy = JSON.<ObjectNode>valueToTree(source).put("profileHash", hash(src));
    var current = JSON.treeToValue(policy, RowModelNegotiation.Source.class);
    var rules = new RowModelNegotiation(true, List.of(current));
    assertThat(rules.check(basis)).isEqualTo(current);
    var service = new RowModelRemote(catalog, owner, rules, store, csv);
    assertThat(service.codelist(bytes(pairRequest()), tenant, id -> {}).get("candidate").isNull()).isTrue();
    assertThat(proof.at("/coverage/rejected/0/reason").asText()).isEqualTo("PAIR_UNPROVEN");
    verifyNoInteractions(owner);
  }

  @Test void downgradeUnknownFieldsAndAmbiguousUnitFailBeforeCallbacks() throws Exception {
    prepare("casi-riferimento/prima");
    var node = JSON.<ObjectNode>valueToTree(source);
    var other = JSON.treeToValue(node.deepCopy().put("sourceId", "other"), RowModelNegotiation.Source.class);
    var ambiguous = new RowModelNegotiation(true, List.of(source, other));
    assertThatThrownBy(() -> ambiguous.check(basis)).isInstanceOf(SecurityException.class);
    for (String last : List.of("ouf.lot-outcome.v2", "ouf.row-model.v1")) {
      node.putArray("contracts").add(V2).add("ouf.mapping-bundle.v1").add(last);
      var mixed = new RowModelNegotiation(true, List.of(JSON.treeToValue(node, RowModelNegotiation.Source.class)));
      assertThatThrownBy(() -> mixed.check(basis)).isInstanceOf(SecurityException.class);
    }
    basis.put("extra", "ignored");
    assertThatIllegalArgumentException().isThrownBy(this::assess);
    basis.remove("extra");
    basis.put("contract", "ouf.row-model.v1");
    assertThatIllegalArgumentException().isThrownBy(this::assess);
    verifyNoInteractions(owner);
  }

  @Test void ownerReconcilesAmbiguousAttestAndRejectsChangedReplay() throws Exception {
    prepare("casi-riferimento/array");
    var request = read(command());
    var ledger = new HashMap<String, String>();
    var attempts = new java.util.concurrent.atomic.AtomicInteger();
    doAnswer(call -> {
      sent = read(call.getArgument(0, byte[].class));
      var id = sent.get("practiceRef").asText() + "/" + sent.get("analysisId").asText() + "/" + sent.get("expectedVersion");
      var prior = ledger.putIfAbsent(id, hash(sent));
      if (prior != null && !prior.equals(hash(sent))) throw new RowModelGateway.Rejected();
      if (attempts.incrementAndGet() == 1) throw new RowModelGateway.Unavailable(java.time.Duration.ofSeconds(5));
      return bytes(ack().put("receiptRef", id));
    }).when(owner).attest(any());
    assertThatThrownBy(() -> remote.assess(bytes(request), tenant, id -> {})).isInstanceOf(RowModelGateway.Unavailable.class);
    assertThat(ledger).hasSize(1);
    assertThat(attempts.get()).isOne();
    var result = remote.assess(bytes(request), tenant, id -> {});
    assertThat(result.size()).isEqualTo(3);
    assertThat(result.has("next")).isFalse();
    ((ObjectNode) request.at("/basis/plan/leaves/0")).put("reason", "changed");
    assertThatThrownBy(() -> remote.assess(bytes(request), tenant, id -> {})).isInstanceOf(RowModelGateway.Rejected.class);
    assertThat(ledger).hasSize(1);
    verify(owner, never()).csvEvidence(any());
  }

  @Test void intentAndBothLotsUseTheSameBasisAndPublishedMap() throws Exception {
    prepare("casi-riferimento/prima");
    var intent = vector("intento");
    var proposal = intent.get("propose");
    assertThat(proposal.get("basisHash").asText()).isEqualTo(hash(basis));
    assertThat(intent.at("/reconcile/requestHash").asText()).isEqualTo(hash(JSON.createArrayNode().add("PROPOSE").add(proposal)));
    assertThat(vector("casi-riferimento/rettifica").at("/model/plan/change/previousBasisHash")).isEqualTo(proposal.get("basisHash"));
    var list = remote.codelist(bytes(codes()), tenant, id -> {}).get("candidate");
    var map = RowModelValues.codes(list.get("valueMap"));
    for (String lot : List.of("lotto-sintetico", "lotto-duplicato")) {
      var input = vector(lot);
      var expectedRows = input.get("expected");
      assertThat(input.path("records").size()).isEqualTo(expectedRows.size());
      for (int i = 0; i < expectedRows.size(); i++) {
        var value = input.get("records").get(i).get("tono");
        var item = expectedRows.get(i);
        assertThat(value).isEqualTo(item.get("original"));
        var resolved = map.get(RowModelValues.trim(value.asText()));
        assertThat(resolved).isEqualTo(item.path("concept").textValue());
        if (resolved == null) {
          assertThat(item.get("reason").asText()).isEqualTo("UNRESOLVED_CODE");
          assertThat(list.at("/codelist/unmatchedPolicy").asText()).isEqualTo("KEEP_RAW");
        }
      }
    }
    verifyNoInteractions(owner);
  }
  @Test void csvEvidenceRequiresTheOwnerDialect() throws Exception {
    prepare("casi-riferimento/csv");
    var projection = (ObjectNode) basis.at("/source/projection");
    for (var field : List.of("encoding", "delimiter", "quote")) {
      var original = projection.get(field);
      projection.put(field, field.equals("encoding") ? "ISO-8859-1" : "|");
      assertThatIllegalArgumentException().isThrownBy(() -> new RowModelProfile(basis, Map.of()))
          .withMessage("CSV_DIALECT");
      projection.set(field, original);
    }
  }
  @ParameterizedTest
  @ValueSource(strings = {",", ";"})
  void originalBytesAndQuotedEvidence(String separator) throws Exception {
    prepare("casi-riferimento/csv");
    var projection = (ObjectNode) basis.at("/source/projection");
    projection.put("delimiter", separator);
    var observed = (ObjectNode) basis.at("/source/observed");
    String cell = "Città è" + separator + "𝄞\nseconda";
    ((ObjectNode) observed.at("/columns/titolo")).put("nullCount", 1).put("distinctCount", 1)
        .put("frequenciesHash", hash(JSON.createObjectNode().put(cell, 1)));
    ((ObjectNode) projection.at("/columns/titolo")).put("nullable", true);
    var hashes = new HashSet<String>();
    for (String bom : List.of("\ufeff", "")) for (String eol : List.of("\r\n", "\n")) {
      String raw = bom + "sigla" + separator + "titolo" + eol + "M01" + separator + "\"" + cell + "\"" + eol
          + "M02" + separator + eol;
      String digest = "sha256:" + SemanticReadService.definitionSha256(raw);
      observed.put("fileHash", digest);
      hashes.add(digest);
      pages = 0;
      evidenceFrom(raw);
      var draft = new RowModelProfile(basis, Map.of());
      var claim = csv.open("scope", "pin");
      var values = RowModelCsv.evidence(owner, read(command()), hash(basis.get("source")), draft,
          () -> {}, csv, claim, 512);
      var verified = new RowModelProfile(basis, values);
      assertThat(verified.values.get("sigla")).containsExactly("M01", "M02");
      assertThat(verified.values.get("titolo")).containsExactly(cell, null);
    }
    assertThat(hashes).hasSize(4);
  }
  @Test void termsResolveOnlyTheCurrentReleaseInRequestOrder() throws Exception {
    prepare("casi-riferimento/csv");
    var reads = mock(SemanticReadService.class);
    var request = JSON.<ObjectNode>valueToTree(release.view());
    var terms = request.putArray("terms");
    var set = release.view().catalog().publicationSetId();
    var rows = new TreeMap<String, SemanticReadService.ReleaseTerm>(Comparator.reverseOrder());
    for (int i = 0; i < 512; i++) {
      String iri = "urn:test:" + (1000 + i);
      terms.add(iri);
      rows.put(iri, new SemanticReadService.ReleaseTerm(iri, "1.0.0", UUID.randomUUID(), set, "PROPERTY"));
    }
    when(reads.releaseTerms(set, strings(terms))).thenReturn(rows);
    var calls = new ArrayList<String>();
    var result = remote.terms(bytes(request), calls::add, reads);
    assertThat(calls).containsExactly(null, null);
    assertThat(result.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder("catalog", "generation", "terms");
    assertThat(result.get("catalog")).isEqualTo(request.get("catalog"));
    assertThat(result.get("generation")).isEqualTo(request.get("generation"));
    assertThat(result.get("terms").findValuesAsText("semanticId")).isEqualTo(strings(terms));
    assertThat(result.at("/terms/0").properties()).extracting(Map.Entry::getKey)
        .containsExactlyInAnyOrder("semanticId", "semanticVersion", "revisionId", "publicationSetId", "artifactType");
    rows.remove("urn:test:1023");
    assertThatThrownBy(() -> remote.terms(bytes(request), id -> {}, reads)).isInstanceOf(RowModelRemote.TermNotInRelease.class);
    terms.add("urn:test:1512");
    assertThatIllegalArgumentException().isThrownBy(() -> remote.terms(bytes(request), id -> {}, reads));
    for (var invalid : List.of(List.of("urn:b", "urn:a"), List.of("urn:a", "urn:a"), List.of("relative"))) {
      request.set("terms", JSON.valueToTree(invalid));
      assertThatIllegalArgumentException().isThrownBy(() -> remote.terms(bytes(request), id -> {}, reads));
    }
    request.putArray("terms").add("urn:test:a");
    assertThatIllegalArgumentException().isThrownBy(() -> remote.terms(bytes(request.deepCopy().put("extra", true)), id -> {}, reads));
    assertThatThrownBy(() -> remote.terms(bytes(request.deepCopy().put("generation", "other")), id -> {}, reads))
        .isInstanceOf(RowModelRemote.Stale.class);
    verify(reads, times(2)).releaseTerms(eq(set), any());
    var row = rows.firstEntry().getValue();
    request.putArray("terms").add(row.semanticId());
    when(reads.releaseTerms(set, List.of(row.semanticId()))).thenReturn(rows);
    when(catalog.snapshot()).thenReturn(release, mock(RowModelCatalog.Release.class));
    assertThatThrownBy(() -> remote.terms(bytes(request), id -> {}, reads)).isInstanceOf(RowModelRemote.Stale.class);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void listTargetDoesNotDependOnUnrelatedText(boolean changed) throws Exception {
    prepare("casi-riferimento/liste");
    if (changed) ((ObjectNode) basis.at("/plan")).put("grain", "Una riga per modulo.");
    assertThatIllegalArgumentException().isThrownBy(() -> new RowModelProfile(basis, Map.of()))
        .withMessage("LIST_TARGET");
  }

  private void useListIdentifier() {
    ((ObjectNode) basis.at("/plan/roots")).put("dataset", "http://www.w3.org/ns/dcat#Dataset");
    ((ObjectNode) basis.at("/plan/leaves/1/target")).put("propertyIri", RowModelV2Checks.LIST_IDENTIFIER);
    expected.set("binding", JSON.valueToTree(RowModelAssessmentService.binding(basis)));
  }
}

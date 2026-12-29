package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CodelistDiscoveryTest {
  static final String NS = "urn:ouf:test:";
  static final String RDF = """
      @prefix : <urn:ouf:test:> .
      @prefix o: <urn:ns:owl:> .
      @prefix r: <urn:ns:rdfs:> .
      @prefix s: <urn:ns:skos:> .
      :row a o:Class . :other a o:Class . :range a o:Class .
      :child a o:Class ; r:subClassOf :range .
      :p a o:ObjectProperty ; r:domain :row ; r:range :range .
      :s a s:ConceptScheme ; r:label "Finiture"@it ; o:versionInfo "v7" .
      :item a s:Concept, :child ; s:inScheme :s ; s:notation "X-A" .
      """;
  static final RowModelNegotiation ENABLED = new RowModelNegotiation(true, List.of(), false, true, List.of());

  static RowModelCatalog.Release release(ObjectNode vector) {
    return release(vector, RDF);
  }

  static RowModelCatalog.Release release(ObjectNode vector, String rdf) {
    var hash = vector.at("/evidence/catalogHash").asText();
    var generation = vector.at("/evidence/generation").asText();
    var catalog = new RowModelCatalog.Catalog("1", UUID.fromString(vector.at("/index/publicationSetId").asText()), hash);
    return new RowModelCatalog.Release(null, new RowModelCatalog.View(catalog, generation), null,
        new RowModelAssessmentService(RowModelMirror.synthetic(rdf, generation), hash, true));
  }

  private AssessmentRules.Result assess(String rdf, String row, boolean codes) {
    return assess(rdf,row,codes,null);
  }

  private AssessmentRules.Result assess(String rdf, String row, boolean codes, TableOntology.Term published) {
    return assess(rdf,row,codes,published,List.of());
  }

  private AssessmentRules.Result assess(String rdf, String row, boolean codes, TableOntology.Term published,
      List<RowModelNegotiation.Vocabulary> configured) {
    var mirror = RowModelMirror.synthetic(rdf, "g");
    var ontology = new TableOntology(mirror, true);
    var profile = new Profile("profile",1,"table:0","b".repeat(64),"d".repeat(64));
    var column = new TargetProfile(1,"row",DataType.STRING,3L,0L,null);
    var context = new AssessContext(profile,"a".repeat(64),NS+row,"c".repeat(64),column,null,null);
    var path = List.of(NS+"p");
    var request = new AssessRequest("analysis",1L,new CandidateRef(UUID.randomUUID(),UUID.randomUUID(),null),
        new Target(1,"row",path,new Transform("IDENTITY",1,JSON.createObjectNode())));
    var term = published == null ? ontology.property(NS+"p") : published;
    var result = AssessmentRules.evaluate(ontology,request,context,term,true,null,
        codes ? new RowModelIndex(mirror).forV2() : null,configured);
    if (!codes) assertEquals(AssessmentRules.evaluate(ontology,request,context,term,true),result);
    if (result.verdict() == Verdict.FIT) {
      assertTrue(result.conditional());
      assertEquals(List.of("ROW_CLASS","COLUMN"), ontology.csvTerms(NS+row,path,null,null,true)
          .stream().map(CsvTerm::role).toList());
      assertFalse(result.evidence().stream().anyMatch(e -> e.code().equals("VERIFIED_OBJECT_VALUE_CLASS")));
    }
    return result;
  }

  private TableOntology.Term published(String constraint) {
    var model = org.apache.jena.riot.RDFParser.fromString(RDF.replace("urn:ns:rdfs:",org.apache.jena.vocabulary.RDFS.getURI())
        .replace("urn:ns:owl:",org.apache.jena.vocabulary.OWL.NS)
        .replace("urn:ns:skos:",org.apache.jena.vocabulary.SKOS.Concept.getNameSpace()) + constraint)
        .lang(org.apache.jena.riot.Lang.TURTLE).toModel();
    try { return TableOntology.assertedTerm(model,NS+"p","PROPERTY",new TableOntology.Release("set","rev","hash",null)); }
    finally { model.close(); }
  }

  @Test void publishedAndMirrorMustBothAdmitScheme() {
    var mirror = RDF + ":p s:inScheme :s .";
    for (String predicate : List.of("s:inScheme",":controlledVocabulary",":hasControlledVocabulary")) {
      var term = published(":p " + predicate + " :otherScheme .");
      assertEquals(List.of("OBJECT_RESOLUTION_REQUIRED"),assess(mirror,"row",true,term).gaps());
      assertEquals(List.of("OBJECT_RESOLUTION_REQUIRED"),assess(mirror,"row",false,term).gaps());
    }
    var malformed = published(":p s:inScheme 42 .");
    assertEquals(List.of("OBJECT_RESOLUTION_REQUIRED"),assess(mirror,"row",true,malformed).gaps());
    assertEquals(List.of("OBJECT_RESOLUTION_REQUIRED"),assess(mirror,"row",false,malformed).gaps());
    var both = RDF + ":b a s:ConceptScheme . :item s:inScheme :b .";
    var result = assess(both,"row",true,published(":p s:inScheme :s ."));
    var schemes = JSON.valueToTree(result.evidence().getLast().details()).path("schemes");
    assertEquals(1,schemes.size());
    assertEquals(NS+"s",schemes.get(0).path("schemeIri").asText());
  }

  @Test void verifyEnforcesPinnedPublicationForDerivedAndConfiguredSchemes() throws Exception {
    var vector = CodelistVerificationTest.vector(1);
    var base = release(vector);
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var live = new LiveCatalog(db,"tenant");
    var bytes = "<urn:ouf:test:p> <http://www.w3.org/2004/02/skos/core#inScheme> <urn:ouf:test:otherScheme> ."
        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    when(db.query(contains("revision_rdf_snapshot"),
        org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.ResultSetExtractor<TableOntology.Vocabularies>>any(),
        eq(base.view().catalog().publicationSetId()),eq(NS+"p"))).thenAnswer(call -> {
      var rows = mock(java.sql.ResultSet.class);
      when(rows.next()).thenReturn(true,false);
      when(rows.getBytes(1)).thenReturn(bytes);
      when(rows.getString(2)).thenReturn("application/n-triples");
      when(rows.getString(3)).thenReturn(digest);
      org.springframework.jdbc.core.ResultSetExtractor<TableOntology.Vocabularies> read = call.getArgument(1);
      return read.extractData(rows);
    });
    var release = new RowModelCatalog.Release(null,base.view(),null,base.evaluator(),null,live);
    var proposal = vector.get("proposal");
    var configured = new RowModelNegotiation(true,List.of(),false,true,base.vocabularies(ENABLED,proposal));
    for (var config : List.of(ENABLED,configured)) {
      assertEquals("INCOMPATIBLE",CodelistVerification.evaluate(vector,release,config,null,()->{})
          .at("/summary/status").asText());
      assertNotEquals(base.verificationBinding(config,proposal,"pin"),
          release.verificationBinding(config,vector.at("/published/rule"),"pin"));
    }
  }

  @Test void configuredSchemeSurvivesTruncationAndOtherSchemesRemainVerifiable() throws Exception {
    var vector = CodelistVerificationTest.vector(1);
    var view = release(vector).view();
    var rdf = new StringBuilder(RDF.replace(":s ",":S21 "));
    for (int i=1;i<=20;i++) rdf.append(":S%1$02d a s:ConceptScheme . :item s:inScheme :S%1$02d . ".formatted(i));
    var mirror = RowModelMirror.synthetic(rdf.toString(),view.generation());
    var release = new RowModelCatalog.Release(null,view,null,
        new RowModelAssessmentService(mirror,view.catalog().hash(),true));
    var v = new RowModelNegotiation.Vocabulary(view.catalog().hash(),view.generation(),NS+"p",NS+"range",
        NS+"S21","manual",UUID.randomUUID(),null,null,null,null,null,null);
    var config = new RowModelNegotiation(true,List.of(),false,true,List.of(v));
    var result = assess(rdf.toString(),"row",true,null,config.applicable(view,NS+"p"));
    var details = JSON.valueToTree(result.evidence().getLast().details());
    assertTrue(details.path("truncated").asBoolean());
    assertEquals(20,details.path("schemes").size());
    for (int i=0;i<20;i++)
      assertEquals(NS+"S%02d".formatted(i==19 ? 21 : i+1),details.path("schemes").get(i).path("schemeIri").asText());
    var proposal = (ObjectNode) vector.get("proposal");
    proposal.put("schemeIri",v.schemeIri());
    assertEquals(List.of(v),release.vocabularies(config,proposal));
    for (var pair : details.path("schemes")) {
      proposal.put("schemeIri",pair.path("schemeIri").asText());
      assertEquals(pair.path("schemeIri").asText(),release.vocabularies(config,proposal).getFirst().schemeIri());
    }
  }

  @Test void ordersByUtf8AcrossPlanes() {
    var rdf = RDF;
    for (String suffix : List.of("\uD800\uDC00","\uF900")) {
      var id = "<"+NS+suffix+">";
      rdf += id+" a s:ConceptScheme . :item s:inScheme "+id+" . ";
    }
    var details = JSON.valueToTree(assess(rdf,"row",true).evidence().getLast().details());
    assertEquals(NS+"\uF900",details.at("/schemes/1/schemeIri").asText());
  }

  @Test void deprecatedParentStopsOnlyItsPath() throws Exception {
    var rdf = RDF + ":item s:broader :old, :live . :old a s:Concept ; s:inScheme :s ; o:deprecated true . "
        + ":live a s:Concept ; s:inScheme :s .";
    assertEquals(Verdict.FIT,assess(rdf,"row",true).verdict());
    var vector = CodelistVerificationTest.vector(1);
    verifyVector(vector,release(vector,rdf));
    var index = new RowModelIndex(RowModelMirror.synthetic(rdf,"g")).forV2();
    for (var branch : List.of("s","live")) {
      var builder = index.builder(NS+"p",NS+"range",NS+"s",NS+branch);
      assertEquals(1,builder.size());
      var item = builder.page(0,1,null,null,null).get(0);
      assertEquals("X-A",item.at("/notations/0").asText());
      assertEquals(JSON.valueToTree(List.of(NS+"item",NS+"live",NS+"s")),item.get("branches"));
    }
  }

  @Test void unresolvedOrCyclicHierarchyKeepsDirectKeysAndIndependentPaths() throws Exception {
    for (var edge : List.of(":item s:broader :missing .",":item s:broader :item .")) {
      var rdf = RDF + edge + """
          :item s:broader :live ; s:prefLabel "Zero"@it ; s:altLabel "Alias"@it ; :level "1" .
          :live a s:Concept ; s:topConceptOf :s .
          :good a s:Concept, :child ; s:inScheme :s ; :level "1" ; s:notation "002" .
          """;
      assertEquals(Verdict.FIT,assess(rdf,"row",true).verdict());
      var index = new RowModelIndex(RowModelMirror.synthetic(rdf,"g")).forV2();
      var direct = index.builder(NS+"p",NS+"range",NS+"s",NS+"s");
      var page = direct.page(0,2,NS+"level",null,null);
      assertEquals("1",page.at("/0/levels/0").asText());
      assertTrue(page.at("/1/levels").isEmpty());
      assertEquals("X-A",page.at("/1/notations/0").asText());
      assertEquals("Alias",page.at("/1/labels/1/text").asText());
      assertEquals(Set.of(NS+"item"),index.vocabulary(NS+"p",NS+"range",NS+"s",NS+"live").keySet());
      assertThrows(RowModelIndex.Violation.class,()->index.builder(NS+"p",NS+"range",NS+"s",NS+"missing"));
      var vector = CodelistVerificationTest.vector(1);
      verifyVector(vector,release(vector,rdf));
    }
  }

  @Test void frozenHealthyProjection() throws Exception {
    var vector = CodelistVerificationTest.vector(1);
    var rule = verifyVector(vector);
    assertEquals("sha256:6f53d3039dbbf07ef49b0e002ae28be9bdc7705b8738856b62b5c40ac4dbff5d",hash(rule));
    assertEquals("sha256:ca3272fb81377e014281e6d970e7c247532f892cdaf603f9a6ddbed7dc649d91",
        rule.at("/vocabulary/indexHash").asText());
  }

  @Test void requiresOnlyObjectGapAndActiveCompatibleMembers() {
    var gap = List.of("OBJECT_RESOLUTION_REQUIRED");
    assertEquals(gap, assess(RDF,"row",false).gaps());
    assertEquals(List.of("DOMAIN_NOT_ESTABLISHED","OBJECT_RESOLUTION_REQUIRED"),assess(RDF,"other",true).gaps());
    for (String rdf : List.of(RDF.replace(":child ; s:inScheme",":other ; s:inScheme"),
        RDF + ":item o:deprecated true .", RDF + ":s o:deprecated true .",
        RDF + ":p s:inScheme :different .", RDF.replace("r:range :range","r:range o:Thing")))
      assertEquals(gap,assess(rdf,"row",true).gaps());
    for (String rdf : List.of(RDF,RDF.replace("r:range :range","r:range s:Concept"),
        RDF.replace(":child ; s:inScheme",":range ; s:inScheme"))) {
      var result = assess(rdf,"row",true);
      assertEquals(Verdict.FIT,result.verdict());
      var e = result.evidence().getLast();
      assertEquals("CODELIST_RESOLUTION_REQUIRED",e.code());
      assertEquals(1,e.ordinal());
      assertEquals(JSON.valueToTree(Map.of("propertyIri",NS+"p","truncated",false,"schemes",
          List.of(Map.of("rangeIri",rdf.contains("r:range s:") ? org.apache.jena.vocabulary.SKOS.Concept.getURI()
              : NS+"range","schemeIri",NS+"s","label","Finiture")))),JSON.valueToTree(e.details()));
    }
  }

  @Test void pairsUseAllDeclaredAlternativesInOrder() {
    var rdf = RDF.replace("r:range :range","r:range [ o:unionOf (:range :child) ]")
        + ":item s:inScheme :b . :b a s:ConceptScheme ; s:prefLabel \"" + "b".repeat(300) + "\"@it .";
    var result = assess(rdf,"row",true);
    var pairs = JSON.valueToTree(result.evidence().getLast().details()).get("schemes");
    assertEquals(4,pairs.size());
    assertEquals(NS+"child",pairs.get(0).get("rangeIri").asText());
    assertEquals(NS+"range",pairs.get(1).get("rangeIri").asText());
    assertEquals("b".repeat(256),pairs.get(0).get("label").asText());
    assertEquals(NS+"s",pairs.get(2).get("schemeIri").asText());
  }

  @Test void schemesAreDistinctSortedAndBounded() {
    String rdf = RDF;
    for (int i=0;i<21;i++) {
      rdf += ":a"+i+" a s:ConceptScheme . :item s:inScheme :a"+i+" . ";
      if (i!=0 && i!=20) continue;
      var details = JSON.valueToTree(assess(rdf,"row",true).evidence().getLast().details());
      assertEquals(i==0 ? 2 : 20,details.path("schemes").size());
      assertEquals(i==20,details.path("truncated").asBoolean());
      assertEquals(NS+"a0",details.at("/schemes/0/label").asText());
    }
  }

  static final String LIVE_RDF = LiveCatalogTest.TURTLE + """
      @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
      x:Elenco a skos:ConceptScheme ; rdfs:label "Elenco"@it .
      x:Voce a skos:Concept, x:Strumento ; skos:inScheme x:Elenco ; skos:notation "A" .
      """;

  @Test void snapshotMatchesForwardLookup(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
    var mirror = RowModelMirror.load(temp.resolve("mirror"),LIVE_RDF);
    var index = new RowModelIndex(mirror).forV2();
    var ns = "https://w3id.org/italia/onto/Orbite/";
    var p = ns+"osservataCon";
    assertEquals(List.of(new RowModelIndex.Scheme(ns+"Strumento",ns+"Elenco","Elenco")), index.schemes(p));
    assertEquals(Set.of(ns+"Voce"),index.vocabulary(p,ns+"Strumento",ns+"Elenco",ns+"Elenco").keySet());
  }

  @Test void pinRequiresExtensionAndLiveFeature() throws Exception {
    var release = release(CodelistVerificationTest.vector(1));
    var catalog = mock(RowModelCatalog.class);
    when(catalog.snapshot()).thenReturn(release);
    when(catalog.live()).thenReturn(true);
    var gateway = mock(it.comune.trieste.ouf.semantic.ports.RowModelGateway.class);
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    when(db.update(anyString(),any(Object[].class))).thenReturn(1);
    var profile = new Profile(UUID.randomUUID().toString(),1,"table:0","b".repeat(64),"d".repeat(64));
    var pin = JSON.createObjectNode().put("tenant","tenant").put("version",1).put("state","ACTIVE")
        .put("eligibleFrom","2026-01-01T00:00:00Z").put("assetId",UUID.randomUUID().toString())
        .put("practiceRef",UUID.randomUUID().toString()).put("sourceId","source")
        .put("profileHash","sha256:"+profile.profileDigest()).put("fileHash","sha256:"+"c".repeat(64))
        .put("generation",release.view().generation());
    pin.set("catalog",JSON.valueToTree(release.view().catalog()));
    pin.putObject("unitProfileRef").put("profileId",profile.profileId()).put("profileVersion",1)
        .put("unitRef",profile.unitRef()).put("schemaHash","sha256:"+profile.schemaHash());
    pin.putArray("contracts").add(V2).add("ouf.mapping-bundle.v1").add("ouf.lot-outcome.v1");
    for (String name : List.of("classifications","sharedLists","points")) pin.putArray(name);
    when(gateway.pin(any(),eq(1),any(),eq(false))).thenAnswer(call -> JSON.writeValueAsBytes(pin));
    var pins = new RowModelPins("tenant",catalog,gateway,db,java.time.Clock.systemUTC(),RowModelLimits.CONTRACT,false,true);
    String hash = release.view().catalog().hash().substring(7);
    assertNull(pins.discovery("tenant",profile,hash).codelists());
    pin.put("accessPolicyRef",RowModelLocalKey.POLICY);
    var chat=pin.deepCopy();
    chat.remove(List.of("sharedLists","points","fileHash"));
    chat.put("verification","PROFILE_VERIFIED").put("columnCount",1).putArray("keyDecisions")
        .addObject().put("ordinal",0).put("code","UNKNOWN");
    var source=JSON.createObjectNode().put("mode","CSV").put("sourceId","source").put("schemaVersion","v1");
    var projection=source.putObject("projection").put("encoding","UTF-8").put("quote",Character.toString(34)).put("delimiter",",");
    projection.putArray("header").add("nome");
    projection.putObject("columns").putObject("nome").put("type","string");
    var schema=JSON.createObjectNode().put("schemaVersion","v1");
    schema.set("projection",projection);
    source.put("schemaHash",hash(schema));
    var unit=hash(JSON.createArrayNode().add("TABLE").add(",").add(projection.get("header")));
    source.set("unitProfileRef",((ObjectNode)chat.get("unitProfileRef")).put("schemaHash",unit));
    chat.put("profileHash",hash(source));
    var compact=new Profile(profile.profileId(),1,"table:0",unit.substring(7),hash(source).substring(7));
    var paired=JSON.createObjectNode();
    paired.set("pin",pin);
    paired.set("csvPin",chat);
    paired.set("csvSource",source);
    when(gateway.pin(any(),eq(1),any(),eq(false))).thenAnswer(call -> JSON.writeValueAsBytes(paired));
    var reduced=pins.discovery("tenant",compact,hash);
    assertEquals(hash(pin),reduced.pinHash());
    reduced.csv().check(new ProfileSummary(null,List.of(new Column(0,"nome",DataType.STRING,null))));
    assertThrows(IllegalArgumentException.class,()->reduced.csv().check(
        new ProfileSummary(null,List.of(new Column(0,"altro",DataType.STRING,null)))));
    assertThrows(IllegalArgumentException.class,()->reduced.csv().check(
        new ProfileSummary(1L,List.of(new Column(0,"nome",DataType.STRING,1L)))));
    for (String key : List.of("tenant","practiceRef","generation","profileHash","verification","rowCount","fileHash")) {
      var wrong=chat.deepCopy().put(key,"alterato");
      paired.set("csvPin",wrong);
      assertThrows(IllegalArgumentException.class,()->pins.discovery("tenant",compact,hash),key);
    }
    var tech=pin.deepCopy();
    var body=tech.putObject("readerProofs").put("contract",CsvReaderProofs.PROOFS_V1)
        .put("profileHash",pin.get("profileHash").textValue()).put("fileHash",pin.get("fileHash").textValue()).put("rowCount",1);
    body.set("unitProfileRef",pin.get("unitProfileRef"));
    body.putArray("columns").add(CsvReaderProofs.sealed(CsvReaderProofs.PROOFS_V1,
        pin.get("profileHash").textValue(),0,List.of("42")));
    tech.putObject("typedColumns").put("contract",CsvReaderProofs.PROOFS_V1).put("proofHash",hash(body));
    var proofs=CsvReaderProofs.from(tech,RowModelLimits.CONTRACT).projection(hash(source));
    var marker=chat.putObject("typedColumns").put("contract",CsvReaderProofs.PROOFS_V1).put("proofHash",hash(proofs));
    paired.set("pin",tech);
    paired.set("csvPin",chat);
    var envelope=paired.putObject("csvSource").put("contract",CsvReaderProofs.PROOFS_V1);
    envelope.set("source",source);
    envelope.set("readerProofs",proofs);
    var typedPins=new RowModelPins("tenant",catalog,gateway,db,java.time.Clock.systemUTC(),RowModelLimits.CONTRACT,true,true);
    assertEquals(hash(proofs),typedPins.discovery("tenant",compact,hash).proofs().digest());
    ((ObjectNode)proofs.at("/columns/0")).put("reader","DATE_ISO_V1");
    marker.put("proofHash",hash(proofs));
    assertThrows(IllegalArgumentException.class,()->typedPins.discovery("tenant",compact,hash));
    when(gateway.pin(any(),eq(1),any(),eq(false))).thenAnswer(call -> JSON.writeValueAsBytes(pin));
    pin.remove("accessPolicyRef");
    pin.put("practiceState","DRAFT").putArray("extensions").add(CODELIST);
    pin.putArray("evidenceHashes");
    assertSame(release.evaluator().second(),pins.discovery("tenant",profile,hash).codelists());
    pin.putArray("extensions").add(CodelistV2Contract.PROFILE);
    assertSame(release.evaluator().second(),pins.discovery("tenant",profile,hash).codelists());
    // A model without vocabularies is verified whichever known profile its practice froze.
    when(gateway.pin(any(),eq(1),any(),eq(true))).thenAnswer(call -> JSON.writeValueAsBytes(pin));
    var command = JSON.createObjectNode().put("practiceRef",pin.get("practiceRef").textValue())
        .put("analysisId",UUID.randomUUID().toString()).put("expectedVersion",0);
    var basis = command.putObject("basis").put("tenant","tenant");
    var origin = basis.putObject("source");
    origin.set("unitProfileRef",pin.get("unitProfileRef"));
    origin.put("sourceId","source").putObject("observed").put("fileHash",pin.get("fileHash").textValue());
    pin.put("profileHash",hash(origin));
    basis.putObject("plan").putArray("leaves").addObject().put("field","titolo").put("reader","IDENTITY");
    for (var frozen : List.of(CODELIST,CodelistV2Contract.PROFILE,CodelistV2Contract.THIRD)) {
      pin.putArray("extensions").add(frozen);
      assertNotNull(pins.model(command,release,ref -> {}),frozen);
    }
    pin.put("profileHash","sha256:"+profile.profileDigest());
    pin.putArray("extensions").add(CodelistV2Contract.PROFILE);
    pin.withArray("extensions").add(CODELIST);
    assertThrows(IllegalArgumentException.class,() -> pins.discovery("tenant",profile,hash));
    pin.putArray("extensions").add("ouf.codelist.v9");
    assertThrows(IllegalArgumentException.class,() -> pins.discovery("tenant",profile,hash));
    pin.putArray("extensions").add(CODELIST);
    assertNull(new RowModelPins("tenant",catalog,gateway,db,java.time.Clock.systemUTC())
        .discovery("tenant",profile,hash).codelists());
    when(catalog.live()).thenReturn(false);
    assertNull(pins.discovery("tenant",profile,hash).codelists());
  }

  private ObjectNode verifyVector(ObjectNode vector) {
    return verifyVector(vector,release(vector));
  }

  private ObjectNode verifyVector(ObjectNode vector, RowModelCatalog.Release release) {
    var store = mock(CodelistIndexStore.class);
    when(store.build(anyString(),any(),any(),any(),any())).thenAnswer(call -> {
      RowModelNegotiation.Vocabulary v = call.getArgument(2);
      CodelistIndexBuilder builder = call.getArgument(3);
      ObjectNode index = vector.get("index").deepCopy();
      index.put("revisionId",v.revisionId().toString()).put("edition",v.edition()).put("conceptCount",builder.size());
      index.set("concepts",builder.page(0,builder.size(),v.levelPredicate(),v.fromPredicate(),v.untilPredicate()));
      return index;
    });
    var result = CodelistVerification.evaluate(vector,release,ENABLED,store,()->{});
    assertEquals("VERIFIED",result.at("/receipt/status").asText());
    return (ObjectNode) result.at("/candidate/rule");
  }

  @Test void verifyWithoutConfigurationAcrossReplicasAndCatalogChange() throws Exception {
    var vector = CodelistVerificationTest.vector(1);
    var first = verifyVector(vector);
    assertEquals(first,verifyVector(vector));
    ((ObjectNode) vector.get("evidence")).put("catalogHash","sha256:"+"a".repeat(64));
    var second = verifyVector(vector);
    assertNotEquals(first.at("/vocabulary/revisionId"),second.at("/vocabulary/revisionId"));
    assertNotEquals(first.at("/vocabulary/indexHash"),second.at("/vocabulary/indexHash"));
    assertEquals(second,verifyVector(vector));
  }

  @Test void proposedSchemeFollowsReleaseAndRuleBinding() throws Exception {
    var vector = CodelistVerificationTest.vector(1);
    var proposal = vector.get("proposal");
    var release = release(vector);
    var options = release.vocabularies(ENABLED, proposal);
    assertEquals(1, options.size());
    var v = options.getFirst();
    var override = new RowModelNegotiation.Vocabulary(v.catalogHash(),v.generation(),v.propertyIri(),v.rangeIri(),
        NS+"configured","manual",UUID.randomUUID(),null,null,null,null,null,null);
    var config = new RowModelNegotiation(true,List.of(),false,true,List.of(override));
    assertEquals(options,release.vocabularies(config,proposal));
    assertEquals(options,release.vocabularies(config,vector.at("/published/rule")));
    assertEquals("v7", v.edition());
    assertNull(v.branchIri());
    assertEquals(options, release(vector).vocabularies(ENABLED, proposal));
    assertEquals(release.verificationBinding(ENABLED, proposal, "pin"),
        release(vector).verificationBinding(ENABLED, vector.at("/published/rule"), "pin"));
    assertTrue(release.vocabularies(new RowModelNegotiation(true,List.of()), proposal).isEmpty());
    ((ObjectNode) vector.get("evidence")).put("catalogHash", "sha256:" + "a".repeat(64));
    var stale = new RowModelNegotiation(true,List.of(),false,true,options);
    assertNotEquals(v.revisionId(), release(vector).vocabularies(stale, proposal).getFirst().revisionId());
    ((ObjectNode) proposal).put("rangeIri",NS+"child");
    assertEquals("INCOMPATIBLE",CodelistVerification.evaluate(vector,release,ENABLED,null,()->{})
        .at("/summary/status").asText());
    ((ObjectNode) proposal).put("rangeIri",NS+"range").put("schemeIri", NS+"missing");
    assertEquals("INCOMPATIBLE", CodelistVerification.evaluate(vector,release,ENABLED,null,()->{})
        .at("/summary/status").asText());
  }
}

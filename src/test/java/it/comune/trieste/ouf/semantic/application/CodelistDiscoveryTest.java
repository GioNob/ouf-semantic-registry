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
    var hash = vector.at("/evidence/catalogHash").asText();
    var generation = vector.at("/evidence/generation").asText();
    var catalog = new RowModelCatalog.Catalog("1", UUID.fromString(vector.at("/index/publicationSetId").asText()), hash);
    return new RowModelCatalog.Release(null, new RowModelCatalog.View(catalog, generation), null,
        new RowModelAssessmentService(RowModelMirror.synthetic(RDF, generation), hash, true));
  }

  private AssessmentRules.Result assess(String rdf, String row, boolean codes) {
    var mirror = RowModelMirror.synthetic(rdf, "g");
    var ontology = new TableOntology(mirror, true);
    var profile = new Profile("profile",1,"table:0","b".repeat(64),"d".repeat(64));
    var column = new TargetProfile(1,"row",DataType.STRING,3L,0L,null);
    var context = new AssessContext(profile,"a".repeat(64),NS+row,"c".repeat(64),column,null,null);
    var path = List.of(NS+"p");
    var request = new AssessRequest("analysis",1L,new CandidateRef(UUID.randomUUID(),UUID.randomUUID(),null),
        new Target(1,"row",path,new Transform("IDENTITY",1,JSON.createObjectNode())));
    var term = ontology.property(NS+"p");
    var result = AssessmentRules.evaluate(ontology,request,context,term,true,null,
        codes ? new RowModelIndex(mirror).forV2() : null);
    if (!codes) assertEquals(AssessmentRules.evaluate(ontology,request,context,term,true),result);
    if (result.verdict() == Verdict.FIT) {
      assertTrue(result.conditional());
      assertEquals(List.of("ROW_CLASS","COLUMN"), ontology.csvTerms(NS+row,path,null,null,true)
          .stream().map(CsvTerm::role).toList());
      assertFalse(result.evidence().stream().anyMatch(e -> e.code().equals("VERIFIED_OBJECT_VALUE_CLASS")));
    }
    return result;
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
    pin.put("practiceState","DRAFT").putArray("extensions").add(CODELIST);
    pin.putArray("evidenceHashes");
    assertSame(release.evaluator().second(),pins.discovery("tenant",profile,hash).codelists());
    assertNull(new RowModelPins("tenant",catalog,gateway,db,java.time.Clock.systemUTC())
        .discovery("tenant",profile,hash).codelists());
    when(catalog.live()).thenReturn(false);
    assertNull(pins.discovery("tenant",profile,hash).codelists());
  }

  private ObjectNode verifyVector(ObjectNode vector) {
    var store = mock(CodelistIndexStore.class);
    when(store.build(anyString(),any(),any(),any(),any())).thenAnswer(call -> {
      RowModelNegotiation.Vocabulary v = call.getArgument(2);
      CodelistIndexBuilder builder = call.getArgument(3);
      ObjectNode index = vector.get("index").deepCopy();
      index.put("revisionId",v.revisionId().toString()).put("edition",v.edition()).put("conceptCount",builder.size());
      index.set("concepts",builder.page(0,builder.size(),v.levelPredicate(),v.fromPredicate(),v.untilPredicate()));
      return index;
    });
    var result = CodelistVerification.evaluate(vector,release(vector),ENABLED,store,()->{});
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
    assertEquals(List.of(override),release.vocabularies(config,proposal));
    assertEquals("INCOMPATIBLE",CodelistVerification.evaluate(vector,release,config,null,()->{})
        .at("/summary/status").asText());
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

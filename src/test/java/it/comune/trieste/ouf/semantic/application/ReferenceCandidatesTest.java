package it.comune.trieste.ouf.semantic.application;

import static org.junit.jupiter.api.Assertions.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.JSON;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.apache.jena.rdf.model.ModelFactory;
import org.apache.jena.vocabulary.*;
import org.junit.jupiter.api.Test;

class ReferenceCandidatesTest {
  static final String NS="https://v.invalid/";
  static ObjectNode fixture(String name) {
    try (var in=ReferenceCandidatesTest.class.getResourceAsStream("/reference-candidates/"+name+".json")) {
      return RowModelJson.read(in.readAllBytes());
    } catch (Exception failure) { throw new AssertionError(failure); }
  }
  private static ObjectNode label(String it) { return JSON.createObjectNode().put("it",it); }
  private static ObjectNode literal(String owner) {
    var doc=JSON.createObjectNode().put("datatype",XSD.xstring.getURI());
    doc.putArray("domainRefs").add(NS+owner);
    return doc;
  }
  private static ObjectNode relationship(String domain,String range) {
    var doc=JSON.createObjectNode().put("inverseRef",NS+"supplies");
    doc.putArray("domainRefs").add(NS+domain);
    doc.putArray("rangeRefs").add(NS+range);
    return doc;
  }
  private static ReferenceCandidates catalog(ObjectNode request,String sourceLabel) {
    var c=new ReferenceCandidates(ReferenceCandidates.parse(request));
    c.add(PublishedReferences.fact("CLASS",NS+"camera",label("Telecamera"),label(""),null,"ouf",null));
    c.add(PublishedReferences.fact("CLASS",NS+"cabinet",label("Armadio"),label(""),null,"ouf",null));
    c.add(PublishedReferences.fact("PROPERTY",NS+"powerCabinetCode",label(sourceLabel),literal("camera"),null,"ouf",null));
    c.add(PublishedReferences.fact("PROPERTY",NS+"cabinetCode",label("Codice"),literal("cabinet"),null,"ouf",null));
    return c;
  }
  private static void relation(ReferenceCandidates c,String name,ObjectNode doc) {
    c.add(PublishedReferences.fact("RELATIONSHIP",NS+name,label("è alimentata da"),doc,null,"ouf",null));
  }

  @Test void exactFixturesAndActivePrecedenceEvenWithDifferentArtifactIdentity() {
    var c=catalog(fixture("path"),"Codice armadio");
    relation(c,"suppliedBy",relationship("camera","cabinet"));
    assertEquals(fixture("proposable"),c.page("scope"));
    var q=catalog(fixture("request"),"CODICE, armadio");
    relation(q,"suppliedBy",relationship("camera","cabinet"));
    var value=ReferenceDefinitionV1.check(fixture("definition"));
    q.add(PublishedReferences.fact("RELATIONSHIP",NS+"definitions/cameraCabinet",label("è alimentata da"),
        value.definition(),null,"ouf",value));
    assertEquals(fixture("active"),q.page("scope"));
    assertEquals(fixture("create").get("definition"),fixture("proposable").at("/items/0/draft"));
  }

  @Test void rdfObjectPropertyAndRelationshipHaveOneMeaningAndNoInferredLimits() {
    var model=ModelFactory.createDefaultModel();
    try {
      var relation=model.createResource(NS+"suppliedBy").addProperty(RDF.type,OWL.ObjectProperty)
          .addProperty(RDFS.domain,model.createResource(NS+"camera"))
          .addProperty(RDFS.range,model.createResource(NS+"cabinet"))
          .addProperty(OWL.inverseOf,model.createResource(NS+"supplies"));
      for (String kind:List.of("PROPERTY","RELATIONSHIP")) {
        var c=catalog(fixture("path"),"Codice armadio");
        c.add(PublishedReferences.fact(kind,relation.getURI(),label("è alimentata da"),label(""),model,"ouf",null));
        assertEquals(fixture("proposable"),c.page("scope"));
      }
      relation.addProperty(RDF.type,OWL.DatatypeProperty);
      var c=catalog(fixture("path"),"Codice armadio");
      c.add(PublishedReferences.fact("PROPERTY",relation.getURI(),label("ambiguous"),label(""),model,"ouf",null));
      assertTrue(c.page("scope").path("items").isEmpty());
    } finally { model.close(); }
  }

  @Test void manualMappingsFollowAutomaticEvidenceAndRequireCompatibleTypes() {
    var request=fixture("request");
    request.withArray("properties").add(NS+"alternative").add(NS+"other");
    var c=catalog(request,"Codice armadio");
    c.add(PublishedReferences.fact("PROPERTY",NS+"alternative",label("Numero"),literal("camera"),null,"ouf",null));
    c.add(PublishedReferences.fact("PROPERTY",NS+"other",label("Numero"),
        literal("camera").put("datatype",XSD.integer.getURI()),null,"ouf",null));
    relation(c,"suppliedBy",relationship("camera","cabinet"));
    var active=ReferenceDefinitionV1.check(fixture("definition"));
    c.add(PublishedReferences.fact("RELATIONSHIP",NS+"definition",label("Relazione"),
        active.definition(),null,"ouf",active));
    var rows=c.page("scope").path("items");
    assertEquals(List.of("QUALIFIED_LABEL","HUMAN_MAPPING"),rows.findValuesAsText("evidence"));
    assertEquals(NS+"alternative",rows.at("/1/from/0").asText());
    assertEquals("ACTIVE",rows.at("/1/state").asText());
  }

  @Test void inheritedDefinitionCannotReplaceSpecificProposalInEitherDirection() {
    for (boolean outbound:List.of(true,false)) {
      var c=catalog(fixture("request"),"Codice armadio");
      String domain=outbound?"camera":"cabinet", range=outbound?"cabinet":"camera";
      c.ancestors(NS+domain,Map.of(NS+"parent",1));
      var active=ReferenceDefinitionV1.check(fixture("definition").put("domain",NS+"parent").put("range",NS+range));
      c.add(PublishedReferences.fact("RELATIONSHIP",NS+"definition",label("Relazione"),
          active.definition(),null,"ouf",active));
      assertTrue(c.page("scope").path("items").isEmpty());
      relation(c,"suppliedBy",relationship("parent",range));
      var rows=c.page("scope").path("items");
      assertEquals(List.of("PROPOSABLE"),rows.findValuesAsText("state"));
      assertEquals(NS+domain,rows.at("/0/draft/domain").asText());
      assertEquals(NS+range,rows.at("/0/draft/range").asText());
      assertEquals(outbound?"OUTBOUND":"INBOUND",rows.at("/0/direction").asText());
    }
  }

  @Test void genericNamesAndUnverifiedLinksGiveOnlyManualEvidence() {
    for (String text:List.of("Codice","Codice armadione","Numero","")) {
      var c=catalog(fixture("path"),text);
      relation(c,"suppliedBy",relationship("camera","cabinet"));
      assertEquals(List.of("HUMAN_MAPPING"),c.page("scope").path("items").findValuesAsText("evidence"));
    }
  }

  @Test void rejectWrongDomainsAndMissingInverse() {
    var c=catalog(fixture("path"),"Codice armadio");
    var noInverse=relationship("camera","cabinet");
    noInverse.remove("inverseRef");
    relation(c,"suppliedBy",noInverse);
    relation(c,"elsewhere",relationship("camera","camera"));
    relation(c,"unrelated",relationship("other","cabinet"));
    assertTrue(c.page("scope").path("items").isEmpty());
    relation(c,"reverse",relationship("cabinet","camera"));
    assertEquals("INBOUND",c.page("scope").at("/items/0/direction").asText());
    assertEquals("QUALIFIED_LABEL",c.page("scope").at("/items/0/evidence").asText());
  }

  @Test void sharedSpecificIdentityRequiresBothClassesAndNeverUsesConfiguredGenerics() {
    var request=fixture("request");
    request.putArray("properties").add(NS+"cabinetCode");
    var c=catalog(request,"Codice armadio");
    relation(c,"suppliedBy",relationship("camera","cabinet"));
    assertTrue(c.page("test").path("items").isEmpty());
    c.ancestors(NS+"camera",Map.of(NS+"cabinet",1));
    assertEquals("PROPERTY_IDENTITY",c.page("test").at("/items/0/evidence").asText());
    c.generics(new ColumnLexicon.Generics(NS+"name",NS+"cabinetCode"));
    assertTrue(c.page("test").path("items").isEmpty());
  }

  @Test void orderedComponentsAndPreliminaryTerminalAreProven() {
    var req=fixture("path");
    req.withArray("properties").add(NS+"area");
    req.withArray("key").insert(0,NS+"area");
    var c=catalog(req,"Codice armadio");
    relation(c,"suppliedBy",relationship("camera","cabinet"));
    assertTrue(c.page("scope").path("items").isEmpty());
    var shared=literal("camera");
    shared.putArray("domainRefs");
    c.add(PublishedReferences.fact("PROPERTY",NS+"area",label("Area"),shared,null,"ouf",null));
    // No declared domain, therefore no evidence that the shared literal identifies the target.
    assertTrue(c.page("scope").path("items").isEmpty());
    var q=fixture("path").putNull("targetType");
    q.putArray("key");
    var before=catalog(q,"Codice armadio");
    relation(before,"suppliedBy",relationship("camera","cabinet"));
    assertTrue(before.page("scope").path("items").isEmpty());
    q.putArray("properties").add(NS+"cabinetCode");
    ((ObjectNode)q.at("/links/0")).put("property",NS+"cabinetCode");
    var after=catalog(q,"Codice");
    relation(after,"suppliedBy",relationship("camera","cabinet"));
    assertEquals("APPROVED_PATH",after.page("scope").at("/items/0/evidence").asText());
  }

  @Test void approvedEquivalenceCompositeOrderProfileArityAndLanguage() {
    var request=fixture("request");
    request.withArray("properties").add(NS+"district");
    request.withArray("key").insert(0,NS+"area");
    var c=catalog(request,"Codice armadio");
    var model=ModelFactory.createDefaultModel();
    try {
      model.createResource(NS+"district").addProperty(RDF.type,OWL.DatatypeProperty)
          .addProperty(RDFS.domain,model.createResource(NS+"camera"))
          .addProperty(RDFS.range,XSD.xstring)
          .addProperty(OWL.equivalentProperty,model.createResource(NS+"area"));
      c.add(PublishedReferences.fact("PROPERTY",NS+"district",label("Zona"),label(""),model,"ouf",null));
      c.add(PublishedReferences.fact("PROPERTY",NS+"area",label("Area"),literal("cabinet"),null,"ouf",null));
      relation(c,"suppliedBy",relationship("camera","cabinet"));
      var item=c.page("scope").at("/items/0");
      assertEquals(List.of(NS+"district",NS+"powerCabinetCode"),RowModelJson.strings(item.path("from")));
      assertEquals(request.get("key"),item.get("to"));
      assertEquals(List.of("identico","identico"),RowModelJson.strings(item.at("/draft/profiles/0/modes")));
      var active=ReferenceDefinitionV1.check(fixture("definition"));
      c.add(PublishedReferences.fact("RELATIONSHIP",NS+"definition",label("Relazione"),
          active.definition(),null,"ouf",active));
      assertTrue(c.page("scope").path("items").isEmpty());
      var simple=fixture("request");
      simple.putArray("properties").add(NS+"district");
      simple.putArray("key").add(NS+"area");
      var one=catalog(simple,"Codice armadio");
      one.add(PublishedReferences.fact("PROPERTY",NS+"district",label("Zona"),label(""),model,"ouf",null));
      one.add(PublishedReferences.fact("PROPERTY",NS+"area",label("Area"),literal("cabinet"),null,"ouf",null));
      relation(one,"suppliedBy",relationship("camera","cabinet"));
      assertEquals("APPROVED_EQUIVALENCE",one.page("scope").at("/items/0/evidence").asText());
      var mismatch=catalog(fixture("request"),"Codice armadio");
      mismatch.add(PublishedReferences.fact("CLASS",NS+"cabinet",JSON.createObjectNode().put("en","Armadio"),
          label(""),null,"ouf",null));
      relation(mismatch,"suppliedBy",relationship("camera","cabinet"));
      assertEquals("HUMAN_MAPPING",mismatch.page("scope").at("/items/0/evidence").asText());
    } finally { model.close(); }
  }

  @Test void onlyAuthorizedStableProjectionCanContinue() {
    var req=fixture("request");
    var c=catalog(req,"Codice armadio");
    for(int i=50;i>=0;i--) relation(c,"r"+i,relationship("camera","cabinet"));
    var page=c.page("scope");
    assertEquals(50,page.path("items").size());
    req.put("cursor",page.path("nextCursor").textValue());
    var second=catalog(req,"Codice armadio");
    for(int i=0;i<51;i++) relation(second,"r"+i,relationship("camera","cabinet"));
    assertEquals(1,second.page("scope").path("items").size());
    assertEquals(page.get("catalogHash"),second.page("scope").get("catalogHash"));
    assertThrows(ReferenceDefinitionV1.Invalid.class,()->second.page("other"));
    var revoked=catalog(req,"Codice armadio");
    assertEquals("REFERENCE_CURSOR_STALE",assertThrows(ReferenceDefinitionV1.Invalid.class,
        ()->revoked.page("scope")).getMessage());
  }

  private static ReferenceCandidates wide(int columns,int parts) {
    var request=fixture("request");
    var properties=request.putArray("properties");
    var key=request.putArray("key");
    for (int i=0;i<columns;i++) properties.add(NS+"source"+i);
    for (int i=0;i<parts;i++) key.add(NS+"part"+i);
    var c=catalog(request,"Codice armadio");
    for (var p:properties)
      c.add(PublishedReferences.fact("PROPERTY",p.asText(),label("Numero"),literal("camera"),null,"ouf",null));
    for (var p:key)
      c.add(PublishedReferences.fact("PROPERTY",p.asText(),label("Codice"),literal("cabinet"),null,"ouf",null));
    relation(c,"suppliedBy",relationship("camera","cabinet"));
    return c;
  }

  @Test void ambiguousKeyDoesNotAbortDiscoveryOrPublishAPrefix() {
    var page=wide(66,2).page("scope");
    assertEquals(JSON.createArrayNode(),page.get("items"));
    assertEquals(RowModelJson.hash(page.get("items")),page.path("catalogHash").asText());
    assertTrue(page.path("nextCursor").isNull());
    assertEquals(50,wide(66,1).page("scope").path("items").size());
  }

  @Test void denseMaximumShapeIsIsolatedEvenWithOneStrongAssignment() {
    var c=wide(512,16);
    for (int i=0;i<16;i++) {
      c.add(PublishedReferences.fact("PROPERTY",NS+"source"+i,label("Armadio parte "+i),literal("camera"),null,"ouf",null));
      c.add(PublishedReferences.fact("PROPERTY",NS+"part"+i,label("Parte "+i),literal("cabinet"),null,"ouf",null));
    }
    var page=c.page("scope");
    assertTrue(page.path("items").isEmpty());
    assertTrue(page.path("nextCursor").isNull());
  }

  private static ReferenceCandidates split(int strings,int integers) {
    var c=wide(strings+integers,2);
    for (int i=strings;i<strings+integers;i++)
      c.add(PublishedReferences.fact("PROPERTY",NS+"source"+i,label("Numero"),
          literal("camera").put("datatype",XSD.integer.getURI()),null,"ouf",null));
    c.add(PublishedReferences.fact("PROPERTY",NS+"part1",label("Numero"),
        literal("cabinet").put("datatype",XSD.integer.getURI()),null,"ouf",null));
    return c;
  }

  @Test void exactLimitAndLastLeafOverflow() {
    var page=split(64,64).page("scope");
    assertEquals(50,page.path("items").size());
    assertTrue(page.path("nextCursor").isTextual());
    var overflow=split(241,17).page("scope");
    assertEquals(JSON.createArrayNode(),overflow.get("items"));
    assertTrue(overflow.path("nextCursor").isNull());
  }

  @Test void overflowAcrossRelationsDiscardsEarlierResultsToo() {
    var c=wide(46,2);
    relation(c,"another",relationship("camera","cabinet"));
    var page=c.page("scope");
    assertEquals(JSON.createArrayNode(),page.get("items"));
    assertTrue(page.path("nextCursor").isNull());
  }

  @Test void tightLastComponentKeepsWireOrderAndCompleteHash() {
    var c=split(511,1);
    var page=c.page("scope");
    assertEquals(50,page.path("items").size());
    assertTrue(page.path("nextCursor").isTextual());
    var expected=JSON.createArrayNode();
    var first=(ObjectNode)page.at("/items/0");
    assertEquals(List.of(NS+"source0",NS+"source511"),RowModelJson.strings(first.get("from")));
    java.util.stream.IntStream.range(0,511).mapToObj(i->NS+"source"+i).sorted().forEach(iri->{
      var row=first.deepCopy();
      row.putArray("from").add(iri).add(NS+"source511");
      expected.add(row);
    });
    assertEquals(RowModelJson.hash(expected),page.path("catalogHash").asText());
  }

  @Test void strictClosedQuery() {
    var q=fixture("request");
    for(var bad:List.of(q.deepCopy().put("sourceId","x"),q.deepCopy().putNull("targetType"),
        q.deepCopy().put("cursor",1),q.deepCopy().put("cursor","x".repeat(513)),
        q.deepCopy().put("recordType","urn:"+"x".repeat(253)),q.deepCopy().put("contract","other")))
      assertThrows(ReferenceDefinitionV1.Invalid.class,()->ReferenceCandidates.parse(bad));
    q.withArray("properties").add(NS+"powerCabinetCode");
    assertThrows(ReferenceDefinitionV1.Invalid.class,()->ReferenceCandidates.parse(q));
    var p=fixture("path");
    ((ObjectNode)p.at("/links/0")).put("extra",1);
    assertThrows(ReferenceDefinitionV1.Invalid.class,()->ReferenceCandidates.parse(p));
  }
}

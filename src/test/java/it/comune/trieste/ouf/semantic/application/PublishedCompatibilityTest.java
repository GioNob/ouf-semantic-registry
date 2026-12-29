package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.PublishedBatchSearch.*;
import static it.comune.trieste.ouf.semantic.application.PublishedHierarchyTest.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.domain.*;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.util.*;
import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.*;

class PublishedCompatibilityTest {
  static final String X = XSD.xstring.getNameSpace();
  static final String ID = NS+"segnale";
  static final String LITERAL = RDFS.Literal.getURI(), PLAIN = RDF.getURI()+"PlainLiteral";

  static boolean fits(TableOntology ontology, TableOntology.Term term, String row, String range, DataType actual) {
    var profile = new Profile("id",1,"table:0",HASH,HASH);
    var target = new TargetProfile(0,"row",actual,1L,0L,actual == DataType.IRI ? range : null);
    var context = new AssessContext(profile,HASH,row,HASH,target,null,null);
    var request = new AssessRequest("test",1L,new CandidateRef(null,null,UUID.randomUUID()),
        new Target(0,"row",List.of(term.iri()),new Transform("IDENTITY",1,JSON.createObjectNode())));
    return AssessmentRules.evaluate(ontology,request,context,term,true).verdict() == Verdict.FIT;
  }

  private final RdfInterchangeCodec codec = new RdfInterchangeCodec(new SafeRdfParser());
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final ResultSet row = mock(ResultSet.class);
  private final UUID set = UUID.randomUUID();
  private int index;

  private void candidate(int count) throws Exception {
    when(row.getInt("idx")).thenAnswer(c -> index);
    when(row.getInt("score")).thenReturn(100);
    when(row.getString("semantic_version")).thenReturn("1.0.0");
    when(row.getString("semantic_id")).thenReturn(ID);
    when(row.getString("artifact_type")).thenReturn("PROPERTY");
    when(row.getObject("publication_set_id",UUID.class)).thenReturn(set);
    when(row.getString("rdf_media")).thenReturn("application/n-triples");
    doAnswer(call -> {
      var callback = call.getArgument(1,RowCallbackHandler.class);
      for (index = 1; index <= count; index++) callback.processRow(row);
      return null;
    }).when(db).query(any(PreparedStatementCreator.class),any(RowCallbackHandler.class));
  }

  // Model the output of the text/visibility query. PostgreSQL exercises the real joins separately.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false,true})
  void generatedSnapshotsMatchAssessmentBeforeRanking(boolean liveAdoption, @TempDir Path temp) throws Exception {
    var provider = RowModelMirror.load(temp.resolve("mirror"), TREE);
    var ontology = new RowModelAssessmentService(provider,"sha256:"+HASH,true).table();
    var adoption = new CandidateAdoptionService(null,JSON,null,liveAdoption);
    var search = new PublishedBatchSearch(db,JSON,true,Optional.of(ontology),Optional.empty());
    var types = new LinkedHashMap<String,DataType>();
    for (String value : List.of(NS+"Child",NS+"Other",NS+"Absent")) types.put(value, DataType.IRI);
    types.put(X+"integer",DataType.INTEGER);
    types.put(X+"decimal",DataType.DECIMAL);
    types.put(X+"string",DataType.STRING);
    types.put(X+"unsignedInt",DataType.UNKNOWN);
    var inputs = types.keySet().stream().map(value -> new Intent(value,"segnale",List.of("it"),
        new Filter(ArtifactType.PROPERTY,NS,NS+"Child",value))).toList();
    candidate(inputs.size());
    var domains = List.of(List.of(NS+"Child"),List.of(NS+"Parent"),List.of(NS+"Root"),List.of(THING),
        List.of(NS+"Absent"),List.of(NS+"Parent",NS+"Other"),List.<String>of());
    var ranges = List.of(List.of(NS+"Parent"),List.of(THING),List.of(NS+"Other"),List.of(NS+"Absent"),
        List.of(NS+"Parent",NS+"Other"),List.of(X+"integer"),List.of(X+"decimal"),List.of(X+"string"),
        List.of(X+"integer",X+"decimal"),List.of(X+"unsignedInt"),List.<String>of(),
        List.of(LITERAL),List.of(PLAIN),List.of(LITERAL,X+"integer"));
    int cases = 0;
    for (var domain : domains) for (var range : ranges) for (int anon=0; anon<4; anon++) {
      var model = ModelFactory.createDefaultModel();
      try {
        var subject = model.createResource(ID);
        subject.addProperty(RDF.type, !range.isEmpty() && (range.getFirst().startsWith(X) || Set.of(LITERAL,PLAIN).contains(range.getFirst()))
            ? OWL.DatatypeProperty : OWL.ObjectProperty);
        domain.forEach(d -> subject.addProperty(RDFS.domain,model.createResource(d)));
        range.forEach(r -> subject.addProperty(RDFS.range,model.createResource(r)));
        if ((anon & 1)!=0) subject.addProperty(RDFS.domain,model.createResource());
        if ((anon & 2)!=0) subject.addProperty(RDFS.range,model.createResource());
        var definition = adoption.referenceDefinition(subject,"PROPERTY",OntopiaMirrorProvider.ID);
        when(row.getString("definition")).thenReturn(definition.toString());
        byte[] bytes = codec.serialize(model,"application/n-triples");
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        var term = TableOntology.assertedTerm(model,ID,"PROPERTY",new TableOntology.Release("fixture",ID,hash,null));
        when(row.getObject("revision_id",UUID.class)).thenReturn(UUID.randomUUID());
        when(row.getString("rdf_hash")).thenReturn(hash);
        when(row.getBytes("rdf_bytes")).thenReturn(bytes);
        for (var pin : Arrays.asList(null,set)) {
          var results = search.search(inputs,1,id -> true,pin).results();
          for (var result : results) {
            var value = result.intentId();
            assertThat(!result.hits().isEmpty()).as("domain=%s range=%s anon=%d value=%s pin=%s",domain,range,anon,value,pin)
                .isEqualTo(fits(ontology,term,NS+"Child",value,types.get(value)));
            cases++;
          }
        }
      } finally { model.close(); }
    }
    assertThat(cases).isEqualTo(5488);
  }

  @Test void genericLiteralAcceptsEveryKnownLiteralOnlyWithLiveCatalog(@TempDir Path temp) throws Exception {
    var provider = RowModelMirror.load(temp.resolve("mirror"),TREE);
    var live = new TableOntology(provider,true);
    var historical = new TableOntology(provider,false);
    for (String range : List.of(LITERAL,PLAIN,X+"string")) for (boolean object : List.of(false,true)) {
      var model = ModelFactory.createDefaultModel();
      try {
        model.createResource(ID).addProperty(RDF.type,object ? OWL.ObjectProperty : OWL.DatatypeProperty)
            .addProperty(RDFS.domain,model.createResource(NS+"Child")).addProperty(RDFS.range,model.createResource(range));
        var term = TableOntology.assertedTerm(model,ID,"PROPERTY",new TableOntology.Release("fixture",ID,HASH,null));
        for (var type : DataType.values()) {
          boolean expected = !object && (type == DataType.STRING
              || range.equals(LITERAL) && type != DataType.IRI && type != DataType.UNKNOWN);
          assertThat(fits(live,term,NS+"Child",NS+"Child",type)).as("%s %s %s",range,object,type).isEqualTo(expected);
          assertThat(fits(historical,term,NS+"Child",NS+"Child",type)).as("off %s %s %s",range,object,type)
              .isEqualTo(!object && type == DataType.STRING && range.equals(X+"string"));
        }
      } finally { model.close(); }
    }
    // An exact datatype ranks before a numeric widening, and that before any literal.
    var distances = new ArrayList<Integer>();
    for (String range : List.of(X+"integer",X+"decimal",LITERAL)) {
      var model = ModelFactory.createDefaultModel();
      try {
        model.createResource(ID).addProperty(RDF.type,OWL.DatatypeProperty)
            .addProperty(RDFS.range,model.createResource(range));
        var match = AssessmentRules.match(live,TableOntology.assertedTerm(model,ID,"PROPERTY",
            new TableOntology.Release("fixture",ID,HASH,null)),null,X+"integer");
        assertThat(match).as(range).isNotNull();
        distances.add(match.range());
      } finally { model.close(); }
    }
    assertThat(distances).isSorted().doesNotHaveDuplicates();
  }

  @Test void nativeKindAndLiteralDirectionComeFromTheCodec(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"),TREE),true);
    var search = new PublishedBatchSearch(db,JSON,true,Optional.of(table),Optional.empty());
    candidate(1);
    when(row.getObject("revision_id",UUID.class)).thenReturn(UUID.randomUUID());
    var expected = Map.of(
        Map.of("datatype",X+"decimal"), Set.of(X+"integer",X+"decimal"),
        Map.of("datatype",X+"integer"), Set.of(X+"integer"),
        Map.of("rangeRefs",List.of(NS+"Parent")), Set.<String>of());
    for (var definition : expected.keySet()) {
      var json = JSON.valueToTree(definition);
      when(row.getString("definition")).thenReturn(json.toString());
      var model = codec.nativeView(ID,"PROPERTY",null,null,json);
      try {
        var term = TableOntology.assertedTerm(model,ID,"PROPERTY",new TableOntology.Release("fixture",ID,HASH,null));
        for (String value : List.of(X+"integer",X+"decimal",NS+"Child")) {
          var hits = search.search(List.of(intent(null,value)),1,id -> true).results().getFirst().hits();
          assertThat(!hits.isEmpty()).as("%s / %s / %s",definition,term.rdfTypes(),value)
              .isEqualTo(expected.get(definition).contains(value));
        }
      } finally { model.close(); }
    }
  }

  @Test void genericLiteralsNeedNoDiscoveryCatalog() throws Exception {
    var search = new PublishedBatchSearch(db,JSON,true,Optional.empty(),Optional.empty());
    candidate(1);
    var model = ModelFactory.createDefaultModel();
    try {
      for (String range : List.of(LITERAL,PLAIN)) {
        var id = model.createResource(ID).removeProperties().addProperty(RDF.type,OWL.DatatypeProperty)
            .addProperty(RDFS.range,model.createResource(range));
        var bytes = new java.io.ByteArrayOutputStream();
        id.getModel().write(bytes,"N-TRIPLES");
        when(row.getObject("revision_id",UUID.class)).thenReturn(UUID.randomUUID());
        when(row.getBytes("rdf_bytes")).thenReturn(bytes.toByteArray());
        when(row.getString("rdf_hash")).thenReturn(HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())));
        for (String value : List.of(X+"string",X+"integer",X+"unsignedInt",NS+"Child"))
          assertThat(search.search(List.of(intent(null,value)),1,i -> true).results().getFirst().hits())
              .as("%s / %s",range,value)
              .hasSize(value.equals(X+"string") || value.equals(X+"integer") && range.equals(LITERAL) ? 1 : 0);
      }
    } finally { model.close(); }
  }

  @Test void blankNodesInvalidateOnlyTheirOwnRole(@TempDir Path temp) throws Exception {
    var ttl = TREE + """
        x:segnale a owl:ObjectProperty ; rdfs:domain x:Parent, [ a owl:Class ] ; rdfs:range x:Parent .
        """;
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"),ttl),true);
    var search = new PublishedBatchSearch(db,JSON,true,Optional.of(table),Optional.empty());
    candidate(1);
    var term = table.csvCandidate(ID,"PROPERTY");
    when(row.getObject("revision_id",UUID.class)).thenReturn(UUID.randomUUID());
    when(row.getString("rdf_hash")).thenReturn(table.property(ID).release().contentHash());
    when(row.getBytes("rdf_bytes")).thenReturn(term.content());
    assertThat(search.search(List.of(intent(NS+"Child",null)),1,id -> true).results().getFirst().hits()).isEmpty();
    assertThat(search.search(List.of(intent(null,NS+"Child")),1,id -> true).results().getFirst().hits()).hasSize(1);
  }

  @Test void columnProjectionKeepsOnlyTheAuthorizedPinAndSkipsBrokenTerms() throws Exception {
    var revisions = new HashMap<String,UUID>();
    var rows = new ArrayList<ResultSet>();
    for (String iri : List.of(ID,NS+"version",NS+"labels",NS+"proof",ID)) {
      var candidate = mock(ResultSet.class);
      var revision = UUID.randomUUID();
      revisions.putIfAbsent(iri,revision);
      when(candidate.getObject("revision_id",UUID.class)).thenReturn(revision);
      when(candidate.getString("semantic_id")).thenReturn(iri);
      when(candidate.getString("artifact_type")).thenReturn("CLASS");
      when(candidate.getString("semantic_version")).thenReturn(iri.endsWith("version") ? "" : "1.0.0");
      when(candidate.getString("definition_json")).thenReturn("{}");
      when(candidate.getString("label_json")).thenReturn(iri.endsWith("labels") ? "invalid" : "{\"it\":\"Locale\"}");
      if (iri.endsWith("proof")) when(candidate.getString("proof")).thenReturn(JSON.writeValueAsString(
          new TableOntology.Proof(UUID.randomUUID(),ClassExpressions.NONE,ClassExpressions.NONE,Map.of())));
      rows.add(candidate);
    }
    doAnswer(call -> {
      var callback = call.getArgument(1,RowCallbackHandler.class);
      for (var candidate : rows) callback.processRow(candidate);
      return null;
    }).when(db).query(anyString(),any(RowCallbackHandler.class),eq(set));
    var generics = ColumnMeasureTest.GENERICS;
    try (var service = new ColumnSearch(db,JSON,Optional.empty(),generics.name(),generics.identifier(),false)) {
      for (int pass=0; pass<2; pass++) {
        var index = service.load(new ColumnSearch.Key(set,"generation",revisions));
        assertThat(index.terms).containsOnlyKeys(ID);
        assertThat(index.terms.get(ID).revision()).isEqualTo(revisions.get(ID));
        Collections.reverse(rows);
      }
    }
  }

  @Test void malformedAndRepeatedRowsDoNotCreateAmbiguityOrHideTheOnlyMatch() throws Exception {
    candidate(1);
    var revision = UUID.randomUUID();
    when(row.getObject("revision_id",UUID.class)).thenReturn(revision);
    when(row.getString("semantic_version")).thenReturn("a".repeat(129),"1.0.0");
    when(row.getString("definition")).thenReturn("invalid", "{\"datatype\":\""+X+"string\"}");
    doAnswer(call -> {
      var callback = call.getArgument(1,RowCallbackHandler.class);
      index = 1;
      for (int i=0; i<4; i++) callback.processRow(row);
      return null;
    }).when(db).query(any(PreparedStatementCreator.class),any(RowCallbackHandler.class));
    var search = new PublishedBatchSearch(db,JSON,true,Optional.empty(),Optional.empty());
    var result = search.search(List.of(intent(null,X+"string")),1,id -> true,set).results().getFirst();
    assertThat(result.state()).isEqualTo(State.MATCH);
    assertThat(result.hasMore()).isFalse();
    assertThat(result.hits()).extracting(Hit::revisionId).containsExactly(revision);
  }

  @Test void invalidSnapshotCannotFallBackToNamedReferences(@TempDir Path temp) throws Exception {
    var table = new TableOntology(RowModelMirror.load(temp.resolve("mirror"),TREE),true);
    var search = new PublishedBatchSearch(db,JSON,true,Optional.of(table),Optional.empty());
    candidate(1);
    when(row.getObject("revision_id",UUID.class)).thenReturn(UUID.randomUUID());
    when(row.getString("rdf_hash")).thenReturn(HASH);
    when(row.getBytes("rdf_bytes")).thenReturn(new byte[]{1});
    when(row.getString("definition")).thenReturn(JSON.writeValueAsString(Map.of("domainRefs",List.of(NS+"Child"))));
    assertThatThrownBy(() -> search.search(List.of(intent(NS+"Child",null)),1,id -> true))
        .hasMessage("SEM_READ_RDF_SNAPSHOT_MISMATCH");
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.springframework.boot.availability.*;
import org.springframework.boot.health.actuate.endpoint.HttpCodeStatusMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class OntopiaReleaseTest {
  static final String A = "https://w3id.org/italia/onto/Orbite/";
  static final String B = A.replace("Orbite", "Museo");
  static final String TTL = LiveCatalogTest.TURTLE + """
      @prefix m: <https://w3id.org/italia/onto/Museo/> .
      @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
      m: a owl:Ontology ; dct:publisher <https://example.test/museo> .
      m:Opera a owl:Class ; rdfs:isDefinedBy m: .
      m:elemento a skos:Concept .
      m:elenco a skos:ConceptScheme .
      m:strumento a owl:ObjectProperty ; rdfs:isDefinedBy m: ;
        rdfs:domain owl:Thing ; rdfs:range x:Strumento .
      m:inversa a owl:ObjectProperty ; owl:inverseOf m:strumento ; rdfs:isDefinedBy m: .
      m:specifica a owl:ObjectProperty ; rdfs:subPropertyOf m:strumento ; rdfs:isDefinedBy m: .
      m:alternativa a owl:ObjectProperty ; rdfs:isDefinedBy m: ;
        rdfs:domain [ owl:unionOf (x:Occultazione m:Opera) ] ; rdfs:range owl:Thing .
      m:orfana a owl:ObjectProperty ; rdfs:isDefinedBy m: ; rdfs:range owl:Thing .
      m:ciclo a owl:ObjectProperty ; rdfs:isDefinedBy m: ; rdfs:subPropertyOf m:ciclo .
      m:incompleta a owl:ObjectProperty ; rdfs:isDefinedBy m: ; rdfs:domain owl:Thing .
      """;
  @TempDir Path temp;

  @Test void onlyANewerFrameNamingTheReturningCopyCanPrepareIt() throws Exception {
    var dir = temp.resolve("return");
    RowModelMirror.load(dir, TTL);
    var config = RowModelMirror.settings(dir);
    var mirror = new OntopiaMirrorProvider(config,true);
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var pins = new RowModelCatalog.Pins(100,"a".repeat(64),config.manifestSha256());
    var head = new LiveCatalog.Head(UUID.randomUUID(),42,null);
    var scope = RowModelJson.JSON.valueToTree(OntopiaRelease.namespaces(config)).toString();
    when(db.queryForList(contains("select manifest_sha256, admission_rules"))).thenReturn(List.of(Map.of(
        "manifest_sha256","b".repeat(64),"admission_rules",OntopiaPublication.ORIGINAL,
        "namespaces",scope,"frame_generation",7L)));
    when(db.queryForObject(contains("exists"),eq(Boolean.class),eq(config.manifestSha256()))).thenReturn(true);
    var service = frame(mirror);
    var publisher = new OntopiaPublication(db,service,config,"D-180");
    for (long generation : List.of(6L,7L)) {
      doReturn(generation).when(service).requireActiveFrame();
      assertThatThrownBy(() -> publisher.prepare(pins,head,mirror)).hasMessage("ONTOPIA_SUPERSEDED");
    }
    var other = temp.resolve("other");
    RowModelMirror.load(other,TTL.replace("Focale","Successiva"));
    var wrong = frame(new OntopiaMirrorProvider(RowModelMirror.settings(other),true));
    doReturn(8L).when(wrong).requireActiveFrame();
    assertThatThrownBy(() -> new OntopiaPublication(db,wrong,config,"D-180").prepare(pins,head,mirror))
        .hasMessage("ONTOPIA_SUPERSEDED");
    doReturn(8L).when(service).requireActiveFrame();
    var plan = publisher.prepare(pins,head,mirror);
    assertThat(plan.manifest()).isEqualTo(config.manifestSha256());
    doReturn(9L).when(service).requireActiveFrame();
    assertThatThrownBy(() -> publisher.publish(plan,1)).isInstanceOf(ArtifactService.Conflict.class);
    verify(db,never()).update(anyString(),any(Object[].class));
  }

  private DiscoveryService frame(OntopiaMirrorProvider provider) {
    return spy(new DiscoveryService(mock(org.springframework.jdbc.core.simple.JdbcClient.class),
        List.of(provider),new it.comune.trieste.ouf.semantic.domain.SafeRdfParser(),RowModelJson.JSON,
        null,null,ProviderCapacityProfile.defaults(),DiscoverySourcePolicy.MIRROR_ONLY,
        DiscoveryRecoveryPolicy.defaults(),"fixture",true,"D-180"));
  }

  @Test void unrestrictedPublishedLiteralHasDistinctReceiptAndRowModelProof() throws Exception {
    var provider = RowModelMirror.load(temp.resolve("literal"), TTL + """
        m:segno a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:range rdfs:Literal .
        """);
    String iri = B+"segno";
    var revision = UUID.randomUUID();
    var proof = new TableOntology.Proof(revision, ClassExpressions.NONE, ClassExpressions.named(Set.of(
        org.apache.jena.vocabulary.RDFS.Literal.getURI())), Map.of("domain", List.of("DOMAIN_UNRESTRICTED")));
    var proofs = Map.of(iri, proof);
    var ontology = new TableOntology(provider, true, proofs);
    var target = new Target(0, "row", List.of(iri), new Transform("IDENTITY", 1, RowModelJson.JSON.createObjectNode()));
    var request = new AssessRequest("a".repeat(64), 1L, new CandidateRef(null, null, revision), target);
    var profile = new TargetProfile(0, "row", DataType.STRING, 3L, 0L, null);
    var source = new Profile(UUID.randomUUID().toString(), 1, "table:0", "b".repeat(64), "d".repeat(64));
    var context = new AssessContext(source, "a".repeat(64), B+"Opera", "b".repeat(64), profile, null, null);
    var term = ontology.property(iri);
    var historical = new TableOntology(provider,true,Map.of());
    assertThat(AssessmentRules.evaluate(historical, request, context, historical.property(iri),true).gaps())
        .contains("DOMAIN_EVIDENCE_MISSING");
    assertThat(AssessmentRules.version(historical,target,historical.property(iri)))
        .isNotEqualTo(AssessmentRules.COLUMN_VERSION);
    var unrelated = new TableOntology.Term(iri,term.type(),term.rdfTypes(),ClassExpressions.NONE,proof.range(),
        new TableOntology.Release("other",UUID.randomUUID().toString(),"x",null));
    assertThat(AssessmentRules.evaluate(ontology,request,context,unrelated,true).gaps())
        .contains("DOMAIN_EVIDENCE_MISSING");
    var result = AssessmentRules.evaluate(ontology, request, context, term, true);
    assertThat(result.verdict()).isEqualTo(Verdict.FIT);
    assertThat(result.evidence()).extracting(Evidence::code).contains("DOMAIN_UNRESTRICTED");
    assertThat(AssessmentRules.version(ontology, target, term)).isEqualTo("d129-assess-v6");
    var base = new RowModelIndex(provider);
    var owner = new RowModelIndex.Subject(B+"Opera", false);
    assertThat(base.forV2(proofs).literalGroups(iri, owner, false)).containsExactlyElementsOf(proof.range().declarations());
    assertThatThrownBy(() -> base.forV2(Map.of()).literalGroups(iri, owner, false))
        .isInstanceOf(RowModelIndex.Violation.class);
  }

  @Test void anUnrepresentablePublisherIsLocalToItsTerm() throws Exception {
    RowModelMirror.load(temp.resolve("bad-text"), LiveCatalogTest.TURTLE
        + "x:Strumento dct:publisher \"Ente\\u0000Test\" .");
    var revision = UUID.randomUUID();
    var plan = prepareActive(temp.resolve("bad-text"),A+"Strumento","CLASS",revision);
    assertThat(plan.retained()).containsExactly(entry(revision,"ONTOPIA_TERM_TEXT_INVALID"));
    assertThat(plan.removals()).isEmpty();
    var payload = RowModelJson.JSON.readTree(plan.data());
    assertThat(it.comune.trieste.ouf.semantic.domain.DiscoveryText.valid(payload)).isTrue();
    assertThat(payload.findValuesAsText("iri")).contains(A+"Strumento",A+"focale");
    for (var row : payload) {
      if (row.path("iri").asText().equals(A+"Strumento")) {
        assertThat(row.path("reason").asText()).isEqualTo("ONTOPIA_TERM_TEXT_INVALID");
        assertThat(row.has("definition")).isFalse();
      } else assertThat(row.has("definition")).isTrue();
    }
  }

  @Test void oneAmbiguousMirrorIdentityDoesNotStopTheRelease() throws Exception {
    var provider = RowModelMirror.load(temp.resolve("mixed"), TTL + """
        x:Ambigua a owl:Class, owl:DatatypeProperty ; rdfs:isDefinedBy x: .
        """);
    var plan = OntopiaRelease.prepare(provider);
    assertThat(plan.get(A+"Ambigua").reason()).isEqualTo("ONTOPIA_AMBIGUOUS_IDENTITY");
    assertThat(plan.get(A+"focale").reason()).isNull();
    assertThat(plan.get(B+"strumento").reason()).isNull();
  }

  @Test void activeAmbiguousTermCannotBeRetiredByTheNextCopy() throws Exception {
    var dir=temp.resolve("ambiguous");
    RowModelMirror.load(dir,TTL+"x:Strumento a owl:DatatypeProperty .");
    var revision=UUID.randomUUID();
    var plan=prepareActive(dir,A+"Strumento","CLASS",revision);
    assertThat(plan.removals()).isEmpty();
    assertThat(plan.retained()).containsExactly(entry(revision,"ONTOPIA_AMBIGUOUS_IDENTITY"));
    assertThat(plan.data()).contains(A+"focale");
  }

  private OntopiaPublication.Plan prepareActive(Path dir,String iri,String kind,UUID revision) throws Exception {
    var config=RowModelMirror.settings(dir);
    var mirror=new OntopiaMirrorProvider(config,true);
    var db=mock(org.springframework.jdbc.core.JdbcTemplate.class);
    when(db.queryForList(contains("artifact_active_revision"))).thenReturn(List.of(Map.of(
        "semantic_id",iri,"revision_id",revision,"artifact_type",kind,"source_path","Ontologie/Fixture/v1.0/model.ttl",
        "source_hash","f".repeat(64))));
    var publisher=new OntopiaPublication(db,mock(DiscoveryService.class),config,"D-180");
    var pins=new RowModelCatalog.Pins(2,"a".repeat(64),config.manifestSha256());
    return publisher.prepare(pins,new LiveCatalog.Head(UUID.randomUUID(),1,null),mirror);
  }

  @Test void reasonsAreLocalAndOnlyProvenWithdrawalRetires() throws Exception {
    var revision=UUID.randomUUID();
    var iri=A+"Strumento";
    for (var change : Map.of(
        "rdfs:label \"senza tipo\"","ONTOPIA_REMOVAL_UNPROVEN",
        "a owl:DatatypeProperty","ONTOPIA_AMBIGUOUS_IDENTITY",
        "a owl:Class ; owl:deprecated true, false","ONTOPIA_AMBIGUOUS_IDENTITY",
        "a owl:Class ; dct:publisher \"Uno\", \"Due\"","CANDIDATE_METADATA_AMBIGUOUS",
        "a owl:Class ; owl:deprecated true","RETIRED",
        "a owl:Class","OK").entrySet()) {
      var dir=temp.resolve(UUID.randomUUID().toString());
      RowModelMirror.load(dir,TTL.replace("x:Strumento a owl:Class","x:Strumento "+change.getKey()));
      var plan=prepareActive(dir,iri,"CLASS",revision);
      assertThat(plan.removals()).isEqualTo("RETIRED".equals(change.getValue()) ? Set.of(revision) : Set.of());
      if (Set.of("OK","RETIRED").contains(change.getValue())) assertThat(plan.retained()).isEmpty();
      else {
        assertThat(plan.retained()).containsExactly(entry(revision,change.getValue()));
        assertThat(OntopiaPublicationStatus.reason(change.getValue())).isNotEqualTo("Termine non ammesso");
      }
    }
    var missing=temp.resolve("missing");
    RowModelMirror.load(missing,Map.of("Ontologie/Fixture/v1.0/other.ttl",TTL.replace("Strumento","Nuovo")));
    assertThat(prepareActive(missing,iri,"CLASS",revision).retained())
        .containsEntry(revision,"ONTOPIA_REMOVAL_UNPROVEN");
    var broken=temp.resolve("domain");
    RowModelMirror.load(broken,TTL.replace("rdfs:domain x:Strumento ;",""));
    assertThat(prepareActive(broken,A+"focale","PROPERTY",revision).retained())
        .containsEntry(revision,"DOMAIN_MISSING");
  }

  @Test void oneUnreadableDefinitionInAVerifiedSnapshotIsIsolated() throws Exception {
    var dir=temp.resolve("rdf");
    RowModelMirror.load(dir,TTL);
    var resources=dir.resolve("resources.json");
    var manifest=dir.resolve("manifest.json");
    var json=RowModelJson.JSON;
    var definitions=json.readTree(Files.readAllBytes(resources));
    var pin=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(Files.readAllBytes(manifest));
    var revision=UUID.randomUUID();
    for (boolean all : List.of(false,true)) {
      for (var def : definitions) if (all || (A+"Strumento").equals(def.path("uri").asText()))
        ((com.fasterxml.jackson.databind.node.ObjectNode)def).put("rdf","invalid");
      var bytes=json.writeValueAsBytes(definitions);
      Files.write(resources,bytes);
      Files.write(manifest,json.writeValueAsBytes(pin.put("artifactSha256",OntopiaPublication.digest(bytes))));
      if (all) assertThatThrownBy(()->prepareActive(dir,A+"Strumento","CLASS",revision)).hasMessage("ONTOPIA_EMPTY_SCOPE");
      else assertThat(prepareActive(dir,A+"Strumento","CLASS",revision).retained())
          .containsEntry(revision,"ONTOPIA_TERM_RDF_INVALID");
    }
  }

  @Test void mixedIndexesUseOriginalClassAndDerivedPropertyWithoutReadoption() throws Exception {
    var old=RowModelMirror.load(temp.resolve("old"),TTL);
    var originals=OntopiaRelease.prepare(old);
    var current=RowModelMirror.load(temp.resolve("current"),TTL.replace("Strumento","Nuovo")
        .replace("m:specifica","m:diversa")+"x:Strumento a owl:DatatypeProperty .");
    var rows=new ArrayList<RowModelIndex.Published>();
    var proofs=new HashMap<String,TableOntology.Proof>();
    for (var iri : List.of(A+"Strumento",B+"specifica")) {
      var item=originals.get(iri);
      var candidate=item.candidate();
      var revision=UUID.randomUUID();
      var origin=new RowModelIndex.Origin(OntopiaRelease.pin(old),candidate.sourceLocation(),item.fileHash(),
          OntopiaPublication.digest(candidate.ontologyProvenance()),item.name());
      rows.add(new RowModelIndex.Published(iri,candidate.artifactType(),revision,"1.0.0",
          new String(candidate.content(),java.nio.charset.StandardCharsets.UTF_8),origin));
      if (!item.derivation().isEmpty())
        proofs.put(iri,new TableOntology.Proof(revision,item.domain(),item.range(),item.derivation()));
    }
    var base=new RowModelAssessmentService(current,"sha256:"+"a".repeat(64),true);
    var prepared=new RowModelAssessmentService(base,null,rows);
    for (var mixed : List.of(new RowModelAssessmentService(prepared,proofs),new RowModelAssessmentService(base,proofs,rows))) {
      var index=mixed.second();
      assertThat(mixed.generation()).isEqualTo(base.generation());
      assertThat(index.publishedCount()).isEqualTo(2);
      assertThat(index.conflicts()).isEmpty();
      index.step(B+"specifica",B+"Opera",A+"Strumento",false);
      index.step(B+"strumento",B+"Opera",A+"Nuovo",false);
      var table=mixed.table();
      assertThat(table.property(A+"Strumento")).isNull();
      assertThat(table.property(B+"specifica").ranges()).containsExactly(A+"Strumento");
      assertThat(table.property(B+"specifica").release().ref()).isEqualTo(OntopiaRelease.pin(old));
      var request=new RowClassesRequest("a".repeat(64),new Profile(UUID.randomUUID().toString(),1,"table:0",
          "b".repeat(64),"c".repeat(64)),"d".repeat(64),
          new ProfileSummary(2L,List.of(new Column(0,"Strumento",DataType.STRING,2L))),List.of());
      assertThat(table.rowClasses(request).candidates()).anyMatch(c -> c.classRef().equals(A+"Strumento")
          && c.definition().release().equals(OntopiaRelease.pin(old)));
      var path=table.csvTerms(B+"Opera",List.of(B+"specifica"),null);
      assertThat(path).hasSize(3);
      assertThat(path.getFirst().definition().release()).isEqualTo(OntopiaRelease.pin(current));
      assertThat(path.getLast().definition().release()).isEqualTo(OntopiaRelease.pin(old));
      assertThat(path.getLast().definition().fileSha256()).isEqualTo(originals.get(A+"Strumento").fileHash());
      assertThatThrownBy(()->table.csvCandidate(A+"Strumento","CLASS")).hasMessage("SEM_ASSESS_BINDING_STALE");
    }
    var proof=proofs.get(B+"specifica");
    var stale=new RowModelAssessmentService(prepared,Map.of(B+"specifica",
        new TableOntology.Proof(UUID.randomUUID(),proof.domain(),proof.range(),proof.derivation())));
    assertThat(stale.table().property(B+"specifica").ranges()).isEmpty();
    assertThatThrownBy(()->stale.second().step(B+"specifica",B+"Opera",A+"Strumento",false))
        .isInstanceOf(RowModelIndex.Violation.class);
    var clean=new RowModelAssessmentService(prepared,Map.of(),List.of());
    assertThat(clean.table().hasClass(A+"Strumento")).isFalse();
    assertThat(clean.table().property(B+"specifica")).isNull();
  }

  @Test void noRetirementOnLostTypeOrUncertainDeprecation() throws Exception {
    String file="Ontologie/Fixture/v1.0/model.ttl", iri=A+"Strumento";
    var a=RowModelMirror.load(temp.resolve("active"),TTL);
    var old=OntopiaRelease.prepare(a).get(iri);
    for (String change : List.of("rdfs:label \"senza tipo\"","a owl:Class ; owl:deprecated \"maybe\"",
        "a owl:Class ; owl:deprecated \"true\"@en","a owl:Class ; owl:deprecated true, false","a owl:Class ; owl:deprecated true","")) {
      var text=change.isEmpty() ? TTL.replace("Strumento","Nuovo") : TTL.replace("x:Strumento a owl:Class","x:Strumento "+change);
      var b=RowModelMirror.load(temp.resolve(UUID.randomUUID().toString()),text);
      var current=OntopiaRelease.prepare(b).get(iri);
      var defined=OntopiaRelease.defined(b);
      assertThat(OntopiaRelease.removalProven(b,file,old.fileHash(),iri,current,defined))
          .as(change).isEqualTo(change.isEmpty() || change.endsWith(" true"));
      assertThat(OntopiaRelease.removalProven(b,"missing.ttl",old.fileHash(),iri,current,defined)).isFalse();
    }
  }

  @Test void newMountIsNeverAdmittedBeforePublication() throws Exception {
    var dir = temp.resolve("mirror");
    RowModelMirror.load(dir, TTL);
    var config = RowModelMirror.settings(dir);
    var provider = new OntopiaMirrorProvider(config,true);
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var discovery = mock(DiscoveryService.class);
    var publisher = spy(new OntopiaPublication(db, discovery, config, "D-180"));
    var live = spy(new LiveCatalog(db,"tenant",publisher));
    var head = new LiveCatalog.Head(UUID.randomUUID(),1,new LiveCatalog.Previous(1,1,"prior","b".repeat(64),UUID.randomUUID(),1));
    doReturn(head).when(live).latest();
    doReturn(List.of()).when(live).published(any());
    doNothing().when(live).recordRelease(any());
    var attempts = mock(RowModelCatalogAttempts.class);
    var loads = mock(RowModelCatalogAttempts.class);
    when(loads.now()).thenReturn(Instant.EPOCH);
    when(loads.publication(anyString(),eq(1L))).thenReturn(attempts);
    doAnswer(call -> { call.getArgument(1,Runnable.class).run(); return null; })
        .when(loads).publish(any(),any());
    var attempt = new RowModelCatalogAttempts.Attempt(UUID.randomUUID(),1,java.time.Instant.MAX,
        java.time.Instant.MAX,"BUILDING",null);
    when(attempts.begin(any())).thenReturn(attempt);
    doAnswer(call -> { call.getArgument(1,Runnable.class).run(); return null; })
        .when(attempts).publish(eq(attempt),any());
    when(attempts.failed(attempt,null)).thenReturn(java.time.Instant.EPOCH);
    var outbox = mock(RowModelOutbox.class);
    var data = RowModelJson.JSON.createObjectNode().put("version","v1").put("publicationSetId",UUID.randomUUID().toString());
    data.put("turtle","").putArray("valueMaps");
    var catalog = Files.writeString(temp.resolve("catalog"),RowModelJson.canonical(data));
    var pins = Files.writeString(temp.resolve("pins"),RowModelJson.JSON.createObjectNode().put("epoch",2)
        .put("catalogHash",RowModelJson.hash(data)).put("mirrorManifestSha256",config.manifestSha256()).toString());
    var worker = new RowModelCatalog(pins,catalog,config,outbox,provider,loads,live);
    assertThatThrownBy(worker::snapshot).isInstanceOf(RowModelCatalog.Updating.class);
    when(discovery.requireActiveFrame()).thenReturn(1L);
    doThrow(new org.springframework.dao.QueryTimeoutException("fixture")).when(publisher).prepare(any(),any(),any());
    assertThatThrownBy(worker::poll).isInstanceOf(RowModelCatalog.Temporary.class);
    assertThatThrownBy(worker::snapshot).isInstanceOf(RowModelCatalog.Temporary.class);
    assertThat(worker.admittedForIndex()).isNull();
    verify(outbox,never()).observe(any());
    verify(live,never()).recordRelease(any());
    verify(attempts).failed(attempt,null);
  }

  @Test void lossCountsRetainedAndRetiredUsedTermsTogetherOnlyAboveOneQuarter() {
    assertThat(OntopiaPublication.abnormalLoss(1,0,1)).isFalse();
    assertThat(OntopiaPublication.abnormalLoss(8,1,1)).isFalse();
    assertThat(OntopiaPublication.abnormalLoss(7,1,1)).isTrue();
    assertThat(OntopiaPublication.abnormalLoss(7,0,2)).isTrue();
    assertThat(OntopiaPublication.abnormalLoss(7,2,0)).isTrue();
  }

  @Test void abnormalLossOpensThePublicationIncidentImmediately() {
    var now=Instant.now();
    assertThat(OntopiaPublicationStatus.reservation("BLOCKED",now.plusSeconds(900),
        "ONTOPIA_ABNORMAL_LOSS",now,now)).containsEntry("incidentOpen",true);
  }

  @Test void originalAndProvenDomainsOnly() throws Exception {
    var provider = RowModelMirror.load(temp.resolve("first"), TTL);
    var plan = OntopiaRelease.prepare(provider);
    assertThat(plan).hasSize(12).doesNotContainKeys(B+"elemento", B+"elenco");
    assertThat(plan.get(B+"orfana").reason()).isEqualTo("DOMAIN_MISSING");
    assertThat(plan.get(B+"ciclo").reason()).isEqualTo("DOMAIN_MISSING");
    assertThat(plan.get(B+"incompleta").reason()).isEqualTo("RANGE_MISSING");
    assertThat(plan.get(B+"alternativa").domain().union()).isTrue();
    assertThat(plan.get(B+"specifica").derivation().toString()).contains("subPropertyOf");
    var inverse = plan.get(B+"inversa");
    assertThat(inverse.domain().named()).containsExactly(A+"Strumento");
    assertThat(inverse.derivation().toString()).contains("inverseOf");
    assertThat(new String(inverse.candidate().content(), java.nio.charset.StandardCharsets.UTF_8))
        .doesNotContain("#domain");
    assertThat(plan.get(B+"strumento").candidate().artifactType()).isEqualTo("PROPERTY");
    var t = new TableOntology(provider, true);
    assertThat(t.property(B+"orfana")).isNotNull();
    var path = List.of(B+"strumento", A+"focale");
    var request = new AssessRequest("a".repeat(64), 1L, new CandidateRef(null, null, UUID.randomUUID()), new Target(0, "row", path,
        new Transform("IDENTITY", 1, RowModelJson.JSON.createObjectNode())));
    var profile = new TargetProfile(0, "row", DataType.INTEGER, 3L, 0L, null);
    var source = new Profile(UUID.randomUUID().toString(), 1, "table:0", "b".repeat(64), "d".repeat(64));
    var context = new AssessContext(source, "a".repeat(64), B+"Opera", "b".repeat(64), profile, null, null);
    assertThat(AssessmentRules.evaluate(t, request, context, t.property(A+"focale"), true).verdict())
        .isEqualTo(Verdict.FIT);
    assertThat(t.csvTerms(B+"Opera", path, null)).hasSize(4);
  }

  @Test void everyPublishedTermHasAReadableNameAndItsOwnLabel() throws Exception {
    var plan = OntopiaRelease.prepare(RowModelMirror.load(temp.resolve("labels"), TTL + """
        m:Address a owl:Class ; rdfs:isDefinedBy m: ; rdfs:label "Accesso Esterno"@it, "Indirizzo"@it .
        m:hasHTMLPage2Note a owl:ObjectProperty ; rdfs:isDefinedBy m: ; rdfs:domain owl:Thing ; rdfs:range owl:Thing .
        m:Boat a owl:Class ; rdfs:isDefinedBy m: ; rdfs:label "Vessel"@en .
        m:callSign a owl:DatatypeProperty ; rdfs:isDefinedBy m: ; rdfs:domain owl:Thing ; rdfs:range rdfs:Literal ;
          <http://www.w3.org/2004/02/skos/core#prefLabel> "call sign"@en, "nominativo"@it .
        """));
    var rows = new HashMap<String, com.fasterxml.jackson.databind.JsonNode>();
    RowModelJson.JSON.readTree(OntopiaPublication.payload(plan)).forEach(row -> rows.put(row.path("iri").asText(), row));
    assertThat(rows.get(B+"Address").at("/labels/it").asText()).isEqualTo("Indirizzo");
    assertThat(rows.get(B+"Address").at("/definition/adoptionProvenance").has("italianLabelSource")).isFalse();
    assertThat(rows.get(B+"hasHTMLPage2Note").at("/labels/it").asText()).isEqualTo("has HTML Page2 Note");
    assertThat(rows.get(B+"hasHTMLPage2Note").at("/definition/adoptionProvenance/italianLabelSource").asText())
        .isEqualTo("LOCAL_NAME");
    assertThat(rows.get(B+"Boat").at("/labels/it").asText()).isEqualTo("Vessel");
    assertThat(rows.get(B+"Boat").at("/definition/adoptionProvenance/italianLabelSource").asText()).isEqualTo("ENGLISH_LABEL");
    assertThat(rows.get(B+"callSign").at("/labels/it").asText()).isEqualTo("nominativo");
    assertThat(rows.get(B+"callSign").at("/definition/adoptionProvenance/italianLabelSource").asText()).isEqualTo("ONTOPIA_COPY");
    assertThat(rows.values()).filteredOn(row -> row.path("reason").isNull())
        .allMatch(row -> !row.at("/labels/it").asText().isBlank());
  }

  @Test void scopeAndEffectiveProofStayBoundToThePublishedRevision() throws Exception {
    var dir = temp.resolve("scoped");
    var provider = RowModelMirror.load(dir, TTL);
    var config = RowModelMirror.settings(dir);
    var restricted = new OntopiaMirrorProperties(true,dir,config.manifestSha256(),null,List.of(B),10);
    assertThat(OntopiaRelease.prepare(new OntopiaMirrorProvider(restricted, true)).keySet())
        .allMatch(iri -> iri.startsWith(B));
    assertThatThrownBy(() -> new OntopiaPublication(null,null,config,""))
        .isInstanceOf(IllegalArgumentException.class);
    var items = OntopiaRelease.prepare(provider);
    var payload = RowModelJson.JSON.readTree(OntopiaPublication.payload(items));
    var revision = UUID.randomUUID();
    var node = java.util.stream.StreamSupport.stream(payload.spliterator(), false)
        .filter(row -> row.path("iri").asText().equals(B+"specifica")).findFirst().orElseThrow();
    var proof = (com.fasterxml.jackson.databind.node.ObjectNode)node.get("proof");
    proof.put("revision",revision.toString());
    var proofs = Map.of(B+"specifica", RowModelJson.JSON.treeToValue(proof,TableOntology.Proof.class));
    var table = new TableOntology(provider,true,proofs);
    var term = table.property(B+"specifica");
    assertThat(AssessmentRules.match(table,term,B+"Opera",A+"Strumento")).isNotNull();
    var local = new TableOntology.Term(term.iri(),term.type(),term.rdfTypes(),ClassExpressions.NONE,
        ClassExpressions.NONE,new TableOntology.Release("other",UUID.randomUUID().toString(),"x",null));
    assertThat(table.effective(local)).isSameAs(local);
    var index = new RowModelIndex(provider).forV2(proofs);
    index.step(term.iri(),B+"Opera",A+"Strumento",false);
    assertThatThrownBy(() -> new RowModelIndex(provider).forV2().step(term.iri(), B+"Opera",A+"Strumento",false))
        .isInstanceOfSatisfying(RowModelIndex.Violation.class, v -> assertThat(v.code).isEqualTo("DOMAIN_UNRESOLVED"));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"prepare","fence","publish","outbox","catalog","verify",
      "ONTOPIA_SCOPE_CHANGED","ONTOPIA_SUPERSEDED","ONTOPIA_EMPTY_SCOPE","revoked","slow"})
  void interruptedStagesNeverInstallAPartialView(String interruption) throws Exception {
    var dir = temp.resolve("mirror");
    RowModelMirror.load(dir, TTL);
    var config = RowModelMirror.settings(dir);
    var provider = new OntopiaMirrorProvider(config,true);
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var discovery = mock(DiscoveryService.class);
    var publisher = spy(new OntopiaPublication(db, discovery, config, "D-180"));
    var live = spy(new LiveCatalog(db,"tenant",publisher));
    var head = new LiveCatalog.Head(null,0,null);
    doReturn(head).when(live).latest();
    doNothing().when(live).recordRelease(any());
    var attempts = mock(RowModelCatalogAttempts.class);
    var loads = mock(RowModelCatalogAttempts.class);
    when(loads.now()).thenReturn(Instant.EPOCH);
    when(loads.publication(anyString(),eq(1L))).thenReturn(attempts);
    doAnswer(call -> { call.getArgument(1,Runnable.class).run(); return null; })
        .when(loads).publish(any(),any());
    var attempt = new RowModelCatalogAttempts.Attempt(UUID.randomUUID(),1,java.time.Instant.MAX,
        java.time.Instant.MAX,"BUILDING",null);
    when(attempts.begin(any())).thenReturn(attempt);
    doAnswer(call -> { call.getArgument(1,Runnable.class).run(); return null; })
        .when(attempts).publish(eq(attempt),any());
    when(attempts.failed(attempt,null)).thenReturn(java.time.Instant.EPOCH);
    var outbox = mock(RowModelOutbox.class);
    var data = RowModelJson.JSON.createObjectNode().put("version","v1").put("publicationSetId",UUID.randomUUID().toString());
    data.put("turtle","").putArray("valueMaps");
    var catalog = Files.writeString(temp.resolve("catalog"),RowModelJson.canonical(data));
    var pins = Files.writeString(temp.resolve("pins"),RowModelJson.JSON.createObjectNode().put("epoch",1)
        .put("catalogHash",RowModelJson.hash(data)).put("mirrorManifestSha256",config.manifestSha256()).toString());
    var worker = new RowModelCatalog(pins,catalog,config,outbox,provider,loads,live);
    when(discovery.requireActiveFrame()).thenThrow(new ArtifactService.Conflict(DiscoveryFrame.DENIED)).thenReturn(1L);
    var baseline = new LiveCatalog.Head(null, 0, new LiveCatalog.Previous(1, 1, RowModelJson.hash(data), null, null, 0));
    doReturn(head, head, baseline).when(live).latest();
    var base = worker.poll();
    when(outbox.currentRevision()).thenReturn(base.revision());
    assertThat(worker.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.WAITING_FOR_FRAME);
    var app = mock(ApplicationAvailability.class);
    when(app.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
    var health = new RowModelRemoteConfiguration().readinessStateHealthIndicator(worker, app);
    Runnable serving = () -> {
      assertThat(HttpCodeStatusMapper.DEFAULT.getStatusCode(health.health().getStatus())).isEqualTo(200);
      assertThat(worker.snapshot()).isSameAs(base);
    };
    serving.run();
    if (interruption.startsWith("ONTOPIA_")) {
      when(attempts.failed(attempt,interruption)).thenReturn(java.time.Instant.EPOCH);
      doThrow(new IllegalStateException(interruption)).doCallRealMethod().when(publisher).prepare(any(),any(),any());
      assertThat(worker.poll()).isSameAs(base);
      assertThat(worker.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.REJECTED);
      verify(attempts).failed(attempt,interruption);
      assertThat(health.health().getDetails()).containsEntry("publicationCause",interruption);
      serving.run();
      assertThat(worker.poll()).isNotSameAs(base);
      assertThat(worker.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PUBLISHED);
      return;
    }
    var failure = new org.springframework.dao.QueryTimeoutException("temporary");
    switch (interruption) {
      case "slow" -> {
        doAnswer(call -> {
          assertThat(worker.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PREPARING);
          serving.run();
          return call.callRealMethod();
        }).doCallRealMethod().when(publisher).prepare(any(),any(),any());
        doAnswer(call -> {
          assertThat(worker.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PUBLISHING);
          serving.run();
          throw failure;
        }).doCallRealMethod().when(publisher).publish(any(),anyInt());
      }
      case "revoked" -> {
        doThrow(new ArtifactService.Conflict(DiscoveryFrame.DENIED)).doCallRealMethod()
            .when(publisher).publish(any(),anyInt());
        assertThat(worker.poll()).isSameAs(base);
        assertThat(worker.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.WAITING_FOR_FRAME);
        serving.run();
        verify(outbox,never()).observePublication(any());
        assertThat(worker.poll()).isNotSameAs(base);
        assertThat(worker.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PUBLISHED);
        return;
      }
      case "prepare" -> doThrow(failure).doCallRealMethod().when(publisher).prepare(any(),any(),any());
      case "fence" -> doThrow(failure).doCallRealMethod().when(live).fence(any());
      case "publish" -> doThrow(failure).doNothing().when(db).execute(contains("insert into ouf_sem.semantic_publication_member"));
      case "outbox" -> doThrow(failure).doNothing().when(outbox).observePublication(any());
      case "catalog" -> doThrow(failure).doNothing().when(live).recordRelease(any());
      case "verify" -> doThrow(failure).doNothing().when(outbox).requireCurrent(any());
    }
    assertThat(worker.poll()).isSameAs(base);
    serving.run();
    assertThat(worker.phase()).isEqualTo(RowModelCatalog.Phase.READY);
    assertThat(worker.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PAUSED);
    verify(attempts).failed(attempt,null);
    verify(loads,never()).failed(any(),any());
    var restart = new RowModelCatalog(pins,catalog,config,outbox,provider,loads,live);
    var release = restart.poll();
    assertThat(restart.publicationPhase()).isEqualTo(OntopiaPublicationWorker.Phase.PUBLISHED);
    assertThat(release.evaluator().table().automatic()).isTrue();
    assertThat(release.pins().catalogHash()).isEqualTo(RowModelJson.hash(RowModelJson.read(release.manifest())));
    verify(discovery,atLeastOnce()).requireActiveFrame();
    verify(outbox,times(2)).observe(any());
    when(outbox.currentRevision()).thenReturn(release.revision());
    var published = new LiveCatalog.Head(release.view().catalog().publicationSetId(), 1, null);
    doReturn(published).when(live).latest();
    clearInvocations(publisher, attempts);
    for (int i = 0; i < 10; i++) assertThat(restart.poll()).isSameAs(release);
    verifyNoInteractions(publisher, attempts);
  }

  @Test void sameIncidentFrom24HoursThroughTheRecheckWithThePublicReason() {
    var since = Instant.parse("2026-12-01T10:00:00Z");
    var day = since.plus(Duration.ofHours(24));
    var next = day.plusSeconds(900);
    var reason = "ONTOPIA_EMPTY_SCOPE";
    assertThat(OntopiaPublicationStatus.reservation("PAUSED",next,null,since,day.minusNanos(1)))
        .containsEntry("incidentOpen",false);
    assertThat(OntopiaPublicationStatus.reservation("PAUSED",next,null,since,day))
        .containsEntry("incidentOpen",true).containsEntry("status","WAITING");
    assertThat(OntopiaPublicationStatus.reservation("BLOCKED",next,reason,since,day))
        .containsEntry("incidentOpen",true).containsEntry("retryAt",next.toString()).containsEntry("reason",reason);
    assertThat(OntopiaPublicationStatus.reservation("BUILDING",next.plusSeconds(300),reason,since,next))
        .containsEntry("incidentOpen",true).containsEntry("reason",reason).doesNotContainKey("retryAt");
  }

  @Test void publishesAutomaticallyAfter48HoursWithoutOnboarding() throws Exception {
    var start = Instant.parse("2026-12-01T10:00:00Z");
    var recovered = start.plus(Duration.ofHours(48));
    var clock = mock(Clock.class);
    var now = new java.util.concurrent.atomic.AtomicReference<>(start);
    when(clock.instant()).thenAnswer(call -> now.get());
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var tx = new org.springframework.transaction.support.TransactionTemplate(
        mock(org.springframework.transaction.PlatformTransactionManager.class));
    var loads = new RowModelCatalogAttempts(db, tx, "tenant", clock);
    when(db.queryForObject(contains("discovery_frame"),eq(Boolean.class),eq(7L))).thenReturn(true);
    var publisher = mock(OntopiaPublication.class);
    when(publisher.identity()).thenReturn("pins");
    when(publisher.checkFrame()).thenReturn(7L);
    var live = spy(new LiveCatalog(db,"tenant",publisher));
    var head = new LiveCatalog.Head(null,0,new LiveCatalog.Previous(1,1,null,null,null,0));
    doReturn(head).when(live).latest();
    var ready = new RowModelCatalog.Release(new RowModelCatalog.Pins(1,"base","mirror"),null,null,null);
    var plan = new OntopiaPublication.Plan(UUID.randomUUID(),"mirror","commit","[]",7);
    when(publisher.prepare(any(),eq(head),isNull())).thenAnswer(call -> {
      if (now.get().isBefore(recovered)) throw new RowModelGateway.Unavailable(Duration.ZERO);
      return plan;
    });
    var catalog = mock(RowModelCatalog.class);
    var published = mock(RowModelCatalog.Release.class);
    when(catalog.publish(any(),any(),eq(ready),eq(head),eq(plan))).thenAnswer(call -> {
      call.getArgument(0,RowModelCatalogAttempts.class).publish(call.getArgument(1), () -> {});
      return published;
    });
    var count = new java.util.concurrent.atomic.AtomicInteger();
    var next = new java.util.concurrent.atomic.AtomicReference<>(start);
    when(db.queryForObject(contains("ontopia_publication_attempt"),any(org.springframework.jdbc.core.RowMapper.class),
        anyString())).thenAnswer(call -> new RowModelCatalogAttempts.Attempt(null,count.get(),
            start.plus(Duration.ofHours(24)),next.get(),"PAUSED",null));
    when(db.update(contains("rejected_pin=?"),any(),any(),any(),any(),any(),any())).thenAnswer(call -> {
      assertThat(call.getArgument(1, String.class)).isEqualTo("PAUSED");
      next.set(call.getArgument(2, java.sql.Timestamp.class).toInstant());
      count.incrementAndGet();
      return 1;
    });
    when(db.update(contains("delete from"),anyString(),any(),any())).thenReturn(1);
    var worker = new OntopiaPublicationWorker(live,loads,null);
    while (now.get().isBefore(recovered)) {
      int before = count.get();
      assertThat(worker.advance(catalog,ready)).isSameAs(ready);
      assertThat(count.get()).isEqualTo(before + 1);
      assertThat(worker.phase()).isEqualTo(OntopiaPublicationWorker.Phase.PAUSED);
      assertThat(next.get()).isAfter(now.get()).isBeforeOrEqualTo(now.get().plusSeconds(900));
      if (count.get() >= 5) assertThat(next.get()).isAfterOrEqualTo(now.get().plusSeconds(900));
      if (count.get() == 128) worker = new OntopiaPublicationWorker(live,loads,null);
      now.set(next.get().minusMillis(1));
      assertThat(worker.advance(catalog,ready)).isSameAs(ready);
      assertThat(count.get()).isEqualTo(before + 1);
      now.set(next.get());
    }
    assertThat(count.get()).isGreaterThan(128);
    assertThat(worker.advance(catalog,ready)).isSameAs(published);
    assertThat(worker.phase()).isEqualTo(OntopiaPublicationWorker.Phase.PUBLISHED);
    assertThat(worker.advance(catalog,published)).isSameAs(published);
    verify(catalog).publish(any(),any(),eq(ready),eq(head),eq(plan));
  }

  @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="mirror.dir", matches=".+")
  void realRelease() throws Exception {
    var dir = Path.of(System.getProperty("mirror.dir"));
    var start = System.nanoTime();
    var provider = new OntopiaMirrorProvider(RowModelMirror.settings(dir), true);
    var loaded = System.nanoTime();
    var plan = OntopiaRelease.prepare(provider);
    var data = OntopiaPublication.payload(plan);
    var reasons = new TreeMap<String,Integer>();
    plan.values().forEach(t -> reasons.merge(Objects.toString(t.reason(), "OK"), 1, Integer::sum));
    System.out.printf("D180 mirror %.3fs plan %.3fs bytes %d derived %d %s%n",
        (loaded-start)/1e9, (System.nanoTime()-loaded)/1e9, data.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
        plan.values().stream().filter(t -> !t.derivation().isEmpty()).count(), reasons);
    var excluded = new ArrayList<String>();
    excluded.add("iri\treason");
    plan.forEach((iri,item) -> { if (item.reason()!=null) excluded.add(iri+"\t"+item.reason()); });
    Files.write(Path.of("target","ontopia-excluded.tsv"),excluded);
    assertThat(plan).isNotEmpty();
    assertThat(plan.values()).allMatch(t -> Set.of("CLASS","PROPERTY","RELATIONSHIP").contains(t.candidate().artifactType()));
  }
}

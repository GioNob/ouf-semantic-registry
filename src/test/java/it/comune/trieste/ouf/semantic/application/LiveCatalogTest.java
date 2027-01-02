package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.RowModelCatalog.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class LiveCatalogTest {
  @TempDir Path temp;
  private Path catalog, pins;
  private OntopiaMirrorProperties config;
  private final RowModelOutbox outbox = mock(RowModelOutbox.class);
  private final RowModelCatalogAttempts attempts = mock(RowModelCatalogAttempts.class);
  private final LiveCatalog source = mock(LiveCatalog.class);
  private final UUID first = UUID.randomUUID(), second = UUID.randomUUID();
  private static final String NS = "https://w3id.org/italia/onto/Orbite/";
  static final String TURTLE = """
      @prefix x: <https://w3id.org/italia/onto/Orbite/> .
      @prefix owl: <http://www.w3.org/2002/07/owl#> .
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      @prefix dct: <http://purl.org/dc/terms/> .
      x: a owl:Ontology ; dct:publisher <https://example.test/planetario> .
      x:Occultazione a owl:Class ; rdfs:label "Occultazione"@it ; rdfs:isDefinedBy x: ;
        rdfs:comment "Passaggio di un corpo davanti a un altro."@it .
      x:Strumento a owl:Class ; rdfs:label "Strumento"@it ; rdfs:isDefinedBy x: ;
        rdfs:comment "Strumento usato per osservare il passaggio."@it .
      x:osservataCon a owl:ObjectProperty ; rdfs:label "Osservata con"@it ; rdfs:isDefinedBy x: ;
        rdfs:domain x:Occultazione ; rdfs:range x:Strumento ; rdfs:comment "Collega il passaggio allo strumento."@it .
      x:focale a owl:DatatypeProperty ; rdfs:domain x:Strumento ; rdfs:isDefinedBy x: ;
        rdfs:label "Focale"@it ; rdfs:comment "Distanza focale in millimetri."@it ;
        rdfs:range <http://www.w3.org/2001/XMLSchema#integer> .
      """;

  @BeforeEach void setup() throws Exception {
    catalog = temp.resolve("catalog");
    pins = temp.resolve("release");
    install(4, TURTLE);
    doAnswer(call -> { call.getArgument(1, Runnable.class).run(); return null; })
        .when(attempts).publish(any(), any());
    doAnswer(call -> {
      var release = call.getArgument(0, Release.class);
      when(outbox.currentRevision()).thenReturn(release.revision());
      return null;
    }).when(source).recordRelease(any());
    when(source.latest()).thenReturn(new LiveCatalog.Head(first, 1, null));
  }

  private void install(int epoch, String turtle) throws Exception {
    var dir = temp.resolve("mirror");
    if (Files.exists(dir)) Files.move(dir, temp.resolve("prior"));
    RowModelMirror.load(dir, turtle);
    config = RowModelMirror.settings(dir);
    var data = JSON.createObjectNode().put("version", "v4").put("publicationSetId", first.toString());
    data.put("turtle", "").putArray("valueMaps");
    Files.writeString(catalog, canonical(data));
    Files.writeString(pins, JSON.createObjectNode().put("epoch", epoch).put("catalogHash", hash(data))
        .put("mirrorManifestSha256", config.manifestSha256()).toString());
  }

  @Test void catalogModeReachesTheLazyCsvEvaluatorAndSurvivesRebinding() throws Exception {
    install(5, PublishedHierarchyTest.TREE);
    for (boolean live : List.of(false,true)) {
      var worker = new RowModelCatalog(pins,catalog,config,outbox,null,attempts,live ? source : null);
      var evaluator = worker.poll().evaluator();
      var table = evaluator.table();
      assertThat(evaluator.rebind("sha256:"+"b".repeat(64)).table()).isSameAs(table);
      var proof = table.subclassProof(NS+"Child",NS+"Absent");
      if (live) assertThat(proof).isNull();
      else assertThat(proof).extracting(TableOntology.Triple::object).containsExactly(NS+"Absent");
    }
  }

  @Test void manifestWithoutAContractFieldIsRefusedBeforeAnyAttestation() throws Exception {
    var data = read(Files.readAllBytes(catalog));
    data.remove("turtle");
    Files.writeString(catalog, canonical(data));
    Files.writeString(pins, JSON.createObjectNode().put("epoch", 5).put("catalogHash", hash(data))
        .put("mirrorManifestSha256", config.manifestSha256()).toString());
    var worker = new RowModelCatalog(pins, catalog, config, outbox, null, attempts, source);
    assertThatThrownBy(worker::poll).isExactlyInstanceOf(Unavailable.class);
    verify(outbox, never()).observe(any());
  }

  @Test void approvedRevisionsSurviveTheArrivalOfTheirIrisInTheMirror() {
    String instrument = NS+"Strumento", property = NS+"focale";
    var local = publishedClass(instrument);
    var literal = new RowModelIndex.Published(property,"PROPERTY",UUID.randomUUID(),"1.0.0","""
        <%1$s> <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <http://www.w3.org/2002/07/owl#DatatypeProperty> .
        <%1$s> <http://www.w3.org/2000/01/rdf-schema#domain> <%2$s> .
        <%1$s> <http://www.w3.org/2000/01/rdf-schema#range> <http://www.w3.org/2001/XMLSchema#string> .
        """.formatted(property,instrument));
    when(source.published(first)).thenReturn(List.of(local,literal));
    var worker = new RowModelCatalog(pins,catalog,config,outbox,null,attempts,source);
    var index = worker.poll().evaluator().second();
    assertThat(index.conflicts()).containsEntry(instrument,"PUBLISHED_IDENTITY")
        .containsEntry(property,"PUBLISHED_DATATYPE_CONFLICT");
    assertThat(OntopiaPublicationStatus.reason(index.conflicts().get(property)))
        .contains("Comune","OntoPiA","tipo di dato diverso");
    assertThat(index.revision(instrument)).isEqualTo(local.revision());
    assertThat(index.revision(property)).isEqualTo(literal.revision());
    index.checkClass(instrument);
    var unrelated = new TableOntology.Proof(UUID.randomUUID(),ClassExpressions.named(Set.of(instrument)),
        ClassExpressions.named(Set.of(CsvReaderProofs.XSD+"integer")),Map.of());
    for (var view : List.of(index,index.forV2(Map.of(property,unrelated))))
      assertThat(view.literalGroups(property,new RowModelIndex.Subject(instrument,false),false))
          .containsExactly(Set.of(CsvReaderProofs.XSD+"string"));
  }

  private static RowModelIndex.Published publishedClass(String iri) {
    return new RowModelIndex.Published(iri,"CLASS",UUID.randomUUID(),"1.0.0",
        "<"+iri+"> <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <http://www.w3.org/2002/07/owl#Class> .");
  }

  @Test void incompatibleKindsCannotLeakFromTheMirrorOrMutateAnotherRelease() {
    var base = new RowModelIndex(new OntopiaMirrorProvider(config));
    String iri = NS+"focale";
    var local = publishedClass(iri);
    var index = base.published(List.of(local,local)).forV2(Map.of());
    var owner = new RowModelIndex.Subject(NS+"Strumento",false);
    index.checkClass(iri);
    assertThat(index.conflicts()).containsEntry(iri,"PUBLISHED_KIND_CONFLICT");
    assertThatThrownBy(() -> index.literalGroups(iri,owner,false))
        .isInstanceOfSatisfying(RowModelIndex.Violation.class,e -> assertThat(e.code).isEqualTo("PROPERTY_UNRESOLVED"));
    var next = index.published(List.of()).forV2(Map.of());
    assertThat(next.revision(iri)).isNull();
    assertThat(next.literalGroups(iri,owner,false)).containsExactly(Set.of(CsvReaderProofs.XSD+"integer"));
    assertThat(index.revision(iri)).isEqualTo(local.revision());
  }

  @Test void badOrAmbiguousTermsAreIsolatedRegardlessOfOrderAndStillFenced() {
    var valid = publishedClass(NS+"Locale");
    String ambiguous = NS+"Strumento";
    var rows = List.of(valid,publishedClass(ambiguous),publishedClass(ambiguous),
        new RowModelIndex.Published(NS+"Occultazione","CLASS",UUID.randomUUID(),"1","invalid RDF"));
    for (var input : List.of(rows,rows.reversed())) {
      when(source.published(first)).thenReturn(input);
      var worker = new RowModelCatalog(pins,catalog,config,outbox,null,attempts,source);
      var index = worker.poll().evaluator().second();
      assertThat(index.publishedCount()).isEqualTo(rows.size());
      index.checkClass(valid.iri());
      assertThat(index.revision(valid.iri())).isEqualTo(valid.revision());
      for (String id : List.of(ambiguous,NS+"Occultazione")) {
        assertThat(index.revision(id)).isNull();
        assertThatThrownBy(() -> index.checkClass(id)).isInstanceOf(RowModelIndex.Violation.class);
      }
    }
  }

  @Test void changedCatalogDigestStillBlocksAdmission() throws Exception {
    var data = read(Files.readAllBytes(catalog)).put("version","changed");
    Files.writeString(catalog,canonical(data));
    var worker = new RowModelCatalog(pins,catalog,config,outbox,null,attempts,source);
    assertThatThrownBy(worker::poll).isInstanceOf(Unavailable.class);
    assertThat(worker.cause()).isEqualTo("SEM_CATALOG_HASH_MISMATCH");
    verify(outbox,never()).observe(any());
  }

  @Test void knownFailureCodesReachReadinessWithoutProviderMessages() {
    var app = mock(org.springframework.boot.availability.ApplicationAvailability.class);
    when(app.getReadinessState()).thenReturn(org.springframework.boot.availability.ReadinessState.ACCEPTING_TRAFFIC);
    for (String code : List.of("SEM_BATCH_CATALOG_INVALID","ONTOPIA_PIN_CHANGED")) {
      doThrow(new IllegalStateException("private",new IllegalStateException(code))).when(source).published(first);
      var worker = new RowModelCatalog(pins,catalog,config,outbox,null,attempts,source);
      assertThatThrownBy(worker::poll).isInstanceOf(Unavailable.class);
      var health = new RowModelRemoteConfiguration().readinessStateHealthIndicator(worker,app).health();
      assertThat(health.getDetails()).containsEntry("cause",code).doesNotContainValue("private");
    }
    for (String unsafe : List.of("ONTOPIA_PIN_CHANGED private","SEM_PRIVATE_TOKEN","private"))
      assertThat(RowModelFailure.code(new IllegalStateException(unsafe))).isEqualTo("IllegalStateException");
  }

  @Test void publishedMapIsPinnedInTheAdmittedManifest() {
    var revision = UUID.randomUUID();
    var definition = JSON.createObjectNode().put("targetVocabulary","urn:ouf:palette@"+first);
    definition.putArray("entries").addObject().put("code","A").put("concept","urn:ouf:amber");
    var row = new RowModelIndex.Published("urn:ouf:codes","VALUE_MAP",revision,"1.0.0",canonical(definition));
    when(source.published(first)).thenReturn(List.of(row));
    var worker = new RowModelCatalog(pins,catalog,config,outbox,null,attempts,source);
    var release = worker.poll();
    var manifest = read(release.manifest());
    var expected = JSON.createObjectNode().put("valueMapRef","urn:ouf:codes@"+first)
        .put("revisionId",revision.toString()).put("targetVocabulary",definition.get("targetVocabulary").asText())
        .put("definitionSha256",SemanticReadService.definitionSha256(canonical(definition)));
    expected.set("definition",definition);
    assertThat(manifest.path("valueMaps")).anyMatch(expected::equals);
    assertThat(hash(manifest)).isEqualTo(release.pins().catalogHash());
    var base = release.installed();
    when(source.latest()).thenReturn(new LiveCatalog.Head(first,1,new LiveCatalog.Previous(
        release.pins().epoch(),base.epoch(),base.catalogHash(),base.mirrorManifestSha256(),first,1,release.pins().catalogHash())));
    when(source.withdrawn(first,1)).thenReturn(true);
    when(source.published(first)).thenReturn(List.of());
    assertThatThrownBy(worker::snapshot).isInstanceOf(Temporary.class);
    var withdrawn = worker.poll();
    assertThat(read(withdrawn.manifest()).path("valueMaps")).isEmpty();
    assertThat(withdrawn.pins().epoch()).isEqualTo(release.pins().epoch()+1);
    assertThat(worker.snapshot()).isSameAs(withdrawn);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false,true})
  void nativePropertyFollowsPublicationAndWithdrawal(boolean sameSet) {
    var worker = new RowModelCatalog(pins,catalog,config,outbox,null,attempts,source);
    var initial = worker.poll();
    String iri = "urn:ouf:distance";
    var revision = UUID.randomUUID();
    var owner = new RowModelIndex.Subject(NS+"Strumento",false);
    var rdf = """
        <urn:ouf:distance> <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <http://www.w3.org/2002/07/owl#DatatypeProperty> .
        <urn:ouf:distance> <http://www.w3.org/2000/01/rdf-schema#domain> <https://w3id.org/italia/onto/Orbite/Strumento> .
        <urn:ouf:distance> <http://www.w3.org/2000/01/rdf-schema#range> <http://www.w3.org/2001/XMLSchema#integer> .
        """;
    when(source.published(second)).thenReturn(List.of(new RowModelIndex.Published(iri,"PROPERTY",revision,"1.0.0",rdf)));
    when(source.latest()).thenReturn(new LiveCatalog.Head(second,2,new LiveCatalog.Previous(4,4,
        initial.pins().catalogHash(),config.manifestSha256(),first,1)));
    var updated = worker.poll();
    assertThat(updated.evaluator().second().revision(iri)).isEqualTo(revision);
    assertThat(updated.evaluator().second().literal(iri,owner,false)).containsExactly(CsvReaderProofs.XSD+"integer");
    assertThat(initial.evaluator().second().revision(iri)).isNull();
    if (sameSet) {
      when(source.withdrawn(second,1)).thenReturn(true);
      when(source.published(second)).thenReturn(List.of());
      assertThatThrownBy(worker::snapshot).isInstanceOf(Temporary.class);
    } else when(source.latest()).thenReturn(new LiveCatalog.Head(UUID.randomUUID(),3,new LiveCatalog.Previous(5,4,
        initial.pins().catalogHash(),config.manifestSha256(),second,2)));
    var retired = worker.poll();
    assertThatThrownBy(() -> retired.evaluator().second().literal(iri,owner,false))
        .isInstanceOfSatisfying(RowModelIndex.Violation.class,e -> assertThat(e.code).isEqualTo("PROPERTY_UNRESOLVED"));
    assertThat(updated.evaluator().second().revision(iri)).isEqualTo(revision);
  }

  @Test void onlyPublicationChangesWhileServingOldPinAndReusingBothIndexes() throws Exception {
    var worker = new RowModelCatalog(pins, catalog, config, outbox, null, attempts, source);
    var before = worker.poll();
    var table = before.evaluator().table();
    var head = new LiveCatalog.Head(second, 2, new LiveCatalog.Previous(4, 4, before.pins().catalogHash(),
        config.manifestSha256(), first, 1));
    when(source.latest()).thenReturn(head);
    var entered = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    doAnswer(call -> { entered.countDown(); assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue(); return null; })
        .when(outbox).observe(any());
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var pending = pool.submit(worker::poll);
      try {
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(worker.snapshot()).isSameAs(before);
      } finally { resume.countDown(); }
      var after = pending.get(5, TimeUnit.SECONDS);
      assertThat(after.evaluator().second()).isSameAs(before.evaluator().second());
      assertThat(after.evaluator().table()).isSameAs(table);
      assertThat(after.view().catalog().publicationSetId()).isEqualTo(second);
      assertThat(after.pins().epoch()).isGreaterThan(before.pins().epoch());
      assertThat(read(after.manifest()).path("valueMaps")).isEqualTo(read(before.manifest()).path("valueMaps"));
      assertThat(hash(read(after.manifest()))).isEqualTo(after.pins().catalogHash());
      assertThat(worker.snapshot()).isSameAs(after);
      assertThat(before.view().catalog().publicationSetId()).isEqualTo(first);
    }
  }

  @Test void changedMirrorRequiresNewGenerationAndFencesOldInstallation() throws Exception {
    var worker = new RowModelCatalog(pins, catalog, config, outbox, null, attempts, source);
    var before = worker.poll();
    var previous = new LiveCatalog.Previous(4, 4, before.pins().catalogHash(), config.manifestSha256(), first, 1);
    when(source.latest()).thenReturn(new LiveCatalog.Head(first, 1, previous));
    install(5, TURTLE.replace("millimetri", "centimetri"));
    var after = worker.poll();
    assertThat(after.view().generation()).isNotEqualTo(before.view().generation());
    assertThat(after.evaluator().second()).isNotSameAs(before.evaluator().second());
    assertThatThrownBy(() -> LiveCatalog.derive(before.pins(), before.manifest(),
        new LiveCatalog.Head(first, 1, new LiveCatalog.Previous(5, 5, after.pins().catalogHash(),
            config.manifestSha256(), first, 1)))).isInstanceOf(Unavailable.class);
  }

  @Test void aCompetingLoaderDoesNotTakeAnAdmittedCatalogOffline() {
    var worker = new RowModelCatalog(pins, catalog, config, outbox, null, attempts, source);
    var before = worker.poll();
    when(source.latest()).thenReturn(new LiveCatalog.Head(second, 2, null));
    when(attempts.begin(anyString())).thenThrow(new Temporary());
    assertThatThrownBy(worker::poll).isInstanceOf(Temporary.class);
    assertThat(worker.snapshot()).isSameAs(before);
  }

  @Test void laggingReplicaReadsExactlyTheCommittedManifestWithoutLoadingTheMirror() {
    var worker = new RowModelCatalog(pins, catalog, config, outbox, null, attempts, source);
    var before = worker.poll();
    var next = LiveCatalog.derive(before.installed(), before.manifest(), new LiveCatalog.Head(second, 3,
        new LiveCatalog.Previous(4, 4, before.pins().catalogHash(), config.manifestSha256(), first, 1)));
    var revision = new Revision(5, new View(new Catalog("v4", second, next.pins().catalogHash()), before.view().generation()));
    when(outbox.currentRevision()).thenReturn(revision);
    when(source.admitted(before.installed(), revision)).thenReturn(next.bytes());
    assertThat(worker.snapshot().revision()).isEqualTo(revision);
    assertThat(worker.snapshot().evaluator().second()).isSameAs(before.evaluator().second());
    verify(attempts, times(1)).begin(anyString());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void firstPublicationNeedsNoFailedLoadOrNewInstallation(boolean baseline) throws Exception {
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var empty = mock(java.sql.ResultSet.class);
    doReturn(true).when(empty).next();
    if (baseline) {
      when(empty.getObject(3)).thenReturn(4L);
      when(empty.getString(10)).thenReturn("BASELINE");
    }
    doAnswer(call -> call.getArgument(1, org.springframework.jdbc.core.ResultSetExtractor.class)
        .extractData(empty)).when(db).query(anyString(),
            any(org.springframework.jdbc.core.ResultSetExtractor.class), any(), eq("tenant-a"));
    var live = spy(new LiveCatalog(db, "tenant-a"));
    var worker = new RowModelCatalog(pins, catalog, config, outbox, null, attempts, live);
    for (int i = 0; i < 130; i++) assertThatThrownBy(worker::poll).isInstanceOf(Temporary.class);
    assertThatThrownBy(worker::snapshot).isInstanceOfSatisfying(Temporary.class,
        wait -> assertThat(wait.retrySeconds()).isPositive());
    if (baseline) assertCatalogHttp(worker, "5");
    verifyNoInteractions(attempts);
    if (baseline) {
      when(empty.getBoolean(11)).thenReturn(true);
      assertThatThrownBy(worker::poll).isExactlyInstanceOf(Unavailable.class);
      when(empty.getBoolean(11)).thenReturn(false);
      when(empty.getObject(7)).thenReturn(first);
      assertThatThrownBy(worker::poll).isExactlyInstanceOf(Unavailable.class);
      assertThat(worker.phase()).isEqualTo(Phase.BLOCKED);
      assertCatalogHttp(worker, null);
      return;
    }
    doReturn(new LiveCatalog.Head(first, 1, null)).when(live).latest();
    doNothing().when(live).fence(any());
    doNothing().when(live).recordRelease(any());
    assertThat(worker.poll().view().catalog().publicationSetId()).isEqualTo(first);
  }

  private void assertCatalogHttp(RowModelCatalog worker, String retryAfter) throws Exception {
    var settings = mock(RowModelRemoteProperties.class);
    when(settings.onboardingClient()).thenReturn("owner");
    when(settings.tenant()).thenReturn("tenant-a");
    var negotiation = new RowModelNegotiation(true, List.of());
    var remote = new RowModelRemote(worker, null, negotiation, null, null);
    var controller = new it.comune.trieste.ouf.semantic.api.RowModelApi(remote, settings, negotiation,
        mock(SemanticReadService.class));
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
    var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
        .post("/api/internal/v1/semantic/row-model/catalog").secure(true).with(request -> {
          it.comune.trieste.ouf.authorization.TestAuthorization.bind(request, "owner", "SERVICE",
              Set.of("ouf.semantic.row-model.read"));
          request.setAttribute("jakarta.servlet.request.X509Certificate",
              new java.security.cert.X509Certificate[]{mock(java.security.cert.X509Certificate.class)});
          return request;
        })).andReturn().getResponse();
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader("Retry-After")).isEqualTo(retryAfter);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"manifest.json", "resources.json"})
  void changingSetRechecksMountedBytesBeforeAdmission(String file) throws Exception {
    var worker = new RowModelCatalog(pins, catalog, config, outbox, null, attempts, source);
    var before = worker.poll();
    when(source.latest()).thenReturn(new LiveCatalog.Head(second, 2, new LiveCatalog.Previous(4, 4,
        before.pins().catalogHash(), config.manifestSha256(), first, 1)));
    var path = config.snapshotDirectory().resolve(file);
    var bytes = Files.readAllBytes(path);
    bytes[bytes.length / 2] ^= 1;
    Files.write(path, bytes);
    assertThatThrownBy(worker::poll).isExactlyInstanceOf(Unavailable.class);
    assertThat(worker.phase()).isEqualTo(Phase.BLOCKED);
    verify(attempts, times(1)).publish(any(), any());
    verify(source, times(1)).recordRelease(any());
  }

  @Test void advancingOutboxIsBoundedAndNeverDropsTheVerifiedIndexes() {
    var worker = new RowModelCatalog(pins, catalog, config, outbox, null, attempts, source);
    var before = worker.poll();
    var manifest = LiveCatalog.derive(before.installed(), before.manifest(), new LiveCatalog.Head(second, 2, null));
    var number = new java.util.concurrent.atomic.AtomicLong(4);
    var advancing = new java.util.concurrent.atomic.AtomicBoolean(true);
    when(outbox.currentRevision()).thenAnswer(call -> {
      long epoch = advancing.get() ? number.incrementAndGet() : number.get();
      assertThat(epoch).isLessThan(15);
      return new Revision(epoch, new View(new Catalog("v4", second, manifest.pins().catalogHash()),
          before.view().generation()));
    });
    when(source.admitted(eq(before.installed()), any())).thenReturn(manifest.bytes());
    assertThatThrownBy(worker::snapshot).isInstanceOf(Temporary.class);
    advancing.set(false);
    assertThat(worker.snapshot().pins().epoch()).isEqualTo(number.get());
    assertThat(worker.snapshot().evaluator().second()).isSameAs(before.evaluator().second());
    when(outbox.currentRevision()).thenReturn(before.revision());
    assertThatThrownBy(worker::snapshot).isExactlyInstanceOf(Unavailable.class);
  }

  @Test void twoSuccessiveCommitsAreFollowedInOneRead() {
    var worker = new RowModelCatalog(pins, catalog, config, outbox, null, attempts, source);
    var before = worker.poll();
    var middle = LiveCatalog.derive(before.installed(), before.manifest(), new LiveCatalog.Head(second, 2, null));
    var five = new Revision(5, new View(new Catalog("v4", second, middle.pins().catalogHash()), before.view().generation()));
    var six = new Revision(6, before.view());
    when(outbox.currentRevision()).thenReturn(five, six);
    when(source.admitted(before.installed(), five)).thenReturn(middle.bytes());
    when(source.admitted(before.installed(), six)).thenReturn(before.manifest());
    assertThat(worker.snapshot().revision()).isEqualTo(six);
  }

  @Test void explicitNullOnlyInLiveWireShape() {
    var old = new TableDiscovery.RowClass(NS+"Occultazione", null, List.of(), List.of());
    var live = new TableDiscovery.RowClass(old.classRef(), null, List.of(), List.of(), null,
        new TableDiscovery.Availability(null));
    assertThat(JSON.valueToTree(old).has("published")).isFalse();
    assertThat(JSON.valueToTree(live).path("published").isNull()).isTrue();
    var term = new TableDiscovery.AssessedTerm(NS+"focale", "PROPERTY", "COLUMN", null, first, "a".repeat(64));
    assertThat(JSON.valueToTree(term).path("published").isNull()).isTrue();
  }

  @Test void activationCannotOverwriteANewerFileBasedRelease() throws Exception {
    var bytes = Files.readAllBytes(catalog);
    var base = new Pins(4, hash(read(bytes)), config.manifestSha256());
    var manual = new LiveCatalog.Previous(5, 5, base.catalogHash(), null, null, 0);
    assertThatThrownBy(() -> LiveCatalog.derive(base, bytes, new LiveCatalog.Head(first, 9, manual)))
        .isInstanceOf(Unavailable.class);
  }

  @Test void offKeepsInstalledFilesAuthoritative() {
    var worker = new RowModelCatalog(pins, catalog, config, outbox, null, attempts);
    var original = worker.poll();
    assertThat(worker.poll()).isSameAs(original);
    assertThat(original.view().catalog().publicationSetId()).isEqualTo(first);
    verifyNoInteractions(source);
  }

  @Test void unacknowledgedNotificationKeepsItsOwnManifestEvenOnRestart() throws Exception {
    var bytes = Files.readAllBytes(catalog);
    var base = new Pins(4, hash(read(bytes)), config.manifestSha256());
    var prior = new LiveCatalog.Previous(7, 4, base.catalogHash(), base.mirrorManifestSha256(), first, 9);
    var held = new LiveCatalog.Head(second, 12, prior, true);
    assertThat(held.target()).isEqualTo(first);
    var restored = LiveCatalog.derive(base, bytes, held);
    assertThat(restored.pins().epoch()).isEqualTo(7);
    assertThat(restored.bytes()).isEqualTo(bytes);
    var admitted = LiveCatalog.derive(base, bytes, new LiveCatalog.Head(second, 12, prior, false));
    assertThat(admitted.pins().epoch()).isEqualTo(8);
    assertThat(read(admitted.bytes()).path("publicationSetId").asText()).isEqualTo(second.toString());
  }

  @Test void repeatedWorkerDerivationCannotAdvanceTwiceOrRegress() throws Exception {
    var bytes = Files.readAllBytes(catalog);
    var base = new Pins(4, hash(read(bytes)), config.manifestSha256());
    var pair = new LiveCatalog.Head(second, 12, new LiveCatalog.Previous(7, 4,
        base.catalogHash(), base.mirrorManifestSha256(), first, 9));
    var latest = LiveCatalog.derive(base, bytes, pair);
    assertThat(latest.pins().epoch()).isEqualTo(8);
    var previous = new LiveCatalog.Previous(8, 4, base.catalogHash(), base.mirrorManifestSha256(), second, 12);
    var replay = LiveCatalog.derive(base, bytes, new LiveCatalog.Head(second, 12, previous));
    assertThat(replay.pins()).isEqualTo(latest.pins());
    assertThat(replay.bytes()).isEqualTo(latest.bytes());
    assertThatThrownBy(() -> LiveCatalog.derive(base, bytes, new LiveCatalog.Head(first, 9, previous)))
        .isInstanceOf(Unavailable.class);
  }

  @Test void anActiveLinkMustProveExactlyTheAssessedStep() {
    var ontology = new TableOntology(new OntopiaMirrorProvider(config));
    var expected = ontology.property(NS+"osservataCon");
    var codec = new it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec(
        new it.comune.trieste.ouf.semantic.domain.SafeRdfParser());
    var definition = JSON.createObjectNode();
    definition.putArray("domainRefs").add(NS+"Occultazione");
    for (String range : List.of("Altro", "Strumento")) {
      definition.putArray("rangeRefs").add(NS+range);
      for (String kind : List.of("RELATIONSHIP", "PROPERTY")) {
        var model = codec.nativeView(expected.iri(), kind, null, null, definition);
        try {
          var actual = TableOntology.assertedTerm(model, expected.iri(), kind, expected.release());
          assertThat(DiscoveryAssessmentService.provesLink(expected, actual))
              .isEqualTo(range.equals("Strumento") && kind.equals("RELATIONSHIP"));
        } finally { model.close(); }
      }
    }
  }

  @Test void activeDiscoveryRetainsOnlyTheMatchingTermIdentityAndTheActualZeroVersion() {
    var candidate = new TableDiscovery.CandidateRef(first, second, null);
    var publication = new DiscoveryAssessmentService.Publication(first, second, NS+"focale", "1.0.0",
        "PROPERTY", UUID.randomUUID(), "a".repeat(64), "b".repeat(64), 0);
    assertThat(ProposalCommandService.activeReference(publication, candidate, NS+"focale"))
        .containsEntry("requestId", first).containsEntry("candidateId", second).containsEntry("expectedRowVersion", 0L);
    assertThat(ProposalCommandService.activeReference(publication, candidate, NS+"altro"))
        .containsEntry("requestId", null).containsEntry("candidateId", null);
  }

  @Test void publishedTerminalUsesItsOwnProofEvenOutsideTheMirror() {
    var ontology = new TableOntology(new OntopiaMirrorProvider(config));
    String row = NS+"Occultazione", iri = "https://example.test/numero";
    var active = new TableOntology.Term(iri, "PROPERTY", Set.of("http://www.w3.org/2002/07/owl#DatatypeProperty"),
        ClassExpressions.named(Set.of(row)), ClassExpressions.named(Set.of("http://www.w3.org/2001/XMLSchema#integer")),
        new TableOntology.Release(first.toString(), second.toString(), "f".repeat(64), null));
    assertThat(ontology.csvTerms(row, List.of(iri), null, active))
        .extracting(TableDiscovery.CsvTerm::iri).containsExactly(row, iri);
    assertThat(ontology.csvTerms(row, List.of(NS+"focale"), null, active)).isEmpty();
    assertThat(ontology.csvTerms(row, List.of(iri), null)).isEmpty();
  }

  @Test void exactClosureHasOneCanonicalKindPerIriAndNeverInventsMissingTerms() throws Exception {
    var ontology = new TableOntology(new OntopiaMirrorProvider(config));
    var path = List.of(NS+"osservataCon", NS+"focale");
    var terms = ontology.csvTerms(NS+"Occultazione", path, null);
    assertThat(terms).extracting(TableDiscovery.CsvTerm::iri)
        .containsExactly(NS+"Occultazione", NS+"osservataCon", NS+"Strumento", NS+"focale");
    assertThat(terms).extracting(TableDiscovery.CsvTerm::type)
        .containsExactly("CLASS", "PROPERTY", "CLASS", "PROPERTY");
    assertThat(terms.getLast().definition().text()).contains("millimetri");
    var row = NS+"Occultazione";
    var target = new TableDiscovery.Target(0, row, path, new TableDiscovery.Transform("IDENTITY", 1, JSON.createObjectNode()));
    var profile = new TableDiscovery.Profile(first.toString(), 1, "table:0", "a".repeat(64), "b".repeat(64));
    var context = new TableDiscovery.AssessContext(profile, "c".repeat(64), row, "d".repeat(64),
        new TableDiscovery.TargetProfile(0, row, TableDiscovery.DataType.INTEGER, 1L, 0L, null), null, null);
    var request = new TableDiscovery.AssessRequest("e".repeat(64), 1L,
        new TableDiscovery.CandidateRef(first, second, null), target);
    var property = ontology.property(NS+"focale");
    assertThat(AssessmentRules.evaluate(ontology, request, context, property, true).verdict())
        .isEqualTo(TableDiscovery.Verdict.FIT);
    assertThat(AssessmentRules.evaluate(ontology, request, context, property, false).verdict())
        .isEqualTo(TableDiscovery.Verdict.INSUFFICIENT_EVIDENCE);
    for (var term : terms) {
      var candidate = ontology.csvCandidate(term.iri(), term.type());
      var hash = java.security.MessageDigest.getInstance("SHA-256");
      var rdf = new PublishedRdfSnapshot().verifiedModel(candidate.content(), candidate.mediaType(),
          HexFormat.of().formatHex(hash.digest(candidate.content())));
      try {
        var metadata = CandidateAdoptionService.metadata(rdf.getResource(term.iri()), candidate.ontologyProvenance(),
            HexFormat.of().formatHex(hash.digest(candidate.ontologyProvenance())));
        assertThat(metadata.publisher()).isEqualTo("https://example.test/planetario");
        assertThat(metadata.descriptions()).containsEntry("it", term.definition().text());
      } finally { rdf.close(); }
    }
    assertThat(ontology.csvTerms(NS+"Assente", path, null)).isEmpty();
    assertThat(ontology.csvTerms(NS+"Occultazione", List.of(NS+"assente"), null)).isEmpty();
  }
}

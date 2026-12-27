package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class RowModelRecoveryTest {
  @Test void checkpointMatrixCoversBothHalvesAndAdmissionOrder() throws Exception {
    var rows = java.nio.file.Files.readString(java.nio.file.Path.of("docs/TABLE_DISCOVERY.md"))
        .split("#### Matrice del checkpoint")[1].split("L'ACK elimina")[0].lines()
        .filter(line -> line.startsWith("| ") && line.endsWith(" |"))
        .map(line -> Arrays.stream(line.substring(1, line.length()-1).split("\\|", -1)).map(String::strip).toList())
        .toList();
    assertThat(rows).hasSize(20).allSatisfy(row -> assertThat(row).hasSize(7).doesNotContain(""));
    for (int header : List.of(0, 10))
      assertThat(rows.subList(header, header+10)).extracting(row -> row.getFirst()).containsExactly(
          "Stato", "Assente", "READING", "PAUSED", "SENDING", "RETRY", "ACKED", "BLOCKED", "EXHAUSTED", "RECONCILE");
    assertThat(rows.get(0).get(1)).isEqualTo("Ammissione o ripetizione");
    assertThat(rows.get(10).get(4)).isEqualTo("Perdita di trasporto comprovata");
    assertThat(rows.get(1).get(1)).contains("pin", "atomici");
    assertThat(rows.get(6).get(1)).contains("prima", "senza checkpoint");
    assertThat(rows.get(12).get(4)).contains("zero pagine");
    assertThat(rows.get(13).get(4)).contains("503", "pin");
    assertThat(rows.get(16).get(6)).contains("senza budget");
  }

  private RowModelCsvStore store(JdbcTemplate db, TransactionTemplate tx) {
    when(db.queryForObject(contains("count(*)"), eq(Integer.class), any())).thenReturn(0);
    when(db.queryForList(contains("for share"), eq(Long.class), eq("tenant"), anyString())).thenReturn(List.of(2L));
    return new RowModelCsvStore(db, tx, new javax.crypto.spec.SecretKeySpec(new byte[32], "AES"), Clock.systemUTC());
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
  @org.junit.jupiter.params.provider.MethodSource("it.comune.trieste.ouf.semantic.application.RowModelFailureTest#outages")
  void transactionTimeoutPausesTheOwnedCheckpointWithoutLosingItsPrefix(String state, RuntimeException failure) {
    var db = mock(JdbcTemplate.class);
    var store = store(db, new TransactionTemplate(mock(PlatformTransactionManager.class)));
    var claim = new RowModelCsvStore.Claim("scope", "pin", UUID.randomUUID(), 2, Instant.MAX,
        new RowModelCsvStore.Cursor(1, 10, 123));
    when(db.update(anyString(), any(Object[].class))).thenReturn(1);
    assertThatThrownBy(() -> store.attempt(claim, () -> {
      throw failure;
    })).isInstanceOfSatisfying(it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable.class,
        wait -> assertThat(wait.retryAfter).isBetween(Duration.ofSeconds(15), Duration.ofSeconds(18)));
    verify(db).update(contains("state='PAUSED'"), any(), eq("scope"), eq("pin"), eq(claim.session()),
        eq(2), eq(java.sql.Timestamp.from(claim.deadline())), any());
    verify(db, never()).update(contains("delete"), any(Object[].class));
  }

  @Test void missingDatabasePermissionPausesTheReviewAndOnlyInvalidDataStopsIt() {
    var db = mock(JdbcTemplate.class);
    var store = store(db, new TransactionTemplate(mock(PlatformTransactionManager.class)));
    var claim = new RowModelCsvStore.Claim("scope", "intent", UUID.randomUUID(), 1, Instant.MAX,
        new RowModelCsvStore.Cursor(0, 0, 0));
    when(db.update(anyString(), any(Object[].class))).thenReturn(1);
    var denied = new org.springframework.dao.PermissionDeniedDataAccessException("internal",
        new java.sql.SQLException("internal", "42501"));
    assertThatThrownBy(() -> store.attempt(claim, () -> { throw denied; }))
        .isInstanceOf(it.comune.trieste.ouf.semantic.ports.RowModelGateway.Unavailable.class);
    verify(db).update(contains("state='PAUSED'"), any(Object[].class));
    var invalid = new org.springframework.dao.DataIntegrityViolationException("internal");
    assertThatThrownBy(() -> store.attempt(claim, () -> { throw invalid; })).isSameAs(invalid);
    verify(db).update(contains("set state=?"), eq("BLOCKED"), eq("scope"));
  }

  @Test void sealedDeliveryAndReceiptStayOnTheirOriginalVersionAfterAdmission() {
    long seed = Long.getLong("csv.seed", 10804L);
    System.out.println("CSV checkpoint seed=" + seed);
    var orders = new ArrayList<>(List.of(0, 1, 2));
    Collections.shuffle(orders, new Random(seed));
    for (int position : orders) reconcileAcrossReplicas(position);
  }

  private void reconcileAcrossReplicas(int position) {
    var db = mock(JdbcTemplate.class);
    var tx = new TransactionTemplate(mock(PlatformTransactionManager.class));
    var store = store(db, tx);
    var sibling = store(db, tx);
    var old = new RowModelCsvStore.Review("practice", 3, 1, "prior", "old", "pin", "identity");
    var head = new RowModelCsvStore.Review("practice", 5, 2, "current", "new", "pin", "identity");
    var current = new java.util.concurrent.atomic.AtomicReference<>(old);
    var claim = new RowModelCsvStore.Claim("old", "intent", UUID.randomUUID(), 2, Instant.MAX,
        new RowModelCsvStore.Cursor(0,0,0));
    var next = new RowModelCsvStore.Claim("new", "other", UUID.randomUUID(), 1, Instant.MAX,
        new RowModelCsvStore.Cursor(0,0,0));
    when(db.update(anyString(), any(Object[].class))).thenReturn(1);
    when(db.query(contains("order by expected_version"), any(RowMapper.class), eq("practice")))
        .thenAnswer(call -> List.of(current.get()));
    when(db.queryForObject(contains("state='SENDING'"), eq(Boolean.class), eq("old"), eq("practice"),
        eq(3L), eq(1L), eq("prior"), eq("pin"), eq("identity"))).thenReturn(true);
    assertThatThrownBy(() -> store.beforeSend(claim, head)).isInstanceOf(RowModelRemote.Stale.class);
    var events = new ArrayList<Runnable>();
    events.add(() -> store.beforeSend(claim, old));
    events.add(() -> store.acknowledge(claim, old, "{}"));
    events.add(position, () -> {
      assertThat(sibling.admit("tenant", head, next.pin(), RowModelJson.JSON.missingNode()).phase())
          .isEqualTo(RowModelCsvStore.Phase.READING);
      current.set(head);
      assertThatThrownBy(() -> sibling.beforeSend(next, head)).isInstanceOf(RowModelRemote.Stale.class);
    });
    events.forEach(Runnable::run);
    verify(db).update(contains("update ouf_sem.row_model_csv_review"), eq("ACKED"), isNull(), isNull(),
        isNull(), eq("{}"), eq("old"), eq("SENDING"));
  }

  @Test void staleBeforeLocalAdmissionAllowsOnlyTheProvenGap() {
    var db = mock(JdbcTemplate.class);
    var store = store(db, new TransactionTemplate(mock(PlatformTransactionManager.class)));
    var head = new RowModelCsvStore.Review("practice", 3, 1, "prior", "old", "pin", "identity");
    when(db.query(contains("order by expected_version"), any(RowMapper.class), eq("practice"))).thenReturn(List.of(head));
    when(db.update(anyString(), any(Object[].class))).thenReturn(1);
    var claim = new RowModelCsvStore.Claim("new", "intent", UUID.randomUUID(), 1, Instant.MAX,
        new RowModelCsvStore.Cursor(0,0,0));
    var next = new RowModelCsvStore.Review("practice", 7, 3, "current", "new", "live", "identity");
    var absent = RowModelJson.JSON.missingNode();
    assertThatThrownBy(() -> store.admit("tenant", next, claim.pin(), absent)).isInstanceOf(RowModelRemote.Stale.class);
    when(db.queryForObject(contains("pin_version"), eq(Long.class), eq("old"))).thenReturn(1L);
    assertThat(store.admit("tenant", next, claim.pin(), absent).phase()).isEqualTo(RowModelCsvStore.Phase.READING);
    var forged = RowModelJson.JSON.createObjectNode().put("previousRevision", 1).put("previousBasisHash", "prior");
    assertThatThrownBy(() -> store.admit("tenant", next, claim.pin(), forged)).isInstanceOf(RowModelRemote.Stale.class);
    for (var invalid : List.of(
        new RowModelCsvStore.Review("practice", 6, 3, "current", "new", "live", "identity"),
        new RowModelCsvStore.Review("practice", 8, 4, "current", "new", "live", "identity"),
        new RowModelCsvStore.Review("practice", 7, 3, "current", "new", "live", "other"),
        new RowModelCsvStore.Review("practice", 7, 1, "current", "new", "live", "identity"),
        new RowModelCsvStore.Review("practice", 2, 3, "current", "new", "live", "identity")))
      assertThatThrownBy(() -> store.admit("tenant", invalid, claim.pin(), absent)).isInstanceOf(RowModelRemote.Stale.class);
    // Two skipped revisions and one new catalog: the other one went out of date for its permissions.
    var longer = new RowModelCsvStore.Review("practice", 9, 4, "current", "new", "live", "identity");
    assertThat(store.admit("tenant", longer, claim.pin(), absent).phase()).isEqualTo(RowModelCsvStore.Phase.READING);
    // Another catalog must be newer than the one of the last admitted revision.
    when(db.queryForObject(contains("pin_version"), eq(Long.class), eq("old"))).thenReturn(Long.MAX_VALUE);
    assertThatThrownBy(() -> store.admit("tenant", next, claim.pin(), absent)).isInstanceOf(RowModelRemote.Stale.class);
  }

  @Test void onlyEnabledV2StartsTheAutonomousWorker(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp)
      throws Exception {
    var file = java.nio.file.Files.write(temp.resolve("fixture"), new byte[32]);
    var remote = mock(RowModelRemote.class);
    var runner = remoteContext(temp, file, remote)
        .withBean(org.springframework.boot.availability.ApplicationAvailability.class,
            () -> mock(org.springframework.boot.availability.ApplicationAvailability.class))
        .withBean(it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProperties.class,
            () -> mock(it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProperties.class));
    runner.withPropertyValues("ouf.semantic.row-model.v2-enabled=false").run(ctx -> {
      assertThat(ctx).hasNotFailed().doesNotHaveBean("rowModelDelivery");
      verifyNoInteractions(remote);
    });
    runner.withPropertyValues("ouf.semantic.row-model.v2-enabled=true").run(ctx -> {
      assertThat(ctx).hasNotFailed().hasBean("rowModelDelivery");
      verify(remote, timeout(5000)).deliverPending(any());
    });
  }

  static org.springframework.boot.test.context.runner.WebApplicationContextRunner remoteContext(
      java.nio.file.Path temp, java.nio.file.Path file, RowModelRemote remote) throws java.io.IOException {
    var credential = java.nio.file.Files.writeString(temp.resolve("client-secret"),"fixture");
    if (credential.getFileSystem().supportedFileAttributeViews().contains("posix"))
      java.nio.file.Files.setPosixFilePermissions(credential,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    var database = mock(StartupDatabase.class);
    when(database.started()).thenReturn(true);
    String prefix = "ouf.semantic.row-model.remote.";
    String endpoint = "https://gateway.invalid/api/internal/v2/onboarding/row-model/";
    return new org.springframework.boot.test.context.runner.WebApplicationContextRunner()
        .withPropertyValues("ouf.semantic.row-model.enabled=true", "ouf.semantic.row-model.remote-enabled=true",
            "ouf.iam.enabled=true", "ouf.semantic.row-model.csv-key-file=" + file, prefix + "tenant=test",
            prefix + "onboarding-client=owner", prefix + "client-id=semantic", prefix + "release-file=" + temp.resolve("release"),
            prefix + "catalog-file=" + temp.resolve("catalog"), prefix + "client-secret-file=" + credential,
            prefix + "attest-uri=" + endpoint + "attest", prefix + "invalidate-uri=" + endpoint + "catalog-changed",
            prefix + "token-endpoint=https://issuer.invalid/token")
        .withBean(com.fasterxml.jackson.databind.ObjectMapper.class, com.fasterxml.jackson.databind.ObjectMapper::new)
        .withBean(StartupDatabase.class, () -> database)
        .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
        .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
        .withBean(it.comune.trieste.ouf.authorization.LocalAuthorization.class,
            () -> mock(it.comune.trieste.ouf.authorization.LocalAuthorization.class))
        .withBean(io.micrometer.core.instrument.MeterRegistry.class,
            io.micrometer.core.instrument.simple.SimpleMeterRegistry::new)
        .withBean("observedRemote", RowModelRemote.class, () -> remote, definition -> definition.setPrimary(true))
        .withUserConfiguration(RowModelRemoteConfiguration.class);
  }

  @Test void disabledCodelistsNeverClaimAnUnfilteredDelivery() throws Exception {
    var db = mock(JdbcTemplate.class);
    var tx = new TransactionTemplate(mock(PlatformTransactionManager.class));
    var csv = store(db, tx);
    var review = new RowModelCsvStore.Review("practice", 3, 1, "basis", "scope", "pin", "identity");
    var claim = new RowModelCsvStore.Claim("scope", "intent", UUID.randomUUID(), 1, Instant.now().plusSeconds(600),
        new RowModelCsvStore.Cursor(0, 0, 0));
    when(db.update(anyString(), any(Object[].class))).thenReturn(1);
    when(db.query(contains("order by expected_version"), any(RowMapper.class), eq("practice"))).thenReturn(List.of(review));
    csv.sending(claim, review, """
        {"model":{"plan":{"leaves":[{"codelist":{"rule":"test"}}]}}}
        """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    var sealed = org.mockito.ArgumentCaptor.forClass(byte[].class);
    verify(db).update(contains("sealed_actor="), eq("SENDING"), sealed.capture(), any(), any(), any(), eq("scope"), eq("READING"));
    when(db.queryForList(contains("select sealed"), eq(byte[].class), eq("scope"))).thenReturn(List.<byte[]>of(sealed.getValue()));
    var row = mock(java.sql.ResultSet.class);
    when(row.getString("scope_hash")).thenReturn(claim.scope());
    when(row.getString("snapshot_hash")).thenReturn(claim.pin());
    when(row.getString("state")).thenReturn("READING");
    when(row.getObject("session_id", UUID.class)).thenReturn(claim.session());
    when(row.getTimestamp("deadline")).thenReturn(java.sql.Timestamp.from(claim.deadline()));
    when(row.getTimestamp("next_at")).thenReturn(java.sql.Timestamp.from(Instant.EPOCH));
    when(db.query(contains("skip locked"), any(RowMapper.class), any(Object[].class)))
        .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0))).thenReturn(List.of());
    var remote = new RowModelRemote(null, null, new RowModelNegotiation(true, List.of()), null, store(db, tx), mock(RowModelPins.class));
    remote.deliverPending(actor -> { throw new AssertionError("disabled callback claimed"); });
    verify(db, never()).update(contains("attempt=?,"), any(Object[].class));
    verify(db, never()).update(contains("state='BLOCKED'"), any(Object[].class));
    verify(db).update(contains("requires_codelist=true"), eq("scope"));
  }

  @Test void autonomousDeliveryChecksTheStoreWithoutAnOwnerRequest() {
    var csv = mock(RowModelCsvStore.class);
    var remote = new RowModelRemote(mock(RowModelCatalog.class), mock(it.comune.trieste.ouf.semantic.ports.RowModelGateway.class),
        new RowModelNegotiation(true, List.of()), null, csv, mock(RowModelPins.class));
    remote.deliverPending(actor -> id -> fail("no pending delivery"));
    verify(csv).due(false);
  }

  @Test void reconciledPublicationHasOnlyB4FieldsAndHistoricalPublicationKeepsMetadata() throws Exception {
    var db = mock(JdbcClient.class);
    var query = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
    var result = mock(JdbcClient.ResultQuerySpec.class);
    when(db.sql(anyString())).thenReturn(query);
    when(query.query()).thenReturn(result);
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    var publication = new LinkedHashMap<String,Object>();
    for (var field : List.of("artifactId","semanticId","semanticVersion","revisionId","publicationSetId",
        "assessRef","bindingHash")) publication.put(field, UUID.randomUUID().toString());
    publication.put("origin", "PUBLISHED");
    publication.put("status", "ACTIVE");
    publication.put("requestId", null);
    publication.put("candidateId", null);
    publication.put("targetOrdinal", 0);
    publication.put("expectedRowVersion", 1);
    var stored = new LinkedHashMap<>(publication);
    stored.put("receiptSemantics", "DURABLE_COMMAND_RESULT_NOT_CURRENT_STATE");
    stored.put("runtimeAuthorityIssued", false);
    stored.put("notReleaseAcceptance", true);
    var encoded = json.writeValueAsString(stored);
    when(result.listOfRows()).thenReturn(
        List.of(Map.of("operation", "ADOPT", "result", encoded, "dynamic", true)),
        List.of(Map.of("operation", "ADOPT", "result", encoded, "dynamic", false)));
    var service = new ProposalCommandService(db, json, null, null, null, null, null, null, null, null, null, null);
    assertThat(service.receipt("tenant", "owner", "new")).containsEntry("result", publication);
    assertThat(service.receipt("tenant", "owner", "old")).containsEntry("result", stored);
  }

  @Test void authenticatedSuccessorMayOmitChangeButCannotSkipOrForgeThePreviousHead() {
    var db = mock(JdbcTemplate.class);
    var tx = new TransactionTemplate(mock(PlatformTransactionManager.class));
    var store = store(db, tx);
    var head = new RowModelCsvStore.Review("practice", 3, 2, "prior", "old", "pin", "identity");
    when(db.query(contains("order by expected_version"), any(RowMapper.class), eq("practice"))).thenReturn(List.of(head));
    when(db.update(anyString(), any(Object[].class))).thenReturn(1);
    var claim = new RowModelCsvStore.Claim("new", "intent", UUID.randomUUID(), 1, Instant.MAX,
        new RowModelCsvStore.Cursor(0,0,0));
    var next = new RowModelCsvStore.Review("practice", 6, 3, "new", "new", "new-pin", "identity");
    var absent = RowModelJson.JSON.missingNode();
    assertThat(store.admit("tenant", next, claim.pin(), absent).phase()).isEqualTo(RowModelCsvStore.Phase.READING);
    var forged = RowModelJson.JSON.createObjectNode().put("previousRevision", 2).put("previousBasisHash", "wrong");
    assertThatThrownBy(() -> store.admit("tenant", next, claim.pin(), forged)).isInstanceOf(RowModelRemote.Stale.class);
    var skipped = new RowModelCsvStore.Review("practice", 6, 4, "new", "new", "new-pin", "identity");
    assertThatThrownBy(() -> store.admit("tenant", skipped, claim.pin(), absent)).isInstanceOf(RowModelRemote.Stale.class);
  }
}

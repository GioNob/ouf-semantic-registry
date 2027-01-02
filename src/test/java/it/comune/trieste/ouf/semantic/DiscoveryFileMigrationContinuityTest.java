package it.comune.trieste.ouf.semantic;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import java.sql.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** Disposable CI database only: exercise upgrades through the latest migration using populated schemas. */
class DiscoveryFileMigrationContinuityTest {
  @Test void cleanCatalogAndUpgradeFromV48PreserveValuesAndHistory() throws Exception {
    String user = Objects.requireNonNull(System.getenv("OUF_SEM_DB_USER"));
    String password = Objects.requireNonNull(System.getenv("OUF_SEM_DB_PASSWORD"));
    var inventory = MigrationInventory.scripts();
    for (int from : List.of(0,48,57)) try (var database = new IsolatedSemanticDatabase()) {
      var url = database.create();
      var config = Flyway.configure().dataSource(url,user,password).schemas("ouf_sem")
          .defaultSchema("ouf_sem").locations("classpath:db/migration");
      try (var db = DriverManager.getConnection(url,user,password); var sql = db.createStatement()) {
        List<String> previous = List.of();
        if (from>0) {
          assertThat(config.target(Integer.toString(from)).load().migrate().migrationsExecuted).isEqualTo(from);
          previous = history(db);
        }
        if (from==48) {
          sql.executeUpdate("insert into ouf_sem.codelist_value_index values ('t','g','s','h','{}',true)");
          sql.executeUpdate("insert into ouf_sem.codelist_value_page values ('t','g','h',0,'[1]')");
        }
        if (from==57) {
          sql.executeUpdate("insert into ouf_sem.discovery_frame(generation,configuration_digest) values (7,repeat('b',64))");
          sql.executeUpdate("""
              insert into ouf_sem.ontopia_publication_attempt(operation_id,attempts,state,next_at,deadline,failing_since)
              values(repeat('a',64),11,'PAUSED',now()+interval '1 hour',now()+interval '2 hours',now()),
                    (repeat('b',64),128,'EXHAUSTED',now()+interval '1 hour',now(),now()-interval '24 hours')
              """);
        }
        var latest = config.target(inventory.lastKey().toString()).load();
        assertThat(latest.migrate().migrationsExecuted).isEqualTo(inventory.size()-from);
        latest.validate();
        assertThat(latest.migrate().migrationsExecuted).isZero();
        var installed = history(db);
        assertThat(installed).hasSize(inventory.size());
        assertThat(installed.subList(0,from)).isEqualTo(previous);
        assertThat(value(db,"select count(*) from ouf_sem.codelist_v2_run")).isEqualTo("0");
        assertThat(value(db,"select count(*) from ouf_sem.codelist_session where joint_evidence")).isEqualTo("0");
        if (from==48) assertThat(value(db,"select content::text from ouf_sem.codelist_value_page")).isEqualTo("[1]");
        if (from==57) {
          assertThat(value(db,"""
              select concat_ws('/',frame_generation,state,attempts) from ouf_sem.ontopia_publication_attempt
              where operation_id=repeat('a',64) and next_at=failing_since+interval '1 hour'
                and deadline=failing_since+interval '2 hours'
              """)).isEqualTo("7/PAUSED/11");
          assertThat(value(db,"""
              select concat_ws('/',frame_generation,state,attempts) from ouf_sem.ontopia_publication_attempt
              where operation_id=repeat('b',64) and next_at=failing_since+interval '25 hours'
              """)).isEqualTo("7/PAUSED/128");
          sql.executeUpdate("""
              insert into ouf_sem.ontopia_publication_attempt(operation_id,frame_generation,next_at,deadline,failing_since)
              values(repeat('a',64),8,now(),now()+interval '1 day',now())
              """);
          assertThat(value(db,"select count(*) from ouf_sem.ontopia_publication_attempt")).isEqualTo("3");
        }
      }
    }
  }

  // SHA-256 of the ordered SQL bodies captured before consolidation (LF, no blank/comment lines).
  // Keep the reference outside Flyway's inventory. Only these verified bodies may be run separately.
  private static List<String> referenceSql() throws Exception {
    var hashes = List.of(
        "649877ccd1ce15be5f7df531c31d9128927f946cb4fcee35786775c052f697b2",
        "4e33f45b35e5b70f4904995d62a0ca2a468e9c64abbe9bc0cc9367b7e7fd091a",
        "9b43b8af4e762ddc78018a81e79c5a1f58034eda7e6321faadee903f119f3b95");
    var name = MigrationInventory.scripts().higherEntry(35).getValue();
    assertThat(name).endsWith("__csv_admission_and_catalog_load.sql");
    var resource = new org.springframework.core.io.ClassPathResource("db/migration/" + name);
    var sql = resource.getContentAsString(UTF_8).replace("\r\n", "\n");
    // Data reconciliation is new in V36 and must never run on the reference path.
    var blocks = sql.split("\n\n-- Reconcile ACKED", -1);
    assertThat(blocks).hasSize(2);
    assertThat(blocks[1]).contains("delete from ouf_sem.row_model_csv_checkpoint");
    var parts = blocks[0].split("\n\n(?=-- )", hashes.size());
    assertThat(parts).hasSize(hashes.size());
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    for (int i = 0; i < parts.length; i++) {
      var body = parts[i].lines().filter(line -> !line.isBlank() && !line.startsWith("--"))
          .collect(java.util.stream.Collectors.joining("\n"));
      assertThat(HexFormat.of().formatHex(digest.digest(body.getBytes(UTF_8)))).isEqualTo(hashes.get(i));
    }
    return List.of(parts);
  }

  @Test void migrationInventoryIncludesTheCsvAdmissionGuard() throws Exception {
    var source = java.nio.file.Path.of("src/main/resources/db/migration");
    try (var files = java.nio.file.Files.list(source)) {
      assertThat(MigrationInventory.scripts().values()).containsExactlyInAnyOrderElementsOf(
          files.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".sql")).toList());
    }
    referenceSql();
  }

  @Test void consolidatedUpgradeMatchesTheReferencePostgresCatalog() throws Exception {
    var reference = upgradedCatalog(35, referenceSql());
    for (int from : List.of(33, 34, 35))
      assertThat(upgradedCatalog(from, List.of())).as("upgrade from V%d", from).isEqualTo(reference);
  }

  private static List<String> upgradedCatalog(int from, List<String> reference) throws Exception {
    String url = Objects.requireNonNull(System.getenv("OUF_SEM_DB_URL"), "isolated PostgreSQL fixture required");
    String user = Objects.requireNonNull(System.getenv("OUF_SEM_DB_USER"));
    String password = Objects.requireNonNull(System.getenv("OUF_SEM_DB_PASSWORD"));
    String database = "csv_upgrade_" + UUID.randomUUID().toString().replace("-", "");
    String dbUrl = url.substring(0, url.lastIndexOf('/') + 1) + database;
    try (var control = DriverManager.getConnection(url, user, password); var admin = control.createStatement()) {
      admin.execute("create database " + database);
      try {
        var config = Flyway.configure().dataSource(dbUrl, user, password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration");
        config.target(Integer.toString(from)).load().migrate();
        try (var db = DriverManager.getConnection(dbUrl, user, password); var sql = db.createStatement()) {
          sql.executeUpdate("""
              insert into ouf_sem.row_model_csv_checkpoint(scope_hash,snapshot_hash,state,attempt,next_at,deadline)
              values ('prefix','pin','PAUSED',7,now(),now()+interval '1 hour')
              """);
          boolean checkReplay = from == 35 && reference.isEmpty();
          if (checkReplay) seedV35Replays(db);
          var prior = history(db);
          if (reference.isEmpty()) {
            var inventory = MigrationInventory.scripts();
            int target = inventory.higherKey(35);
            var upgrade = config.target(Integer.toString(target)).load();
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(inventory.subMap(from, false, target, true).size());
            upgrade.validate();
            assertThat(history(db)).startsWith(prior.toArray(String[]::new));
          } else {
            // Each original body commits independently, without installing obsolete Flyway versions.
            for (var body : reference) sql.execute(body);
            // The new V36 column is independent of the three frozen bodies and ACK reconciliation.
            sql.execute("""
                alter table ouf_sem.row_model_csv_checkpoint add column database_failure boolean
                  not null default false check (not database_failure or state = 'BLOCKED')
                """);
          }
          assertThat(value(db, "select database_failure::text from ouf_sem.row_model_csv_checkpoint where scope_hash='prefix'"))
              .isEqualTo("false");
          if (checkReplay) verifyReplays(db);
          assertThat(value(db, "select phase||'/'||attempt from ouf_sem.row_model_csv_status where scope_hash='prefix'"))
              .isEqualTo("PAUSED/7");
          return rowModelCatalog(db);
        }
      } finally {
        admin.execute("drop database " + database + " with (force)");
      }
    }
  }

  private static final String FREE_SLOTS = """
      select 32-count(*) from ouf_sem.row_model_csv_checkpoint where state in ('READING','PAUSED')
      """;

  private static void seedV35Replays(Connection db) throws SQLException {
    try (var sql = db.createStatement()) {
      sql.executeUpdate("""
          insert into ouf_sem.row_model_csv_review
            (practice_hash,expected_version,revision,basis_hash,identity_hash,scope_hash,pin_hash,state,receipt)
          select 'practice-'||i,3,1,'basis','identity','ack-'||i,'old-pin','ACKED',
                 jsonb_build_object('receiptRef','ref-'||i,'version',4,'state','PASS')
          from generate_series(1,30) i
          """);
      sql.executeUpdate("""
          insert into ouf_sem.row_model_csv_review
            (practice_hash,expected_version,revision,basis_hash,identity_hash,scope_hash,pin_hash,state,sealed)
          values ('practice-1',5,2,'other','identity','sending','old-pin','SENDING',decode(repeat('ab',29),'hex'))
          """);
      sql.executeUpdate("""
          insert into ouf_sem.row_model_csv_checkpoint(scope_hash,snapshot_hash,state,attempt,next_at,deadline,page_count)
          select scope_hash,'intent',case when scope_hash='ack-30' then 'PAUSED' else 'READING' end,
                 2,now()+interval '1 hour',now()+interval '2 hours',1 from ouf_sem.row_model_csv_review
          """);
      sql.executeUpdate("""
          insert into ouf_sem.row_model_csv_page(scope_hash,page_index,sealed)
          select scope_hash,0,decode(repeat('cd',29),'hex') from ouf_sem.row_model_csv_checkpoint where page_count=1
          """);
    }
    assertThat(value(db, FREE_SLOTS)).isEqualTo("0");
  }

  private static void verifyReplays(Connection db) throws SQLException {
    assertThat(value(db, FREE_SLOTS)).isEqualTo("30");
    assertThat(value(db, """
        select count(*) from ouf_sem.row_model_csv_review r join ouf_sem.row_model_csv_status s using(scope_hash)
        where s.phase='ACKED' and s.checkpoint is null and r.receipt=jsonb_build_object(
          'receiptRef',replace(r.scope_hash,'ack-','ref-'),'version',4,'state','PASS')
        """)).isEqualTo("30");
    assertThat(value(db, "select count(*) from ouf_sem.row_model_csv_page")).isEqualTo("1");
    assertThat(value(db, """
        select count(*) from ouf_sem.row_model_csv_status join ouf_sem.row_model_csv_page using(scope_hash)
        where scope_hash='sending' and phase='SENDING' and attempt=2 and sealed=decode(repeat('cd',29),'hex')
        """)).isEqualTo("1");
  }

  // Compare definitions, not database-specific OIDs, timestamps or Flyway's intentionally different history.
  private static List<String> rowModelCatalog(Connection db) throws SQLException {
    var definitions = new ArrayList<String>();
    try (var sql = db.createStatement(); var rows = sql.executeQuery("""
        with rel as (
          select oid,relname,relkind from pg_class where relnamespace='ouf_sem'::regnamespace
            and starts_with(relname,'row_model_') and relkind in ('r','v')
        )
        select jsonb_build_array('column',relname,relkind,attnum,attname,format_type(atttypid,atttypmod),
               attnotnull,attidentity,attgenerated,pg_get_expr(adbin,adrelid))::text
          from rel r join pg_attribute a on a.attrelid=r.oid
          left join pg_attrdef d on d.adrelid=r.oid and d.adnum=a.attnum
          where a.attnum>0 and not a.attisdropped
        union all select jsonb_build_array('constraint',relname,conname,convalidated,pg_get_constraintdef(c.oid))::text
          from rel r join pg_constraint c on c.conrelid=r.oid
        union all select pg_get_indexdef(indexrelid) from rel r join pg_index i on i.indrelid=r.oid
        union all select pg_get_viewdef(oid) from rel where relkind='v'
        union all select pg_get_triggerdef(t.oid)||'/'||t.tgenabled::text
          from rel r join pg_trigger t on t.tgrelid=r.oid where not t.tgisinternal
        union all select pg_get_functiondef(oid) from pg_proc
          where pronamespace='ouf_sem'::regnamespace and proname='require_csv_pin_version'
        order by 1
        """)) {
      while (rows.next()) definitions.add(rows.getString(1));
    }
    assertThat(definitions).isNotEmpty();
    return definitions;
  }

  @Test void predecessorReturnDefaultsIdentifyThePr85V32Image() throws Exception {
    var workflow=java.nio.file.Files.readAllLines(java.nio.file.Path.of(".github/workflows/module-ci.yml"));
    assertThat(workflow).contains(
        "      PREDECESSOR_COMMIT: ${{ inputs.predecessor || '6fe26f97a59b585d77bab32e5798b0bd2365dd6b' }}",
        "      PREDECESSOR_RUN: ${{ inputs.predecessor_run || '49035049021' }}",
        "      PREDECESSOR_IMAGE_ID: ${{ inputs.predecessor_image_id || 'sha256:d77278efa0844a640aa017b897a827edfe3817e7dc53f23e3c5611b62c556820' }}");
    assertThat(workflow).anyMatch(line -> line.startsWith(
        "      PREDECESSOR_DEPLOYED_IMAGE_ID: ${{ (inputs.predecessor_run || '49035049021') == '49035049021' && 'sha256:dd208755780e4038da2fb234288ee0bce0508901a153220b428bb5b818a9ae89'"));
    // The image comes from the preserved release asset, pinned by digest.
    assertThat(workflow).anyMatch(line -> line.startsWith(
        "          PREDECESSOR_ZIP_SHA256: ${{ env.PREDECESSOR_RUN == '49035049021' && 'd0fd4b2cf118efe8607f9e68ddccac41ec8afb50ea7994f1b7eb5b324f74e194'"));
  }
  @Test void fileReceiptsHistoryAndDiscoveryBudgetsSurviveAdditiveUpgradeAndReconnect() throws Exception {
    String url=Objects.requireNonNull(System.getenv("OUF_SEM_DB_URL"),"isolated PostgreSQL fixture required");
    String user=Objects.requireNonNull(System.getenv("OUF_SEM_DB_USER"));
    String password=Objects.requireNonNull(System.getenv("OUF_SEM_DB_PASSWORD"));
    String database="m2_discovery_upgrade_"+UUID.randomUUID().toString().replace("-","");
    String dbUrl=url.substring(0,url.lastIndexOf('/')+1)+database;
    try(var control=DriverManager.getConnection(url,user,password)) {
      try(var statement=control.createStatement()){statement.execute("CREATE DATABASE "+database);}
      try {
        var before=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").target("10").load();
        before.migrate();
        List<String> oldHistory;
        UUID legacy=UUID.randomUUID(),durable=UUID.randomUUID();
        try(var connection=DriverManager.getConnection(dbUrl,user,password)) {
          oldHistory=history(connection);
          assertThat(oldHistory).hasSize(10);
          try(var s=connection.createStatement()) {
            s.execute("insert into ouf_sem.proposal_command_receipt(tenant_id,principal_id,idempotency_key,operation,request_hash,result_json) values('fixture-tenant','fixture-user','same-file-intent','CREATE',repeat('a',64),'{\"revision\":1,\"proposalId\":\"retained\"}')");
          }
          try(var s=connection.prepareStatement("insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject,attempt_count) values(?,'CLASS','retained discovery','PENDING','legacy-caller',5)")) {
            s.setObject(1,legacy);s.executeUpdate();
          }
          try(var s=connection.createStatement()) {
            s.executeUpdate("""
                insert into ouf_sem.discovery_candidate(candidate_id,request_id,provider_id,canonical_uri,source_location,
                  artifact_type,provider_trust,score,normalized_payload,content_hash,media_type,content_bytes,expires_at)
                select gen_random_uuid(),request_id,'TEST','urn:v4','urn:source','CLASS','HIGH',1,'{}',
                  encode(public.digest('v4','sha256'),'hex'),'text/turtle',convert_to('v4','UTF8'),now()+interval '1 hour'
                from ouf_sem.discovery_request
                """);
            s.execute("select ouf_sem.adopt_candidate(candidate_id,'urn:v4','urn:','v4','owner','authority','legacy-caller') from ouf_sem.discovery_candidate");
          }
        }
        var after=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").target("13").load();
        assertThat(after.migrate().migrationsExecuted).isEqualTo(3);
        after.validate();
        try(var connection=DriverManager.getConnection(dbUrl,user,password)) {
          assertThat(history(connection).subList(0,10)).isEqualTo(oldHistory);
          assertThat(history(connection)).hasSize(13);
          assertThat(value(connection,"""
              select semantic_version || ':' || row_version || ':' || convert_from(s.content_bytes,'UTF8')
              from ouf_sem.artifact_revision r join ouf_sem.revision_rdf_snapshot s using(revision_id)
              where r.definition_json->'adoptionProvenance'->>'snapshotId'=s.snapshot_id::text
              """)).isEqualTo("1.0.0:1:v4");
          assertThat(value(connection,"select result_json->>'proposalId' from ouf_sem.proposal_command_receipt where idempotency_key='same-file-intent'" )).isEqualTo("retained");
          try(var s=connection.prepareStatement("select intent,state,attempt_count,worker_generation,recovery_state from ouf_sem.discovery_request where request_id=?")) {
            s.setObject(1,legacy);
            try(var row=s.executeQuery()) {
              assertThat(row.next()).isTrue();assertThat(row.getString(1)).isEqualTo("retained discovery");
              assertThat(row.getString(2)).isEqualTo("PENDING");assertThat(row.getInt(3)).isEqualTo(5);
              assertThat(row.getLong(4)).isZero();assertThat(row.getString(5)).isEqualTo("ACTIVE");
            }
          }
          // No worker or provider ran during migration. Preserve an exhausted incident explicitly.
          assertThat(value(connection,"select count(*)::text from ouf_sem.discovery_attempt")).isEqualTo("0");
          try(var s=connection.prepareStatement("insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject,idempotency_key_hash,request_fingerprint,attempt_count,recovery_state,budget_deadline) values(?,'CLASS','durable intent','PENDING','composed-caller',repeat('b',64),repeat('c',64),128,'PAUSED_EXHAUSTED',clock_timestamp()-interval '1 second')")) {
            s.setObject(1,durable);s.executeUpdate();
          }
          try(var s=connection.createStatement()) {
            s.execute("insert into ouf_sem.discovery_dependency(scope_subject,provider_id,state,attempts,cumulative_attempts) values('composed-caller','TEST','PAUSED_EXHAUSTED',128,128)");
            s.execute("update ouf_sem.discovery_request set next_attempt_at=now()+interval '1 hour' where created_by_subject='legacy-caller'");
          }
          seedV13Block(connection,"D078","PROVIDER_UNKNOWN");
          seedV13Block(connection,"TLS","PROVIDER_TLS_UNPROVEN");
        }
        // Seed a real V13 publication and historical claims for the V16 reconciliation.
        String legacySet;
        try(var connection=DriverManager.getConnection(dbUrl,user,password);var statement=connection.createStatement()) {
          statement.execute("select ouf_sem.validate_revision(revision_id,'fixture') from ouf_sem.artifact_revision");
          statement.execute("""
              update ouf_sem.artifact_revision r set lifecycle_status='UNDER_REVIEW',content_hash=v.validated_content_hash
              from ouf_sem.validation_run v where v.revision_id=r.revision_id and v.status='PASS'
              """);
          statement.execute("""
              insert into ouf_sem.approval_challenge(challenge_id,revision_id,target_content_hash,status,expires_at,created_by_subject)
              select gen_random_uuid(),revision_id,content_hash,'APPROVED',now()+interval '15 minutes','fixture'
              from ouf_sem.artifact_revision
              """);
          statement.execute("""
              insert into ouf_sem.approval_decision(decision_id,challenge_id,decision,target_content_hash,decided_by_subject)
              select gen_random_uuid(),challenge_id,'APPROVED',target_content_hash,'fixture' from ouf_sem.approval_challenge
              """);
          legacySet=legacyPublish(connection,"v13-bound");
          statement.execute("insert into ouf_sem.publish_claim(idempotency_key,request_hash) values('v13-incomplete',repeat('c',64))");
          // A later manifest contains the same revision but has contradictory publication evidence.
          statement.execute("""
              insert into ouf_sem.semantic_publication_set
              select gen_random_uuid(),nextval('ouf_sem.publication_no_seq'),repeat('f',64),now(),'fixture','BUILDING'
              """);
          statement.execute("""
              insert into ouf_sem.semantic_publication_member
              select s.publication_set_id,a.semantic_id,r.revision_id from ouf_sem.semantic_publication_set s
              cross join ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id)
              where s.status='BUILDING'
              """);
          statement.execute("update ouf_sem.semantic_publication_set set status='PUBLISHED' where status='BUILDING'");
          statement.execute("""
              insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,detail_json)
              select gen_random_uuid(),'SEMANTIC_PUBLISHED','fixture','REVISION',m.revision_id::text,
                jsonb_build_object('publicationSetId',m.publication_set_id)
              from ouf_sem.semantic_publication_member m join ouf_sem.semantic_publication_set s using(publication_set_id)
              cross join generate_series(1,2) where s.checksum=repeat('f',64)
              """);
          statement.execute("""
              insert into ouf_sem.publish_claim(idempotency_key,request_hash,publication_set_id)
              select 'v13-ambiguous',r.content_hash,s.publication_set_id from ouf_sem.artifact_revision r
              cross join ouf_sem.semantic_publication_set s where s.checksum=repeat('f',64)
              """);
        }
        var v14=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem").defaultSchema("ouf_sem")
            .locations("classpath:db/migration").target("14").load();
        assertThat(v14.migrate().migrationsExecuted).isOne();
        try(var connection=DriverManager.getConnection(dbUrl,user,password);var s=connection.createStatement()){
          // V14 could leave this dependency exhausted even though the failed job still had time.
          s.executeUpdate("update ouf_sem.discovery_dependency set state='PAUSED_EXHAUSTED',budget_deadline=now()-interval '1 hour' where provider_id='D078'");
        }
        var v15=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").target("15").load();
        assertThat(v15.migrate().migrationsExecuted).isOne();
        try(var connection=DriverManager.getConnection(dbUrl,user,password)) {
          assertThat(history(connection)).hasSize(15);
          assertThat(value(connection,"select count(*) from ouf_sem.discovery_incident where state='OPEN' and opened_worker_version is null")).isEqualTo("2");
          assertThat(value(connection,"select count(*) from ouf_sem.claim_discovery_version_probe('new',array['TLS'])")).isEqualTo("0");
          try(var s=connection.createStatement()) {
            s.executeUpdate("""
                with review as (
                  insert into ouf_sem.artifact_revision(revision_id,artifact_id,revision_no,lifecycle_status,content_hash,created_by_subject)
                  select gen_random_uuid(),artifact_id,2,'UNDER_REVIEW',repeat('d',64),'fixture' from ouf_sem.semantic_artifact
                  returning revision_id,content_hash
                )
                insert into ouf_sem.approval_challenge(challenge_id,revision_id,target_content_hash,status,created_at,expires_at,created_by_subject)
                select gen_random_uuid(),revision_id,content_hash,'OPEN',now()-interval '1 hour',now()-interval '1 minute','fixture' from review
                """);
          }
        }
        var v16=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").target("16").load();
        assertThat(v16.migrate().migrationsExecuted).isOne();
        var v17=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").target("17").load();
        assertThat(v17.migrate().migrationsExecuted).isOne();
        var v18=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").target("18").load();
        assertThat(v18.migrate().migrationsExecuted).isOne();
        String published="select to_jsonb(r)::text from ouf_sem.artifact_revision r where lifecycle_status='ACTIVE'";
        String beforeDescriptionUpgrade;
        try(var connection=DriverManager.getConnection(dbUrl,user,password)){
          beforeDescriptionUpgrade=value(connection,published);
        }
        var v26=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").target("26").load();
        assertThat(v26.migrate().migrationsExecuted).isEqualTo(8); // V19 through V26
        List<String> mainHistory;
        try(var connection=DriverManager.getConnection(dbUrl,user,password)){
          mainHistory=history(connection);
          assertThat(mainHistory).hasSize(26);
        }
        var v27=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").target("27").load();
        assertThat(v27.migrate().migrationsExecuted).isOne();
        List<String> t2History;
        String legacyHold;
        String crashHold;
        try(var connection=DriverManager.getConnection(dbUrl,user,password)){
          t2History=history(connection);
          assertThat(t2History).hasSize(27);
          assertThat(t2History.subList(0,26)).isEqualTo(mainHistory);
          seedV13Block(connection,"D400","PROVIDER_HTTP_400");
          seedV13Block(connection,"D429","PROVIDER_HTTP_400");
          seedV13Block(connection,"D429CRASH","PROVIDER_HTTP_400");
          legacyHold=seedV27RetryAfter(connection,"D429",true);
          crashHold=seedV27RetryAfter(connection,"D429CRASH",false);
        }
        // Reopen on V35 to verify which pre-existing review serials V36 can prove.
        var delivery=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").target("35").load();
        var inventory = MigrationInventory.scripts();
        assertThat(delivery.migrate().migrationsExecuted).isEqualTo(inventory.subMap(t2History.size(), false, 35, true).size());
        try(var connection=DriverManager.getConnection(dbUrl,user,password); var sql=connection.createStatement()) {
          sql.executeUpdate("""
              insert into ouf_sem.row_model_pin_locator
              (tenant_id,source_id,profile_hash,profile_id,profile_version,practice_ref,pin_version,pin_hash)
              values ('tenant','source','profile',gen_random_uuid(),1,gen_random_uuid(),4,'current')
              """);
          sql.executeUpdate("""
              insert into ouf_sem.row_model_csv_review
              (practice_hash,expected_version,revision,basis_hash,identity_hash,scope_hash,pin_hash,state)
              values ('practice',3,1,'basis1','identity','first','former','READING'),
                     ('practice',5,2,'basis2','identity','second','current','READING')
              """);
        }
        var reopened=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").load();
        assertThat(reopened.migrate().migrationsExecuted).isEqualTo(inventory.tailMap(35, false).size());
        assertThat(reopened.migrate().migrationsExecuted).isZero();
        reopened.validate();
        try(var connection=DriverManager.getConnection(dbUrl,user,password)) {
          var upgradedHistory=history(connection);
          assertThat(upgradedHistory).hasSize(inventory.size());
          inventory.forEach((version, name) ->
              assertThat(upgradedHistory.get(version - 1)).startsWith(version + ":" + name + ":"));
          assertThat(value(connection,"select count(*) from ouf_sem.row_model_catalog_load")).isEqualTo("0");
          assertThat(value(connection,"select count(*) from ouf_sem.row_model_csv_review where scope_hash='first' and pin_version is null")).isEqualTo("1");
          try (var sql = connection.createStatement()) {
            assertThatThrownBy(() -> sql.executeUpdate("""
                insert into ouf_sem.row_model_csv_review
                  (practice_hash,expected_version,revision,basis_hash,identity_hash,scope_hash,pin_hash,state)
                values ('practice',7,3,'basis3','identity','third','former','READING')
                """)).isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("23502"));
          }
          assertThat(value(connection,"select pin_version from ouf_sem.row_model_csv_review where scope_hash='second'")).isEqualTo("4");
          assertThat(value(connection,"select count(*) from ouf_sem.row_model_pin_locator")).isEqualTo("1");
          assertThat(upgradedHistory.subList(0,27)).isEqualTo(t2History);
          assertThat(value(connection,"select count(*) from ouf_sem.row_model_csv_checkpoint")).isEqualTo("0");
          assertThat(value(connection,"select count(*) from ouf_sem.row_model_csv_page")).isEqualTo("0");
          assertThat(value(connection,"select count(*) from ouf_sem.row_model_codelist_proof")).isEqualTo("0");
          assertThat(value(connection,"select count(*) from ouf_sem.row_model_catalog_outbox")).isEqualTo("0");
          assertThat(value(connection,"select count(*) from ouf_sem.discovery_assessment")).isEqualTo("0");
          assertThat(value(connection,"select count(*) from ouf_sem.discovery_job_traffic")).isEqualTo("0");
          assertThat(value(connection,published)).isEqualTo(beforeDescriptionUpgrade);
          assertThat(value(connection,"select count(*) from ouf_sem.discovery_request where fetch_denied_count<>0")).isEqualTo("0");
          // Exercise the running 1.0.2 publication signature on the upgraded schema.
          try(var statement=connection.createStatement()){
            statement.executeUpdate("insert into ouf_sem.discovery_traffic_count(request_id,metric,route,origin,amount) values ('"+legacy+"','searchSent','','',1)");
            statement.executeUpdate("update ouf_sem.discovery_request set state='RUNNING', worker_generation=1, lease_until=now()+interval '1 minute', budget_deadline=now()+interval '1 hour' where request_id='"+legacy+"'");
          }
          assertThat(value(connection,"select ouf_sem.publish_discovery_candidates('"+legacy+"',0,'[]',0,0,3)::text")).isEqualTo("false");
          assertThat(value(connection,"select ouf_sem.publish_discovery_candidates('"+legacy+"',1,'[]',1,2)::text")).isEqualTo("true");
          assertThat(value(connection,"select rdf_invalid_count||':'||rdf_bound_count||':'||fetch_denied_count from ouf_sem.discovery_request where request_id='"+legacy+"'")).isEqualTo("1:2:0");
          assertThat(value(connection,"select amount from ouf_sem.discovery_job_traffic where request_id='"+legacy+"' and metric='searchSent'")).isEqualTo("1");
          verifyGovernedUpgrade(connection,legacyHold,crashHold);
          assertThat(value(connection,"select state from ouf_sem.discovery_incident where provider_id='D078'")).isEqualTo("OPEN");
          assertThat(value(connection,"select count(*) from ouf_sem.claim_discovery_version_probe('new',array['D078'])")).isEqualTo("0");
          assertThat(history(connection).subList(0,10)).isEqualTo(oldHistory);
          assertThat(value(connection,"select attempt_count::text||':'||recovery_state from ouf_sem.discovery_request where idempotency_key_hash=repeat('b',64)")).isEqualTo("128:PAUSED_EXHAUSTED");
          assertThat(value(connection,"select cumulative_attempts::text||':'||state from ouf_sem.discovery_dependency where scope_subject='composed-caller'")).isEqualTo("128:PAUSED_EXHAUSTED");
          assertThat(value(connection,"select count(*) from ouf_sem.immutable_semantic_snapshot where ontology_rdf is not null")).isEqualTo("0");
          assertThat(legacyPublish(connection,"v13-bound")).isEqualTo(legacySet);
          assertThatThrownBy(()->legacyPublish(connection,"v13-incomplete"))
              .isInstanceOf(SQLException.class).hasMessageContaining("PUBLICATION_RECONCILIATION_REQUIRED");
          assertThatThrownBy(()->legacyPublish(connection,"v13-ambiguous"))
              .isInstanceOf(SQLException.class).hasMessageContaining("PUBLICATION_RECONCILIATION_REQUIRED");
          assertThat(value(connection,"select count(*) from ouf_sem.publish_claim where decision_id is null")).isEqualTo("2");
          assertThat(value(connection,"select ouf_sem.expire_review(revision_id,row_version,'fixture')::text from ouf_sem.artifact_revision where revision_no=2"))
              .isEqualTo("true");
          assertThat(value(connection,"""
              select c.status||':'||r.lifecycle_status||':'||r.row_version from ouf_sem.approval_challenge c
              join ouf_sem.artifact_revision r using(revision_id) where r.revision_no=2
              """)).isEqualTo("EXPIRED:DRAFT:1");
          try(var s=connection.createStatement()) {
            assertThatThrownBy(()->s.executeUpdate("update ouf_sem.proposal_command_receipt set result_json='{}' where idempotency_key='same-file-intent'"))
                .isInstanceOf(SQLException.class).hasMessageContaining("PROPOSAL_RECEIPT_IMMUTABLE");
          }
        }
      } finally {
        try(var statement=control.createStatement()){statement.execute("DROP DATABASE "+database+" WITH (FORCE)");}
      }
    }
  }
  private static String seedV27RetryAfter(Connection c,String provider,boolean workerFinishes) throws SQLException {
    String request=value(c,"select request_id from ouf_sem.claim_discovery_version_probe('probe',array['"+provider+"'])");
    String generation=value(c,"select worker_generation from ouf_sem.discovery_request where request_id='"+request+"'");
    assertThat(value(c,"select ouf_sem.bind_discovery_owner('"+request+"','"+provider+"','"+provider+"')::text")).isEqualTo("true");
    String token=value(c,"select ouf_sem.reserve_owner_dependency('"+request+"',"+generation+",'"+provider+"','probe')->>'generation'");
    if(workerFinishes){
      assertThat(value(c,"select ouf_sem.finish_owner_dependency('"+request+"',"+generation+
          ",'"+provider+"',"+token+",'TRANSIENT','PROVIDER_HTTP_429',7200)::text")).isEqualTo("true");
      assertThat(value(c,"select ouf_sem.finish_discovery_job('"+request+"',"+generation+
          ",'BLOCKED','PROVIDER_HTTP_429','[]',null)::text")).isEqualTo("true");
    }else{
      // Reproduce the committed V27 slot-close cooldown without a worker outcome.
      try(var statement=c.createStatement()){
        assertThat(statement.executeUpdate("""
            with cooldown as (
              update ouf_sem.discovery_dependency set next_attempt_at=clock_timestamp()+interval '2 hours'
              where active_request='%s' and request_generation=%s and provider_id='%s' and generation=%s
              returning next_attempt_at
            )
            update ouf_sem.discovery_request r set next_attempt_at=cooldown.next_attempt_at
            from cooldown where r.request_id='%s'
            """.formatted(request,generation,provider,token,request))).isOne();
      }
    }
    assertThat(value(c,"select state from ouf_sem.discovery_dependency where provider_id='"+provider+"'")).isEqualTo("BLOCKED");
    return value(c,"select next_attempt_at::text from ouf_sem.discovery_dependency where provider_id='"+provider+"'");
  }

  private static void verifyGovernedUpgrade(Connection c,String legacyHold,String crashHold) throws SQLException {
    assertThat(value(c,"""
        select d.state||':'||i.state||':'||i.code from ouf_sem.discovery_dependency d
        join ouf_sem.discovery_incident i using(incident_id)
        where d.provider_id='D400' and d.next_attempt_at is null and d.budget_deadline is null
          and d.retry_not_before is null and i.blocked_budget_deadline is not null
        """)).isEqualTo("BLOCKED:OPEN:PROVIDER_HTTP_400");
    assertThat(value(c,"select retry_not_before::text from ouf_sem.discovery_dependency where provider_id='D429'"))
        .isEqualTo(legacyHold);
    assertThat(value(c,"""
        select d.retry_not_before::text from ouf_sem.discovery_dependency d
        join ouf_sem.discovery_attempt a using(scope_subject,provider_id,generation)
        join ouf_sem.discovery_incident i on i.incident_id=d.incident_id
        where d.provider_id='D429CRASH' and d.state='BLOCKED' and d.next_attempt_at is null
          and a.version_probe and a.outcome='LEASE_EXPIRED' and i.state='OPEN' and i.code='PROVIDER_HTTP_400'
        """)).isEqualTo(crashHold);
    String resume="""
        select ouf_sem.resume_discovery_dependency(d.incident_id,d.generation,'operator','tenant','fixture',
          'decision','Adapter repaired',3600,128)::text from ouf_sem.discovery_dependency d where provider_id=
        """.stripTrailing();
    assertThat(value(c,resume+"'D429'")).isNull();
    assertThat(value(c,resume+"'D429CRASH'")).isNull();
    try(var statement=c.createStatement()){
      statement.executeUpdate("update ouf_sem.discovery_dependency set retry_not_before=now()-interval '1 second' where provider_id='D429CRASH'");
    }
    assertThat(value(c,resume+"'D429CRASH'")).isNotBlank();
    assertThat(value(c,resume+"'D400'")).isNotBlank();

    UUID job=UUID.randomUUID();
    try(var statement=c.createStatement()){
      statement.executeUpdate("""
          insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject,created_at)
          values('%s','CLASS','fresh provider search','PENDING','D400',timestamp '1600-01-01')
          """.formatted(job));
    }
    assertThat(value(c,"select request_id from ouf_sem.claim_discovery_owner_job(array['D400'])")).isEqualTo(job.toString());
    assertThat(value(c,"select ouf_sem.bind_discovery_owner('"+job+"','D400','D400')::text")).isEqualTo("true");
    String token=value(c,"select ouf_sem.reserve_owner_dependency('"+job+"',1,'D400','t2')->>'generation'");
    assertThat(value(c,"select (ouf_sem.discovery_owner_deadline('"+job+"',1,'D400',"+token+") is not null)::text")).isEqualTo("true");
    assertThat(value(c,"select ouf_sem.finish_owner_dependency('"+job+"',1,'D400',"+token+",'SUCCESS',null,0)::text")).isEqualTo("true");
    assertThat(value(c,"select ouf_sem.publish_discovery_candidates('"+job+"',1,'[]',0,0,0)::text")).isEqualTo("true");
    assertThat(value(c,"select state from ouf_sem.discovery_incident where provider_id='D400'")).isEqualTo("RESOLVED");
  }
  private static void seedV13Block(Connection c,String provider,String code) throws SQLException {
    UUID job=UUID.randomUUID();
    try(var s=c.prepareStatement("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject,
          attempt_count,worker_generation,lease_until,budget_deadline)
        values(?,'CLASS','poi','RUNNING',?,1,1,now()+interval '120 seconds',now()+interval '24 hours')
        """)){
      s.setObject(1,job);s.setString(2,provider);s.executeUpdate();
    }
    try(var s=c.createStatement()){
      s.execute("select ouf_sem.reserve_discovery_dependency('"+job+"',1,'"+provider+"')");
      s.execute("select ouf_sem.finish_discovery_dependency('"+job+"',1,'"+provider+"',1,'BLOCKED','"+code+"',0)");
      s.execute("select ouf_sem.finish_discovery_job('"+job+"',1,'BLOCKED','"+code+"','[]',null)");
      s.executeUpdate("update ouf_sem.discovery_dependency set next_attempt_at=now() where provider_id='"+provider+"'");
    }
  }
  private static String legacyPublish(Connection c,String fixtureKey) throws SQLException {
    try(var statement=c.prepareStatement("""
        select ouf_sem.publish_revision(c.revision_id,d.decision_id,?,d.target_content_hash,'fixture','test')
        from ouf_sem.approval_challenge c join ouf_sem.approval_decision d using(challenge_id)
        """)) {
      statement.setString(1,fixtureKey);
      try(var row=statement.executeQuery()){assertThat(row.next()).isTrue();return row.getString(1);}
    }
  }
  private static List<String> history(Connection c) throws SQLException {
    var rows=new ArrayList<String>();
    try(var s=c.createStatement();var r=s.executeQuery("select version,script,checksum from ouf_sem.flyway_schema_history where type='SQL' and success order by installed_rank")) {
      while(r.next())rows.add(r.getString(1)+":"+r.getString(2)+":"+r.getInt(3));
    }
    return rows;
  }
  private static String value(Connection c,String sql) throws SQLException {
    try(var s=c.createStatement();var r=s.executeQuery(sql)){assertThat(r.next()).isTrue();return r.getString(1);}
  }
}

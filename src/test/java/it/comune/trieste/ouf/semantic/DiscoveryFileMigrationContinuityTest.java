package it.comune.trieste.ouf.semantic;

import static org.assertj.core.api.Assertions.*;
import java.sql.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/** Disposable CI database only: exercise upgrades through V33 using populated schemas. */
class DiscoveryFileMigrationContinuityTest {
  @Test void predecessorReturnDefaultsIdentifyThePr85V32Image() throws Exception {
    var workflow=java.nio.file.Files.readAllLines(java.nio.file.Path.of(".github/workflows/module-ci.yml"));
    assertThat(workflow).contains(
        "      PREDECESSOR_COMMIT: ${{ inputs.predecessor || '6fe26f97a59b585d77bab32e5798b0bd2365dd6b' }}",
        "      PREDECESSOR_RUN: ${{ inputs.predecessor_run || '49035049021' }}",
        "      PREDECESSOR_IMAGE_ID: ${{ inputs.predecessor_image_id || 'sha256:d77278efa0844a640aa017b897a827edfe3817e7dc53f23e3c5611b62c556820' }}");
    assertThat(workflow).anyMatch(line -> line.startsWith(
        "      PREDECESSOR_DEPLOYED_IMAGE_ID: ${{ (inputs.predecessor_run || '49035049021') == '49035049021' && 'sha256:dd208755780e4038da2fb234288ee0bce0508901a153220b428bb5b818a9ae89'"));
    assertThat(workflow).containsSequence(
        "          if [[ \"$PREDECESSOR_RUN\" == 49035049021 ]]; then",
        "            artifact=16642018991",
        "            sha=d0fd4b2cf118efe8607f9e68ddccac41ec8afb50ea7994f1b7eb5b324f74e194");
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
        // Location reopening applies V28 through V33 on the populated V27 schema.
        var reopened=Flyway.configure().dataSource(dbUrl,user,password).schemas("ouf_sem")
            .defaultSchema("ouf_sem").locations("classpath:db/migration").load();
        assertThat(reopened.migrate().migrationsExecuted).isEqualTo(6);
        assertThat(reopened.migrate().migrationsExecuted).isZero();
        reopened.validate();
        try(var connection=DriverManager.getConnection(dbUrl,user,password)) {
          var upgradedHistory=history(connection);
          assertThat(upgradedHistory).hasSize(33);
          assertThat(upgradedHistory.get(32)).startsWith("33:V33__discovery_frame.sql:");
          assertThat(upgradedHistory.subList(0,27)).isEqualTo(t2History);
          assertThat(upgradedHistory.get(27)).startsWith("28:V28__governed_discovery_recovery.sql:");
          assertThat(upgradedHistory.get(28)).startsWith("29:V29__table_discovery_assessment.sql:");
          assertThat(upgradedHistory.get(31)).startsWith("32:V32__row_model_csv_checkpoint.sql:");
          assertThat(value(connection,"select count(*) from ouf_sem.row_model_csv_checkpoint")).isEqualTo("0");
          assertThat(value(connection,"select count(*) from ouf_sem.row_model_csv_page")).isEqualTo("0");
          assertThat(upgradedHistory.get(30)).startsWith("31:V31__row_model_proofs_and_recovery.sql:");
          assertThat(value(connection,"select count(*) from ouf_sem.row_model_codelist_proof")).isEqualTo("0");
          assertThat(upgradedHistory.get(29)).startsWith("30:V30__row_model_catalog_outbox.sql:");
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

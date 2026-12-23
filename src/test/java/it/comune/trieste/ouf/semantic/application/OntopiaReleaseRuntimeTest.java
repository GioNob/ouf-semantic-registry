package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.OntopiaReleaseTest.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = {"ouf.semantic.row-model.live-catalog=true",
    "ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.schema-gov.enabled=false"})
@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
class OntopiaReleaseRuntimeTest extends IsolatedDiscoveryContext {
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  @Autowired DiscoveryService discovery;
  @TempDir Path temp;
  private static final String TENANT = "d180";
  private final Clock clock = Clock.systemUTC();

  private RowModelOutbox queue() { return new RowModelOutbox(db, tx, TENANT, "e".repeat(64), clock); }
  private RowModelCatalog worker(Path dir, int epoch, RowModelOutbox queue) throws Exception {
    var config = RowModelMirror.settings(dir);
    var mirror = new OntopiaMirrorProvider(config, true);
    var base = JSON.createObjectNode().put("version","v1").put("publicationSetId",new UUID(0,0).toString());
    base.put("turtle","").putArray("valueMaps");
    var catalog = Files.writeString(temp.resolve("catalog"), canonical(base));
    var pins = Files.writeString(temp.resolve("release"), JSON.createObjectNode().put("epoch",epoch)
        .put("catalogHash",hash(base)).put("mirrorManifestSha256",config.manifestSha256()).toString());
    return new RowModelCatalog(pins,catalog,config,queue,mirror,new RowModelCatalogAttempts(db,tx,TENANT,clock),
        new LiveCatalog(db,TENANT,new OntopiaPublication(db,discovery,config,"D-180")));
  }

  private UUID member(UUID set, String iri) {
    return db.queryForObject("select revision_id from ouf_sem.semantic_publication_member where publication_set_id=? and semantic_id=?",
        UUID.class,set,iri);
  }

  // First: it needs a database without publications.
  @Test @org.junit.jupiter.api.Order(1) void restartFencesRollbackDeltaHistoryAndOneNotification() throws Exception {
    var first = temp.resolve("first");
    RowModelMirror.load(first, TTL);
    var attempts = new RowModelCatalogAttempts(db,tx,TENANT,clock);
    var lost = attempts.begin("test");
    assertThatThrownBy(() -> worker(first,1,queue()).poll()).isInstanceOf(RowModelCatalog.Temporary.class);
    db.update("update ouf_sem.row_model_catalog_load set next_at=now() where token=?",lost.token());
    var broken = spy(queue());
    doAnswer(call -> {
      call.callRealMethod();
      throw new RowModelCatalog.Temporary();
    }).when(broken).observePublication(any());
    assertThatThrownBy(() -> worker(first,1,broken).poll()).isInstanceOf(RowModelCatalog.Temporary.class);
    assertThat(db.queryForObject("select count(*) from ouf_sem.semantic_publication_set",Integer.class)).isZero();
    assertThat(queue().pending()).isZero();
    assertThat(db.queryForObject("select attempts from ouf_sem.row_model_catalog_load where tenant_id=?",Integer.class,TENANT)).isEqualTo(2);
    db.update("update ouf_sem.row_model_catalog_load set next_at=now() where tenant_id=?",TENANT);
    var release = worker(first,1,queue()).poll();
    assertThatThrownBy(() -> attempts.publish(lost, () -> fail("expired worker"))).isInstanceOf(RowModelCatalog.Temporary.class);
    var set = release.view().catalog().publicationSetId();
    var before = member(set, A+"focale");
    assertThat(release.evaluator().table().property(B+"inversa").domains()).containsExactly(A+"Strumento");
    assertThat(worker(first,1,queue()).poll().view()).isEqualTo(release.view());
    assertThat(queue().pending()).isOne();
    var gateway = mock(RowModelGateway.class);
    queue().deliver(gateway, release.revision());
    verify(gateway).catalogChanged(any());

    var second = temp.resolve("second");
    RowModelMirror.load(second, TTL.replace("Focale", "Focale aggiornata")
        .replace("m:alternativa", "m:nuova") + "m:locale a owl:Class .");
    db.update("""
        insert into ouf_sem.semantic_artifact(artifact_id,semantic_id,artifact_type,namespace,local_name,
          owner_ref,authority_ref,origin_kind) values(gen_random_uuid(),?,'CLASS',?,'locale','owner','owner','LOCAL')
        """,B+"locale", B);
    var next = worker(second,2,queue()).poll();
    var updated = next.view().catalog().publicationSetId();
    assertThat(updated).isNotEqualTo(set);
    assertThat(member(updated,A+"focale")).isNotEqualTo(before);
    assertThat(member(updated,A+"Strumento")).isEqualTo(member(set,A+"Strumento"));
    assertThat(member(updated,B+"nuova")).isNotNull();
    assertThat(db.queryForObject("select lifecycle_status from ouf_sem.artifact_revision where revision_id=?",
        String.class,member(set,B+"alternativa"))).isEqualTo("RETIRED");
    assertThat(db.queryForObject("select content_bytes from ouf_sem.revision_rdf_snapshot where revision_id=?",
        byte[].class,before)).isNotEmpty();
    assertThat(db.queryForObject("select outcome from ouf_sem.ontopia_result where publication_set_id=? and semantic_id=?",
        String.class,updated,B+"locale")).isEqualTo("CONFLICT");
    assertThat(db.queryForObject("select count(*) from ouf_sem.approval_decision",Integer.class)).isZero();
    assertThat(db.queryForObject("select count(*) from ouf_sem.semantic_publication_set",Integer.class)).isEqualTo(2);
    assertThat(db.queryForObject("select count(*) from ouf_sem.row_model_live_catalog",Integer.class)).isEqualTo(2);
    assertThat(queue().pending()).isOne();
    queue().deliver(gateway, next.revision());
    assertThat(queue().pending()).isZero();
  }

  @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="mirror.db.dir", matches=".+")
  @org.junit.jupiter.api.Order(2)
  void measurePostgres() throws Exception {
    var before = size();
    long start = System.nanoTime();
    var w = worker(Path.of(System.getProperty("mirror.db.dir")),100,queue());
    long loaded = System.nanoTime();
    w.poll();
    System.out.printf("D180 Postgres load %.3fs publish %.3fs database delta %d bytes%n",
        (loaded-start)/1e9,(System.nanoTime()-loaded)/1e9,size()-before);
  }

  private long size() {
    return db.queryForObject("select pg_database_size(current_database())",Long.class);
  }
}

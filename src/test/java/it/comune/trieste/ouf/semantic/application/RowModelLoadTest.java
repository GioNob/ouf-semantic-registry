package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelMirror;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.crypto.KeyGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Opt-in component benchmark. Run only on an isolated, disposable test database. */
@EnabledIfSystemProperty(named = "row.load", matches = "true")
@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.providers.schema-gov.enabled=false"})
class RowModelLoadTest {
  private static final int SEED = 5031, JOBS = 3000, CLIENTS = 100;
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;
  @TempDir Path temp;
  private final String scope = UUID.randomUUID().toString();
  private final byte[][] pages = new byte[2][];
  private final Map<String, Queue<Long>> samples = new ConcurrentHashMap<>();
  private final Queue<String> trace = new ConcurrentLinkedQueue<>();
  private final Semaphore permits = new Semaphore(2, true);
  private final AtomicInteger peak = new AtomicInteger();
  private final AtomicInteger errors = new AtomicInteger();
  private final ThreadLocal<Integer> correlation = new ThreadLocal<>();
  private final AtomicInteger acked = new AtomicInteger();

  private void sample(String stage, long start) {
    long nanos = System.nanoTime() - start;
    samples.computeIfAbsent(stage, ignored -> new ConcurrentLinkedQueue<>()).add(nanos);
    trace.add(correlation.get() + "," + stage + "," + nanos);
  }

  private void network() {
    try {
      Thread.sleep(40 + new Random(SEED + correlation.get()).nextInt(21));
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(stopped);
    }
  }

  private final RowModelGateway counterpart = new RowModelGateway() {
    @Override public byte[] csvEvidence(byte[] body) {
      long start = System.nanoTime();
      int page = read(body).get("offset").asInt();
      network();
      sample("page" + page, start);
      return pages[page];
    }
    @Override public byte[] attest(byte[] body) {
      network();
      require(read(body).at("/model/result/status").asText().equals("PASS"), "LOAD_STATUS");
      var ack = JSON.createObjectNode().put("version", 4).put("state", "PASS").put("receiptRef", "load");
      ack.putObject("next").put("contract", "ouf.next-step.v1").put("action", "DONE")
          .put("reasonCode", "ROW_MODEL_RECORDED").put("outcome", "SUCCEEDED").put("userMessage", "Registrata");
      return canonical(ack).getBytes(UTF_8);
    }
    @Override public void catalogChanged(byte[] body) {
      network();
      acked.incrementAndGet();
    }
  };

  private ObjectNode wide() throws Exception {
    var vector = read(Files.readAllBytes(Path.of("contracts/ouf.row-model.v1/casi-riferimento/csv.json")));
    var basis = (ObjectNode) vector.get("model");
    basis.remove("result");
    basis.put("contract", V2);
    var source = (ObjectNode) basis.get("source");
    var projection = (ObjectNode) source.get("projection");
    var fields = (ArrayNode) projection.get("header");
    var leaves = (ArrayNode) basis.at("/plan/leaves");
    var columns = (ObjectNode) projection.get("columns");
    var stats = (ObjectNode) source.at("/observed/columns");
    for (int i = 2; i < 1000; i++) {
      String name = "f" + i;
      fields.add(name);
      columns.set(name, columns.get("titolo").deepCopy());
      stats.set(name, stats.get("titolo").deepCopy());
      leaves.add(((ObjectNode) leaves.get(1)).deepCopy().put("field", name));
    }
    var schema = JSON.createObjectNode();
    schema.set("schemaVersion", source.get("schemaVersion"));
    schema.set("projection", projection);
    source.put("schemaHash", hash(schema));
    ((ObjectNode) source.get("unitProfileRef")).put("schemaHash", hash(schema));
    String csv = String.join(";", strings(fields)) + "\nM01" + ";Luce".repeat(999) + "\nM02" + ";Ombra".repeat(999) + "\n";
    ((ObjectNode) source.get("observed")).put("fileHash", "sha256:" + SemanticReadService.definitionSha256(csv));
    for (int i = 0; i < 2; i++) {
      var page = JSON.createObjectNode().put("profileHash", hash(source)).put("offset", i);
      page.putArray("notRecords");
      if (i == 0) page.put("nextOffset", 1);
      else page.putNull("nextOffset");
      var data = page.putObject("columns");
      for (String field : strings(fields)) data.putArray(field).add(field.equals("sigla")
          ? (i == 0 ? "M01" : "M02") : (i == 0 ? "Luce" : "Ombra"));
      pages[i] = canonical(page).getBytes(UTF_8);
    }
    validate(basis);
    return basis;
  }

  private RowModelOutbox queue(String tenant) {
    return new RowModelOutbox(db, tx, tenant, "a".repeat(64), Clock.systemUTC());
  }

  @Test void paired() throws Exception {
    RowModelParity.inventory();
    var basis = wide();
    var path = Path.of("contracts/ouf.row-model.v1/catalogo.json").toAbsolutePath();
    var manifest = read(Files.readAllBytes(path));
    RowModelMirror.load(temp.resolve("mirror"), manifest.get("turtle").asText());
    var settings = RowModelMirror.settings(temp.resolve("mirror"));
    var release = Files.writeString(temp.resolve("release.json"), JSON.createObjectNode().put("epoch", 1)
        .put("mirrorManifestSha256", settings.manifestSha256()).put("catalogHash", hash(manifest)).toString());
    var catalog = new RowModelCatalog(release, path, settings, queue(scope));
    catalog.snapshot();
    var ref = basis.at("/source/unitProfileRef");
    var source = new RowModelNegotiation.Source(basis.at("/source/sourceId").asText(),
        UUID.fromString(ref.get("profileId").asText()), ref.get("profileVersion").asInt(), ref.get("unitRef").asText(),
        ref.get("schemaHash").asText(), hash(basis.get("source")), List.of(V2, "ouf.mapping-bundle.v1", "ouf.lot-outcome.v1"),
        List.of(), List.of(), List.of());
    var generator = KeyGenerator.getInstance("AES");
    generator.init(256);
    var key = generator.generateKey();
    for (boolean enabled : List.of(false, true)) {
      samples.clear();
      trace.clear();
      errors.set(0);
      peak.set(0);
      acked.set(0);
      var tag = scope + "/" + enabled + "/";
      db.update("""
          insert into ouf_sem.row_model_catalog_outbox
          (tenant_id,epoch,event_id,catalog_version,publication_set_id,catalog_hash,generation,
           destination_hash,state,deadline,next_at)
          select cast(? as text)||n,1,gen_random_uuid(),'load',gen_random_uuid(),catalog_hash,generation,
                 destination_hash,'READY',now()+interval '24 hours',now()
          from ouf_sem.row_model_catalog_outbox cross join generate_series(0,?) s(n) where tenant_id=?
          """, tag, JOBS-1, scope);
      long begin = System.nanoTime();
      for (int half = 0; half < 2; half++) {
        var remote = new RowModelRemote(catalog, counterpart, new RowModelNegotiation(enabled, List.of(source)),
            new RowModelProofs(db), new RowModelCsvStore(db, tx, key, Clock.systemUTC()));
        var jobs = new ArrayList<Callable<Void>>();
        for (int j = half * JOBS/2; j < (half+1) * JOBS/2; j++) {
          final int id = j;
          jobs.add(() -> {
            correlation.set(id);
            try {
              var outbox = queue(tag + id);
              long start = System.nanoTime();
              require(outbox.pending() == 1, "LOAD_PENDING");
              sample("state", start);
              var request = JSON.createObjectNode().put("practiceRef",
                  UUID.nameUUIDFromBytes((SEED + "/" + id).getBytes(UTF_8)).toString()).put("expectedVersion", 3);
              request.set("analysisId", basis.get("analysisId"));
              request.set("basis", basis);
              start = System.nanoTime();
              peak.accumulateAndGet(permits.getQueueLength(), Math::max);
              permits.acquire();
              try {
                sample("queue", start);
                start = System.nanoTime();
                try {
                  remote.assess(canonical(request).getBytes(UTF_8), basis.get("tenant").asText(),
                      idRef -> require(source.sourceId().equals(idRef), "LOAD_AUTHORITY"));
                  require(enabled, "LOAD_DISABLED");
                } catch (SecurityException denied) {
                  if (enabled) throw denied;
                }
                sample(enabled ? "decision" : "denial", start);
              } finally {
                permits.release();
              }
              // Each synthetic stream was seeded with its own random publication ID.
              var fixture = outbox.currentRevision();
              start = System.nanoTime();
              outbox.deliver(counterpart, fixture);
              require(outbox.pending() == 0, "LOAD_ACK");
              sample("localAck", start);
            } catch (RuntimeException failed) {
              errors.incrementAndGet();
              trace.add(id + ",error-" + failed.getClass().getSimpleName() + ",0");
            } finally {
              correlation.remove();
            }
            return null;
          });
        }
        try (var pool = Executors.newFixedThreadPool(CLIENTS)) {
          for (var result : pool.invokeAll(jobs)) result.get();
        }
      }
      var remaining = db.queryForObject("select count(*) from ouf_sem.row_model_catalog_outbox where tenant_id like ? and state!='ACKED'",
          Integer.class, tag + "%");
      System.out.printf("LOAD v2=%s jobs=%d peakWaiters=%d errors=%d remaining=%d elapsedMs=%d restartAt=%d%n",
          enabled, JOBS, peak.get(), errors.get(), remaining, (System.nanoTime()-begin)/1000000, JOBS/2);
      samples.forEach((stage, values) -> {
        var sorted = values.stream().sorted().toList();
        System.out.printf(Locale.ROOT, "LOAD v2=%s stage=%s n=%d p99Ms=%.3f%n", enabled, stage, sorted.size(),
            sorted.get((int) Math.ceil(0.99 * sorted.size()) - 1) / 1e6);
      });
      Files.write(Path.of("target", "row-load-" + enabled + ".csv"), trace, UTF_8);
      assertThat(errors.get()).isZero();
      assertThat(remaining).isZero();
      assertThat(acked.get()).isEqualTo(JOBS);
      for (String stage : List.of("page0", "page1", "decision"))
        assertThat(samples.getOrDefault(stage, new ArrayDeque<>())).hasSize(enabled ? JOBS : 0);
      db.update("delete from ouf_sem.row_model_catalog_outbox where tenant_id like ?", tag + "%");
    }
    db.update("delete from ouf_sem.row_model_catalog_outbox where tenant_id=?", scope);
  }
}

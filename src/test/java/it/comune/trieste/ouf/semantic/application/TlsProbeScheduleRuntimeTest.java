package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={"ouf.semantic.discovery-worker.enabled=false","ouf.semantic.providers.catalogs="})
class TlsProbeScheduleRuntimeTest extends it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext {
  @Autowired JdbcTemplate db;
  @Autowired TransactionTemplate tx;

  private TlsProbeSchedule schedule(String issuer, String gateway) {
    var file = Path.of("unused").toAbsolutePath();
    var origin = URI.create("https://"+gateway+".invalid/");
    var settings = new RowModelRemoteProperties("tenant","owner",file,file,origin.resolve("attest"),
        origin.resolve("invalidate"),URI.create("https://"+issuer+".invalid/token"),"client",file);
    return new TlsProbeSchedule(db,tx,settings);
  }

  @Test void restartAndConcurrentAdmissionRespectBothEndpoints() throws Exception {
    var first = schedule("iam","gateway");
    var second = schedule("iam","gateway");
    try (var pool = Executors.newFixedThreadPool(2)) {
      var start = new CyclicBarrier(2);
      var a = pool.submit(() -> { start.await(5,TimeUnit.SECONDS); return first.reserve(); });
      var b = pool.submit(() -> { start.await(5,TimeUnit.SECONDS); return second.reserve(); });
      assertThat(java.util.List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS)))
          .filteredOn(n -> n == 0).hasSize(1);
    }
    db.update("update ouf_sem.tls_probe_schedule set next_at=next_at-interval '4 seconds'");
    assertThat(first.defer(new RowModelGateway.Unavailable(Duration.ofSeconds(15),"HTTP_429","IAM"))).isEqualTo(15);
    assertThat(second.defer(new RowModelGateway.Unavailable(Duration.ofHours(6),"HTTP_429","IAM"))).isEqualTo(21600);
    assertThat(first.defer(new RowModelGateway.Unavailable(Duration.ofSeconds(1),"HTTP_429","IAM"))).isGreaterThan(21590);
    db.update("update ouf_sem.tls_probe_schedule set next_at=next_at-interval '1 minute'");
    assertThat(schedule("iam","gateway").reserve()).isBetween(21530L,21540L);
    assertThat(schedule("iam","other").reserve()).isGreaterThan(21530);
    assertThat(schedule("other","gateway").reserve()).isZero();
    db.update("update ouf_sem.tls_probe_schedule set next_at=next_at-interval '6 hours'");
    assertThat(schedule("iam","gateway").reserve()).isZero();
  }
}

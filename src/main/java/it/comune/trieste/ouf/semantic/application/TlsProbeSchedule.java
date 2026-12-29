package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.adapters.discovery.ProviderFailurePolicy;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** A TLS challenge contacts both destinations. Reserve them together, then release all locks before I/O. */
public final class TlsProbeSchedule {
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final String issuer, gateway;

  TlsProbeSchedule(JdbcTemplate db, TransactionTemplate tx, RowModelRemoteProperties settings) {
    this.db = db;
    this.tx = tx;
    issuer = SemanticReadService.definitionSha256(settings.tokenEndpoint().toASCIIString());
    gateway = SemanticReadService.definitionSha256(settings.attestUri().resolve("/").toASCIIString());
  }

  private long remaining() {
    return db.queryForObject("""
        select case when isfinite(max(next_at))
          then greatest(0,ceil(extract(epoch from max(next_at)-clock_timestamp())))::bigint
          else 9223372036854775807 end
        from ouf_sem.tls_probe_schedule where destination in (?,?)
        """, Long.class, issuer, gateway);
  }

  /** Zero means this caller took the window. Only configured endpoints can allocate rows. */
  public long reserve() {
    return tx.execute(status -> {
      db.update("""
          insert into ouf_sem.tls_probe_schedule(destination,next_at)
          values (?, 'epoch'), (?, 'epoch') on conflict do nothing
          """, issuer, gateway);
      db.queryForList("""
          select destination from ouf_sem.tls_probe_schedule where destination in (?,?)
          order by destination for update
          """, String.class, issuer, gateway);
      long wait = remaining();
      if (wait == 0) db.update("""
          update ouf_sem.tls_probe_schedule set next_at=clock_timestamp()+interval '15 seconds'
          where destination in (?,?)
          """, issuer, gateway);
      return wait;
    });
  }

  public long defer(RowModelGateway.Unavailable response) {
    if (response.retryAfter.isPositive()) {
      db.update("""
          update ouf_sem.tls_probe_schedule
          set next_at=greatest(next_at,ouf_sem.discovery_retry_at(clock_timestamp(),?))
          where destination=?
          """, ProviderFailurePolicy.retrySeconds(response.retryAfter), "IAM".equals(response.route) ? issuer : gateway);
    }
    return remaining();
  }
}

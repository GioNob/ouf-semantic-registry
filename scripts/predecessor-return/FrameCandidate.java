package it.comune.trieste.ouf.semantic.application;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** CI only. Leave two interrupted attempts for the real V33 poller, with its normal leases. */
public class FrameCandidate {
  private static final String PROVIDER = "first";

  public static void main(String[] args) throws InterruptedException {
    var ds = new DriverManagerDataSource(System.getenv("OUF_SEM_DB_URL"),
        System.getenv("OUF_SEM_DB_USER"), System.getenv("OUF_SEM_DB_PASSWORD"));
    var db = JdbcClient.create(ds);
    var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    var policy = DiscoveryRecoveryPolicy.defaults();
    var machine = new DiscoveryRecovery(db, policy, "ci-frame");

    // The application is stopped. Simulate a charged attempt parked between two reads.
    tx.executeWithoutResult(txStatus -> {
      seed(db, "ci-resuming");
      var lease = claim(machine, "ci-resuming", false);
      DiscoveryRecovery.started(db, policy, lease, true);
      machine.slotTimeout(lease);
    });
    // Let PostgreSQL's retry time pass outside the transaction, including maximum jitter.
    Thread.sleep((long) Math.ceil(policy.slotRetry().toMillis() * (1 + policy.jitter())));
    tx.executeWithoutResult(txStatus -> {
      claim(machine, "ci-resuming", true);
      seed(db, "ci-reserved");
      claim(machine, "ci-reserved", false);
    });
  }

  private static DiscoveryRecovery.Lease claim(DiscoveryRecovery machine, String actor, boolean resume) {
    var job = machine.next(new String[]{PROVIDER}, false);
    if (job == null || !actor.equals(job.actor())) throw new AssertionError("Unexpected frame job");
    var open = machine.verified(job);
    if (open == null || open.size() != (resume ? 1 : 0) || (resume && !open.getFirst().parked()))
      throw new AssertionError("Unexpected ownership before claim");
    var lease = machine.admit(machine.claim(job, resume), List.of(PROVIDER), open);
    if (lease == null) throw new AssertionError("Frame admission denied");
    return lease;
  }

  private static void seed(JdbcClient db, String actor) {
    // Same request in independent synthetic scopes. Copy only admission data, never results.
    int rows = db.sql("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,preferred_languages,
          state,created_by_subject,idempotency_key_hash,request_fingerprint,provider_policy)
        select gen_random_uuid(),requested_artifact_type,intent,preferred_languages,
          'PENDING',?,idempotency_key_hash,request_fingerprint,jsonb_build_object(
            'frameGeneration',provider_policy->'frameGeneration','frameDigest',provider_policy->'frameDigest',
            'admittedProviderIds',provider_policy->'admittedProviderIds',
            'discoveryContext',provider_policy->'discoveryContext',
            'v32ProviderId',provider_policy->'v32ProviderId',
            'requestFingerprint',provider_policy->'requestFingerprint')
        from ouf_sem.discovery_request where state='SUCCEEDED'
          and provider_policy->'requestFingerprint'->>'version'='2'
          and provider_policy->'admittedProviderIds'='["first"]'::jsonb
          and provider_policy->'discoveryContext'->>'verifiedTerms'='true'
        """).param(actor).update();
    if (rows != 1) throw new AssertionError("Expected one successful candidate discovery");
  }
}

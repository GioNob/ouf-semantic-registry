package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Synthetic outcomes use the same local identity and admission check as a real request. */
public final class DiscoveryFixtures {
  private DiscoveryFixtures() {}

  public static RowModelPins.Selection typed(RowModelCatalog.View view,
      it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology ontology, String pin,
      com.fasterxml.jackson.databind.JsonNode transport) {
    return new RowModelPins.Selection(view,ontology,pin,new CsvReaderProofs(transport,RowModelJson.hash(transport)));
  }

  /** The pins of a service that publishes ontologies by itself. */
  public static RowModelPins livePins() {
    var pins = org.mockito.Mockito.mock(RowModelPins.class);
    org.mockito.Mockito.when(pins.live()).thenReturn(true);
    return pins;
  }

  public static String digest(RowModelPins.Selection selection) { return selection.proofs().digest(); }

  public static void completed(JdbcClient db,DiscoveryService service,UUID id,String type,String intent,String actor){
    long generation=service.requireActiveFrame();
    assertThat(db.sql("""
        insert into ouf_sem.discovery_request(request_id,requested_artifact_type,intent,state,created_by_subject,provider_policy)
        values(?,?,?,'SUCCEEDED',?,jsonb_build_object('frameDigest',cast(? as text),'frameGeneration',cast(? as bigint)))
        """).param(id).param(type).param(intent).param(actor).param(service.configurationDigest()).param(generation).update()).isOne();
  }

  public static void reserveWithoutSending(JdbcClient db,TransactionTemplate tx,DiscoveryService service,UUID id,
                                           DiscoveryRecoveryPolicy policy,String provider){
    tx.executeWithoutResult(status->{
      service.requireActiveFrame();
      var recovery=new DiscoveryRecovery(db,policy,null);
      var job=recovery.next(new String[]{provider},false);
      assertThat(job.id()).isEqualTo(id);
      assertThat(recovery.admit(recovery.claim(job,false),java.util.List.of(provider),java.util.List.of())).isNotNull();
    });
  }

  /** Stage a charged job before a V28 reservation, without admitting a legacy worker in V33. */
  public static long claim(JdbcClient db,TransactionTemplate tx,DiscoveryService service,UUID id,DiscoveryRecoveryPolicy policy){
    return tx.execute(status->{
      service.requireActiveFrame();
      var recovery=new DiscoveryRecovery(db,policy,null);
      var job=recovery.next(new String[0],false);
      assertThat(job.id()).isEqualTo(id);
      var claimed=recovery.claim(job,false);
      db.sql("update ouf_sem.discovery_request set attempt_count=attempt_count+1 where request_id=?").param(id).update();
      return claimed.generation();
    });
  }
}

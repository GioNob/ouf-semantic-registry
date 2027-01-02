package it.comune.trieste.ouf.semantic;

import static org.assertj.core.api.Assertions.assertThat;

import it.comune.trieste.ouf.semantic.application.DiscoveryService;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Each manual worker configuration represents its own installation. */
public abstract class DiscoveryInstallation extends IsolatedDiscoveryContext {
  @Autowired private IsolatedSemanticDatabase database;
  @Autowired private DataSource source;
  @Autowired private DiscoveryService service;

  @BeforeEach protected void freshInstallation() throws SQLException {
    install("latest");
  }

  protected void install(String version) throws SQLException {
    database.verify(source);
    var migrations=Flyway.configure().dataSource(source).schemas("ouf_sem").cleanDisabled(false).target(version).load();
    migrations.clean();
    migrations.migrate();
  }

  protected void upgrade(){
    Flyway.configure().dataSource(source).schemas("ouf_sem").load().migrate();
  }

  /** Exercise predecessor SQL only after an authorized handoff. */
  protected void activateLegacy(){
    var db=JdbcClient.create(source);
    if(db.sql("select count(*) from ouf_sem.discovery_frame where configuration_digest='LEGACY'")
        .query(Long.class).single()==1)return;
    service.initializeFrame();
    assertThat(db.sql("select ouf_sem.begin_discovery_drain(0,30,'fixture')").query(Boolean.class).single()).isTrue();
    assertThat(service.executeOne()).isZero();
    assertThat(db.sql("select ouf_sem.activate_discovery_frame(0,'LEGACY','fixture')").query(Boolean.class).single()).isTrue();
  }
}

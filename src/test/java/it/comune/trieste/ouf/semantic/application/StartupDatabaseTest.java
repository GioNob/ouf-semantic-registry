package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.sql.Connection;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

class StartupDatabaseTest {
  @Test void frameToleratesOneMissButNeverMasksGenerationChange() {
    var db = mock(StartupDatabase.class);
    when(db.started()).thenReturn(true);
    var discovery = mock(DiscoveryService.class);
    var lost = new org.springframework.dao.DataAccessResourceFailureException("offline");
    when(discovery.frameReadinessFailure()).thenThrow(lost,lost).thenReturn(null,"generation changed");
    var frame = new DiscoveryFrameHealthIndicator(discovery,db);
    for (String expected : java.util.List.of("UP","DOWN","UP","DOWN"))
      assertThat(frame.health().getStatus().getCode()).isEqualTo(expected);
  }

  @Test void noWorkerBeforeMigrationFrameAndProjectionAndNoReinitialization() throws Exception {
    var source = mock(DataSource.class);
    var connection = mock(Connection.class);
    when(source.getConnection()).thenReturn(connection);
    when(connection.isValid(2)).thenReturn(false,true,true,true);
    var beans = new DefaultListableBeanFactory();
    var migration = mock(Flyway.class);
    var discovery = mock(DiscoveryService.class);
    var projection = mock(MirrorDomainProjection.class);
    beans.registerSingleton("flyway",migration);
    beans.registerSingleton("projection",projection);
    var db = new StartupDatabase(source,beans.getBeanProvider(Flyway.class),discovery,
        beans.getBeanProvider(MirrorDomainProjection.class));
    assertThat(db.probe()).isFalse();
    verifyNoInteractions(migration,discovery,projection);
    doThrow(new org.springframework.dao.DataAccessResourceFailureException("offline")).doNothing()
        .when(discovery).initializeFrame();
    assertThatThrownBy(db::probe).isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
    assertThat(db.started()).isFalse();
    verifyNoInteractions(projection);
    assertThat(db.probe()).isTrue();
    assertThat(db.started()).isTrue();
    assertThat(db.probe()).isTrue();
    verify(migration,times(2)).migrate();
    verify(discovery,times(2)).initializeFrame();
    verify(projection).rebuild();
    verify(connection,times(4)).close();
  }
}

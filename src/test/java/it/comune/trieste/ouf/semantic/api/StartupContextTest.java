package it.comune.trieste.ouf.semantic.api;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.sql.*;
import java.time.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties={"spring.datasource.username=fixture","spring.datasource.password=fixture",
    // The group that the installation uses when it changes release.
    "management.endpoint.health.group.cutover.include=livenessState,readinessState,db"})
@AutoConfigureMockMvc
class StartupContextTest {
  @TestConfiguration(proxyBeanMethods=false)
  static class Offline {
    @Bean @Primary Clock fixed() { return Clock.fixed(Instant.EPOCH, ZoneOffset.UTC); }
    @Bean TaskScheduler taskScheduler() { return mock(TaskScheduler.class); }
    @Bean DataSource dataSource() throws SQLException {
      var source = mock(DataSource.class);
      when(source.getConnection()).thenThrow(new SQLTransientConnectionException("offline"));
      return source;
    }
  }

  @Test void databaseOutageLeavesOnlyHealthAccessible(@Autowired MockMvc http) throws Exception {
    http.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    http.perform(get("/actuator/health/readiness")).andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.components.db.details.DATABASE").value("WAITING"));
    http.perform(get("/api/semantic/v1/catalog")).andExpect(status().isServiceUnavailable())
        .andExpect(header().string("Retry-After","5"));
  }
}

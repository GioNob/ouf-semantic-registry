package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.core.simple.JdbcClient;

class OrdinarySearchTest {
  @Test void ordinarySearchIncludesHistoricalDomainsWithLiveCatalog() {
    var db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    new ApplicationContextRunner().withPropertyValues("ouf.semantic.row-model.live-catalog=true")
        .withBean(JdbcClient.class, () -> db).withBean(ObjectMapper.class, () -> new ObjectMapper())
        .withUserConfiguration(SemanticReadService.class).run(context -> {
          context.getBean(SemanticReadService.class).search("term", "ACTIVE", 1, null, null, "urn:domain", null);
          var sql = ArgumentCaptor.forClass(String.class);
          verify(db).sql(sql.capture());
          assertThat(sql.getValue()).contains(SemanticReadService.SEARCH_JOINS,
              SemanticReadService.referenceFilter("DOMAIN", ":domain", true)).contains("mirror_domain_projection");
        });
  }

  @Test void batchSearchIncludesHistoricalDomainsWithOrWithoutPin() throws Exception {
    var db = mock(JdbcTemplate.class);
    var reads = new PublishedBatchSearch(db, new ObjectMapper(), true);
    var filter = new PublishedBatchSearch.Filter(PublishedBatchSearch.ArtifactType.PROPERTY, null, "urn:domain", null);
    var intents = List.of(new PublishedBatchSearch.Intent("i", "term", List.of("it"), filter));
    reads.search(intents, 1, id -> true);
    reads.search(intents, 1, id -> true, UUID.randomUUID());
    var queries = ArgumentCaptor.forClass(PreparedStatementCreator.class);
    verify(db, times(2)).query(queries.capture(), any(RowCallbackHandler.class));
    var connection = mock(Connection.class);
    when(connection.prepareStatement(anyString())).thenReturn(mock(PreparedStatement.class));
    for (var query : queries.getAllValues()) query.createPreparedStatement(connection);
    var sql = ArgumentCaptor.forClass(String.class);
    verify(connection, times(2)).prepareStatement(sql.capture());
    assertThat(sql.getAllValues().getFirst()).contains("mirror_domain_projection").doesNotContain("and m.publication_set_id=?");
    assertThat(sql.getAllValues().getLast()).contains("mirror_domain_projection", "and m.publication_set_id=?");
  }
}

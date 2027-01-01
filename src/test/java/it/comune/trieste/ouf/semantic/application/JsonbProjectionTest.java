package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.api.ArtifactApi;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;
import org.springframework.boot.autoconfigure.AutoConfigurationPackages;
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class JsonbProjectionTest {
  private static PGobject jsonb(String value) throws Exception {
    var pg = new PGobject();
    pg.setType("jsonb");
    pg.setValue(value);
    return pg;
  }

  @Test void newSearchProjectionIsDecodedBeforeTheSizeCheck() throws Exception {
    var db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    var json = new ObjectMapper();
    // Simulate adding r.definition_json AS raw_definition to the dynamic SELECT.
    var raw = jsonb("{\"items\":[1,2]}");
    var row = new LinkedHashMap<String,Object>();
    row.put("label", jsonb("{}"));
    row.put("description", jsonb("{}"));
    row.put("definition", raw);
    row.put("raw_definition", raw);
    var columns = List.copyOf(row.keySet());
    var meta = mock(java.sql.ResultSetMetaData.class);
    when(meta.getColumnCount()).thenReturn(columns.size());
    when(meta.getColumnLabel(anyInt())).thenAnswer(i -> columns.get(i.<Integer>getArgument(0)-1));
    var rows = mock(java.sql.ResultSet.class);
    when(rows.next()).thenReturn(true, false);
    when(rows.getMetaData()).thenReturn(meta);
    when(rows.getObject(anyInt())).thenAnswer(i -> row.get(columns.get(i.<Integer>getArgument(0)-1)));
    when(db.sql(anyString()).params(anyMap()).withFetchSize(anyInt())
        .query(any(org.springframework.jdbc.core.ResultSetExtractor.class)))
        .thenAnswer(i -> i.<org.springframework.jdbc.core.ResultSetExtractor<?>>getArgument(0).extractData(rows));
    var reads = new SemanticReadService(db, json, 1024);
    var results = reads.search("term", "ACTIVE", 1, "CLASS", null, null, null);
    assertThat(results.getFirst()).containsEntry("definition", Map.of("items", List.of(1, 2)));
    assertThat(json.readTree(json.writeValueAsBytes(results)).at("/0/raw_definition")).isEqualTo(json.readTree(raw.getValue()));
  }

  @Test void resolveCanonicalizesTheDecodedDefinition() throws Exception {
    var db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    var revision = UUID.randomUUID();
    var publication = UUID.randomUUID();
    var row = new LinkedHashMap<String,Object>();
    row.put("revision_id", revision);
    row.put("artifact_type", "DATATYPE");
    row.put("definition", jsonb("{\"z\":1,\"a\":[2]}"));
    row.put("extra", jsonb("[false]"));
    when(db.sql(anyString()).param("p", publication).param("r", revision).param("s", "term").query().listOfRows())
        .thenReturn(List.of(row));
    when(db.sql(anyString()).param("r", revision).query().listOfRows()).thenReturn(List.of());
    var reads = new SemanticReadService(db, new ObjectMapper(), 1024);
    assertThat(reads.resolve("term", revision, publication)).containsEntry("extra", List.of(false))
        .containsEntry("definition", Map.of("z", 1, "a", List.of(2)))
        .containsEntry("definitionSha256", SemanticReadService.definitionSha256("{\"a\":[2],\"z\":1}"));
  }

  @Test void springSerializesAnyDriverColumnEvenInsideAnUnmodifiedRow() throws Exception {
    try (var context = new AnnotationConfigApplicationContext()) {
      AutoConfigurationPackages.register(context, getClass().getPackageName());
      context.register(Jackson2AutoConfiguration.class);
      var scanner = new ClassPathBeanDefinitionScanner(context, false);
      scanner.addIncludeFilter(new AssignableTypeFilter(com.fasterxml.jackson.databind.Module.class));
      scanner.scan(getClass().getPackageName());
      context.refresh();
      var json = context.getBean(ObjectMapper.class);
      var db = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
      var id = UUID.randomUUID();
      var field = UUID.randomUUID().toString();
      var row = Map.<String,Object>of("status", "ACTIVE", field, jsonb("{\"items\":[1,2]}"),
          "nested", List.of(jsonb("true"), jsonb("null"), jsonb("\"text\""), jsonb("[3]"), jsonb(null)));
      when(db.sql(anyString()).param("id", id).query().singleRow()).thenReturn(row);
      var service = new ArtifactService(db, json, null, null);
      var mvc = MockMvcBuilders.standaloneSetup(new ArtifactApi(service, null, null))
          .setMessageConverters(new MappingJackson2HttpMessageConverter(json)).build();
      var response = mvc.perform(get("/api/semantic/v1/artifacts/{id}", id))
          .andExpect(status().isOk()).andReturn().getResponse();
      var body = json.readTree(response.getContentAsByteArray());
      assertThat(body.get(field)).isEqualTo(json.readTree("{\"items\":[1,2]}"));
      assertThat(body.get("nested")).isEqualTo(json.readTree("[true,null,\"text\",[3],null]"));
      assertThat(json.readTree(json.writeValueAsBytes(row))).isEqualTo(body);
      var other = jsonb("same");
      other.setType("other");
      assertThat(json.valueToTree(other).toString()).isEqualTo(new ObjectMapper().valueToTree(other).toString());
      assertThatThrownBy(() -> json.writeValueAsBytes(jsonb("invalid-data")))
          .hasMessageContaining("SEM_READ_JSON_INVALID").hasMessageNotContaining("invalid-data");
    }
  }
}

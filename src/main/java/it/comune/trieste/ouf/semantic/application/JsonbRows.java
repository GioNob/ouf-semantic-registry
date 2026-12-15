package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.postgresql.util.PGobject;

/** Decode JDBC values before HTTP projection, including the serialized page size check. */
final class JsonbRows {
  private JsonbRows() {}

  static List<Map<String,Object>> decode(ObjectMapper json, List<Map<String,Object>> rows) {
    rows.forEach(row -> decode(json, row));
    return rows;
  }

  static Map<String,Object> decode(ObjectMapper json, Map<String,Object> row) {
    row.replaceAll((key, value) -> {
      if (!(value instanceof PGobject pg) || !"jsonb".equals(pg.getType())) return value;
      if (pg.getValue() == null) return null;
      try {
        return json.readValue(pg.getValue(), Object.class);
      } catch (JsonProcessingException invalid) {
        throw new IllegalStateException("SEM_READ_JSON_INVALID");
      }
    });
    return row;
  }
}

package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.ObjectCodec;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.postgresql.util.PGobject;
import org.springframework.stereotype.Component;

/** Spring registers this module on the mapper shared by MVC and pre-serialized responses. */
@Component
final class JsonbRows extends SimpleModule {
  JsonbRows() {
    setSerializerModifier(new BeanSerializerModifier() {
      @Override @SuppressWarnings("unchecked")
      public JsonSerializer<?> modifySerializer(SerializationConfig config, BeanDescription bean,
                                                JsonSerializer<?> serializer) {
        if (!PGobject.class.isAssignableFrom(bean.getBeanClass())) return serializer;
        return new JsonSerializer<PGobject>() {
          @Override public void serialize(PGobject pg, JsonGenerator out, SerializerProvider provider) throws IOException {
            if ("jsonb".equals(pg.getType())) provider.defaultSerializeValue(value(out.getCodec(), pg), out);
            else ((JsonSerializer<Object>) serializer).serialize(pg, out, provider);
          }
        };
      }
    });
  }

  private static Object value(ObjectCodec json, PGobject pg) {
    if (pg.getValue() == null) return null;
    try (var parser = json.getFactory().createParser(pg.getValue())) {
      Object result = json.readValue(parser, Object.class);
      if (parser.nextToken() == null) return result;
    } catch (IOException invalid) {
      // Never include driver data in the exception.
    }
    throw new IllegalStateException("SEM_READ_JSON_INVALID");
  }

  // Services that inspect the Java values before serialization need the same conversion eagerly.
  static List<Map<String,Object>> decode(ObjectMapper json, List<Map<String,Object>> rows) {
    rows.forEach(row -> decode(json, row));
    return rows;
  }

  static Map<String,Object> decode(ObjectMapper json, Map<String,Object> row) {
    row.replaceAll((key, raw) -> raw instanceof PGobject pg && "jsonb".equals(pg.getType()) ? value(json, pg) : raw);
    return row;
  }
}

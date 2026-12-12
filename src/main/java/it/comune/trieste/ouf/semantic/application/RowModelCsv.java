package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.util.*;

/** One bounded, read-only snapshot. Never attest a prefix or mix offsets from different profiles. */
final class RowModelCsv {
  private static final int PAGE = 512;

  static Map<String, List<String>> readPages(RowModelGateway gateway, ObjectNode command, String profileHash,
      RowModelProfile profile, Runnable fence) {
    require(!profile.schema, "SCHEMA_INSTANCES");
    if (profile.rowCount == 0 || profile.included.isEmpty()) return Map.of();
    var request = command.deepCopy();
    request.remove("basis");
    request.put("profileHash", profileHash).put("limit", PAGE);
    var result = new LinkedHashMap<String, List<String>>();
    for (String field : profile.included) result.put(field, new ArrayList<>());
    long offset = 0, bytes = 0;
    for (int page = 0; page < 4096; page++) {
      fence.run();
      var raw = gateway.csvEvidence(canonical(request.put("offset", offset)).getBytes(UTF_8));
      fence.run();
      if (raw == null || raw.length == 0) return Map.of();
      bytes += raw.length;
      if (raw.length > RowModelRemote.LIMIT || bytes > 32L * 1024 * 1024) throw new RowModelRemote.TooLarge();
      var response = read(raw);
      var columns = response.path("columns");
      require(response.size() == 4 && response.has("nextOffset") && columns.isObject()
          && response.path("offset").isIntegralNumber() && response.get("offset").asLong() == offset
          && profileHash.equals(response.path("profileHash").textValue()), "CSV_PAGE");
      for (var entry : columns.properties()) require(result.containsKey(entry.getKey()), "CSV_COLUMNS");
      if (columns.size() != result.size()) return Map.of();
      int size = columns.elements().next().size();
      require(size <= PAGE && offset + size <= profile.rowCount, "CSV_PAGE_SIZE");
      for (var entry : result.entrySet()) {
        var cells = columns.get(entry.getKey());
        require(cells.isArray() && cells.size() == size, "CSV_ALIGNMENT");
        for (var cell : cells) {
          require(cell.isNull() || cell.isTextual(), "CSV_CELL");
          entry.getValue().add(cell.textValue());
        }
      }
      var next = response.get("nextOffset");
      offset += size;
      if (next.isNull()) return offset == profile.rowCount ? result : Map.of();
      require(size > 0 && offset < profile.rowCount && next.isIntegralNumber() && next.asLong() == offset, "CSV_OFFSET");
    }
    throw new RowModelRemote.TooLarge();
  }
}

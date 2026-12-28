package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.util.*;
import java.util.function.Function;

/** One bounded, read-only snapshot. Never attest a prefix or mix offsets from different profiles. */
final class RowModelCsv {
  record Evidence(Map<String, List<String>> columns, BitSet notRecords) {
    static Evidence empty() { return new Evidence(Map.of(), new BitSet()); }
  }

  /** Only called on a negotiated, owner-pinned basis, after collecting the entire CSV. */
  static RowModelAssessmentService.Receipt assessLocal(ObjectNode basis, RowModelCatalog.Release release,
      Evidence columns, RowModelCodelist codes) {
    return assessPinned(basis, release, columns, codes, null, Map.of());
  }

  static RowModelAssessmentService.Receipt assessPinned(ObjectNode basis, RowModelCatalog.Release release,
      Evidence columns, RowModelCodelist codes, CsvReaderProofs proofs,
      Map<String,CsvReaderBinding.Selection> selections) {
    require(!basis.has("result") && V2.equals(basis.path("contract").textValue())
        && (proofs != null || RowModelLocalKey.present(basis.path("plan"))), "ROW_MODEL_NEGOTIATION");
    validate(basis, true, codes.negotiated());
    var manifest = read(release.manifest());
    var catalog = basis.get("catalog");
    var digest = hash(manifest);
    require((release.pins() == null || digest.equals(release.pins().catalogHash()))
        && catalog.equals(JSON.valueToTree(release.view().catalog()))
        && digest.equals(catalog.path("hash").textValue())
        && catalog.get("publicationSetId").equals(manifest.get("publicationSetId"))
        && catalog.get("version").equals(manifest.get("version")), "CATALOG_HASH");
    var binding = RowModelAssessmentService.binding(basis);
    var profile = new RowModelProfile(basis, columns);
    if (proofs != null) profile.verifyReaders(proofs, selections);
    codes.verify(basis, profile);
    var evaluator = release.evaluator();
    var result = new RowModelRules(evaluator.second(), profile, manifest).evaluate(binding);
    return new RowModelAssessmentService.Receipt(evaluator.generation(), digest, result);
  }

  static RowModelAssessmentService.Receipt assess(RowModelGateway gateway, ObjectNode command, String profileHash,
      RowModelProfile profile, Runnable fence, RowModelCsvStore store, String generation, String sourceHash,
      Function<Evidence, RowModelAssessmentService.Receipt> evaluate) {
    require(!profile.schema, "SCHEMA_INSTANCES");
    if (profile.rowCount == 0 || profile.included.isEmpty()) return evaluate.apply(Evidence.empty());
    var request = command.deepCopy();
    var basis = request.remove("basis");
    var scope = request.deepCopy().put("tenant", basis.path("tenant").asText());
    var pin = scope.deepCopy().put("profileHash", profileHash).put("generation", generation)
        .put("fileHash", basis.at("/source/observed/fileHash").asText()).put("sourceHash", sourceHash)
        .put("basisHash", hash(basis));
    pin.set("columns", JSON.valueToTree(new TreeSet<>(profile.included)));
    fence.run();
    var claim = store.open(hash(scope), RowModelCsvStore.intent(pin));
    return store.attempt(claim, () -> {
      var result = collect(gateway::csvEvidence, request.put("profileHash", profileHash).put("limit", RowModelLimits.CONTRACT.pageRows()),
          profileHash, profile, fence, store, claim);
      fence.run();
      // Verify the whole population before releasing the claim, even after a restart.
      var receipt = evaluate.apply(result);
      fence.run();
      store.complete(claim);
      return receipt;
    });
  }

  static Evidence evidence(RowModelGateway gateway, ObjectNode command, String profileHash,
      RowModelProfile profile, Runnable fence, RowModelCsvStore store, RowModelCsvStore.Claim claim, int pageSize) {
    if (profile.rowCount == 0 || profile.included.isEmpty()) return Evidence.empty();
    var request = command.deepCopy();
    request.remove("basis");
    request.put("profileHash", profileHash).put("limit", pageSize);
    return collect(body -> gateway.csvEvidence(body, fence), request, profileHash, profile, fence, store, claim);
  }

  private static Evidence collect(Function<byte[], byte[]> fetch, ObjectNode request, String profileHash,
      RowModelProfile profile, Runnable fence, RowModelCsvStore store, RowModelCsvStore.Claim claim) {
    var result = new LinkedHashMap<String, List<String>>();
    for (String field : profile.included) result.put(field, new ArrayList<>());
    var notRecords = new BitSet();
    long offset = 0;
    int bytes = 0;
    for (int page = 0; page < 4096; page++) {
      fence.run();
      boolean cached = page < claim.cursor().pages();
      var cursor = new RowModelCsvStore.Cursor(page, offset, bytes);
      byte[] raw;
      if (cached) raw = store.load(claim, page);
      else {
        if (page == claim.cursor().pages()) require(cursor.equals(claim.cursor()), "CSV_CURSOR");
        store.check(claim);
        raw = fetch.apply(canonical(request.put("offset", offset)).getBytes(UTF_8));
      }
      fence.run();
      boolean joint = !cached && CodelistV2Exchange.selected(request);
      if (raw == null || raw.length == 0) {
        if (joint) throw new RowModelGateway.Unavailable(java.time.Duration.ZERO,"MALFORMED_RESPONSE");
        return Evidence.empty();
      }
      if (raw.length > RowModelRemote.LIMIT) throw new RowModelRemote.TooLarge();
      bytes += raw.length;
      store.requireSize(bytes);
      ObjectNode response;
      try { response = read(raw); }
      catch (IllegalArgumentException malformed) {
        if (joint) throw new RowModelGateway.Unavailable(java.time.Duration.ZERO,"MALFORMED_RESPONSE");
        throw malformed;
      }
      var columns = response.path("columns");
      require(response.size() == 5 && response.path("notRecords").isArray() && response.has("nextOffset") && columns.isObject()
          && response.path("offset").isIntegralNumber() && response.get("offset").asLong() == offset
          && profileHash.equals(response.path("profileHash").textValue()), "CSV_PAGE");
      for (var entry : columns.properties()) require(result.containsKey(entry.getKey()), "CSV_COLUMNS");
      if (columns.size() != result.size()) {
        if (joint) throw new RowModelGateway.Unavailable(java.time.Duration.ZERO,"MALFORMED_RESPONSE");
        return Evidence.empty();
      }
      int size = columns.elements().next().size();
      long previous = offset - 1;
      for (var index : response.get("notRecords")) {
        require(index.isIntegralNumber() && index.canConvertToInt() && index.intValue() > previous
            && index.intValue() < offset + size, "CSV_PAGE");
        notRecords.set(index.intValue());
        previous = index.intValue();
      }
      // A page already verified may be longer than the pages asked for now.
      require((cached || size <= request.get("limit").intValue()) && offset + size <= profile.rowCount, "CSV_PAGE_SIZE");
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
      if (next.isNull()) {
        if (joint && offset!=profile.rowCount)
          throw new RowModelGateway.Unavailable(java.time.Duration.ZERO,"MALFORMED_RESPONSE");
        if (claim.typed()) {
          require(offset == profile.rowCount, CsvReaderProofs.MISMATCH);
          if (!cached) store.append(claim, cursor, offset, raw);
          else require(page+1 == claim.cursor().pages() && offset == claim.cursor().offset()
              && bytes == claim.cursor().bytes(), "CSV_CURSOR");
        } else require(!cached, "CSV_CURSOR");
        return offset == profile.rowCount ? new Evidence(result, notRecords) : Evidence.empty();
      }
      require(size > 0 && offset < profile.rowCount && next.isIntegralNumber() && next.asLong() == offset, "CSV_OFFSET");
      if (!cached) {
        fence.run();
        store.append(claim, cursor, offset, raw);
      }
    }
    throw new RowModelRemote.TooLarge();
  }
}

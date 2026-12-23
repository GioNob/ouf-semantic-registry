package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.Duration;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Page and artifact writes join the fenced completion transaction. No network I/O here. */
final class CodelistExchangeStore {
  private static final int ARTIFACT_BYTES = 64 * 1024 * 1024;
  private final JdbcTemplate db;
  private final RowModelCsvStore vault;
  private final RowModelProofs proofs;

  CodelistExchangeStore(JdbcTemplate db, RowModelCsvStore vault) {
    this(db,vault,new RowModelProofs(db));
  }

  CodelistExchangeStore(JdbcTemplate db, RowModelCsvStore vault, RowModelProofs proofs) {
    this.db = db;
    this.vault = vault;
    this.proofs = proofs;
  }

  static String scope(String tenant, String sourceHash) {
    return hash(JSON.createArrayNode().add(tenant).add("ouf.semantic.row-model.assess/codelist:" + sourceHash));
  }

  private static String upload(ObjectNode request) {
    if (CodelistV2Exchange.selected(request)) return CodelistV2Exchange.attestation(request);
    return hash(JSON.createArrayNode().add(request.get("proposal")).add(request.get("evidenceHash")));
  }

  static ObjectNode binding(ObjectNode request) {
    var copy = request.deepCopy();
    copy.remove(List.of("offset", "observations", "pageHash"));
    return copy;
  }

  private void capacity(String tenant, long bytes) {
    db.query("select pg_advisory_xact_lock(hashtextextended(?, 251))", (rs,i) -> true, tenant);
    if (!Boolean.TRUE.equals(db.queryForObject("""
        select coalesce((select sum(stored_bytes) from ouf_sem.codelist_upload where tenant_id=?),0)
             + coalesce((select sum(octet_length(sealed)) from ouf_sem.codelist_artifact where tenant_id=?),0)
             + ? <= 1073741824
        """, Boolean.class, tenant, tenant, bytes))) throw new RowModelGateway.Unavailable(Duration.ofMinutes(5),"STORE_FULL");
  }

  private static String pageKey(String tenant, String id, int offset) {
    return "page/" + tenant + "/" + id + "/" + offset;
  }

  // Do not permanently block an otherwise valid page that arrived ahead of its prefix.
  void checkPrefix(String tenant, ObjectNode page) {
    var cursors = db.query("""
        select binding,next_offset from ouf_sem.codelist_upload where tenant_id=? and upload_id=?
        """, (rs,i) -> {
          if (!hash(binding(page)).equals(rs.getString(1))) throw new RowModelRemote.Stale();
          return rs.getInt(2);
        }, tenant, upload(page));
    int offset = page.get("offset").intValue();
    int next = cursors.isEmpty() ? 0 : cursors.getFirst();
    if (offset > next) throw new RowModelRemote.Stale();
    if (offset < next) append(tenant, page, true);
  }

  void append(String tenant, ObjectNode page, boolean replay) {
    String id = upload(page), binding = hash(binding(page));
    int offset = page.get("offset").intValue(), end = offset + page.get("observations").size();
    String digest = page.get("pageHash").asText();
    if (!replay && offset == 0) db.update("""
        insert into ouf_sem.codelist_upload values (?,?,?,0,0) on conflict do nothing
        """, tenant, id, binding);
    var cursors = db.queryForList("""
        select next_offset from ouf_sem.codelist_upload where tenant_id=? and upload_id=? and binding=?
        """ + (replay ? "" : " for update"), Integer.class, tenant, id, binding);
    if (cursors.isEmpty() || cursors.getFirst() < offset) throw new RowModelRemote.Stale();
    String key = pageKey(tenant, id, offset);
    if (cursors.getFirst() > offset) {
      var rows = db.queryForList("""
          select sealed from ouf_sem.codelist_chunk where tenant_id=? and upload_id=? and page_offset=? and page_hash=?
          """, byte[].class, tenant, id, offset, digest);
      if (rows.size() != 1 || !read(vault.material(key, rows.getFirst(), false)).equals(page))
        throw new RowModelRemote.Stale();
      return;
    }
    if (replay) throw new RowModelRemote.Stale();
    byte[] sealed = vault.material(key, canonical(page).getBytes(UTF_8), true);
    capacity(tenant, sealed.length);
    if (db.update("""
        update ouf_sem.codelist_upload set next_offset=?,stored_bytes=stored_bytes+?
        where tenant_id=? and upload_id=? and next_offset=? and stored_bytes+? <= 67108864
        """, end, sealed.length, tenant, id, offset, sealed.length) != 1) throw new RowModelRemote.TooLarge();
    db.update("insert into ouf_sem.codelist_chunk values (?,?,?,?,?)", tenant, id, offset, digest, sealed);
  }

  static ObjectNode ack(ObjectNode page) {
    var ack = JSON.createObjectNode().put("nextOffset",page.get("offset").intValue() + page.get("observations").size());
    ack.set("extensions", page.get("extensions"));
    ack.set("pageHash", page.get("pageHash"));
    return ack;
  }

  ObjectNode assemble(String tenant, ObjectNode finish) {
    String id = upload(finish);
    var request = finish.deepCopy();
    var context = (ObjectNode)request.remove("context");
    var evidence = CodelistV2Exchange.selected(finish) ? JSON.createObjectNode() : context;
    if (evidence != context) evidence.set("context",context);
    var items = evidence.putArray("observations");
    db.query("""
        select page_offset,page_hash,sealed from ouf_sem.codelist_chunk join ouf_sem.codelist_upload
        using(tenant_id,upload_id) where tenant_id=? and upload_id=? and binding=? and next_offset=?
        order by page_offset
        """, rs -> {
          int offset = rs.getInt(1);
          var page = read(vault.material(pageKey(tenant, id, offset), rs.getBytes(3), false));
          CodelistEvidenceReader.validateRequest(page,tenant);
          require(offset == items.size() && offset == page.path("offset").asInt()
              && rs.getString(2).equals(page.path("pageHash").asText()) && binding(page).equals(finish), "CODELIST_PREFIX");
          page.get("observations").forEach(items::add);
        }, tenant, id, hash(finish), finish.get("observationCount").intValue());
    if (items.size() != request.remove("observationCount").intValue()
        || !hash(evidence).equals(request.remove("evidenceHash").textValue())) throw new RowModelRemote.Stale();
    request.set("evidence", evidence);
    CodelistEvidenceReader.validateRequest(request,tenant);
    return request;
  }

  void publish(CodelistSessions.Claim claim, ObjectNode result, ObjectNode request,
      RowModelCatalog.Release release, RowModelNegotiation config) {
    boolean second = result.has("published");
    if (!second && !result.has("candidate")) return;
    var rule = result.at("/candidate/rule");
    var receipt = result.path("receipt");
    var group = RowModelPins.selectors(request);
    if (db.update("""
        update ouf_sem.codelist_receipt set attestation=?,batch_id=?,expected_revision=?
        where tenant_id=? and operation=? and attestation is null
        """, second ? CodelistV2Exchange.attestation(request) : CodelistEvidenceReader.attestation(request.get("proposal"),request.get("evidence")),
        group == null ? null : group.batchId(), group == null ? null : group.expectedRevision(),
        claim.tenant(), claim.operation()) != 1) throw new RowModelRemote.Stale();
    if (second) {
      CodelistV2Exchange.check(result.get("published"),receipt,proofs.identities);
      save(claim,receipt,"receipt",result.at("/published/verification/receiptHash"),receipt);
      save(claim,receipt,"evidence",receipt.get("evidenceHash"),request.get("evidence"));
      return;
    }
    require(hash(rule).equals(receipt.path("ruleHash").asText())
        && hash(rule).equals(result.at("/candidate/ruleHash").asText()), "CODELIST_RULE");
    var index = rule.path("vocabulary");
    var manifest = new CodelistIndexStore(db).manifest(claim.tenant(), index.get("indexRef").asText(),
        index.get("indexHash").asText());
    require(manifest.path("revisionId").equals(index.path("revisionId"))
        && manifest.path("publicationSetId").equals(rule.path("publicationSetId")), "CODELIST_INDEX");
    save(claim, receipt, "receipt", result.at("/candidate/verification/receiptHash"), receipt);
    save(claim, receipt, "evidence", receipt.get("evidenceHash"), request.get("evidence"));
    if (rule.path("match").has("localMapHash")) {
      var choices = release.configuredVocabularies(config, request.get("proposal"));
      require(choices.size() == 1 && choices.getFirst().localMap() != null, "LOCAL_MAP_PIN");
      var v = choices.getFirst();
      save(claim, receipt, "localMap", rule.at("/match/localMapHash"), JSON.valueToTree(v.localMap()));
    }
  }

  private void save(CodelistSessions.Claim c, JsonNode receipt, String kind, JsonNode digest, JsonNode content) {
    var result = result(kind, digest.asText(), content,CodelistV2Contract.RECEIPT3.equals(receipt.path("contract").asText())
        || "ouf.codelist.receipt.v2".equals(receipt.path("contract").asText()));
    var sealed = vault.material("artifact/" + c.operation() + "/" + kind, canonical(result).getBytes(UTF_8), true);
    capacity(c.tenant(), sealed.length);
    db.update("insert into ouf_sem.codelist_artifact values (?,?,?,?,?,?,?)", c.tenant(), c.operation(),
        hash(receipt.get("sourceId")), receipt.get("generation").asText(), kind, digest.asText(), sealed);
  }

  static ObjectNode result(String kind, String digest, JsonNode content) {
    return result(kind,digest,content,false);
  }

  private static ObjectNode result(String kind, String digest, JsonNode content, boolean second) {
    require(hash(content).equals(digest), "CODELIST_CONTENT");
    var result = envelope(kind,digest,content);
    if (second) {
      CodelistV2Contract.shape(content,kind,CodelistV2Contract.RECEIPT3.equals(content.path("contract").asText()));
      CodelistV2Exchange.bounded(result);
    } else {
      exchange(result, "artifactResult");
      if (canonical(result).getBytes(UTF_8).length > ARTIFACT_BYTES) throw new RowModelRemote.TooLarge();
    }
    return result;
  }

  static ObjectNode envelope(String kind, String digest, JsonNode content) {
    var result = JSON.createObjectNode().put("kind",kind).put("digest",digest);
    result.set("content",content);
    return result;
  }

  ObjectNode artifact(String tenant, ObjectNode request) {
    String digest = request.get("digest").asText(), kind = request.get("kind").asText();
    var rows = db.query("""
        select a.operation,a.sealed,r.pin_hash from ouf_sem.codelist_artifact a join ouf_sem.codelist_receipt r
        using(tenant_id,operation) where tenant_id=? and source_hash=? and generation=? and kind=? and digest=?
          and r.receipt->>'contract'=?
        order by a.operation limit 1
        """, (rs,i) -> {
          String op = rs.getString(1);
          var proof = proofs.load(tenant, rs.getString(3), op, null);
          var expected = switch (kind) {
            case "receipt" -> proof.at(proof.has("published") ? "/published/verification/receiptHash" : "/candidate/verification/receiptHash");
            case "evidence" -> proof.at("/receipt/evidenceHash");
            default -> proof.at("/candidate/rule/match/localMapHash");
          };
          require(request.get("digest").equals(expected) && request.get("sourceId").equals(proof.at("/receipt/sourceId"))
              && request.get("generation").equals(proof.at("/receipt/generation")), "CODELIST_CHAIN");
          var stored = read(vault.material("artifact/" + op + "/" + kind, rs.getBytes(2), false));
          return result(kind, digest, stored.required("content"),proof.has("published"));
        }, tenant, hash(request.get("sourceId")), request.get("generation").asText(), kind, digest,
        CodelistV2Contract.third(request) ? CodelistV2Contract.RECEIPT3
            : CodelistV2Exchange.selected(request) ? "ouf.codelist.receipt.v2" : "ouf.codelist.receipt.v1");
    if (rows.isEmpty()) throw new RowModelRemote.Stale();
    return rows.getFirst();
  }
}

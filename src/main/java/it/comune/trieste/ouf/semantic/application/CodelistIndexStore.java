package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.CodelistIndexBuilder;
import org.springframework.jdbc.core.JdbcTemplate;

final class CodelistIndexStore {
  private static final int PAGE = 256;
  private final JdbcTemplate db;
  CodelistIndexStore(JdbcTemplate db) { this.db = db; }

  ObjectNode build(String tenant, RowModelCatalog.View view, RowModelNegotiation.Vocabulary v,
      CodelistIndexBuilder builder, Runnable fence) {
    if (builder.size() < 1 || builder.size() > 4096 * PAGE) throw new RowModelRemote.TooLarge();
    var set = view.catalog().publicationSetId();
    var projection = JSON.<ObjectNode>valueToTree(v);
    projection.remove(List.of("localMap","localMapRef"));
    String digest = hash(projection);
    String ref = "urn:ouf:codelist:index:" + digest;
    db.update("""
        insert into ouf_sem.codelist_index
        (tenant_id,publication_set,scheme,revision,format_version,projection_hash,index_ref,catalog_hash,generation)
        values (?,?,?,?,1,?,?,?,?) on conflict do nothing
        """, tenant, set, v.schemeIri(), v.revisionId(), digest, ref, view.catalog().hash(), view.generation());
    var artifact = JSON.createObjectNode().put("contract", "ouf.codelist.index.v1").put("indexRef", ref)
        .put("schemeIri", v.schemeIri()).put("revisionId", v.revisionId().toString()).put("edition", v.edition())
        .put("publicationSetId", set.toString()).put("normalizerVersion", 1).put("complete", true)
        .put("conceptCount", builder.size());
    var manifest = artifact.deepCopy().put("order", "IRI_UTF16");
    var pages = manifest.putArray("pages");
    var concepts = artifact.putArray("concepts");
    for (int first = 0; first < builder.size(); first += PAGE) {
      fence.run();
      int ordinal = first / PAGE, end = Math.min(first + PAGE, builder.size());
      var saved = page(tenant, ref, ordinal);
      if (saved == null) {
        var items = builder.page(first, end, v.levelPredicate(), v.fromPredicate(), v.untilPredicate());
        var body = JSON.createObjectNode();
        body.set("concepts", items);
        bounded(body, 2 * RowModelRemote.LIMIT);
        db.update("""
            insert into ouf_sem.codelist_page values (?,?,?,?,cast(? as jsonb)) on conflict do nothing
            """, tenant, ref, ordinal, hash(items), canonical(body));
        saved = page(tenant, ref, ordinal);
        require(saved != null && saved.path("concepts").equals(items), "INDEX_DRIFT");
      }
      var items = saved.path("concepts");
      require(items.size() == end - first, "INDEX_COUNT");
      items.forEach(concepts::add);
      pages.addObject().put("ordinal", ordinal).put("count", items.size()).put("hash", hash(items));
    }
    validateCode(artifact, "index");
    ordered(concepts, "");
    for (var item : concepts) CodelistResolver.interval(item.path("validity"));
    String content = hash(artifact);
    manifest.put("indexHash", content);
    exchange(manifest,"manifest");
    bounded(manifest, RowModelRemote.LIMIT);
    fence.run();
    db.update("""
        update ouf_sem.codelist_index set state='READY',manifest=cast(? as jsonb),index_hash=?,manifest_hash=?
        where tenant_id=? and index_ref=? and state='BUILDING'
        """, canonical(manifest), content, hash(manifest), tenant, ref);
    require(manifest(tenant, ref, content).equals(manifest), "INDEX_DRIFT");
    // Previously READY indexes acquire a seal only after complete reconstruction.
    db.update("""
        update ouf_sem.codelist_index set manifest_hash=? where tenant_id=? and index_ref=? and index_hash=?
        and manifest_hash is null and manifest=cast(? as jsonb)
        """,hash(manifest),tenant,ref,content,canonical(manifest));
    return artifact;
  }

  private ObjectNode page(String tenant, String ref, int ordinal) {
    var rows = db.query("""
        select content::text,page_hash from ouf_sem.codelist_page where tenant_id=? and index_ref=? and ordinal=?
        """, (rs, i) -> {
          var body = read(rs.getBytes(1));
          require(hash(body.path("concepts")).equals(rs.getString(2)), "INDEX_PAGE_HASH");
          return body;
        }, tenant, ref, ordinal);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  ObjectNode manifest(String tenant, String ref, String hash) {
    var rows = db.query("""
        select manifest::text from ouf_sem.codelist_index
        where tenant_id=? and index_ref=? and index_hash=? and state='READY'
        """, (rs,i) -> read(rs.getBytes(1)), tenant, ref, hash);
    if (rows.size() != 1) throw new RowModelRemote.Stale();
    var value = rows.getFirst();
    require(value.path("complete").asBoolean() && hash.equals(value.path("indexHash").asText())
        && ref.equals(value.path("indexRef").asText()), "INDEX_MANIFEST");
    return value;
  }

  private static void bounded(ObjectNode value, int limit) {
    if (canonical(value).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > limit)
      throw new RowModelRemote.TooLarge();
  }

  private static String ordered(JsonNode concepts, String previous) {
    for (var item : concepts) {
      String iri = item.path("iri").asText();
      require(previous.compareTo(iri) < 0, "CODELIST_INDEX_ORDER");
      previous = iri;
    }
    return previous;
  }

  ObjectNode verifiedPage(String tenant, String ref, String digest, int ordinal) {
    var manifest = manifest(tenant, ref, digest);
    if (!Boolean.TRUE.equals(db.queryForObject("""
        select exists(select 1 from ouf_sem.codelist_index i join ouf_sem.codelist_receipt r using(tenant_id,index_ref)
          where tenant_id=? and index_ref=? and i.index_hash=? and i.manifest_hash=?
          and r.candidate #>> '{rule,vocabulary,indexHash}'=i.index_hash
          and r.candidate #>> '{rule,vocabulary,revisionId}'=i.revision::text)
        """, Boolean.class, tenant, ref, digest, hash(manifest)))) throw new RowModelRemote.Stale();
    exchange(manifest,"manifest");
    bounded(manifest, RowModelRemote.LIMIT);
    var pages = manifest.path("pages");
    int total = 0;
    for (var p : pages) {
      require(p.path("ordinal").asInt() == total / PAGE && total % PAGE == 0, "CODELIST_ORDINAL");
      total += p.path("count").asInt();
    }
    require(total == manifest.path("conceptCount").intValue(), "CODELIST_COUNT");
    if (ordinal == -1) return manifest;
    var page = readPage(tenant, ref, digest, ordinal);
    exchange(page,"page");
    bounded(page, 2 * RowModelRemote.LIMIT);
    require(page.get("concepts").size() == pages.path(ordinal).path("count").asInt(), "CODELIST_PAGE_SIZE");
    ordered(page.get("concepts"), "");
    return page;
  }

  ObjectNode readPage(String tenant, String ref, String digest, int ordinal) {
    var manifest = manifest(tenant, ref, digest);
    if (ordinal == -1) return manifest;
    var pin = manifest.path("pages").path(ordinal);
    require(pin.isObject(), "INDEX_PAGE");
    var body = page(tenant, ref, ordinal);
    require(body != null && hash(body.path("concepts")).equals(pin.path("hash").asText()), "INDEX_PAGE_HASH");
    return body;
  }
}

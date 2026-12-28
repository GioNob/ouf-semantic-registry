package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.CodelistIndexBuilder;
import it.comune.trieste.ouf.semantic.adapters.discovery.CodelistValues.Member;
import org.springframework.jdbc.core.JdbcTemplate;

public final class CodelistIndexStore {
  private static final int PAGE = 256;
  // Internal mirror projection. It is independent of property, admission of a rule and v1 wire coordinates.
  public record Page(int ordinal, int count, String hash) {}
  public record Manifest(String schemeIri, String order, int conceptCount, int hierarchyAffected, List<Page> pages) {
    public Manifest { pages = List.copyOf(pages); }
  }

  public static final class Direct {
    private final Manifest manifest;
    private final String hash;
    private final long bytes;
    private final List<Member> members;
    private final Map<String,Member> byIri;
    private final Map<String,List<Member>> byNotation;
    private final Map<String,List<Member>> byLabel;

    private Direct(String scheme, List<Member> source) {
      members = List.copyOf(source);
      if (members.size() > 4096 * PAGE) throw new RowModelRemote.TooLarge();
      var pins = new ArrayList<Page>();
      var lookup = new HashMap<String,Member>();
      long weight = 0;
      String previous = "";
      for (int first = 0; first < members.size(); first += PAGE) {
        var items = page(first / PAGE);
        for (var item : items) {
          require(previous.compareTo(item.iri()) < 0, "CODELIST_INDEX_ORDER");
          previous = item.iri();
          lookup.put(previous, item);
        }
        var body = canonical(JSON.valueToTree(items));
        int length = body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (length > 2 * RowModelRemote.LIMIT) throw new RowModelRemote.TooLarge();
        weight += length;
        pins.add(new Page(first / PAGE, items.size(), "sha256:" + SemanticReadService.definitionSha256(body)));
      }
      byIri = Map.copyOf(lookup);
      byNotation = keys(Member::notations);
      byLabel = keys(m -> m.labels().stream().map(l -> l.text()).distinct().toList());
      int affected = (int) members.stream().filter(m -> !m.issues().isEmpty()).count();
      manifest = new Manifest(scheme, "IRI_UTF16", members.size(), affected, pins);
      var metadata = JSON.<ObjectNode>valueToTree(manifest);
      bounded(metadata, RowModelRemote.LIMIT);
      hash = RowModelJson.hash(metadata);
      bytes = weight + canonical(metadata).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
      verify(java.util.stream.IntStream.range(0,pins.size()).mapToObj(this::page).toList());
    }

    // Keep every distinct IRI for a lexical key. Selection and normalization belong to the rule.
    private Map<String,List<Member>> keys(java.util.function.Function<Member,List<String>> values) {
      var index = new HashMap<String,List<Member>>();
      for (var member : members) for (String value : values.apply(member))
        index.computeIfAbsent(value,k -> new ArrayList<>()).add(member);
      index.replaceAll((key,hits) -> List.copyOf(hits));
      return Map.copyOf(index);
    }

    public Manifest manifest() { return manifest; }
    public String hash() { return hash; }
    public long bytes() { return bytes; }
    public List<Member> members() { return members; }
    public Member member(String iri) { return byIri.get(iri); }
    public List<Member> notation(String key) { return byNotation.getOrDefault(key,List.of()); }
    public List<Member> label(String key) { return byLabel.getOrDefault(key,List.of()); }
    public List<Member> page(int ordinal) {
      int first = Math.multiplyExact(ordinal, PAGE);
      if (first < 0 || first >= members.size()) throw new IndexOutOfBoundsException();
      return members.subList(first, Math.min(first + PAGE, members.size()));
    }

    public void verify(List<List<Member>> pages) {
      require(pages.size() == manifest.pages().size(), "INDEX_COUNT");
      String previous = "";
      int total = 0;
      for (int i=0; i<pages.size(); i++) {
        var items = JSON.valueToTree(pages.get(i));
        var pin = manifest.pages().get(i);
        previous = verifyPage(pin,items,previous,total,manifest.conceptCount());
        total += items.size();
      }
      require(total == manifest.conceptCount() && hash.equals(RowModelJson.hash(JSON.valueToTree(manifest))),
          "INDEX_MANIFEST");
    }
  }

  public static Direct direct(String scheme, List<Member> members) { return new Direct(scheme, members); }
  private final JdbcTemplate db;
  CodelistIndexStore(JdbcTemplate db) { this.db = db; }

  /** Idempotent per admitted generation. Compare every persisted page to its trusted mirror pin before sealing. */
  void materialize(String tenant, String generation, Direct source, Runnable fence) {
    var manifest = source.manifest();
    String digest = source.hash();
    String metadata = canonical(JSON.valueToTree(manifest));
    fence.run();
    // Renew the use first: what is found in use cannot expire before it is read.
    if (db.update("""
        update ouf_sem.codelist_value_index set used_at=now() where tenant_id=? and generation=? and scheme=?
        """,tenant,generation,manifest.schemeIri()) == 0) db.update("""
        insert into ouf_sem.codelist_value_index (tenant_id,generation,scheme,index_hash,manifest)
        values (?,?,?,?,cast(? as jsonb)) on conflict do nothing
        """,tenant,generation,manifest.schemeIri(),digest,metadata);
    var states = db.query("""
        select ready from ouf_sem.codelist_value_index
        where tenant_id=? and generation=? and scheme=? and index_hash=? and manifest=cast(? as jsonb)
        """,(rs,i)->rs.getBoolean(1),tenant,generation,manifest.schemeIri(),digest,metadata);
    require(states.size()==1,"INDEX_DRIFT");
    boolean ready = states.getFirst();
    int total = 0;
    String previous = "";
    for (var pin : manifest.pages()) {
      fence.run();
      if (!ready) db.update("""
          insert into ouf_sem.codelist_value_page (tenant_id,generation,index_hash,ordinal,content)
          values (?,?,?,?,cast(? as jsonb)) on conflict do nothing
          """,tenant,generation,digest,pin.ordinal(),canonical(JSON.valueToTree(source.page(pin.ordinal()))));
      var rows = db.query("""
          select jsonb_build_object('concepts',content)::text from ouf_sem.codelist_value_page
          where tenant_id=? and generation=? and index_hash=? and ordinal=?
          """,(rs,i)->read(rs.getBytes(1)).path("concepts"),tenant,generation,digest,pin.ordinal());
      require(rows.size()==1,"INDEX_PAGE");
      var items = rows.getFirst();
      previous = verifyPage(pin,items,previous,total,manifest.conceptCount());
      total += items.size();
    }
    require(total == manifest.conceptCount(),"INDEX_COUNT");
    fence.run();
    if (!ready) db.update("""
        update ouf_sem.codelist_value_index set ready=true
        where tenant_id=? and generation=? and index_hash=? and not ready and manifest=cast(? as jsonb)
          and (select count(*) from ouf_sem.codelist_value_page
               where tenant_id=? and generation=? and index_hash=?)=?
        """,tenant,generation,digest,metadata,tenant,generation,digest,manifest.pages().size());
    require(Boolean.TRUE.equals(db.queryForObject("""
        select exists(select 1 from ouf_sem.codelist_value_index
          where tenant_id=? and generation=? and index_hash=? and ready and manifest=cast(? as jsonb)
          and (select count(*) from ouf_sem.codelist_value_page
               where tenant_id=? and generation=? and index_hash=?)=?)
        """,Boolean.class,tenant,generation,digest,metadata,tenant,generation,digest,manifest.pages().size())),
        "INDEX_MANIFEST");
  }

  private static String verifyPage(Page pin, JsonNode items, String previous, int total, int count) {
    require(items.isArray() && pin.ordinal() == total / PAGE && pin.count() == Math.min(PAGE, count-total)
        && pin.count() == items.size(), "CODELIST_PAGE_SIZE");
    require(pin.hash().equals(hash(items)), "INDEX_PAGE_HASH");
    return ordered(items,previous);
  }

  ObjectNode build(String tenant, RowModelCatalog.View view, RowModelNegotiation.Vocabulary v,
      CodelistIndexBuilder builder, Runnable fence) {
    if (builder.size() < 1 || builder.size() > 4096 * PAGE) throw new RowModelRemote.TooLarge();
    var source = builder.source();
    require(v.schemeIri().equals(source.manifest().schemeIri()), "INDEX_DRIFT");
    materialize(tenant, view.generation(), source, fence);
    var set = view.catalog().publicationSetId();
    var projection = JSON.<ObjectNode>valueToTree(v);
    projection.remove(List.of("localMap","localMapRef"));
    String digest = hash(projection);
    String ref = "urn:ouf:codelist:index:" + digest;
    if (db.update("update ouf_sem.codelist_index set used_at=now() where tenant_id=? and index_ref=?", tenant, ref) == 0)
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

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Tenant-bound local access for the v2 reader. Never fall back to another generation. */
public final class CodelistV2Store {
  private final JdbcTemplate db;
  private final String tenant;

  CodelistV2Store(JdbcTemplate db, String tenant) {
    this.db = db;
    this.tenant = tenant;
  }

  private record Header(UUID id, UUID set, String digest, byte[] metadata) {}

  public CodelistV2Index index(String scheme, String generation) {
    String pin = generation.matches("[a-f0-9]{64}") ? "sha256:"+generation : generation;
    var matches = db.query("""
        select s.id,r.publication_set_id,s.index_hash,s.manifest
        from ouf_sem.codelist_v2_run r join ouf_sem.codelist_v2_scheme s on s.run_id=r.id
        where r.tenant_id=? and r.generation=? and s.scheme=? and s.state='READY'
        """,(rs,i) -> new Header(rs.getObject(1,UUID.class),rs.getObject(2,UUID.class),
            rs.getString(3),rs.getBytes(4)),tenant,pin,scheme);
    require(matches.size()==1,"INDEX_UNAVAILABLE");
    var row = matches.getFirst();
    try {
      return checked(row,scheme,pin);
    } catch (IllegalArgumentException corrupt) {
      // Preserve the evidence and stop serving only this projection.
      db.update("""
          update ouf_sem.codelist_v2_scheme set state='DEGRADED',reason='INTEGRITY'
          where id=? and state='READY' and index_hash=?
          """,row.id(),row.digest());
      throw corrupt;
    }
  }

  private CodelistV2Index checked(Header row, String scheme, String pin) {
    var manifest = read(row.metadata());
    var pins = CodelistV2Index.Pins.from(manifest);
    require(scheme.equals(pins.schemeIri()) && pin.equals(pins.generation())
        && row.set().toString().equals(pins.publicationSetId())
        && row.digest().equals(manifest.path("indexHash").textValue()), "INDEX_DRIFT");
    var pages = db.query("""
        select ordinal,content from ouf_sem.codelist_v2_page where scheme_id=? order by ordinal
        """,(rs,i) -> {
          require(rs.getInt(1)==i,"INDEX_PAGE");
          return read(rs.getBytes(2));
        },row.id());
    var result = new CodelistV2Index(manifest,List.copyOf(pages));
    result.verify(pins);
    return result;
  }

  static Map<String,Object> status(JdbcTemplate db, String tenant, UUID set) {
    var counts = new TreeMap<String,Object>();
    var reasons = new TreeMap<String,Long>();
    counts.put("ready",0L);
    counts.put("building",0L);
    counts.put("degraded",0L);
    counts.put("reasons",reasons);
    counts.put("state","PENDING");
    db.query("""
        select r.state,r.reason,r.attempts,r.state in ('BUILDING','PAUSED') and
               (r.attempts>=128 or r.started_at<=now()-interval '24 hours'),
               s.state,s.reason,count(s.id)
        from ouf_sem.codelist_v2_run r left join ouf_sem.codelist_v2_scheme s on s.run_id=r.id
        where r.tenant_id=? and r.publication_set_id=?
        group by r.id,s.state,s.reason
        """,rs -> {
          counts.put("state",rs.getString(1));
          if (rs.getString(2)!=null) counts.put("reason",rs.getString(2));
          counts.put("attempts",rs.getLong(3));
          counts.put("incidentOpen",rs.getBoolean(4));
          if (rs.getString(5)==null) return;
          boolean blocked = "BLOCKED".equals(rs.getString(1)) && "BUILDING".equals(rs.getString(5));
          String state = blocked ? "degraded" : rs.getString(5).toLowerCase(Locale.ROOT);
          counts.merge(state,rs.getLong(7),(old,n) -> (Long)old+(Long)n);
          String reason = rs.getString(blocked ? 2 : 6);
          if (reason!=null) reasons.merge(reason,rs.getLong(7),Long::sum);
        },tenant,set);
    return counts;
  }
}

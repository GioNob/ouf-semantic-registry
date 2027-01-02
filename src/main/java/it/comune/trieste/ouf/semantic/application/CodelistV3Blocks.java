package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import ouf.codelist.v3.RowIndex.Outcome;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Encrypted intermediate results, tied to the exact input, pin, projections and candidate.
 * The pending operation owns their lifetime. Only its current fence can advance the prefix.
 * The store holds the blocks of one rule at most, plus the progress of the whole search. */
record CodelistV3Blocks(JdbcTemplate db, TransactionTemplate tx, CodelistSessions sessions,
    CodelistSessions.Claim claim, String binding, RowModelCsvStore vault) implements CodelistV2Verification.Blocks {
  private static final String PROGRESS = "progress";

  private String key(String rule, int first) {
    return "verify-v3/"+claim.tenant()+"/"+claim.operation()+"/"+binding+"/"+rule+"/"+first;
  }

  private byte[] load(String rule, int first) {
    var rows = db.queryForList("""
        select sealed from ouf_sem.codelist_v3_block
        where tenant_id=? and operation=? and binding=? and rule_hash=? and first_tuple=?
        """,byte[].class,claim.tenant(),claim.operation(),binding,rule,first);
    if (rows.isEmpty()) return null;
    byte[] data = vault.material(key(rule,first),rows.getFirst(),false);
    if (data.length==0 || data[0]!=0x1f) return data; // blocks written before compression
    try (var in = new GZIPInputStream(new ByteArrayInputStream(data))) { return in.readAllBytes(); }
    catch (IOException invalid) { throw new IllegalArgumentException("CODELIST_CHECKPOINT"); }
  }

  private byte[] seal(String rule, int first, byte[] data) {
    var out = new ByteArrayOutputStream();
    try (var zip = new GZIPOutputStream(out)) { zip.write(data); }
    catch (IOException impossible) { throw new UncheckedIOException(impossible); }
    return vault.material(key(rule,first),out.toByteArray(),true);
  }

  // Inside the fenced transaction.
  private void insert(String rule, int first, byte[] sealed) {
    int inserted = db.update("""
        insert into ouf_sem.codelist_v3_block
        select ?,?,?,?,?,? where coalesce((select sum(octet_length(sealed)) from ouf_sem.codelist_v3_block
          where tenant_id=? and operation=?),0)+? <= 67108864
        """,claim.tenant(),claim.operation(),binding,rule,first,sealed,claim.tenant(),claim.operation(),sealed.length);
    if (inserted!=1) throw new RowModelRemote.TooLarge();
  }

  @Override public List<Outcome> read(String rule, int first) {
    byte[] data = load(rule,first);
    if (data==null) return null;
    try { return Arrays.asList(JSON.readValue(data,Outcome[].class)); }
    catch (IOException invalid) { throw new IllegalArgumentException("CODELIST_CHECKPOINT"); }
  }

  @Override public void save(String rule, int first, List<Outcome> outcomes) {
    byte[] data;
    try { data = JSON.writeValueAsBytes(outcomes); }
    catch (IOException invalid) { throw new IllegalArgumentException("CODELIST_CHECKPOINT"); }
    byte[] sealed = seal(rule,first,data);
    tx.executeWithoutResult(status -> {
      sessions.check(claim);
      insert(rule,first,sealed);
    });
  }

  @Override public byte[] progress() { return load(PROGRESS,0); }

  @Override public void advance(byte[] progress) {
    byte[] sealed = progress==null ? null : seal(PROGRESS,0,progress);
    tx.executeWithoutResult(status -> {
      sessions.check(claim);
      db.update("delete from ouf_sem.codelist_v3_block where tenant_id=? and operation=?",
          claim.tenant(),claim.operation());
      if (sealed!=null) insert(PROGRESS,0,sealed);
    });
  }
}

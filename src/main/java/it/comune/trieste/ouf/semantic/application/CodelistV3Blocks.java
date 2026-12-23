package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import java.util.*;
import ouf.codelist.v3.RowIndex.Outcome;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** Encrypted intermediate results, tied to the exact input, pin, projections and candidate.
 * The pending operation owns their lifetime. Only its current fence can advance the prefix. */
record CodelistV3Blocks(JdbcTemplate db, TransactionTemplate tx, CodelistSessions sessions,
    CodelistSessions.Claim claim, String binding, RowModelCsvStore vault) implements CodelistV2Verification.Blocks {
  private String key(String rule, int first) {
    return "verify-v3/"+claim.tenant()+"/"+claim.operation()+"/"+binding+"/"+rule+"/"+first;
  }

  @Override public List<Outcome> read(String rule, int first) {
    var rows = db.queryForList("""
        select sealed from ouf_sem.codelist_v3_block
        where tenant_id=? and operation=? and binding=? and rule_hash=? and first_tuple=?
        """,byte[].class,claim.tenant(),claim.operation(),binding,rule,first);
    if (rows.isEmpty()) return null;
    byte[] data = vault.material(key(rule,first),rows.getFirst(),false);
    try { return Arrays.asList(JSON.readValue(data,Outcome[].class)); }
    catch (java.io.IOException invalid) { throw new IllegalArgumentException("CODELIST_CHECKPOINT"); }
  }

  @Override public void save(String rule, int first, List<Outcome> outcomes) {
    byte[] data;
    try { data = JSON.writeValueAsBytes(outcomes); }
    catch (java.io.IOException invalid) { throw new IllegalArgumentException("CODELIST_CHECKPOINT"); }
    byte[] sealed = vault.material(key(rule,first),data,true);
    tx.executeWithoutResult(status -> {
      sessions.check(claim);
      int inserted = db.update("""
          insert into ouf_sem.codelist_v3_block
          select ?,?,?,?,?,? where coalesce((select sum(octet_length(sealed)) from ouf_sem.codelist_v3_block
            where tenant_id=? and operation=?),0)+? <= 67108864
          """,claim.tenant(),claim.operation(),binding,rule,first,sealed,claim.tenant(),claim.operation(),sealed.length);
      if (inserted!=1) throw new RowModelRemote.TooLarge();
    });
  }
}

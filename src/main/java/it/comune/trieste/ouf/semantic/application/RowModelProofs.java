package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** No original code, description or row is stored. The proof includes rejected alternatives. */
final class RowModelProofs {
  private final JdbcTemplate db;
  RowModelProofs(JdbcTemplate db) { this.db = db; }

  String save(String tenant, ObjectNode proof) {
    String digest = hash(proof);
    db.update("""
        insert into ouf_sem.row_model_codelist_proof(tenant_id,digest,assessment_ref,proof)
        values (?,?,?,cast(? as jsonb)) on conflict (tenant_id,digest) do nothing
        """, tenant, digest, UUID.randomUUID().toString(), canonical(proof));
    return find(tenant, proof);
  }

  String find(String tenant, ObjectNode proof) {
    var refs = db.queryForList("""
        select assessment_ref from ouf_sem.row_model_codelist_proof
        where tenant_id=? and digest=? and proof=cast(? as jsonb)
        """, String.class, tenant, hash(proof), canonical(proof));
    if (refs.size() != 1) throw new RowModelRemote.Stale();
    return refs.getFirst();
  }
}

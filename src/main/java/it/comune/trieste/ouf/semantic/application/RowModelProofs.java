package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** No original code, description or row is stored. The proof includes rejected alternatives. */
final class RowModelProofs {
  private final JdbcTemplate db;
  final CodelistV2Identities identities;
  RowModelProofs(JdbcTemplate db) { this(db,CodelistV2Identities.NONE); }
  final CodelistArchive archive;
  RowModelProofs(JdbcTemplate db, CodelistV2Identities identities) { this(db,identities,CodelistArchive.DEFAULT); }
  RowModelProofs(JdbcTemplate db, CodelistV2Identities identities, CodelistArchive archive) {
    this.archive = archive;
    this.db = db;
    this.identities = identities;
  }

  CodelistExchangeStore exchangeStore(RowModelCsvStore vault) { return new CodelistExchangeStore(db, vault, this); }
  CodelistIndexStore indexes() { return new CodelistIndexStore(db); }
  CodelistSessions sessions() { return new CodelistSessions(db, java.time.Clock.systemUTC(), archive); }

  void save(CodelistSessions.Claim claim, String pin, ObjectNode result) {
    var receipt = result.path("receipt");
    var candidate = result.path(result.has("published") ? "published" : "candidate");
    db.update("""
        insert into ouf_sem.codelist_receipt
        (tenant_id,operation,assessment_ref,pin_hash,index_ref,receipt,receipt_hash,candidate,descriptor,cited_at)
        values (?,?,?,?,?,cast(? as jsonb),?,cast(? as jsonb),cast(? as jsonb),null)
        """, claim.tenant(), claim.operation(), UUID.fromString(receipt.get("assessmentRef").asText()), pin,
        candidate.at("/rule/vocabulary/indexRef").textValue(), canonical(receipt), hash(receipt),
        candidate.isObject() ? canonical(candidate) : null,
        result.has("descriptor") ? canonical(result.get("descriptor")) : null);
  }

  /** From here on a model leaves with these proofs: they never expire. */
  void cite(String tenant, java.util.Set<String> assessments) {
    if (assessments.isEmpty()) return;
    var ids = assessments.stream().map(UUID::fromString).toArray(UUID[]::new);
    int cited = db.update(connection -> {
      var update = connection.prepareStatement("""
          update ouf_sem.codelist_receipt set cited_at=coalesce(cited_at,now()) where tenant_id=? and assessment_ref=any(?)
          """);
      update.setString(1, tenant);
      update.setArray(2, connection.createArrayOf("uuid", ids));
      return update;
    });
    if (cited != ids.length) throw new RowModelRemote.StaleProof();
  }

  void requireBinding(String tenant, UUID assessment, String binding) {
    var found = db.queryForList("""
        select e.binding from ouf_sem.codelist_receipt r join ouf_sem.codelist_evaluation e
        using(tenant_id,operation) where tenant_id=? and assessment_ref=?
        """, String.class, tenant, assessment);
    if (!found.equals(java.util.List.of(binding))) throw new RowModelRemote.Stale();
  }

  ObjectNode load(String tenant, String pin, String operation, UUID assessment) {
    var rows = db.query("""
        select receipt::text,receipt_hash,candidate::text,descriptor::text from ouf_sem.codelist_receipt
        where tenant_id=? and pin_hash=? and (operation=? or assessment_ref=?)
        """, (rs,i) -> {
          var receipt = read(rs.getBytes(1));
          require(hash(receipt).equals(rs.getString(2)), "CODELIST_RECEIPT_HASH");
          if ("ouf.codelist.receipt.v2".equals(receipt.path("contract").asText())
              || CodelistV2Contract.RECEIPT3.equals(receipt.path("contract").asText())) {
            var saved = JSON.createObjectNode();
            if (rs.getString(3) != null) {
              var published = read(rs.getBytes(3));
              CodelistV2Exchange.check(published,receipt,identities);
              saved.set("published",published);
            } else CodelistV2Exchange.negative(receipt);
            saved.set("receipt",receipt);
            return saved;
          }
          var result = CodelistVerification.response(receipt);
          if (rs.getString(3) != null) {
            var candidate = read(rs.getBytes(3));
            var descriptor = read(rs.getBytes(4));
            var rule = candidate.path("rule");
            var definition = descriptor.path("definition");
            require(hash(rule).equals(receipt.get("ruleHash").asText())
                && candidate.equals(new CodelistIndexPublication(descriptor, (ObjectNode) rule).candidate(receipt))
                && descriptor.path("valueMapRef").equals(rule.get("valueMapRef"))
                && descriptor.path("revisionId").equals(rule.at("/vocabulary/revisionId"))
                && descriptor.path("targetVocabulary").asText().equals(rule.at("/vocabulary/schemeIri").asText()
                    + "@" + rule.path("publicationSetId").asText())
                && descriptor.path("targetVocabulary").equals(definition.get("targetVocabulary"))
                && hash(definition).substring(7).equals(descriptor.path("definitionSha256").asText())
                && definition.path("indexRef").equals(rule.at("/vocabulary/indexRef"))
                && definition.path("indexHash").equals(rule.at("/vocabulary/indexHash")), "CODELIST_BINDING");
            result.set("candidate", candidate);
            result.set("descriptor", descriptor);
          }
          return result;
        }, tenant, pin, operation, assessment);
    if (rows.size() != 1) throw new RowModelRemote.Stale();
    var result = rows.getFirst();
    if (result.has("descriptor")) {
      var index = result.at("/descriptor/definition");
      indexes().manifest(tenant, index.get("indexRef").asText(), index.get("indexHash").asText());
    }
    return result;
  }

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

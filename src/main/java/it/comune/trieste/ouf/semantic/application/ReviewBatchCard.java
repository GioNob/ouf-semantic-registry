package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Prepare the exact OPEN rows before issuing any challenges. The SQL transition freezes these rows. */
@Component
public class ReviewBatchCard {
  static final int MAX_BYTES = 8 * 1024 * 1024;
  static final int HEADER_RESERVE = 64 * 1024;
  static final int ROW_RESERVE = 4 * 1024;

  private final JdbcClient db;
  private final ObjectMapper json;
  private final boolean live;

  ReviewBatchCard(JdbcClient db, ObjectMapper json,
      @org.springframework.beans.factory.annotation.Value("${ouf.semantic.row-model.live-catalog:false}") boolean live) {
    this.live = live;
    this.db = db;
    this.json = json;
  }

  public record Prepared(int size, String rows) {}

  boolean fitsAtAdd(UUID batch, UUID revision) {
    return project(batch, 1, revision, json.createArrayNode()) == 1;
  }

  public Prepared prepare(UUID batch, int cap) {
    while (true) {
      var rows = json.createArrayNode();
      int accepted = project(batch, cap, null, rows);
      if (accepted == rows.size()) {
        try {
          return new Prepared(accepted, json.writeValueAsString(rows));
        } catch (JsonProcessingException e) {
          throw new IllegalStateException("SEMANTIC_CARD_ENCODING_FAILED", e);
        }
      }
      // A dependency that moved to the remainder now needs an external warning.
      cap = accepted;
    }
  }

  private int project(UUID batch, int cap, UUID admissionRevision, ArrayNode rows) {
    // At ADD neither the final position nor any dependency's eventual membership/state is fixed.
    // Position 100 and UNDER_REVIEW are the widest values the submitted row can display.
    boolean admission = admissionRevision != null;
    return db.sql("""
        with selected as materialized (
          select i.*, case when :admission then 100 else row_number() over(order by i.added_at,i.revision_id) end pos
          from ouf_sem.review_batch_item i where i.review_batch_id=:id and (not :admission or i.revision_id=:revision)
          order by i.added_at,i.revision_id limit :cap
        )
        select jsonb_build_object(
          'position',s.pos,'revision_id',r.revision_id,'artifact_id',a.artifact_id,'semantic_id',a.semantic_id,
          'artifact_type',a.artifact_type,'namespace',a.namespace,'local_name',a.local_name,
          'owner_ref',a.owner_ref,'authority_ref',a.authority_ref,'revision_no',r.revision_no,
          'semantic_version',r.semantic_version,'row_version',r.row_version,'lifecycleStatus','UNDER_REVIEW',
          'label_json',r.label_json,'description_json',r.description_json,'definition_json',r.definition_json,
          'dependsOnPositions',(select coalesce(jsonb_agg(distinct t.pos order by t.pos),'[]')
            from ouf_sem.semantic_dependency d join ouf_sem.semantic_artifact dest on dest.semantic_id=d.target_semantic_id
            join selected t on t.artifact_id=dest.artifact_id where not :admission and d.source_revision_id=r.revision_id),
          'externalDependencies',(select coalesce(jsonb_agg(jsonb_build_object('semanticId',d.target_semantic_id,
              'state',case when :admission then 'UNDER_REVIEW' else latest.lifecycle_status end) order by d.target_semantic_id),'[]')
            from (select distinct target_semantic_id from ouf_sem.semantic_dependency where source_revision_id=r.revision_id) d
            left join ouf_sem.semantic_artifact dest on dest.semantic_id=d.target_semantic_id
            left join lateral (select lifecycle_status from ouf_sem.artifact_revision where artifact_id=dest.artifact_id
              order by revision_no desc limit 1) latest on true
            where :admission or (latest.lifecycle_status is not null
              and not exists(select from selected t where t.artifact_id=dest.artifact_id)
              and not exists(select from ouf_sem.artifact_active_revision x where x.artifact_id=dest.artifact_id)))
        ) as content, j.intent, ar.revision_no active_no,ar.semantic_version active_version,
          (select jsonb_build_object('term',d.binding->'csv'->'term',
                  'ordinal',d.binding#>'{request,target,ordinal}','profile',d.binding#>'{context,profile,profileId}')
           from ouf_sem.proposal_command_receipt c
           join ouf_sem.discovery_assessment d on d.assess_ref=cast(c.result_json->>'assessRef' as uuid)
           join ouf_sem.review_batch b on b.review_batch_id=s.review_batch_id
           where c.tenant_id=b.tenant_id and c.principal_id=b.principal_id and c.operation='ADOPT'
             and c.result_json->>'revisionId'=cast(r.revision_id as text) and d.analysis_id=b.context_ref
             and d.binding#>>'{csv,term,iri}'=a.semantic_id and d.verdict='FIT'
           order by d.created_at desc,d.assess_ref limit 1) csv_use,
          case when a.artifact_type='DATATYPE' then (
            select jsonb_build_object('semantic_version',prior.semantic_version,'definition_json',prior.definition_json,
              'label_json',prior.label_json,'description_json',prior.description_json)
            from ouf_sem.artifact_revision prior where prior.artifact_id=a.artifact_id
              and prior.revision_no<r.revision_no and prior.published_at is not null
            order by prior.revision_no desc limit 1
          ) end previous_datatype,
          %s as original_mirror, ra.snapshot_id, p.position previous_position,p.review_batch_id previous_batch,p.comment previous_comment,
          case when p.position is not null then jsonb_build_object('semantic_id',p.submitted_content->'semantic_id',
            'label_json',p.submitted_content->'label_json','description_json',p.submitted_content->'description_json',
            'definition_json',p.submitted_content->'definition_json') end previous
        from selected s join ouf_sem.artifact_revision r using(revision_id)
        join ouf_sem.semantic_artifact a on a.artifact_id=r.artifact_id
        left join ouf_sem.discovery_request j on j.request_id=s.request_id
        left join ouf_sem.revision_adoption ra on ra.revision_id=r.revision_id
        left join ouf_sem.artifact_active_revision active on active.artifact_id=a.artifact_id
        left join ouf_sem.artifact_revision ar on ar.revision_id=active.revision_id
        left join ouf_sem.review_batch_item p on p.review_batch_id=s.supersedes_batch_id and p.position=s.supersedes_position
        order by s.pos
        """.formatted(live ? "ouf_sem.original_mirror_definition(r.revision_id,r.definition_json)" : "false"))
        .param("id",batch).param("cap",cap).param("admission",admission)
        .param("revision",admissionRevision,java.sql.Types.OTHER).query(rs -> {
          long bytes = HEADER_RESERVE;
          try {
            while (rs.next()) {
              var row = (ObjectNode) json.readTree(rs.getString("content"));
              row.put("challengeId", UUID.randomUUID().toString());
              if (rs.getString("intent") != null) row.put("discoveryIntent", rs.getString("intent"));
              if (rs.getObject("snapshot_id") != null) {
                row.set("adoptionProvenance", row.path("definition_json").get("adoptionProvenance"));
                if (rs.getBoolean("original_mirror")) row.put("adoptionNote", CandidateAdoptionService.ORIGINAL_NOTE);
                row.putNull("replacesActiveRevision");
              }
              if (rs.getString("csv_use") != null) {
                var usage = json.readTree(rs.getString("csv_use"));
                var term = usage.path("term");
                var column = Integer.toString(usage.path("ordinal").asInt() + 1);
                var use = switch (term.path("role").asText()) {
                  case "ROW_CLASS" -> "Indica che cosa rappresenta ogni riga del CSV.";
                  case "LINK" -> "Collega la riga del CSV all'oggetto descritto nella colonna " + column + ".";
                  case "RANGE_CLASS" -> "Indica il tipo di oggetto collegato alla riga del CSV per la colonna " + column + ".";
                  default -> "Specifica il significato dei valori della colonna " + column + " del CSV.";
                };
                var meaning = term.at("/definition/text").asText();
                if (org.apache.jena.vocabulary.RDF.type.getURI().equals(term.at("/definition/predicate").asText()))
                  meaning = "La fonte indica solo il tipo " + meaning + ". Non fornisce una definizione descrittiva.";
                row.putObject("csvReview").put("definition", meaning)
                    .put("source", term.at("/definition/sourceRef").asText())
                    .put("use", use).put("profileId", usage.path("profile").asText())
                    .put("consequence", "Con l'approvazione il termine viene pubblicato e diventa disponibile anche alle altre pratiche.");
              }
              if (rs.getObject("active_no") != null) {
                row.putObject("replacesActiveRevision").put("revisionNo", rs.getInt("active_no"))
                    .put("semanticVersion", rs.getString("active_version"));
              }
              if ("DATATYPE".equals(row.path("artifact_type").asText())) {
                String previous = rs.getString("previous_datatype");
                var review = DatatypeReviewCard.build(row, previous == null ? null : json.readTree(previous));
                row.set("datatypeReview", json.valueToTree(review));
                row.set("validationFindings", json.valueToTree(review.get("avvisi")));
              }
              if (rs.getObject("previous_batch") != null) {
                row.putObject("supersedes").put("reviewBatchId", rs.getString("previous_batch"))
                    .put("position", rs.getInt("previous_position")).put("comment", rs.getString("previous_comment"))
                    .set("previous", json.readTree(rs.getString("previous")));
              }
              bytes += ROW_RESERVE + (long) json.writeValueAsBytes(row).length;
              if (admission) return bytes <= MAX_BYTES ? 1 : 0;
              rows.add(row);
              if (bytes > MAX_BYTES && rows.size() > 1) return rows.size() - 1;
            }
            return rows.size();
          } catch (JsonProcessingException e) {
            throw new IllegalStateException("SEMANTIC_CARD_ENCODING_FAILED", e);
          }
        });
  }
}

package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
public class ReviewBatchObservation {
  private final JdbcClient db;
  private final ObjectMapper json;
  private final ReviewBatchProperties config;
  private final GovernanceService governance;
  ReviewBatchObservation(JdbcClient db,ObjectMapper json,ReviewBatchProperties config,GovernanceService governance) {
    this.db=db;this.json=json;this.config=config;this.governance=governance;
  }
  public Map<String,Object> read(String tenant,String actor,String context,UUID id,int offset,String expected) {
    var sql="""
        select b.*,case when b.state='UNDER_REVIEW' and expires_at<=transaction_timestamp() then 'EXPIRED'
        else b.state end observed,(select s.review_batch_id from ouf_sem.review_batch s where s.resubmitted_from=b.review_batch_id) successor
        from ouf_sem.review_batch b where tenant_id=:t and principal_id=:a and
        """;
    var query=id!=null ? db.sql(sql+" review_batch_id=:id").param("id",id)
        : db.sql(sql+"""
          context_ref=:ctx and state<>'DISCARDED' order by case when state='COLLECTING' then 0
          when state='UNDER_REVIEW' and expires_at>transaction_timestamp() then 1 else 2 end,
          created_at desc,review_batch_id limit 1
          """).param("ctx",context);
    var rows=query.param("t",tenant).param("a",actor).query().listOfRows();
    if(rows.isEmpty() && id!=null) throw new ReviewBatchProblem("NOT_FOUND",Map.of("reviewBatchId",id));
    Map<String,Object> row=rows.isEmpty()?Map.of():rows.getFirst();
    UUID batch=(UUID)row.get("review_batch_id");
    String state=(String)row.getOrDefault("observed","NONE");
    Map<String,Object> out=new LinkedHashMap<>();
    out.put("kind","REVIEW_BATCH");
    if(batch!=null) out.put("reviewBatchId",batch);
    out.put("reviewContextRef",row.getOrDefault("context_ref",context));
    out.put("state",state);
    out.put("maxItems",config.maxItems());
    List<Map<String,Object>> items=batch==null?List.of():items(batch,state);
    var counts=emptyCounts();
    for(var item:items) {
      var key=switch((String)item.get("itemState")) {
        case "COLLECTED" -> "collected"; case "UNDER_REVIEW" -> "underReview"; case "PUBLISHED" -> "published";
        case "CHANGES_REQUESTED" -> "changesRequested"; case "REJECTED" -> "rejected"; case "EXPIRED" -> "expired";
        default -> "notReady";
      };
      counts.merge(key,1,Integer::sum);
    }
    out.put("counts",counts);
    out.put("itemCount",items.size());
    String action=switch(state) {
      case "COLLECTING" -> "SUBMIT_REVIEW"; case "UNDER_REVIEW" -> "WAIT_HUMAN_DECISION";
      case "DECIDED" -> counts.get("published")==items.size()?"NONE":"REVISE_ITEMS";
      case "EXPIRED" -> counts.get("expired")>0 && row.get("successor")==null?"RESUBMIT_REVIEW":"NONE";
      default -> "NONE";
    };
    out.put("allowedActions",List.of(action));
    if(row.get("expires_at") instanceof java.sql.Timestamp expires) {
      Map<String,Object> challenge=new LinkedHashMap<>();
      challenge.put("challengeId",batch);
      challenge.put("challengeStatus","UNDER_REVIEW".equals(state)?"OPEN":state);
      challenge.put("expiresAt",expires.toInstant().toString());
      governance.reviewUrl(batch).ifPresent(url->challenge.put("reviewUrl",url));
      out.put("currentChallenge",challenge);
    }
    if("UNDER_REVIEW".equals(state)) out.put("pollAfterSeconds",5);
    if(row.get("publication_set_id")!=null) out.put("publicationSetId",row.get("publication_set_id"));
    if(row.get("remaining_batch_id")!=null) {
      out.put("remainingBatchId",row.get("remaining_batch_id"));out.put("remainingCount",row.get("remaining_count"));
    }
    if(row.get("successor")!=null) out.put("successorBatchId",row.get("successor"));
    return page(out,items,offset,expected,json);
  }
  static Map<String,Integer> emptyCounts() {
    var counts=new LinkedHashMap<String,Integer>();
    for(String count:List.of("collected","underReview","published","changesRequested","rejected","expired","notReady")) counts.put(count,0);
    return counts;
  }
  static Map<String,Object> page(Map<String,Object> out,List<Map<String,Object>> items,int offset,String expected,ObjectMapper json) {
    out.put("items",items);
    String version;
    try {
      var bytes=json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsBytes(out);
      version=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch(com.fasterxml.jackson.core.JsonProcessingException | NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    out.put("version",version);
    if(version.equals(expected)) {
      out.keySet().retainAll(Set.of("version","state","allowedActions","pollAfterSeconds"));
      out.put("changed",false);
    } else {
      int end=Math.min(offset+10,items.size());
      out.put("items",items.subList(Math.min(offset,end),end));
      out.put("itemsOffset",offset);
      if(end<items.size()) out.put("nextItemsOffset",end);
    }
    return out;
  }
  // Drive the view by the complete member key even when statistics miss a new, large batch.
  // OFFSET 0 keeps PostgreSQL from flattening the parameterized lookup into the outer join.
  static final String ITEMS_SQL="""
        select m.revision_id,m.position,coalesce(cast(s.resubmission_readiness->m.revision_id::text->>'rowVersion' as bigint),
          i.row_version) row_version,m.expected_row_version,m.validation_run_id,
        coalesce(m.submitted_content->>'semantic_id',i.semantic_id) semantic_id,
        coalesce(m.submitted_content->>'artifact_type',i.artifact_type) artifact_type,
        m.request_id,
        m.outcome,m.comment,m.publication_set_id,m.submitted_content->>'semantic_version' semantic_version,
        case when s.resubmitted_from is null then i.reason else s.resubmission_readiness->m.revision_id::text->>'reason' end reason
        from ouf_sem.review_batch_item m
        cross join lateral (
          select row_version,semantic_id,artifact_type,reason from ouf_sem.review_batch_readiness ready
          where ready.review_batch_id=m.review_batch_id and ready.revision_id=m.revision_id
          offset 0
        ) i
        left join ouf_sem.review_batch s on s.resubmitted_from=m.review_batch_id
        where m.review_batch_id=:id order by m.position,m.added_at,m.revision_id
        """;

  private List<Map<String,Object>> items(UUID batch,String state) {
    return db.sql(ITEMS_SQL).param("id",batch).query((rs,n)->{
          Map<String,Object> item=new LinkedHashMap<>();
          if(rs.getObject("position")!=null) item.put("position",rs.getInt("position"));
          item.put("revisionId",rs.getObject("revision_id"));
          String reason=rs.getString("reason"), outcome=rs.getString("outcome");
          String status=switch(state) {
            case "COLLECTING" -> reason==null?"COLLECTED":"NOT_READY";
            case "EXPIRED" -> reason==null?"EXPIRED":"NOT_READY";
            case "DECIDED" -> "APPROVED".equals(outcome)?"PUBLISHED":outcome;
            default -> "UNDER_REVIEW";
          };
          item.put("rowVersion","DECIDED".equals(state)?rs.getLong("expected_row_version")+("PUBLISHED".equals(status)?0:1):rs.getLong("row_version"));
          if(!"NOT_READY".equals(status) && !"CHANGES_REQUESTED".equals(status) && !"REJECTED".equals(status))
            item.put("currentValidationRunId",rs.getObject("validation_run_id"));
          item.put("semanticId",rs.getString("semantic_id"));item.put("artifactType",rs.getString("artifact_type"));
          if(rs.getObject("request_id")!=null) item.put("discoveryRequestId",rs.getObject("request_id"));
          item.put("itemState",status);
          if("NOT_READY".equals(status)) item.put("notReadyReason",reason);
          if("PUBLISHED".equals(status)) item.put("publication",Map.of("publicationSetId",rs.getObject("publication_set_id"),
              "semanticVersion",rs.getString("semantic_version")));
          if(Set.of("REJECTED","CHANGES_REQUESTED").contains(status)) {
            Map<String,Object> feedback=new LinkedHashMap<>();feedback.put("decision",outcome);
            if(rs.getString("comment")!=null) feedback.put("comment",rs.getString("comment"));
            item.put("reviewFeedback",feedback);
          }
          return item;
        }).list();
  }
}

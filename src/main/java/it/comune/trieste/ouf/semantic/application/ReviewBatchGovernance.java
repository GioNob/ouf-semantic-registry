package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
public class ReviewBatchGovernance {
  private final JdbcClient db;
  private final ObjectMapper json;
  private final ReviewBatchLocks locks;
  private final GovernanceService governance;
  private final TermGovernanceRules termRules;
  ReviewBatchGovernance(JdbcClient db,ObjectMapper json,ReviewBatchLocks locks,GovernanceService governance,
      TermGovernanceRules termRules){
    this.db=db;this.json=json;this.locks=locks;this.governance=governance;this.termRules=termRules;
  }
  public boolean isBatch(UUID id,java.util.function.Supplier<String> tenant) {
    var matches=db.sql("""
        select b.tenant_id,b.review_batch_id from ouf_sem.review_batch b where b.review_batch_id=:id
        union all select b.tenant_id,b.review_batch_id from ouf_sem.review_batch_item i join ouf_sem.review_batch b using(review_batch_id)
          where i.challenge_id=:id
        """).param("id",id).query().listOfRows();
    if(matches.isEmpty()) return false;
    var owner=matches.getFirst();
    if(!tenant.get().equals(owner.get("tenant_id"))) throw new ReviewBatchProblem("NOT_FOUND",Map.of("reviewBatchId",id));
    return id.equals(owner.get("review_batch_id"));
  }
  public record Choice(int position,UUID revisionId,String decision,String comment){}
  public record Decision(String expectedContentHash,List<Choice> items) {}

  // Persist the decision's wire values in position order, independent of DTO
  // declaration order, mapper inclusion settings and presentation of the card.
  static String decisionDigest(Decision decision) {
    var values=RowModelJson.JSON.createArrayNode().add("review-decision-v1").add(decision.expectedContentHash());
    for(var choice:decision.items())
      values.addArray().add(choice.position()).add(choice.revisionId().toString()).add(choice.decision()).add(choice.comment());
    return SemanticReadService.definitionSha256(RowModelJson.canonical(values));
  }
  public Decision parse(JsonNode body) {
    var rows=body.path("items");
    if(body.size()!=2 || !body.path("expectedContentHash").isTextual() || !body.path("expectedContentHash").asText("").matches("[a-f0-9]{64}") ||
        !rows.isArray() || rows.isEmpty() || rows.size()>100) throw invalid();
    var choices=new ArrayList<Choice>();
    Set<Integer> positions=new HashSet<>();
    int bytes=0;
    for(JsonNode row:rows) {
      var pos=row.path("position");String outcome=row.path("decision").asText("");
      if(row.size()!=(row.has("comment")?4:3) || !pos.isIntegralNumber() || !pos.canConvertToInt() ||
          pos.intValue()<1 || !positions.add(pos.intValue()) || !Set.of("APPROVED","CHANGES_REQUESTED","REJECTED").contains(outcome)) throw invalid();
      String value=row.path("revisionId").asText("");
      UUID revision;
      try {revision=UUID.fromString(value);} catch(IllegalArgumentException e){throw invalid();}
      if(!revision.toString().equalsIgnoreCase(value)) throw invalid();
      String comment=row.path("comment").textValue();
      if(row.has("comment") && (comment==null || comment.codePointCount(0,comment.length())>500 ||
          comment.codePoints().anyMatch(Character::isISOControl) || !StandardCharsets.UTF_8.newEncoder().canEncode(comment))) throw invalid();
      if("CHANGES_REQUESTED".equals(outcome) && (comment==null || comment.codePoints()
          .filter(cp->!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)).count()<10)) throw invalid();
      if(comment!=null) bytes+=comment.getBytes(StandardCharsets.UTF_8).length;
      choices.add(new Choice(pos.intValue(),revision,outcome,comment));
    }
    if(bytes>32768) throw invalid();
    choices.sort(Comparator.comparingInt(Choice::position));
    return new Decision(body.get("expectedContentHash").textValue(),List.copyOf(choices));
  }
  private static IllegalArgumentException invalid(){return new IllegalArgumentException("SEM_REQUEST_INVALID");}

  @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
  public Map<String,Object> card(UUID id) {
    var head=db.sql("""
        select review_batch_id challenge_id,content_hash target_content_hash,created_at,expires_at,case
          when state='UNDER_REVIEW' and expires_at<=transaction_timestamp() then 'EXPIRED'
          when state='UNDER_REVIEW' then 'OPEN' else state end status
        from ouf_sem.review_batch where review_batch_id=:id and submitted_at is not null
        """).param("id",id).query().listOfRows().stream().findFirst()
        .orElseThrow(()->new NoSuchElementException("APPROVAL_CHALLENGE_NOT_FOUND"));
    var rows=db.sql("""
        select i.submitted_content::text snapshot,i.outcome,i.comment,i.publication_set_id,r.lifecycle_status
        from ouf_sem.review_batch_item i join ouf_sem.artifact_revision r using(revision_id)
        where i.review_batch_id=:id order by i.position
        """).param("id",id).query((rs,n)->{
          var item=decode(rs.getString("snapshot"));
          item.put("lifecycleStatus",rs.getString("lifecycle_status"));
          if(rs.getString("outcome")!=null) {
            item.put("decision",rs.getString("outcome"));
            if(rs.getString("comment")!=null) item.put("comment",rs.getString("comment"));
            if(rs.getObject("publication_set_id")!=null) item.put("publicationSetId",rs.getObject("publication_set_id"));
          }
          return item;
        }).list();
    var out=new LinkedHashMap<>(head);
    for(String field:List.of("created_at","expires_at"))
      out.put(field,((java.sql.Timestamp)head.get(field)).toInstant().toString());
    out.put("kind","REVIEW_BATCH");out.put("itemCount",rows.size());out.put("items",rows);
    out.put("trustedApprovalRef","ths://semantic-approval-challenges/"+id);out.put("humanAuthorityRequired",true);
    governance.reviewUrl(id).ifPresent(url->out.put("reviewUrl",url));
    return out;
  }
  private Map<String,Object> decode(String value) {
    try{return json.readValue(value,new TypeReference<LinkedHashMap<String,Object>>(){});}
    catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException("SEMANTIC_CARD_DECODE_FAILED",e);}
  }
  @Transactional
  public void rejectPublish(UUID id) {
    var row=db.sql("""
        select b.review_batch_id from ouf_sem.review_batch b where b.review_batch_id=:id or exists
        (select from ouf_sem.review_batch_item i where i.review_batch_id=b.review_batch_id and i.challenge_id=:id)
        for update
        """).param("id",id).query(UUID.class).optional();
    if(row.isPresent()) {
      locks.lockMembers(row.get());locks.expire(row.get());
      throw new ReviewBatchProblem("DECISION_REQUIRED",Map.of("reviewBatchId",row.get()));
    }
  }
  @Transactional(timeout=10, noRollbackFor = TermGovernanceRules.PreWriteRejection.class)
  public Map<String,Object> decide(UUID id,Decision decision,String actor,String type,String auth,String correlation) {
    if(!"HUMAN".equals(type)) throw new GovernanceService.Forbidden("SEM_HUMAN_REQUIRED");
    String payload,digest;
    try {
      payload=json.writeValueAsString(decision.items());
      digest=decisionDigest(decision);
    } catch(Exception e){throw new IllegalStateException("SEMANTIC_DECISION_ENCODING_FAILED",e);}
    var batch=db.sql("select * from ouf_sem.review_batch where review_batch_id=:id for update")
        .param("id",id).query().singleRow();
    if("DECIDED".equals(batch.get("state"))) {
      if(actor.equals(batch.get("decided_by_subject")) && digest.equals(batch.get("decision_request_hash"))) return response(id);
      throw new ReviewBatchProblem("ALREADY_DECIDED",Map.of("reviewBatchId",id));
    }
    if(Boolean.TRUE.equals(batch.get("require_complete")) &&
        decision.items().stream().map(Choice::decision).distinct().limit(2).count()>1)
      throw new ReviewBatchProblem("UNITARY_DECISION_REQUIRED",Map.of("reviewBatchId",id));
    locks.lockMembers(id);locks.lockChallenges(id);
    if(!"UNDER_REVIEW".equals(batch.get("state")) || locks.expire(id)) throw new GovernanceService.Conflict("APPROVAL_CHALLENGE_NOT_OPEN");
    if(!decision.expectedContentHash().equals(batch.get("content_hash"))) throw new ReviewBatchProblem("STALE_CARD",Map.of("reviewBatchId",id));
    var entries=db.sql("""
        select i.position,i.revision_id,c.status,r.lifecycle_status,(r.content_hash=c.target_content_hash
          and c.target_content_hash=encode(public.digest(convert_to(r.label_json::text||r.description_json::text||
            r.definition_json::text,'UTF8'),'sha256'),'hex')) bound
        from ouf_sem.review_batch_item i join ouf_sem.approval_challenge c using(challenge_id)
        join ouf_sem.artifact_revision r on r.revision_id=i.revision_id where review_batch_id=:id order by i.position
        """).param("id",id).query().listOfRows();
    if(entries.size()!=decision.items().size()) throw invalid();
    for(int n=0;n<entries.size();n++) {
      var entry=entries.get(n);var choice=decision.items().get(n);
      if(choice.position()!=(Integer)entry.get("position") || !choice.revisionId().equals(entry.get("revision_id"))) throw invalid();
      if(!"OPEN".equals(entry.get("status")) || !"UNDER_REVIEW".equals(entry.get("lifecycle_status")) ||
          !Boolean.TRUE.equals(entry.get("bound"))) throw new GovernanceService.Conflict("APPROVAL_CHALLENGE_NOT_OPEN");
    }
    var approved=decision.items().stream().filter(choice -> "APPROVED".equals(choice.decision()))
        .map(Choice::revisionId).toList();
    if(!approved.isEmpty())
      ReviewBatchService.requireWholeEnums(db,id,(i,revision)->approved.contains(revision));
    var incompatible=db.sql("""
        with choices as (select * from jsonb_to_recordset(cast(:payload as jsonb)) as x(position int,decision text))
        select distinct i.position,other.position as "dependsOnPosition" from ouf_sem.review_batch_item i
        join choices src using(position) join ouf_sem.semantic_dependency d on d.source_revision_id=i.revision_id
        join ouf_sem.semantic_artifact target on target.semantic_id=d.target_semantic_id
        join ouf_sem.review_batch_item t on t.artifact_id=target.artifact_id and t.review_batch_id=i.review_batch_id
        join choices other on other.position=t.position where i.review_batch_id=:id and src.decision='APPROVED'
        and other.decision<>'APPROVED' order by 1,2
        """).param("id",id).param("payload",payload).query().listOfRows();
    if(!incompatible.isEmpty()) throw new ReviewBatchProblem("DEPENDENCY_NOT_APPROVED",Map.of("reviewBatchId",id,"items",incompatible));
    termRules.requirePublishable(approved);
    termRules.requireReviewedReferences(id,approved);
    boolean applied=db.sql("select ouf_sem.decide_review_batch(:id,cast(:payload as jsonb),:hash,:actor,:auth,:cor)")
        .param("id",id).param("payload",payload).param("hash",digest).param("actor",actor).param("auth",auth)
        .param("cor",correlation).query(Boolean.class).single();
    if(!applied){locks.expire(id);throw new GovernanceService.Conflict("APPROVAL_CHALLENGE_NOT_OPEN");}
    return response(id);
  }
  private Map<String,Object> response(UUID id) {
    var rows=db.sql("""
        select position,revision_id,outcome,publication_set_id,submitted_content->>'semantic_id' semantic_id,submitted_content->>'semantic_version' version
        from ouf_sem.review_batch_item where review_batch_id=:id order by position
        """).param("id",id).query().listOfRows();
    var counts=new LinkedHashMap<>(Map.of("approved",0,"published",0,"changesRequested",0,"rejected",0));
    List<Map<String,Object>> items=new ArrayList<>();
    for(var row:rows) {
      String outcome=(String)row.get("outcome");
      var item=new LinkedHashMap<String,Object>();
      item.put("position",row.get("position"));item.put("revisionId",row.get("revision_id"));item.put("decision",outcome);
      if("APPROVED".equals(outcome)) {
        counts.merge("approved",1,Integer::sum);
        item.put("publication",Map.of("publicationSetId",row.get("publication_set_id"),"semanticVersion",row.get("version"),
            "semanticId",row.get("semantic_id"),"revisionId",row.get("revision_id")));
      }
      counts.merge(switch(outcome){case "APPROVED"->"published";case "REJECTED"->"rejected";default->"changesRequested";},1,Integer::sum);
      items.add(item);
    }
    var out=new LinkedHashMap<String,Object>(Map.of("reviewBatchId",id,"state","DECIDED","counts",counts,"items",items));
    db.sql("""
        select s.publication_set_id,s.checksum from ouf_sem.semantic_publication_set s join ouf_sem.review_batch b
        using(publication_set_id) where b.review_batch_id=:id
        """).param("id",id).query().listOfRows().forEach(s->{out.put("publicationSetId",s.get("publication_set_id"));out.put("manifestHash",s.get("checksum"));});
    return out;
  }
}

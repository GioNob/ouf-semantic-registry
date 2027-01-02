package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Review;
import it.comune.trieste.ouf.semantic.api.ProposalCommandApi.Item;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class ReviewBatchService {
  static final int MAX_SEMANTIC_ID_CODE_POINTS = 1024;
  static final int MAX_SEMANTIC_VERSION_CODE_POINTS = 128;
  private final JdbcClient db;
  private final ReviewBatchLocks locks;
  private final ReviewBatchProperties config;
  private final ReviewBatchCard cards;
  private final ReviewBatchObservation observations;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private ReferenceRevisions references;
  ReviewBatchService(JdbcClient db,ReviewBatchLocks locks,ReviewBatchProperties config,ReviewBatchCard cards,
      ReviewBatchObservation observations) {
    this.observations=observations;
    this.cards=cards;
    this.db=db;this.locks=locks;this.config=config;
  }
  UUID command(String tenant,String actor,Review request,String correlation) {
    return switch(request.batchAction()) {
      case "ADD","REMOVE" -> collect(tenant,actor,request,correlation);
      case "SUBMIT","RESUBMIT" -> submit(tenant,actor,request,correlation);
      default -> throw new IllegalArgumentException("SEM_REQUEST_INVALID");
    };
  }
  private UUID collect(String tenant,String actor,Review cmd,String correlation) {
    var item=cmd.item();
    UUID revision=item.revisionId();
    boolean add="ADD".equals(cmd.batchAction());
    var locked=locks.revision(revision,tenant,actor,cmd.reviewContextRef(),add);
    UUID id=locked.destination();
    if(!add) {
      if(id==null) throw new ReviewBatchProblem("NOT_FOUND",Map.of());
      locks.remove(id,revision,actor,correlation);
      return id;
    }
    var row=db.sql("""
        select r.artifact_id,r.created_by_subject,r.lifecycle_status,r.row_version,a.artifact_type,char_length(a.semantic_id) id_length,
        coalesce(char_length(r.semantic_version),0) version_length,
        exists(select from ouf_sem.validation_run v where v.validation_run_id=:v and v.revision_id=r.revision_id
        and v.validated_row_version=r.row_version and v.status='PASS' and v.error_count=0
        and v.validated_content_hash=encode(public.digest(convert_to(r.label_json::text||r.description_json::text||
        r.definition_json::text,'UTF8'),'sha256'),'hex')) valid
        from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id) where r.revision_id=:r
        """).param("r",revision).param("v",item.validationRunId()).query().listOfRows().stream().findFirst();
    var draft=row.orElseThrow(()->new NoSuchElementException("REVISION_NOT_FOUND"));
    if(!actor.equals(draft.get("created_by_subject"))) throw new ReviewBatchProblem("ITEM_NOT_OWNED",Map.of());
    if(locked.member()!=null) {
      var parent=db.sql("select state,tenant_id,principal_id from ouf_sem.review_batch where review_batch_id=:id")
          .param("id",locked.member()).query().singleRow();
      if(!tenant.equals(parent.get("tenant_id")) || !actor.equals(parent.get("principal_id")))
        throw new ReviewBatchProblem("ITEM_NOT_OWNED",Map.of());
      if("UNDER_REVIEW".equals(parent.get("state"))) throw new ReviewBatchProblem("ITEM_UNDER_REVIEW",
          Map.of("revisionId",revision,"reviewBatchId",locked.member()));
    }
    if(!"DRAFT".equals(draft.get("lifecycle_status")) || !item.expectedRowVersion().equals(draft.get("row_version")))
      throw new GovernanceService.Conflict("DRAFT_VERSION_CONFLICT");
    if(!Boolean.TRUE.equals(draft.get("valid"))) throw new GovernanceService.Conflict("CURRENT_GREEN_VALIDATION_REQUIRED");
    boolean supported=Set.of("CLASS","PROPERTY","RELATIONSHIP","CONCEPT","VOCABULARY","DATATYPE").contains(draft.get("artifact_type"));
    String artifactType=(String)draft.get("artifact_type");
    if(!supported) throw unsupported(item,artifactType,"ARTIFACT_TYPE");
    if((Integer)draft.get("id_length")>MAX_SEMANTIC_ID_CODE_POINTS)
      throw unsupported(item,artifactType,"SEMANTIC_ID_TOO_LONG");
    if((Integer)draft.get("version_length")>MAX_SEMANTIC_VERSION_CODE_POINTS)
      throw unsupported(item,artifactType,"SEMANTIC_VERSION_TOO_LONG");
    if(db.sql("""
        select exists(select from ouf_sem.review_batch_item where review_batch_id=:id and artifact_id=:a and revision_id<>:r)
        """).param("id",id).param("a",draft.get("artifact_id")).param("r",revision).query(Boolean.class).single())
      throw new ReviewBatchProblem("ITEM_DUPLICATE_ARTIFACT",Map.of("revisionId",revision,"reviewBatchId",id));
    if(!id.equals(locked.member())) {
      if(db.sql("select count(*) from ouf_sem.review_batch_item where review_batch_id=:id").param("id",id)
          .query(Integer.class).single()>=config.maxCollectingItems())
        throw new ReviewBatchProblem("COLLECTING_LIMIT",Map.of("reviewBatchId",id,"reviewContextRef",cmd.reviewContextRef()));
      if(locked.member()!=null) {
        locks.remove(locked.member(),revision,actor,correlation);
        db.sql("""
            insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,correlation_id,detail_json)
            values(gen_random_uuid(),'SEMANTIC_REVIEW_BATCH_ITEM_MOVED',:a,'REVISION',cast(:r as text),:c,
              jsonb_build_object('fromBatchId',cast(:old as uuid),'reviewBatchId',cast(:id as uuid)))
            """).param("a",actor).param("r",revision).param("c",correlation).param("old",locked.member()).param("id",id).update();
      }
    }
    db.sql("""
        with receipts as (
          select distinct cast(result_json->>'requestId' as uuid) request_id
          from ouf_sem.proposal_command_receipt
          where tenant_id=:t and principal_id=:actor and operation='ADOPT' and result_json->>'revisionId'=cast(:r as text)
        ), contextual as (
          select r.request_id from receipts r where exists (
            select from ouf_sem.review_batch_item linked join ouf_sem.review_batch b using(review_batch_id)
            where linked.request_id=r.request_id and b.tenant_id=:t and b.principal_id=:actor and b.context_ref=:ctx)
        ), origin as (
          select coalesce((select request_id from ouf_sem.review_batch_item where review_batch_id=:id and revision_id=:r),
            (select (array_agg(request_id))[1] from contextual having count(*)=1),
            (select (array_agg(request_id))[1] from receipts having count(*)=1)) request_id
        ), previous as (select review_batch_id from ouf_sem.review_batch where tenant_id=:t and principal_id=:actor
          and context_ref=:ctx and state='DECIDED' order by decided_at desc,review_batch_id limit 1),
        matching as (select i.review_batch_id,i.position,i.revision_id=:r same_revision
          from previous join ouf_sem.review_batch_item i using(review_batch_id)
          where i.outcome='CHANGES_REQUESTED' and (i.revision_id=:r or i.request_id=(select request_id from origin))),
        prior as (select review_batch_id,min(position) position from matching
          where same_revision or not exists(select from matching where same_revision)
          group by review_batch_id having count(*)=1)
        insert into ouf_sem.review_batch_item(review_batch_id,revision_id,artifact_id,expected_row_version,validation_run_id,
          request_id,supersedes_batch_id,supersedes_position)
        values(:id,:r,:art,:ver,:v,(select request_id from origin),(select review_batch_id from prior),(select position from prior))
        on conflict(review_batch_id,revision_id) do update set expected_row_version=excluded.expected_row_version,
          validation_run_id=excluded.validation_run_id,request_id=excluded.request_id,supersedes_batch_id=excluded.supersedes_batch_id,
          supersedes_position=excluded.supersedes_position
        """).param("id",id).param("r",revision).param("art",draft.get("artifact_id")).param("ver",item.expectedRowVersion())
        .param("v",item.validationRunId()).param("t",tenant).param("actor",actor).param("ctx",cmd.reviewContextRef()).update();
    // Project the upserted links in the command transaction. Rejection also rolls back a move or refresh.
    if(!cards.fitsAtAdd(id,revision)) throw unsupported(item,artifactType,"CARD_ROW_TOO_LARGE");
    return id;
  }
  private ReviewBatchProblem unsupported(Item item,String artifactType,String reason) {
    return new ReviewBatchProblem("ITEM_TYPE_UNSUPPORTED",Map.of("revisionId",item.revisionId(),
        "expectedRowVersion",item.expectedRowVersion(),"validationRunId",item.validationRunId(),
        "artifactType",artifactType,"reason",reason));
  }
  private void transferCollected(UUID expired,UUID successor,ReviewBatchLocks.Resubmission locked,String actor,String correlation) {
    db.sql("""
        with moved as (
          delete from ouf_sem.review_batch_item live using ouf_sem.review_batch_readiness original
          where original.review_batch_id=:old and original.reason is null and live.review_batch_id in (:collections)
          and live.revision_id in (:revisions) and live.revision_id=original.revision_id returning live.review_batch_id,live.revision_id)
        insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,correlation_id,detail_json)
        select gen_random_uuid(),'SEMANTIC_REVIEW_BATCH_ITEM_REMOVED',:a,'REVISION',revision_id::text,:cor,
          jsonb_build_object('reviewBatchId',review_batch_id,'toBatchId',cast(:next as uuid)) from moved
        """).param("old",expired).param("next",successor).param("collections",locked.collections()).param("revisions",locked.revisions())
        .param("a",actor).param("cor",correlation).update();
    db.sql("""
        update ouf_sem.review_batch b set state='DISCARDED' where b.review_batch_id in (:ids) and b.state='COLLECTING'
        and not exists(select from ouf_sem.review_batch_item i where i.review_batch_id=b.review_batch_id)
        """).param("ids",locked.collections()).update();
  }
  // Members are locked. Use the same order as the card and submit_review_batch, including ties.
  // For a resubmission the original card, not a subsequently edited draft, defines the group.
  static void requireWholeEnums(JdbcClient db, UUID batch, java.util.function.BiPredicate<Integer,UUID> selected) {
    var members=db.sql("""
        select i.revision_id,a.artifact_type,case when a.origin_kind='OUF' then
          case when a.artifact_type='VOCABULARY' then a.semantic_id
               when a.artifact_type in ('PROPERTY','CONCEPT') then
                 coalesce(i.submitted_content->'definition_json',r.definition_json)->>'vocabularyRef'
          end end scheme
        from ouf_sem.review_batch_item i join ouf_sem.artifact_revision r using(revision_id)
        join ouf_sem.semantic_artifact a on a.artifact_id=i.artifact_id
        where i.review_batch_id=:id order by i.added_at,i.revision_id
        """).param("id",batch).query().listOfRows();
    var groups=new HashMap<String,Boolean>();
    var vocabularies=new HashSet<String>();
    var entries=new HashSet<String>();
    for(int i=0;i<members.size();i++) {
      var member=members.get(i);
      if(!(member.get("scheme") instanceof String scheme)) continue;
      boolean included=selected.test(i,(UUID)member.get("revision_id"));
      if(included && "VOCABULARY".equals(member.get("artifact_type"))) vocabularies.add(scheme);
      if(included && "CONCEPT".equals(member.get("artifact_type"))) entries.add(scheme);
      var prior=groups.putIfAbsent(scheme,included);
      if(prior!=null && prior!=included)
        throw new ReviewBatchProblem("ENUM_INCOMPLETE",Map.of("reviewBatchId",batch));
    }
    vocabularies.removeAll(entries);
    if(!vocabularies.isEmpty()) {
      // A revision of an existing vocabulary can retain its already published entries.
      var available=db.sql("""
          select distinct r.definition_json->>'vocabularyRef'
          """ + SemanticReadService.SEARCH_JOINS + """
          where a.artifact_type='CONCEPT' and r.lifecycle_status='ACTIVE'
            and r.definition_json->>'vocabularyRef' in (:schemes) and
          """ + SemanticReadService.CURRENT_PUBLISHED)
          .param("schemes",vocabularies).query(String.class).list();
      if(!available.containsAll(vocabularies))
        throw new ReviewBatchProblem("ENUM_INCOMPLETE",Map.of("reviewBatchId",batch));
    }
  }

  // Compare the ADD triples, independent of order. Positions belong to the submitted card.
  static void checkManifest(Review cmd,List<Item> actual,boolean stale) {
    var missing=new LinkedHashSet<>(cmd.expectedItems());
    var extra=new ArrayList<Item>();
    for(var item:actual) if(!missing.remove(item)) extra.add(item);
    if(stale || !missing.isEmpty() || !extra.isEmpty())
      throw new ReviewBatchProblem("CHANGED",Map.of("reviewBatchId",cmd.reviewBatchId(),
          "missingItems",List.copyOf(missing),"extraItems",extra,"versionChanged",stale));
  }

  private void checkCollection(String tenant,String actor,Review cmd,UUID collection) {
    if(cmd.expectedItems()==null) return;
    var actual=db.sql("""
        select revision_id,expected_row_version,validation_run_id from ouf_sem.review_batch_item
        where review_batch_id=:id order by added_at,revision_id
        """).param("id",collection).query((rs,n)->new Item(rs.getObject(1,UUID.class),rs.getLong(2),
            rs.getObject(3,UUID.class))).list();
    boolean stale=cmd.expectedBatchVersion()!=null && !cmd.expectedBatchVersion().textValue().equals(
        observations.read(tenant,actor,null,cmd.reviewBatchId(),0,null).get("version"));
    checkManifest(cmd,actual,stale);
  }

  private UUID submit(String tenant,String actor,Review cmd,String correlation) {
    UUID id=cmd.reviewBatchId();
    boolean resubmit="RESUBMIT".equals(cmd.batchAction());
    ReviewBatchLocks.Resubmission locked=null;
    if(resubmit) {
      boolean own=db.sql("select exists(select from ouf_sem.review_batch where review_batch_id=:id and tenant_id=:t and principal_id=:a)")
          .param("id",id).param("t",tenant).param("a",actor).query(Boolean.class).single();
      if(!own) throw new ReviewBatchProblem("NOT_FOUND",Map.of("reviewBatchId",id));
      locked=locks.lockResubmission(id,tenant,actor);
    }
    var parent=db.sql("""
        select state,context_ref,require_complete from ouf_sem.review_batch where review_batch_id=:id and tenant_id=:t and principal_id=:a for update
        """).param("id",id).param("t",tenant).param("a",actor).query().listOfRows().stream().findFirst()
        .orElseThrow(()->new ReviewBatchProblem("NOT_FOUND",Map.of("reviewBatchId",cmd.reviewBatchId())));
    var state=(String)parent.get("state");
    int memberCount=resubmit?locked.revisions().size():("COLLECTING".equals(state) || "UNDER_REVIEW".equals(state)?locks.lockMembers(id):0);
    if((!resubmit || locked.expiryDue()) && locks.expire(id)) state="EXPIRED";
    if(!cmd.reviewContextRef().equals(parent.get("context_ref")) || !(resubmit?"EXPIRED":"COLLECTING").equals(state))
      throw new ReviewBatchProblem("NOT_COLLECTING",Map.of("reviewBatchId",id,"state",state));
    boolean complete=Boolean.TRUE.equals(parent.get("require_complete")) ||
        cmd.requireComplete()!=null && cmd.requireComplete().booleanValue();
    checkCollection(tenant,actor,cmd,id);
    if(!resubmit && memberCount==0) throw new ReviewBatchProblem("EMPTY",Map.of("reviewBatchId",id));
    if(resubmit) {
      var successor=db.sql("select review_batch_id from ouf_sem.review_batch where resubmitted_from=:id")
          .param("id",id).query(UUID.class).optional();
      if(successor.isPresent()) throw new ReviewBatchProblem("ALREADY_RESUBMITTED",Map.of("reviewBatchId",id,"successorBatchId",successor.get()));
      if(memberCount==0) {
        if(cmd.expectedItems()!=null) checkManifest(cmd,List.of(),false);
        throw new ReviewBatchProblem("EMPTY",Map.of("reviewBatchId",id));
      }
      UUID next=db.sql("""
          insert into ouf_sem.review_batch(tenant_id,principal_id,context_ref,resubmitted_from,resubmission_readiness)
          select :t,:a,:c,:id,jsonb_object_agg(revision_id::text,jsonb_build_object('rowVersion',row_version,'reason',reason))
          from ouf_sem.review_batch_readiness where review_batch_id=:id returning review_batch_id
          """).param("t",tenant).param("a",actor).param("c",cmd.reviewContextRef()).param("id",id).query(UUID.class).single();
      if(!locked.collections().isEmpty()) transferCollected(id,next,locked,actor,correlation);
      int n=db.sql("""
          insert into ouf_sem.review_batch_item(review_batch_id,revision_id,artifact_id,added_at,expected_row_version,
            validation_run_id,request_id,supersedes_batch_id,supersedes_position)
          select :next,revision_id,artifact_id,added_at,expected_row_version,validation_run_id,request_id,supersedes_batch_id,supersedes_position
          from ouf_sem.review_batch_readiness where review_batch_id=:id and revision_id in (:revisions) and reason is null
          """).param("id",id).param("next",next).param("revisions",locked.revisions()).update();
      var ready=db.sql("select revision_id from ouf_sem.review_batch_item where review_batch_id=:id")
          .param("id",next).query(UUID.class).set();
      if(cmd.expectedItems()!=null && n!=cmd.expectedItems().size())
        checkManifest(cmd,cmd.expectedItems().stream().filter(i->ready.contains(i.revisionId())).toList(),false);
      if(complete && n!=db.sql("select count(*) from ouf_sem.review_batch_item where review_batch_id=:id")
          .param("id",id).query(Integer.class).single())
        throw new ReviewBatchProblem("ITEMS_NOT_READY",Map.of("reviewBatchId",id));
      if(n==0) throw new ReviewBatchProblem("EMPTY",Map.of("reviewBatchId",id));
      requireWholeEnums(db,id,(i,revision)->ready.contains(revision));
      memberCount=n;
      id=next;
    }
    var prepared=cards.prepare(id,resubmit?100:config.maxItems());
    if (references!=null) {
      var submitted=db.sql("""
          select revision_id from ouf_sem.review_batch_item
          where review_batch_id=:id order by added_at,revision_id limit :cap
          """).param("id",id).param("cap",prepared.size()).query(UUID.class).list();
      if (!submitted.isEmpty()) references.verify(submitted);
    }
    if((complete || cmd.expectedItems()!=null) && prepared.size()!=memberCount)
      throw new ReviewBatchProblem("TOO_LARGE",Map.of("reviewBatchId",cmd.reviewBatchId(),
          "itemCount",memberCount,"fittingItemCount",prepared.size()));
    if(prepared.size()<memberCount) requireWholeEnums(db,id,(i,revision)->i<prepared.size());
    var failures=db.sql("""
        select revision_id as "revisionId",reason,row_version as "rowVersion" from
        (select * from ouf_sem.review_batch_readiness where review_batch_id=:id order by added_at,revision_id limit :cap) selected
        where reason is not null order by added_at,revision_id
        """).param("id",id).param("cap",prepared.size()).query().listOfRows();
    if(!failures.isEmpty()) throw new ReviewBatchProblem("ITEMS_NOT_READY",Map.of("reviewBatchId",id,
        "reviewContextRef",cmd.reviewContextRef(),"items",failures));
    db.sql("select ouf_sem.submit_review_batch(:id,cast(:rows as jsonb),cast(:ttl as interval),:a,:cor,:complete)")
        .param("complete",complete)
        .param("id",id).param("rows",prepared.rows()).param("ttl",config.challengeTtl().toMillis()+" milliseconds")
        .param("a",actor).param("cor",correlation).query().singleRow();
    return id;
  }
}

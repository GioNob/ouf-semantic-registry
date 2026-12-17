package it.comune.trieste.ouf.semantic.application;

import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class ReviewBatchLocks {
  private final JdbcClient db;
  private final TransactionTemplate separate;
  ReviewBatchLocks(JdbcClient db, PlatformTransactionManager manager) {
    this.db=db;
    separate=new TransactionTemplate(manager);
    separate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }
  UUID membership(UUID revision) {
    return db.sql("select review_batch_id from ouf_sem.review_batch_item where revision_id=:r and live")
        .param("r",revision).query(UUID.class).optional().orElse(null);
  }
  UUID collecting(String tenant,String actor,String context) {
    return db.sql("""
        select review_batch_id from ouf_sem.review_batch where tenant_id=:t and principal_id=:a
        and context_ref=:c and state='COLLECTING'
        """).param("t",tenant).param("a",actor).param("c",context).query(UUID.class).optional().orElse(null);
  }
  record Locked(UUID member,UUID destination) {}

  // A savepoint releases *all* locks from the obsolete lookup before retrying.
  Locked revision(UUID revision,String tenant,String actor,String context,boolean create) {
    return revision(revision,tenant,actor,context,create,()->{});
  }

  Locked revision(UUID revision,String tenant,String actor,String context,boolean create,Runnable beforeExpiry) {
    var tx=TransactionAspectSupport.currentTransactionStatus();
    for(int attempt=0;attempt<2;attempt++) {
      Object mark=tx.createSavepoint();
      UUID source=membership(revision);
      UUID destination=context==null?null:collecting(tenant,actor,context);
      var parents=new ArrayList<UUID>();
      if(source!=null) parents.add(source);
      if(destination!=null) parents.add(destination);
      if(!parents.isEmpty()) db.sql("""
          select review_batch_id from ouf_sem.review_batch where review_batch_id in (:ids)
          order by review_batch_id for update
          """).param("ids",parents).query(UUID.class).list();
      if(create && destination==null) destination=db.sql("""
          insert into ouf_sem.review_batch(tenant_id,principal_id,context_ref) values(:t,:a,:c)
          on conflict do nothing returning review_batch_id
          """).param("t",tenant).param("a",actor).param("c",context).query(UUID.class).optional().orElse(null);
      if(source!=null && db.sql("select state='UNDER_REVIEW' from ouf_sem.review_batch where review_batch_id=:id")
          .param("id",source).query(Boolean.class).single()) lockMembers(source);
      db.sql("select revision_id from ouf_sem.artifact_revision where revision_id=:r for update")
          .param("r",revision).query(UUID.class).optional();
      if(Objects.equals(source,membership(revision)) && (context==null ||
          Objects.equals(destination,collecting(tenant,actor,context)) && (!create || destination!=null))) {
        tx.releaseSavepoint(mark);
        beforeExpiry.run();
        if(source!=null && expire(source)) source=null;
        return new Locked(source,destination);
      }
      tx.rollbackToSavepoint(mark);
      tx.releaseSavepoint(mark);
    }
    throw new GovernanceService.Conflict("DRAFT_VERSION_CONFLICT");
  }

  private record Candidate(UUID revision,UUID collection) {}
  record Resubmission(List<UUID> revisions,List<UUID> collections,boolean expiryDue) {}

  private List<Candidate> candidates(UUID id,String tenant,String actor) {
    return db.sql("""
        select i.revision_id,owner.review_batch_id collection
        from ouf_sem.review_batch_readiness i join ouf_sem.review_batch b using(review_batch_id)
        join ouf_sem.artifact_revision r on r.revision_id=i.revision_id
        left join ouf_sem.review_batch_item live on live.revision_id=i.revision_id and live.live
        left join ouf_sem.review_batch owner on owner.review_batch_id=live.review_batch_id and owner.state='COLLECTING'
        where b.review_batch_id=:id and b.tenant_id=:t and b.principal_id=:a
          and (b.state='EXPIRED' or b.state='UNDER_REVIEW' and b.expires_at<=clock_timestamp())
          and (i.reason is null or b.state='UNDER_REVIEW' and i.live and r.lifecycle_status='UNDER_REVIEW')
        order by i.revision_id
        """).param("id",id).param("t",tenant).param("a",actor)
        .query((rs,n)->new Candidate(rs.getObject("revision_id",UUID.class),rs.getObject("collection",UUID.class))).list();
  }

  Resubmission lockResubmission(UUID id,String tenant,String actor) {
    var tx=TransactionAspectSupport.currentTransactionStatus();
    for(int attempt=0;attempt<2;attempt++) {
      Object mark=tx.createSavepoint();
      var before=candidates(id,tenant,actor);
      var revisions=before.stream().map(Candidate::revision).toList();
      var collections=before.stream().map(Candidate::collection).filter(Objects::nonNull).distinct().toList();
      var parents=new ArrayList<>(collections);parents.add(id);
      db.sql("""
          select review_batch_id from ouf_sem.review_batch where review_batch_id in (:parents)
          and tenant_id=:t and principal_id=:a order by review_batch_id for update
          """).param("parents",parents).param("t",tenant).param("a",actor).query(UUID.class).list();
      if(!revisions.isEmpty()) db.sql("""
          select revision_id from ouf_sem.artifact_revision where revision_id in (:ids) order by revision_id for update
          """).param("ids",revisions).query(UUID.class).list();
      boolean expiryDue=db.sql("""
          select state='UNDER_REVIEW' and expires_at<=clock_timestamp() from ouf_sem.review_batch where review_batch_id=:id
          """).param("id",id).query(Boolean.class).single();
      if(before.equals(candidates(id,tenant,actor))) {
        tx.releaseSavepoint(mark);
        return new Resubmission(revisions,collections,expiryDue);
      }
      tx.rollbackToSavepoint(mark);tx.releaseSavepoint(mark);
    }
    throw new GovernanceService.Conflict("DRAFT_VERSION_CONFLICT");
  }
  int lockMembers(UUID id) {
    return db.sql("""
        select r.revision_id from ouf_sem.artifact_revision r join ouf_sem.review_batch_item i using(revision_id)
        where i.review_batch_id=:id order by r.revision_id for update of r
        """).param("id",id).query(UUID.class).list().size();
  }
  void lockChallenges(UUID id) {
    db.sql("""
        select c.challenge_id from ouf_sem.approval_challenge c join ouf_sem.review_batch_item i using(challenge_id)
        where i.review_batch_id=:id order by c.challenge_id for update of c
        """).param("id",id).query(UUID.class).list();
  }
  void touchExpired(UUID id) {
    var expired=db.sql("""
        select review_batch_id from ouf_sem.review_batch where review_batch_id=:id and state='UNDER_REVIEW'
        and expires_at<=clock_timestamp() for update
        """).param("id",id).query(UUID.class).optional();
    if(expired.isPresent()){lockMembers(id);expire(id);}
  }
  boolean expire(UUID id) {
    if(!db.sql("""
        select exists(select from ouf_sem.review_batch where review_batch_id=:id and state='UNDER_REVIEW'
        and expires_at<=clock_timestamp())
        """).param("id",id).query(Boolean.class).single()) return false;
    expireLocked(id);
    // Expiry is an independent observation of elapsed authority. If the command
    // fails later, persist expiry under fresh locks without replaying its effects.
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
      @Override public void afterCompletion(int status) {
        if(status==STATUS_ROLLED_BACK) separate.executeWithoutResult(tx->{
          var open=db.sql("""
              select review_batch_id from ouf_sem.review_batch where review_batch_id=:id
              and state='UNDER_REVIEW' and expires_at<=clock_timestamp() for update
              """).param("id",id).query(UUID.class).optional();
          if(open.isPresent()){lockMembers(id);expireLocked(id);}
        });
      }
    });
    return true;
  }
  private void expireLocked(UUID id) {
    lockChallenges(id);
    db.sql("""
        with expired as (
          update ouf_sem.approval_challenge c set status='EXPIRED' from ouf_sem.review_batch_item i
          where i.review_batch_id=:id and c.challenge_id=i.challenge_id and c.status='OPEN' returning c.revision_id,c.target_content_hash)
        update ouf_sem.artifact_revision r set lifecycle_status='DRAFT'
        from expired e where r.revision_id=e.revision_id and r.lifecycle_status='UNDER_REVIEW' and r.content_hash=e.target_content_hash
        """).param("id",id).update();
    db.sql("update ouf_sem.review_batch_item set live=false where review_batch_id=:id").param("id",id).update();
    db.sql("update ouf_sem.review_batch set state='EXPIRED' where review_batch_id=:id").param("id",id).update();
  }
  void remove(UUID id,UUID revision,String actor,String correlation) {
    int removed=db.sql("delete from ouf_sem.review_batch_item where review_batch_id=:id and revision_id=:r")
        .param("id",id).param("r",revision).update();
    if(removed==0) return;
    db.sql("""
        insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,correlation_id,detail_json)
        values(gen_random_uuid(),'SEMANTIC_REVIEW_BATCH_ITEM_REMOVED',:a,'REVISION',cast(:r as text),:c,
        jsonb_build_object('reviewBatchId',cast(:id as uuid)))
        """).param("id",id).param("r",revision).param("a",actor).param("c",correlation).update();
    db.sql("""
        update ouf_sem.review_batch set state='DISCARDED' where review_batch_id=:id and state='COLLECTING'
        and not exists(select from ouf_sem.review_batch_item where review_batch_id=:id)
        """).param("id",id).update();
  }
}

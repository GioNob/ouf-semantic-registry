package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** EXPLAIN the full projection. A count(*) would let PostgreSQL omit the readiness checks. */
public final class ReviewBatchPlans {
  private static final ObjectMapper JSON=new ObjectMapper();
  private static final String EXPLAIN="explain (analyze,buffers,timing off,format json) ";
  private static final boolean DIAGNOSTICS=Boolean.getBoolean("reviewBatch.explain");
  private static final String ORIGINAL="""
      select revision_id,position,coalesce(cast(s.resubmission_readiness->i.revision_id::text->>'rowVersion' as bigint),
        i.row_version) row_version,expected_row_version,validation_run_id,
      coalesce(submitted_content->>'semantic_id',semantic_id) semantic_id,
      coalesce(submitted_content->>'artifact_type',artifact_type) artifact_type,
      request_id,
      outcome,comment,i.publication_set_id,submitted_content->>'semantic_version' semantic_version,
      case when s.resubmitted_from is null then i.reason else s.resubmission_readiness->i.revision_id::text->>'reason' end reason
      from ouf_sem.review_batch_readiness i left join ouf_sem.review_batch s on s.resubmitted_from=i.review_batch_id
      where i.review_batch_id=:id order by position,added_at,revision_id
      """;

  private ReviewBatchPlans() {}

  public static void analyze(JdbcClient db) {
    db.sql("""
        analyze ouf_sem.review_batch_item, ouf_sem.review_batch, ouf_sem.artifact_revision,
          ouf_sem.semantic_artifact, ouf_sem.validation_run, ouf_sem.approval_challenge, ouf_sem.semantic_dependency
        """).update();
  }

  /** The projection repeats the view's readiness rules: any difference is a defect of one of the two. */
  public static void sameAsView(JdbcClient db,UUID id) {
    assertThat(db.sql(ReviewBatchObservation.ITEMS_SQL).param("id",id).query().listOfRows())
        .isEqualTo(db.sql(ORIGINAL).param("id",id).query().listOfRows());
  }

  public static void compare(JdbcClient db,UUID id,String phase) {
    if(DIAGNOSTICS) measure(phase,"ae92f13",explain(db,id,ORIGINAL));
    measure(phase,"current",explain(db,id,ReviewBatchObservation.ITEMS_SQL));
  }

  private static String explain(JdbcClient db,UUID id,String sql) {
    return db.sql(EXPLAIN+sql).param("id",id).query(String.class).single();
  }

  public static void compareGeneric(JdbcClient db,UUID id) {
    // Reproduce plan reuse without depending on the driver's prepare threshold.
    db.sql("set local plan_cache_mode=force_generic_plan").update();
    if(DIAGNOSTICS) measure("generic","ae92f13",genericPlan(db,id,ORIGINAL));
    measure("generic","current",genericPlan(db,id,ReviewBatchObservation.ITEMS_SQL));
  }

  private static String genericPlan(JdbcClient db,UUID id,String sql) {
    db.sql("prepare review_items(uuid) as "+sql.replace(":id","$1")).update();
    String result=db.sql(EXPLAIN+"execute review_items('"+id+"')").query(String.class).single();
    db.sql("deallocate review_items").update();
    return result;
  }

  private static void measure(String phase,String version,String result) {
    JsonNode report;
    try {report=JSON.readTree(result).get(0);}
    catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException(e);}
    var plan=report.required("Plan");
    long visits=maxVisits(plan);
    if(DIAGNOSTICS) {
      System.out.printf("review-batch %s %s estimated=%s maxVisits=%d ms=%s%n%s%n",
          phase,version,plan.path("Plan Rows"),visits,report.path("Execution Time"),report);
    }
    assertThat(plan.required("Actual Rows").asInt()).isEqualTo(4096);
    // Allow small sequential scans and indexed loops, but reject rescanning even a quarter
    // of the collection for every member, including comparisons on materialized rows.
    if(version.equals("current")) assertThat(visits).as("largest node in %s",phase).isLessThan(4096L*1024);
  }

  private static long maxVisits(JsonNode node) {
    long visits=node.path("Actual Loops").asLong()*(node.path("Actual Rows").asLong()
        +node.path("Rows Removed by Filter").asLong()+node.path("Rows Removed by Join Filter").asLong()
        +node.path("Rows Removed by Index Recheck").asLong());
    for(var child:node.path("Plans")) visits=Math.max(visits,maxVisits(child));
    return visits;
  }
}

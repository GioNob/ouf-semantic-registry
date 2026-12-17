package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ValidationService {
  private final JdbcClient db; private final SemanticReadService reads;
  private final ObjectMapper json;
  private final TermGovernanceRules termRules;

  public ValidationService(JdbcClient db, SemanticReadService reads, ObjectMapper json) {
    this(db, reads, json, new TermGovernanceRules(db, json, null));
  }

  @org.springframework.beans.factory.annotation.Autowired
  ValidationService(JdbcClient db, SemanticReadService reads, ObjectMapper json, TermGovernanceRules termRules) {
    this.db = db;
    this.reads = reads;
    this.json = json;
    this.termRules = termRules;
  }

  @Transactional public Map<String,Object> validate(UUID revision, String actor) {
    var issue = termRules.validate(revision);
    return validation(issue == null ? runValidation(revision, actor) : failedTermValidation(revision, actor, issue));
  }

  protected UUID runValidation(UUID revision, String actor) {
    return db.sql("select ouf_sem.validate_revision(:r,:a)").param("r",revision).param("a",actor).query(UUID.class).single();
  }

  private UUID failedTermValidation(UUID revision, String actor, TermGovernanceRules.Issue issue) {
    UUID run = UUID.randomUUID();
    db.sql("""
        insert into ouf_sem.validation_run(validation_run_id,revision_id,status,error_count,warning_count,
          validated_row_version,validated_content_hash,validator_version,created_by_subject)
        select :run,revision_id,'BUILDING',0,0,row_version,
          encode(sha256(convert_to(label_json::text||description_json::text||definition_json::text,'UTF8')),'hex'),
          'ouf-sem-validator/term-governance-1',:actor
        from ouf_sem.artifact_revision where revision_id=:revision
        """).param("run", run).param("revision", revision).param("actor", actor).update();
    db.sql("""
        insert into ouf_sem.validation_issue values(gen_random_uuid(),:run,'L2',:rule,'ERROR',:path,:message,
          jsonb_strip_nulls(jsonb_build_object('capability',cast(:capability as text))))
        """).param("run", run).param("rule", issue.name()).param("path", issue.path)
        .param("message", issue.message).param("capability", issue.capability).update();
    db.sql("update ouf_sem.validation_run set status='FAIL',error_count=1 where validation_run_id=:run")
        .param("run", run).update();
    return run;
  }
  public Map<String,Object> validation(UUID run) {
    var header=db.sql("""
        select validation_run_id,revision_id,status,error_count,warning_count,validated_row_version,
          validated_content_hash,validator_version,created_by_subject,created_at
        from ouf_sem.validation_run where validation_run_id=:i
        """).param("i",run).query().singleRow();
    var issues=JsonbRows.decode(json,db.sql("""
        select level,case i.rule_id when 'MIRROR_IRI' then :mirror when 'ITALIAN_LABEL' then :label
          when 'WITHDRAWN_DRAFT' then :withdrawn when 'ADOPTION_LABEL' then :adoptionLabel
          when 'SUPERSEDED_ADOPTION' then :superseded else i.rule_id end rule_id,severity,path,message,details_json
        from ouf_sem.validation_issue i where validation_run_id=:i order by severity,rule_id,path
        """).param("i",run).param("mirror",TermGovernanceRules.Issue.MIRROR_IRI.code)
        .param("label",TermGovernanceRules.Issue.ITALIAN_LABEL.code)
        .param("withdrawn",TermGovernanceRules.Issue.WITHDRAWN_DRAFT.code)
        .param("adoptionLabel",TermGovernanceRules.Issue.ADOPTION_LABEL.code)
        .param("superseded",TermGovernanceRules.Issue.SUPERSEDED_ADOPTION.code).query().listOfRows());
    var out=new LinkedHashMap<>(header);
    out.put("issues",issues);
    return out;
  }
  @Transactional public Map<String,Object> impact(UUID from,UUID to,String actor){UUID id=db.sql("select ouf_sem.compute_impact(:f,:t,:a)").param("f",from).param("t",to).param("a",actor).query(UUID.class).single();return impact(id);}
  public Map<String,Object> impact(UUID id) {
    return JsonbRows.decode(json,db.sql("""
        select i.change_id,a.semantic_id artifact,i.from_revision_id,i.to_revision_id,
          i.computed_classification classification,i.approved_classification,i.impacts_json impacts,
          i.blocking_issues,i.migration_proposal_id,i.created_at
        from ouf_sem.impact_report i join ouf_sem.semantic_artifact a using(artifact_id) where i.change_id=:i
        """).param("i",id).query().singleRow());
  }
  public Map<String,Object> resolve(String semanticId,UUID revision,UUID publicationSet){return reads.resolve(semanticId,revision,publicationSet);}
  @Transactional public void registerConsumer(String consumerType,String consumerId,String semanticId,UUID revision,UUID publicationSet){long member=db.sql("select count(*) from ouf_sem.semantic_publication_member where publication_set_id=:p and revision_id=:r and semantic_id=:s").param("p",publicationSet).param("r",revision).param("s",semanticId).query(Long.class).single();if(member!=1)throw new IllegalArgumentException("SEMANTIC_REFERENCE_NOT_FOUND");db.sql("insert into ouf_sem.semantic_consumer_reference(consumer_type,consumer_id,semantic_id,revision_id,publication_set_id) values(:t,:c,:s,:r,:p) on conflict(consumer_type,consumer_id,semantic_id) do update set revision_id=excluded.revision_id,publication_set_id=excluded.publication_set_id,registered_at=transaction_timestamp()").param("t",consumerType).param("c",consumerId).param("s",semanticId).param("r",revision).param("p",publicationSet).update();}
}

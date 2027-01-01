package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.PatchRevision;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ArtifactService {
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private ReferenceRevisions references;
  private final JdbcClient db; private final ObjectMapper json; private final SemanticReadService reads;
  private final ReviewBatchLocks batchLocks;
  private final OntopiaMirrorProvider mirror;
  public ArtifactService(JdbcClient db,ObjectMapper json,SemanticReadService reads,ReviewBatchLocks batchLocks){
    this(db,json,reads,batchLocks,null);
  }
  @org.springframework.beans.factory.annotation.Autowired
  public ArtifactService(JdbcClient db,ObjectMapper json,SemanticReadService reads,ReviewBatchLocks batchLocks,
      OntopiaMirrorProvider mirror){
    this.db=db;this.json=json;this.reads=reads;this.batchLocks=batchLocks;this.mirror=mirror;
  }
  private String j(Object o){try{return json.writeValueAsString(o==null?Map.of():o);}catch(JsonProcessingException e){throw new IllegalArgumentException(e);}}
  private Map<String,Object> checked(String kind,Map<String,Object> definition) {
    if (definition==null || Collections.disjoint(definition.keySet(),Set.of("unit","vocabularyRef","notation"))) return definition;
    var node = json.<com.fasterxml.jackson.databind.JsonNode>valueToTree(definition);
    TermGovernanceRules.checkDefinition(kind,node);
    if (!node.has("unit")) return definition;
    var unit = node.get("unit");
    String iri = TermGovernanceRules.unitIri(db,unit);
    if (iri==null) return definition;
    var result = new LinkedHashMap<>(definition);
    result.put("unit",Map.of("label",unit.get("label").asText(),"iri",iri));
    return result;
  }

  @Transactional(noRollbackFor = TermGovernanceRules.PreWriteRejection.class)
  public Map<String,Object> create(CreateArtifact c,String actor,String actorType,String correlation){
    TermGovernanceRules.requireUnreserved(mirror,c.semanticId());
    UUID a=UUID.randomUUID(),r=UUID.randomUUID();
    boolean valueMap="VALUE_MAP".equals(c.artifactType());
    boolean reference=references!=null && ReferenceRevisions.requested(c.artifactType(),c.definition());
    var definition=reference ? c.definition() : checked(c.artifactType(),c.definition());
    try {
      int revisionNo=1;
      if (reference || valueMap || "DATATYPE".equals(c.artifactType())) {
        String invalidId=valueMap?"SEMANTIC_VALUE_MAP_INVALID":"DT-IRI";
        try {
          if (!new java.net.URI(c.semanticId()).isAbsolute()) {
            if (reference) throw ReferenceDefinitionV1.arguments();
            throw new IllegalArgumentException(invalidId);
          }
        } catch (java.net.URISyntaxException invalid) {
          if (reference) throw ReferenceDefinitionV1.arguments();
          throw new IllegalArgumentException(invalidId);
        }
        if (c.semanticVersion()==null || !c.semanticVersion().matches("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\\+[A-Za-z0-9.-]+)?"))
          throw new IllegalArgumentException("SEMANTIC_VERSION_INVALID");
        var existing=db.sql("""
            select artifact_id, artifact_type, namespace, local_name, owner_ref, authority_ref, retired_at
            from ouf_sem.semantic_artifact where semantic_id=:s for update
            """).param("s",c.semanticId()).query().listOfRows();
        if (!existing.isEmpty()) {
          var identity=existing.getFirst();
          if (!c.artifactType().equals(identity.get("artifact_type")) || identity.get("retired_at")!=null ||
              !c.namespace().equals(identity.get("namespace")) || !c.localName().equals(identity.get("local_name")) ||
              !c.ownerRef().equals(identity.get("owner_ref")) || !c.authorityRef().equals(identity.get("authority_ref")))
            throw new Conflict("SEMANTIC_ID_CONFLICT");
          a=(UUID)identity.get("artifact_id");
          var revisions=db.sql("""
              select max(revision_no)+1 next_no, bool_or(published_at is null or semantic_version=:v) blocked
              from ouf_sem.artifact_revision where artifact_id=:a
              """).param("v",c.semanticVersion()).param("a",a).query().singleRow();
          if (!Boolean.FALSE.equals(revisions.get("blocked"))) {
            if (reference) throw ReferenceRevisions.conflict();
            throw new Conflict(valueMap?"SEMANTIC_VERSION_CONFLICT":"DT-VERSION");
          }
          revisionNo=((Number)revisions.get("next_no")).intValue();
        }
      }
      var projected=reference ? ReferenceDefinitionV1.materialize(definition,a,revisionNo,r) : null;
      if (revisionNo==1) db.sql("insert into ouf_sem.semantic_artifact(artifact_id,semantic_id,artifact_type,namespace,local_name,owner_ref,authority_ref,origin_kind) values(:a,:s,:t,:n,:l,:o,:u,'OUF')")
        .param("a",a).param("s",c.semanticId()).param("t",c.artifactType()).param("n",c.namespace()).param("l",c.localName()).param("o",c.ownerRef()).param("u",c.authorityRef()).update();
      db.sql("insert into ouf_sem.artifact_revision(revision_id,artifact_id,revision_no,lifecycle_status,semantic_version,label_json,definition_json,created_by_subject) values(:r,:a,:no,'DRAFT',:v,cast(:l as jsonb),cast(:d as jsonb),:x)")
        .param("no",revisionNo)
        .param("r",r).param("a",a).param("v",c.semanticVersion()).param("l",j(c.labels()))
        .param("d",valueMap?valueMapJson(c.definition()):j(reference?projected.definition():definition)).param("x",actor).update();
      if (reference) references.pin(r,projected);
      audit(revisionNo==1?"SEMANTIC_ARTIFACT_CREATED":"SEMANTIC_REVISION_CREATED",actor,actorType,"ARTIFACT",a.toString(),correlation,Map.of("revisionId",r,"semanticId",c.semanticId()));
    } catch(DuplicateKeyException e){throw new Conflict("SEMANTIC_ID_CONFLICT");}
    catch(DataAccessException e){throw valueMap?valueMapError(e):e;}
    return Map.of("artifactId",a,"revisionId",r,"semanticId",c.semanticId(),"status","DRAFT","etag","\"0\"");
  }
  public boolean referencesEnabled() { return references!=null; }
  public Map<String,Object> historical(UUID id,String version,String hash) {
    if (references==null || version==null && hash==null) throw ReferenceDefinitionV1.arguments();
    return references.historical(id,version,hash);
  }
  public Map<String,Object> get(UUID id){var row=db.sql("select a.artifact_id,a.semantic_id,a.artifact_type,r.revision_id,r.lifecycle_status status,r.row_version from ouf_sem.semantic_artifact a join lateral (select * from ouf_sem.artifact_revision r where r.artifact_id=a.artifact_id order by r.revision_no desc limit 1) r on true where a.artifact_id=:id").param("id",id).query().singleRow();
    if (references!=null) references.detail(row);
    return row;
  }
  public List<Map<String,Object>> search(String q,String status,int limit){return search(q,status,limit,null,null,null,null);}
  public List<Map<String,Object>> search(String q,String status,int limit,String type,String namespace,String domain,String range){return reads.search(q,status,limit,type,namespace,domain,range);}
  public List<Map<String,Object>> search(String q,String status,int limit,String type,String namespace,String domain,
      String range,java.util.function.Predicate<UUID> visible){
    return reads.search(q,status,limit,type,namespace,domain,range,visible);
  }
  @Transactional public Map<String,Object> patch(UUID id,String etag,PatchRevision p,String actor,String actorType,String correlation){
    batchLocks.revision(id,null,actor,null,false);
    final long expected;
    try{expected=Long.parseLong(etag.replace("\"",""));}
    catch(RuntimeException e){throw new IllegalArgumentException("ETAG_INVALID",e);}
    String kind=db.sql("""
        select a.artifact_type from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using (artifact_id)
          where r.revision_id=:id
        """).param("id",id).query(String.class).optional().orElse("");
    boolean valueMap="VALUE_MAP".equals(kind);
    var draft=references!=null && "RELATIONSHIP".equals(kind) ? references.draft(id) : null;
    if (references!=null && ReferenceRevisions.requested(kind,p.definition()) && draft==null)
      throw ReferenceRevisions.conflict();
    var projected=draft!=null && p.definition()!=null
        ? ReferenceDefinitionV1.materialize(p.definition(),draft.artifact(),draft.version(),id) : null;
    var definition=draft==null ? checked(kind,p.definition()) : null;
    try{
      if(p.semanticVersion()!=null){
        if (draft!=null && db.sql("""
            select exists(select from ouf_sem.artifact_revision
              where artifact_id=:a and published_at is not null and semantic_version=:v)
            """).param("a",draft.artifact()).param("v",p.semanticVersion()).query(Boolean.class).single())
          throw ReferenceRevisions.conflict();
        if(!p.semanticVersion().matches("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\\+[A-Za-z0-9.-]+)?"))throw new IllegalArgumentException("SEMANTIC_VERSION_INVALID");
        int changed=db.sql("update ouf_sem.artifact_revision set semantic_version=:version where revision_id=:id and lifecycle_status='DRAFT' and row_version=:expected")
          .param("version",p.semanticVersion()).param("id",id).param("expected",expected).update();
        if(changed!=1) {
          if (draft!=null) throw ReferenceRevisions.conflict();
          throw new Conflict("VERSION_CONFLICT");
        }
      }
      Long v=db.sql("select ouf_sem.edit_draft(:id,:v,cast(:l as jsonb),cast(:d as jsonb))")
          .param("id",id).param("v",expected).param("l",(valueMap || draft!=null)&&p.labels()==null?null:j(p.labels()))
          .param("d",draft!=null ? (projected==null ? null : j(projected.definition())) :
              valueMap?(p.definition()==null?null:valueMapJson(p.definition())):j(definition)).query(Long.class).single();
      if (projected!=null) references.pin(id,projected);
      audit("SEMANTIC_DRAFT_EDITED",actor,actorType,"REVISION",id.toString(),correlation,Map.of("rowVersion",v));return Map.of("revisionId",id,"etag","\""+v+"\"");
    }catch(DataAccessException e){
      if(e.getMessage()!=null&&e.getMessage().contains("VERSION_CONFLICT")) {
        if (draft!=null) throw ReferenceRevisions.conflict();
        throw new Conflict("VERSION_CONFLICT");
      }
      throw valueMap?valueMapError(e):e;
    }
  }
  private String valueMapJson(Map<String,Object> definition) {
    try {
      // A numeric overflow in an untyped request must not turn into a quoted code.
      String encoded=json.writer().without(com.fasterxml.jackson.core.JsonGenerator.Feature.QUOTE_NON_NUMERIC_NUMBERS)
          .writeValueAsString(definition);
      if (java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(encoded)) return encoded;
    } catch(JsonProcessingException invalid) {
      throw new IllegalArgumentException("SEMANTIC_VALUE_MAP_INVALID");
    }
    throw new IllegalArgumentException("SEMANTIC_VALUE_MAP_INVALID");
  }
  static RuntimeException valueMapError(DataAccessException error) {
    if (error.getMostSpecificCause() instanceof java.sql.SQLException sql) {
      return switch (sql.getSQLState()) {
        case "P0842", "22003", "22P02", "22P05" -> new IllegalArgumentException("SEMANTIC_VALUE_MAP_INVALID");
        case "P0843" -> new IllegalArgumentException("SEMANTIC_VERSION_INVALID");
        default -> error;
      };
    }
    return error;
  }
  private void audit(String event,String actor,String actorType,String resourceType,String resourceId,String correlation,Object detail){db.sql("insert into ouf_sem.audit_event(event_id,event_type,subject_ref,resource_type,resource_id,correlation_id,detail_json) values(:i,:e,:a,:t,:r,:c,cast(:d as jsonb))").param("i",UUID.randomUUID()).param("e",event).param("a",actor).param("t",resourceType).param("r",resourceId).param("c",correlation).param("d",j(Map.of("actorType",actorType,"detail",detail))).update();}
  public static class Conflict extends RuntimeException{public Conflict(String m){super(m);}}
}

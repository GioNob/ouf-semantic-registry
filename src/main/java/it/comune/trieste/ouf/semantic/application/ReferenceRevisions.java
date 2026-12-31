package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ReferenceDefinitionV1.*;
import static it.comune.trieste.ouf.semantic.application.SemanticReadService.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BiPredicate;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Enrol only revisions created by ArtifactService. An arbitrary marker in a
 * legacy artifact is neither evidence of approval nor of an ontology adoption. */
@Component
@ConditionalOnProperty(name="ouf.semantic.reference-definitions.enabled",havingValue="true")
public class ReferenceRevisions {
  private final JdbcClient db;
  private final OntopiaMirrorProvider mirror;

  private final ColumnLexicon.Generics generics;

  ReferenceRevisions(JdbcClient db, OntopiaMirrorProvider mirror,
      @org.springframework.beans.factory.annotation.Value("${ouf.semantic.column-meaning.name}") String name,
      @org.springframework.beans.factory.annotation.Value("${ouf.semantic.column-meaning.identifier}") String identifier) {
    this.generics=new ColumnLexicon.Generics(name,identifier);
    this.db=db;
    this.mirror=mirror;
  }

  static boolean requested(String kind, Map<String,Object> fields) {
    if (fields==null) return false;
    if (CONTRACT.equals(fields.get("contract"))) {
      if (!"RELATIONSHIP".equals(kind)) throw arguments();
      return true;
    }
    if ("RELATIONSHIP".equals(kind) && !Collections.disjoint(fields.keySet(),
        Set.of("profiles","inverseIri","maxIn","maxOut","definitionId"))) throw arguments();
    return false;
  }

  static Invalid conflict() {
    return new Invalid(CONFLICT,"La revisione richiesta non è quella attiva o la base è cambiata.");
  }

  // Different command keys can express the same intent. Serialize only that logical relation
  // inside the existing command transaction. The durable receipt still owns each replay.
  Map<String,Object> reconcile(String tenant,String actor,CreateArtifact command) {
    var definition=command.definition();
    if (!ColumnMeaning.iri(command.semanticId()) || !command.semanticId().equals(command.namespace()+command.localName()))
      throw arguments();
    for (String field:List.of("iri","domain","range"))
      if (!(definition.get(field) instanceof String value) || !ReferenceDefinitionV1.iri(value)) throw arguments();
    String key=RowModelJson.canonical(RowModelJson.JSON.valueToTree(
        List.of(CONTRACT,definition.get("iri"),definition.get("domain"),definition.get("range"))));
    db.sql("select pg_advisory_xact_lock(hashtextextended(:key,0))").param("key",key).query().singleRow();
    var found=db.sql("""
        select r.artifact_id,r.revision_id,r.revision_no,r.lifecycle_status,r.row_version,a.semantic_id,
          r.definition_json::text doc,d.definition_hash,
          (a.semantic_id=:id and a.retired_at is null and a.namespace=:ns and a.local_name=:name
            and a.owner_ref=:owner and a.authority_ref=:authority and r.semantic_version=:version
            and r.label_json=cast(:labels as jsonb) and r.created_by_subject=:actor
            and exists (select from ouf_sem.proposal_command_receipt c
              where c.tenant_id=:tenant and c.principal_id=:actor and c.operation='CREATE'
                and c.result_json->>'revisionId'=r.revision_id::text)) same_owner
        from ouf_sem.artifact_revision r join ouf_sem.semantic_artifact a using(artifact_id)
        join ouf_sem.reference_definition d using(revision_id)
        where r.definition_json->>'contract'='ReferenceDefinitionV1'
          and r.definition_json->>'iri'=:iri and r.definition_json->>'domain'=:domain
          and r.definition_json->>'range'=:range and r.lifecycle_status in ('DRAFT','UNDER_REVIEW','ACTIVE')
        order by r.revision_id for update of r
        """).param("id",command.semanticId()).param("ns",command.namespace()).param("name",command.localName())
        .param("owner",command.ownerRef()).param("authority",command.authorityRef()).param("version",command.semanticVersion())
        .param("labels",RowModelJson.canonical(RowModelJson.JSON.valueToTree(command.labels())))
        .param("actor",actor).param("tenant",tenant).param("iri",definition.get("iri"))
        .param("domain",definition.get("domain")).param("range",definition.get("range")).query().listOfRows();
    if (found.isEmpty()) return null;
    var row=found.getFirst();
    if (found.size()!=1 || !Boolean.TRUE.equals(row.get("same_owner")) || !"DRAFT".equals(row.get("lifecycle_status"))
        || ((Number)row.get("row_version")).longValue()!=0) throw conflict();
    var artifact=(UUID)row.get("artifact_id");
    var revision=(UUID)row.get("revision_id");
    var existing=stored((String)row.get("doc"),(String)row.get("definition_hash"));
    if (!existing.equals(materialize(definition,artifact,((Number)row.get("revision_no")).intValue(),revision)))
      throw conflict();
    verify(List.of(revision));
    return Map.of("artifactId",artifact,"revisionId",revision,"semanticId",command.semanticId(),
        "status","DRAFT","etag","\"0\"");
  }

  record Draft(UUID artifact, int version) {}

  Draft draft(UUID revision) {
    return db.sql("""
        select r.artifact_id,r.revision_no from ouf_sem.artifact_revision r
        join ouf_sem.reference_definition d using(revision_id) where r.revision_id=:id
        """).param("id",revision).query((r,i) -> new Draft(r.getObject(1,UUID.class),r.getInt(2)))
        .optional().orElse(null);
  }

  static ReferenceDefinitionV1 stored(String raw, String hash) {
    var checked=check(read(raw.getBytes(StandardCharsets.UTF_8)));
    if (!checked.definitionHash().equals(hash)) throw invalid("Impronta della definizione non valida.");
    return checked;
  }

  // The governed local artifact retains its identity when the relation IRI changes.
  // Never infer OntoPiA provenance from a URI or a caller-provided origin alone.
  private UUID ontology(ReferenceDefinitionV1 value) {
    var doc=value.definition();
    String iri=doc.get("iri").textValue();
    if ("ouf".equals(doc.get("origin").textValue())) {
      if (mirror!=null && mirror.containsIri(iri))
        throw invalid("La relazione richiede una revisione ontologica adottata.");
      return null;
    }
    return db.sql("""
        select r.revision_id,s.content_bytes,s.media_type,s.content_hash
        """ + SEARCH_JOINS + """
        join ouf_sem.revision_adoption b on b.revision_id=r.revision_id
        join ouf_sem.immutable_semantic_snapshot s on s.snapshot_id=b.snapshot_id
        join ouf_sem.external_semantic_origin o on o.origin_id=s.origin_id and o.artifact_id=a.artifact_id
        where a.semantic_id=:iri and o.canonical_uri=a.semantic_id and o.provider_id=:provider
          and a.artifact_type in ('RELATIONSHIP','PROPERTY') and r.lifecycle_status='ACTIVE'
          and o.upstream_status<>'WITHDRAWN' and
        """ + CURRENT_PUBLISHED + " for share of r,o")
        .param("iri",iri).param("provider",OntopiaMirrorProvider.ID).query((r,i) -> {
          var model=new PublishedRdfSnapshot().verifiedModel(r.getBytes(2),r.getString(3),r.getString(4));
          try {
            var subject=model.getResource(iri);
            if (!subject.hasProperty(org.apache.jena.vocabulary.RDF.type,org.apache.jena.vocabulary.OWL.ObjectProperty)
                || subject.hasProperty(org.apache.jena.vocabulary.RDF.type,org.apache.jena.vocabulary.OWL.DatatypeProperty))
              throw invalid("La revisione adottata non identifica una relazione ontologica.");
            var asserted=it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology
                .assertedTerm(model,iri,"RELATIONSHIP",null);
            if (!applicable(asserted.domain(),doc.path("domain").textValue())
                || !applicable(asserted.range(),doc.path("range").textValue()))
              throw invalid("Dominio o codominio non confermati dalla revisione ontologica.");
            checkAssertion(subject,org.apache.jena.vocabulary.OWL.inverseOf,doc.path("inverseIri").textValue());
            return r.getObject(1,UUID.class);
          } finally { model.close(); }
        }).optional()
        .orElseThrow(() -> invalid("Manca una revisione OntoPiA adottata e attiva per la relazione."));
  }

  private static void checkAssertion(org.apache.jena.rdf.model.Resource subject,
      org.apache.jena.rdf.model.Property property, String expected) {
    var statements=subject.listProperties(property);
    try {
      while (statements.hasNext()) {
        var object=statements.next().getObject();
        if (!object.isURIResource() || !expected.equals(object.asResource().getURI()))
          throw invalid("Dominio, codominio o inversa non confermati dalla revisione ontologica.");
      }
    } finally { statements.close(); }
  }

  // A separately governed local relationship may change between preparation and HUMAN
  // approval. Fence its active head, independently of the definition artifact's own version.
  private UUID localSource(ReferenceDefinitionV1 value) {
    var doc=value.definition();
    if (!"ouf".equals(doc.path("origin").asText())) return null;
    String iri=doc.get("iri").textValue();
    var owner=UUID.fromString(doc.get("definitionId").asText());
    var source=db.sql("""
        select artifact_id from ouf_sem.semantic_artifact where semantic_id=:iri for share
        """).param("iri",iri).query(UUID.class).optional();
    if (source.isEmpty() || source.get().equals(owner)) return null;
    return db.sql("""
        select v.revision_id,v.artifact_type,v.automatic,v.definition_hash,v.provider_id,
          v.definition_json::text doc,rdf.media_type,rdf.content_bytes,rdf.content_hash
        from ouf_sem.reference_discovery v
        join ouf_sem.artifact_active_revision head on head.revision_id=v.revision_id
        join ouf_sem.artifact_revision r on r.revision_id=v.revision_id
        """ + PublishedReferences.JOIN + """
        where v.artifact_id=:source for share of head,r
        """).param("source",source.get()).query((rs,i)->{
          if (rs.getBoolean("automatic") || rs.getString("definition_hash")!=null
              || OntopiaMirrorProvider.ID.equals(rs.getString("provider_id"))) throw conflict();
          var fields=read(rs.getString("doc").getBytes(StandardCharsets.UTF_8));
          var hash=rs.getString("content_hash");
          var model=hash==null?null:new PublishedRdfSnapshot().verifiedModel(rs.getBytes("content_bytes"),rs.getString("media_type"),hash);
          try {
            var fact=PublishedReferences.fact(rs.getString("artifact_type"),iri,fields,fields,model,"ouf",null);
            if (fact==null || !"RELATIONSHIP".equals(fact.kind())
                || !fact.inverse().equals(doc.get("inverseIri").textValue())
                || !applicable(fact.domain(),doc.get("domain").asText())
                || !applicable(fact.range(),doc.get("range").asText())) throw conflict();
            return rs.getObject("revision_id",UUID.class);
          } finally { if (model!=null) model.close(); }
        }).optional().orElseThrow(ReferenceRevisions::conflict);
  }

  private boolean applicable(it.comune.trieste.ouf.semantic.adapters.discovery.ClassExpressions role,String type) {
    return ReferenceCandidates.fits(type,role,new PublishedClassHierarchy(db,RowModelJson.JSON).current(null).get(type));
  }

  void pin(UUID revision, ReferenceDefinitionV1 value) {
    var doc=value.definition();
    UUID predecessor=null;
    var compatible=new ArrayList<String>();
    int version=doc.get("version").intValue();
    if (version>1) {
      var prior=db.sql("""
          select r.revision_id,r.definition_json::text doc,d.definition_hash
          from ouf_sem.artifact_revision r join ouf_sem.reference_definition d using(revision_id)
          where r.artifact_id=:a and r.revision_no=:v and r.published_at is not null
          """).param("a",UUID.fromString(doc.get("definitionId").textValue())).param("v",version-1)
          .query().listOfRows();
      if (prior.size()!=1) throw conflict();
      var row=prior.getFirst();
      predecessor=(UUID)row.get("revision_id");
      var previous=stored((String)row.get("doc"),(String)row.get("definition_hash"));
      for (var profile : doc.get("profiles")) {
        String id=profile.get("id").textValue();
        if (previous.compatible(value,id)) compatible.add(id);
      }
    }
    db.sql("""
        insert into ouf_sem.reference_definition(revision_id,definition_hash,predecessor_id,ontology_revision_id,source_revision_id,compatible_profiles)
        values(:r,:hash,:prior,:ontology,:source,string_to_array(:profiles,','))
        on conflict(revision_id) do update set definition_hash=excluded.definition_hash,
          ontology_revision_id=excluded.ontology_revision_id,source_revision_id=excluded.source_revision_id,
          compatible_profiles=excluded.compatible_profiles
        """).param("r",revision).param("hash",value.definitionHash()).param("prior",predecessor)
        .param("ontology",ontology(value)).param("source",localSource(value)).param("profiles",String.join(",",compatible)).update();
  }

  void verify(List<UUID> revisions) {
    for (var row : db.sql("""
        select r.definition_json::text doc,d.definition_hash,d.ontology_revision_id,d.source_revision_id
        from ouf_sem.artifact_revision r join ouf_sem.reference_definition d using(revision_id)
        where r.revision_id in (:ids) and r.published_at is null
        """).param("ids",revisions).query().listOfRows()) {
      var value=stored((String)row.get("doc"),(String)row.get("definition_hash"));
      if (!Objects.equals(ontology(value),row.get("ontology_revision_id"))
          || !Objects.equals(localSource(value),row.get("source_revision_id"))) throw conflict();
    }
  }

  @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ,timeout=10)
  public ObjectNode candidates(ReferenceCandidates.Query query,String scope,BiPredicate<UUID,UUID> authorized) {
    var types=new LinkedHashSet<String>();
    types.add(query.recordType());
    if (query.targetType()!=null) types.add(query.targetType());
    else query.links().forEach(link->types.add(link.targetType()));
    var result=new ReferenceCandidates(query);
    result.generics(generics);
    if (types.size()==1 && query.targetType()==null && query.links().isEmpty()) return result.page(scope);
    var names=new LinkedHashSet<>(types);
    names.addAll(query.properties());
    names.addAll(query.key());
    var hierarchy=new PublishedClassHierarchy(db,RowModelJson.JSON,authorized).current(null);
    var classes=new LinkedHashSet<>(types);
    for (String type:types) {
      var parents=hierarchy.get(type);
      result.ancestors(type,parents);
      classes.addAll(parents.keySet());
    }
    var snapshots=new PublishedRdfSnapshot();
    // For adopted properties the RDF may be the only source of domain/range assertions.
    // Never use the caller's links as a substitute for the immutable revision.
    db.sql("""
        select r.*,rdf.content_bytes,rdf.media_type,rdf.content_hash,proof.artifact_id proof_owner,proof.revision_id proof_id
        from ouf_sem.reference_discovery r
        left join ouf_sem.artifact_revision proof on proof.revision_id=coalesce(r.ontology_revision_id,r.source_revision_id)
        """ + PublishedReferences.JOIN + """
        where r.semantic_id in (:names) or (
          r.definition_json->>'contract'='ReferenceDefinitionV1' and r.definition_hash is not null
          and r.definition_json->>'domain' in (:classes) and r.definition_json->>'range' in (:classes))
        or (r.artifact_type in ('PROPERTY','RELATIONSHIP') and r.definition_hash is null and
          not r.automatic and (rdf.revision_id is not null or (r.artifact_type='RELATIONSHIP' and exists (
            select from ouf_sem.semantic_dependency dep where dep.source_revision_id=r.revision_id
              and dep.dependency_role in ('DOMAIN','RANGE') and dep.target_semantic_id in (:classes)))))
        """).param("names",names).param("classes",classes).withFetchSize(16)
        .query((org.springframework.jdbc.core.RowCallbackHandler)rs->{
          var artifact=rs.getObject("artifact_id",UUID.class);
          var revision=rs.getObject("revision_id",UUID.class);
          if (!authorized.test(artifact,revision)) return;
          var proof=rs.getObject("proof_id",UUID.class);
          if (proof!=null && !authorized.test(rs.getObject("proof_owner",UUID.class),proof)) return;
          String kind=rs.getString("artifact_type"), iri=rs.getString("semantic_id");
          var hash=rs.getString("definition_hash");
          var raw=rs.getString("definition_json");
          var active=hash==null?null:stored(raw,hash);
          if (active!=null && (!artifact.toString().equals(active.definition().path("definitionId").textValue())
              || !revision.toString().equals(active.definition().path("revisionId").textValue())
              || rs.getInt("revision_no")!=active.definition().path("version").longValue())) throw conflict();
          var labels=read(rs.getString("label_json").getBytes(StandardCharsets.UTF_8));
          var doc=active==null?read(raw.getBytes(StandardCharsets.UTF_8)):active.definition();
          String origin=OntopiaMirrorProvider.ID.equals(rs.getString("provider_id"))?"ontopia":"ouf";
          String rdfHash=rs.getString("content_hash");
          var model=rdfHash==null?null:snapshots.verifiedModel(rs.getBytes("content_bytes"),rs.getString("media_type"),rdfHash);
          try {
            var fact=PublishedReferences.fact(kind,iri,labels,doc,model,origin,active);
            if (fact!=null && "RELATIONSHIP".equals(fact.kind()) && active==null &&
                (rs.getBoolean("automatic") || "ouf".equals(origin) && mirror!=null && mirror.containsIri(iri))) return;
            if (fact!=null && ("RELATIONSHIP".equals(fact.kind()) || names.contains(iri))) result.add(fact);
          } finally { if (model!=null) model.close(); }
        });
    return result.page(scope);
  }

  private static final String FIELDS = """
      select r.definition_json::text doc,d.definition_hash,d.predecessor_id,d.ontology_revision_id,
             array_to_string(d.compatible_profiles,',') compatible
      """ + SEARCH_JOINS + """
      join ouf_sem.reference_definition d on d.revision_id=r.revision_id
      where a.artifact_type='RELATIONSHIP' and a.artifact_id=:id
      """;

  public ReferenceDefinitionV1 active(Selector selector) {
    return db.sql(FIELDS + """
        and r.revision_no=:version and exists (
          select from ouf_sem.reference_discovery current_ref where current_ref.revision_id=r.revision_id)
        """).param("id",selector.definitionId()).param("version",selector.version())
        .query((r,i) -> stored(r.getString("doc"),r.getString("definition_hash")))
        .optional().orElseThrow(ReferenceRevisions::conflict);
  }

  Map<String,Object> historical(UUID id, String version, String hash) {
    if (version!=null && (!version.matches("[1-9][0-9]{0,15}") || Long.parseLong(version)>9_007_199_254_740_991L)
        || hash!=null && !hash.matches("sha256:[0-9a-f]{64}")) throw arguments();
    var rows=db.sql("""
        select a.artifact_id,a.semantic_id,a.artifact_type,r.revision_id,r.lifecycle_status status,r.row_version
        """ + SEARCH_JOINS + """
        join ouf_sem.reference_definition d on d.revision_id=r.revision_id
        where a.artifact_id=:id and p.publication_set_id is not null and r.published_at is not null
          and r.revision_no=coalesce(cast(:version as bigint),r.revision_no)
          and d.definition_hash=coalesce(:hash,d.definition_hash)
        """).param("id",id).param("version",version).param("hash",hash).query().listOfRows();
    if (rows.size()!=1) throw conflict();
    var result=rows.getFirst();
    detail(result);
    return result;
  }

  void detail(Map<String,Object> result) {
    if (!"RELATIONSHIP".equals(result.get("artifact_type"))) return;
    db.sql(FIELDS + " and r.revision_id=:r").param("id",result.get("artifact_id")).param("r",result.get("revision_id"))
        .query().listOfRows().forEach(row -> {
          var value=stored((String)row.get("doc"),(String)row.get("definition_hash"));
          result.put("definition",value.definition());
          result.put("definitionHash",value.definitionHash());
          if (row.get("predecessor_id")!=null) {
            result.put("predecessorRevisionId",row.get("predecessor_id"));
            result.put("compatibleProfiles",row.get("compatible").equals("") ? List.of() :
                List.of(row.get("compatible").toString().split(",")));
          }
          if (row.get("ontology_revision_id")!=null) result.put("ontologyRevisionId",row.get("ontology_revision_id"));
        });
  }
}

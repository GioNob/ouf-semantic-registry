package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.ReferenceDefinitionV1.*;
import static it.comune.trieste.ouf.semantic.application.SemanticReadService.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import java.nio.charset.StandardCharsets;
import java.util.*;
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

  ReferenceRevisions(JdbcClient db, OntopiaMirrorProvider mirror) {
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
          and a.artifact_type='RELATIONSHIP' and r.lifecycle_status='ACTIVE'
          and o.upstream_status<>'WITHDRAWN' and
        """ + CURRENT_PUBLISHED + " for share of r,o")
        .param("iri",iri).param("provider",OntopiaMirrorProvider.ID).query((r,i) -> {
          var model=new PublishedRdfSnapshot().verifiedModel(r.getBytes(2),r.getString(3),r.getString(4));
          try {
            var subject=model.getResource(iri);
            if (!subject.hasProperty(org.apache.jena.vocabulary.RDF.type,org.apache.jena.vocabulary.OWL.ObjectProperty))
              throw invalid("La revisione adottata non identifica una relazione ontologica.");
            checkAssertion(subject,org.apache.jena.vocabulary.RDFS.domain,doc.path("domain").textValue());
            checkAssertion(subject,org.apache.jena.vocabulary.RDFS.range,doc.path("range").textValue());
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
        insert into ouf_sem.reference_definition(revision_id,definition_hash,predecessor_id,ontology_revision_id,compatible_profiles)
        values(:r,:hash,:prior,:ontology,string_to_array(:profiles,','))
        on conflict(revision_id) do update set definition_hash=excluded.definition_hash,
          ontology_revision_id=excluded.ontology_revision_id,compatible_profiles=excluded.compatible_profiles
        """).param("r",revision).param("hash",value.definitionHash()).param("prior",predecessor)
        .param("ontology",ontology(value)).param("profiles",String.join(",",compatible)).update();
  }

  void verify(List<UUID> revisions) {
    for (var row : db.sql("""
        select r.definition_json::text doc,d.definition_hash,d.ontology_revision_id
        from ouf_sem.artifact_revision r join ouf_sem.reference_definition d using(revision_id)
        where r.revision_id in (:ids) and r.published_at is null
        """).param("ids",revisions).query().listOfRows()) {
      var value=stored((String)row.get("doc"),(String)row.get("definition_hash"));
      if (!Objects.equals(ontology(value),row.get("ontology_revision_id"))) throw conflict();
    }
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
        and r.revision_no=:version and r.lifecycle_status='ACTIVE' and
        """ + CURRENT_PUBLISHED + """
         and (d.ontology_revision_id is null or exists (
           select from ouf_sem.artifact_active_revision x join ouf_sem.artifact_revision y using(revision_id)
           join ouf_sem.revision_adoption b on b.revision_id=y.revision_id
           join ouf_sem.immutable_semantic_snapshot s on s.snapshot_id=b.snapshot_id
           join ouf_sem.external_semantic_origin o on o.origin_id=s.origin_id
           where x.revision_id=d.ontology_revision_id and y.lifecycle_status='ACTIVE' and o.upstream_status<>'WITHDRAWN'))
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

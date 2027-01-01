package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.adapters.discovery.FamilyHierarchy;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal search and exact historical reads; no discovery or lifecycle mutation. */
@Service
public class SemanticReadService {
  private static final int MAX_VALUE_MAP_RESULT_BYTES = 32 * 1024 * 1024;
  private final JdbcClient db;
  private final ObjectMapper json;
  private final int maxResultBytes;
  private final PublishedClassHierarchy classHierarchy;
  @Value("${ouf.semantic.row-model.live-catalog:false}")
  private boolean live;
  private TableOntology discovery;
  private RowModelCatalog catalog;
  private TransactionOperations searchSnapshot = TransactionOperations.withoutTransaction();

  @org.springframework.beans.factory.annotation.Autowired
  void configureSearch(Optional<TableOntology> discovery, Optional<RowModelCatalog> catalog) {
    this.discovery = discovery.orElse(null);
    this.catalog = catalog.orElse(null);
  }

  private CodelistV2Store vocabularies;

  @org.springframework.beans.factory.annotation.Autowired
  void configureVocabularies(Optional<CodelistV2Store> vocabularies) {
    this.vocabularies = vocabularies.orElse(null);
  }

  @org.springframework.beans.factory.annotation.Autowired(required=false)
  void configureSearchSnapshot(PlatformTransactionManager transactions) {
    var snapshot = new TransactionTemplate(transactions);
    snapshot.setReadOnly(true);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    searchSnapshot = snapshot;
  }
  public SemanticReadService(JdbcClient db, ObjectMapper json,
      @Value("${ouf.semantic.read.max-result-bytes:262144}") int maxResultBytes) {
    if (maxResultBytes < 1024 || maxResultBytes > 1048576)
      throw new IllegalArgumentException("SEM_READ_LIMIT_INVALID");
    this.db=db; this.json=json; this.maxResultBytes=maxResultBytes;
    this.classHierarchy = new PublishedClassHierarchy(db,json);
  }

  // Match domain and range IRIs as declared references, without tokenizing their shared namespace.
  private static final String SEARCH_DEFINITION = """
      case when a.artifact_type in ('PROPERTY','RELATIONSHIP')
           then r.definition_json - 'domainRefs' - 'rangeRefs' - 'adoptionProvenance' else r.definition_json end
      """;
  private static final String REVISION_FIELDS = "r.revision_id,r.semantic_version,r.lifecycle_status status,r.content_hash";
  static final String REFERENCE_DETAIL = "a.semantic_id,a.artifact_type,"+REVISION_FIELDS;
  private static final String DETAIL = """
      a.semantic_id,a.artifact_id,a.artifact_type,a.namespace,a.local_name,
      a.owner_ref,a.authority_ref,a.origin_kind,%s,r.label_json label,
      r.description_json description,r.definition_json definition
      """.formatted(REVISION_FIELDS);
  static final String PUBLICATION_FIELDS = "m.publication_set_id,s.checksum publication_checksum";
  static final String PUBLICATION_JOINS = """
      from ouf_sem.semantic_publication_member m
      join ouf_sem.semantic_publication_set s using(publication_set_id)
      join ouf_sem.artifact_revision r on r.revision_id=m.revision_id
      join ouf_sem.semantic_artifact a on a.artifact_id=r.artifact_id
      """;
  static final String VISIBLE_REFERENCE = """
      a.semantic_id=m.semantic_id and s.status='PUBLISHED'
      and r.lifecycle_status in ('ACTIVE','DEPRECATED','RETIRED')
      """;
  static final String SEARCH_JOINS = searchJoins(false);
  static String searchJoins(boolean pinned) { return searchJoins(pinned ? "?" : null); }
  private static String searchJoins(String parameter) {
    return """
      from ouf_sem.semantic_artifact a
      join ouf_sem.artifact_revision r on r.artifact_id=a.artifact_id
      left join ouf_sem.artifact_active_revision ar on ar.artifact_id=a.artifact_id
      left join lateral (
        select m.publication_set_id,s.checksum
        from ouf_sem.semantic_publication_member m
        join ouf_sem.semantic_publication_set s using(publication_set_id)
        where m.revision_id=r.revision_id and m.semantic_id=a.semantic_id and s.status='PUBLISHED'
        %s
        order by s.publication_no desc,m.publication_set_id limit 1
      ) p on true
      """.formatted(parameter==null ? "" : "and m.publication_set_id="+parameter);
  }
  static final String CURRENT_PUBLISHED =
      "a.retired_at is null and ar.revision_id=r.revision_id and p.publication_set_id is not null";
  static String referenceFilter(String role,String parameter) {
    return referenceFilter(role,parameter,false);
  }
  static String referenceFilter(String role,String parameter,boolean live) {
    String key=role.toLowerCase(Locale.ROOT);
    String historical = live && "DOMAIN".equals(role) ? """
        or exists(select from ouf_sem.revision_adoption b
          join ouf_sem.mirror_domain_projection mp using(snapshot_id)
          where b.revision_id=r.revision_id and (%s)=any(mp.domains))
        """.formatted(parameter) : "";
    return "(jsonb_exists(r.definition_json->'"+key+"Refs',"+parameter+") or exists(select 1 from ouf_sem.semantic_dependency d where d.source_revision_id=r.revision_id and d.dependency_role='"+role+"' and d.target_semantic_id="+parameter+") "+historical+")";
  }

  public record LocalizedText(String it, String en) {}
  public record PublishedTerm(UUID revisionId, String semanticId, String artifactType, String semanticVersion,
      LocalizedText label, LocalizedText description, String publisher, String license, String licenseWarning,
      UUID publicationSetId, String status,
      @JsonInclude(JsonInclude.Include.NON_NULL) String datatype,
      @JsonInclude(JsonInclude.Include.NON_NULL) Map<String,String> unit,
      @JsonInclude(JsonInclude.Include.NON_NULL) String vocabularyRef) {
    public PublishedTerm(UUID revisionId, String semanticId, String artifactType, String semanticVersion,
        LocalizedText label, LocalizedText description, String publisher, String license, String licenseWarning,
        UUID publicationSetId, String status) {
      this(revisionId,semanticId,artifactType,semanticVersion,label,description,publisher,license,licenseWarning,
          publicationSetId,status,null,null,null);
    }
  }
  public record PublishedTerms(List<PublishedTerm> terms, List<UUID> missing) {}

  public PublishedTerms publishedTerms(List<UUID> revisionIds) {
    var rows = db.sql("""
        select r.revision_id, a.semantic_id, a.artifact_type, r.semantic_version, r.lifecycle_status,
               r.label_json->>'it' label_it, r.label_json->>'en' label_en,
               coalesce(nullif(r.definition_json #>> '{description,it}',''),
                        case when jsonb_typeof(r.definition_json->'description')='string'
                             then nullif(r.definition_json->>'description','') end,
                        r.description_json->>'it') description_it, r.description_json->>'en' description_en,
               case when a.artifact_type='PROPERTY' and jsonb_typeof(r.definition_json->'datatype')='string'
                    then nullif(r.definition_json->>'datatype','') end datatype,
               case when a.artifact_type='PROPERTY' then r.definition_json #>> '{unit,label}' end unit_label,
               r.definition_json #>> '{unit,iri}' unit_iri,
               case when a.artifact_type in ('PROPERTY','CONCEPT') and jsonb_typeof(r.definition_json->'vocabularyRef')='string'
                    then nullif(r.definition_json->>'vocabularyRef','') end vocabulary_ref,
               coalesce(case when b.revision_id is not null or auto.revision_id is not null
                             then r.definition_json #>> '{adoptionProvenance,publisher}' end,
                        a.authority_ref) publisher,
               case when b.revision_id is not null or auto.revision_id is not null
                    then r.definition_json #>> '{adoptionProvenance,license}' end license,
               p.publication_set_id
        from ouf_sem.artifact_revision r
        join ouf_sem.semantic_artifact a using (artifact_id)
        join ouf_sem.artifact_active_revision ar on ar.artifact_id=a.artifact_id and ar.revision_id=r.revision_id
        join lateral (
          select m.publication_set_id from ouf_sem.semantic_publication_member m
          join ouf_sem.semantic_publication_set s using (publication_set_id)
          where m.revision_id=r.revision_id and m.semantic_id=a.semantic_id and s.status='PUBLISHED'
          order by s.publication_no limit 1
        ) p on true
        left join ouf_sem.revision_adoption b on b.revision_id=r.revision_id
        left join ouf_sem.ontopia_revision auto on auto.revision_id=r.revision_id
        where r.revision_id in (:ids) and r.lifecycle_status='ACTIVE' and a.retired_at is null
        """).param("ids", revisionIds).query((rs, n) -> {
          String license = rs.getString("license");
          String label=rs.getString("unit_label"), iri=rs.getString("unit_iri");
          Map<String,String> unit=label==null || label.isBlank() ? null
              : iri==null ? Map.of("label",label) : Map.of("label",label,"iri",iri);
          return new PublishedTerm(rs.getObject("revision_id", UUID.class), rs.getString("semantic_id"),
              rs.getString("artifact_type"), rs.getString("semantic_version"),
              new LocalizedText(rs.getString("label_it"), rs.getString("label_en")),
              new LocalizedText(rs.getString("description_it"), rs.getString("description_en")),
              rs.getString("publisher"), license, license == null ? "licenza mancante" : null,
              rs.getObject("publication_set_id", UUID.class), rs.getString("lifecycle_status"),
              rs.getString("datatype"),unit,rs.getString("vocabulary_ref"));
        }).list();
    var byId = new HashMap<UUID, PublishedTerm>();
    for (var term : rows) byId.put(term.revisionId(), term);
    var unresolved = revisionIds.stream().filter(id -> !byId.containsKey(id)).toList();
    // Vocabularies of the national copy live in the sealed indexes, not among the published artifacts.
    if (vocabularies != null && !unresolved.isEmpty())
      for (var term : vocabularies.published(unresolved)) byId.put(term.revisionId(), term);
    var terms = new ArrayList<PublishedTerm>();
    var missing = new ArrayList<UUID>();
    for (var id : revisionIds) {
      var term = byId.get(id);
      if (term == null) missing.add(id);
      else terms.add(term);
    }
    return new PublishedTerms(terms, missing);
  }

  public List<Map<String,Object>> search(String q,String status,int limit,
      String type,String namespace,String domain,String range) {
    return search(q,status,limit,type,namespace,domain,range,id -> true);
  }

  public List<Map<String,Object>> search(String q,String status,int limit,
      String type,String namespace,String domain,String range,java.util.function.Predicate<UUID> visible) {
    return search(q,status,limit,type,namespace,domain,range,visible,null);
  }

  List<Map<String,Object>> search(String q,String status,int limit,String type,String namespace,String domain,
      String range,java.util.function.Predicate<UUID> visible,UUID publicationSet) {
    bounded(q,"q",256,true); bounded(namespace,"namespace",512,false);
    bounded(domain,"domain",2048,false); bounded(range,"range",2048,false);
    if (limit<1 || limit>100) throw new IllegalArgumentException("SEM_SEARCH_LIMIT_INVALID");
    if (!Set.of("ACTIVE","DEPRECATED","RETIRED","DRAFT","UNDER_REVIEW").contains(status))
      throw new IllegalArgumentException("SEM_SEARCH_STATUS_INVALID");
    if (type!=null && !Set.of("CLASS","PROPERTY","RELATIONSHIP","VOCABULARY","CONCEPT","ONTOLOGY","DATATYPE","VALUE_MAP").contains(type))
      throw new IllegalArgumentException("SEM_SEARCH_TYPE_INVALID");
    boolean active = "ACTIVE".equals(status), filtered = domain != null || range != null;
    boolean propertySearch = active && (type == null || AssessmentRules.propertyType(type));
    if (active && filtered && !propertySearch) return List.of();
    var refs = propertySearch ? new PublishedReferences(live && filtered ? catalog : null,discovery,publicationSet,json) : null;
    if (refs!=null && references!=null) refs.includeReferenceDefinitions();
    String lexical = """
        ((not :iriQuery and (a.semantic_id %% :q or a.local_name %% :q)) or
         strpos(lower(a.semantic_id),lower(:q))>0 or
         exists(select 1 from jsonb_each_text(r.label_json) l where starts_with(lower(l.value),lower(:q))) or
         jsonb_to_tsvector('simple',jsonb_build_array(r.label_json,r.description_json,%s),'["string"]')
             @@ plainto_tsquery('simple',:q) or
         (a.artifact_type='CLASS' and cardinality(search_terms.terms)>0
           and description.hits>=least(2,cardinality(search_terms.terms))))
        """.formatted(SEARCH_DEFINITION);
    // Historical RDF-only adoptions may name classes that have no JSON projection.
    // Send those candidates to the same asserted-reference reader used for applicability.
    String namedReferences = """
        or (a.artifact_type in ('PROPERTY','RELATIONSHIP') and (
          rdf.content_hash is not null or exists (
            select from jsonb_array_elements_text(jsonb_path_query_array(r.definition_json,
              '$.domainRefs[*] ? (@.type() == "string")')) ref(iri)
            where lower(ref.iri)=lower(:q) or lower(regexp_replace(ref.iri,'^.*[/#:]',''))=lower(:q)
          ) or exists (
            select from jsonb_array_elements_text(jsonb_path_query_array(r.definition_json,
              '$.rangeRefs[*] ? (@.type() == "string")')) ref(iri)
            where lower(ref.iri)=lower(:q) or lower(regexp_replace(ref.iri,'^.*[/#:]',''))=lower(:q)
          )))
        """;
    String joins=publicationSet==null ? SEARCH_JOINS : searchJoins(":publicationSet");
    String sql="""
        with search_terms as (
          select tsvector_to_array(to_tsvector('italian',:q)) terms
        )
        select %s,p.publication_set_id,p.checksum publication_checksum,
          case when lower(a.semantic_id)=lower(:q) or lower(a.local_name)=lower(:q) then 10
               when exists(select 1 from jsonb_each_text(r.label_json) l where lower(l.value)=lower(:q)) then 8
               else 0 end + greatest(similarity(a.semantic_id,:q),similarity(a.local_name,:q)) +
          ts_rank(jsonb_to_tsvector('simple',jsonb_build_array(r.label_json,r.description_json,%s),'["string"]'),
                  plainto_tsquery('simple',:q)) + least(.95, .15 * coalesce(description.hits,0)) score%s
        %s
        cross join search_terms
        left join lateral (
          select count(*) hits from unnest(search_terms.terms) word
          where word = any(tsvector_to_array(jsonb_to_tsvector('italian',r.description_json,'["string"]')))
        ) description on a.artifact_type='CLASS'
        where r.lifecycle_status=:status
          and (:status<>'DRAFT' or a.retired_at is null)
          and (:status<>'ACTIVE' or (%s))
          and (%s%s)
        """.formatted(refs == null ? DETAIL : DETAIL+PublishedReferences.FIELDS,
            SEARCH_DEFINITION,refs == null ? "" : ","+lexical+" lexical_match",
            refs == null ? joins : joins+PublishedReferences.JOIN,CURRENT_PUBLISHED,
            lexical, refs == null ? "" : namedReferences);
    var params=new LinkedHashMap<String,Object>();
    params.put("q",q.strip()); params.put("iriQuery",q.strip().matches("[A-Za-z][A-Za-z0-9+.-]*:\\S+"));
    params.put("status",status);
    if(publicationSet!=null)params.put("publicationSet",publicationSet);
    if(type!=null){sql+=" and a.artifact_type=:type";params.put("type",type);}
    if(namespace!=null){sql+=" and a.namespace=:namespace";params.put("namespace",namespace);}
    if (refs != null) {
      if (filtered && type == null) sql+=" and a.artifact_type in ('PROPERTY','RELATIONSHIP')";
      sql+=" order by score desc,a.semantic_id,r.revision_no desc";
      var query = db.sql(sql).params(params);
      var rows = searchSnapshot.execute(ignored -> {
        var hierarchy = new java.util.HashMap<String,Map<String,Integer>>();
        if (filtered) {
          var graph = classHierarchy.current(refs.ontology());
          if (domain != null) hierarchy.put(domain,graph.get(domain));
          if (range != null) hierarchy.computeIfAbsent(range,graph::get);
        }
        return refs.search(query,q.strip(),domain,range,limit,hierarchy,visible);
      });
      // Check the admitted release outside the database snapshot used for matching.
      refs.checkCurrent();
      return boundedResult(JsonbRows.decode(json, rows));
    }
    for(var filter:Map.of("DOMAIN",domain==null?"":domain,"RANGE",range==null?"":range).entrySet()) {
      if(!filter.getValue().isEmpty()) {
        String key=filter.getKey().toLowerCase(Locale.ROOT);
        sql+=" and "+referenceFilter(filter.getKey(),":"+key,live);
        params.put(key,filter.getValue());
      }
    }
    sql+=" order by score desc,a.semantic_id,r.revision_no desc";
    var query=db.sql(sql).params(params).withFetchSize(16);
    var rows=searchSnapshot.execute(ignored -> query.query((org.springframework.jdbc.core.ResultSetExtractor<List<Map<String,Object>>>) rs -> {
      var mapper=new org.springframework.jdbc.core.ColumnMapRowMapper();
      var result=new ArrayList<Map<String,Object>>();
      while(result.size()<limit && rs.next()){
        if(visible.test(rs.getObject("artifact_id",UUID.class)))result.add(mapper.mapRow(rs,result.size()));
      }
      return result;
    }));
    return boundedResult(JsonbRows.decode(json, rows));
  }

  public record ReleaseTerm(String semanticId, String semanticVersion, UUID revisionId,
                            UUID publicationSetId, String artifactType) {}

  // One snapshot of the requested publication, including members carried over from prior sets.
  Map<String, ReleaseTerm> releaseTerms(UUID publicationSet, List<String> ids) {
    var rows = db.sql("""
        select a.semantic_id,r.semantic_version,r.revision_id,m.publication_set_id,a.artifact_type
        """ + PUBLICATION_JOINS + """
        join ouf_sem.artifact_active_revision ar on ar.artifact_id=a.artifact_id and ar.revision_id=r.revision_id
        where a.semantic_id=m.semantic_id and s.status='PUBLISHED' and r.lifecycle_status='ACTIVE'
          and a.retired_at is null and m.publication_set_id=:set and m.semantic_id in (:ids)
        """).param("set", publicationSet).param("ids", ids)
        .query((rs, i) -> new ReleaseTerm(rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class),
            rs.getObject(4, UUID.class), rs.getString(5))).list();
    var terms = new HashMap<String, ReleaseTerm>();
    for (var term : rows)
      if (terms.putIfAbsent(term.semanticId(), term) != null) throw new RowModelRemote.TermNotInRelease();
    return terms;
  }

  FamilyHierarchy familyDefinitions(UUID publicationSet, List<UUID> revisions) {
    var graph = new FamilyHierarchy();
    var snapshots = new PublishedRdfSnapshot();
    db.sql("select a.semantic_id,a.artifact_type,r.definition_json definition " + PublishedReferences.FIELDS
        + " " + PUBLICATION_JOINS + PublishedReferences.JOIN + """
        where m.publication_set_id=:set and m.revision_id in (:revisions)
          and a.semantic_id=m.semantic_id and s.status='PUBLISHED'
        """).param("set", publicationSet).param("revisions", revisions)
        .query((org.springframework.jdbc.core.RowCallbackHandler) row -> {
          String iri = row.getString("semantic_id");
          String type = row.getString("artifact_type");
          String hash = row.getString("rdf_hash");
          if (hash != null) {
            var model = snapshots.verifiedModel(row.getBytes("rdf_bytes"), row.getString("rdf_media"), hash);
            try { graph.add(model.getResource(iri), type); }
            finally { model.close(); }
          } else {
            try { graph.addNative(iri, type, json.readTree(row.getString("definition"))); }
            catch (JsonProcessingException invalid) { throw new IllegalStateException("SEM_READ_JSON_INVALID"); }
          }
        });
    return graph;
  }

  public record ExactPublication(String semanticId, String semanticVersion, UUID revisionId,
                                 UUID publicationSetId, String artifactType, String status) {}

  public ExactPublication exact(String semanticId, UUID revision, UUID publicationSet) {
    bounded(semanticId, "semanticId", 2048, true);
    if (revision == null || publicationSet == null) throw new IllegalArgumentException("SEM_REFERENCE_INVALID");
    var rows = db.sql("""
        select a.semantic_id,r.semantic_version,r.revision_id,m.publication_set_id,a.artifact_type,r.lifecycle_status
        """ + PUBLICATION_JOINS + """
        join ouf_sem.artifact_active_revision ar on ar.artifact_id=a.artifact_id and ar.revision_id=r.revision_id
        where a.semantic_id=m.semantic_id and s.status='PUBLISHED' and r.lifecycle_status='ACTIVE'
          and a.retired_at is null and m.semantic_id=:id and m.revision_id=:revision and m.publication_set_id=:set
        """).param("id", semanticId).param("revision", revision).param("set", publicationSet)
        .query((rs, i) -> new ExactPublication(rs.getString(1), rs.getString(2), rs.getObject(3, UUID.class),
            rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6))).list();
    if (rows.size() != 1) throw new NoSuchElementException("SEMANTIC_REFERENCE_NOT_FOUND");
    return boundedResult(rows.getFirst());
  }

  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private ReferenceRevisions references;
  public Map<String,Object> resolve(String semanticId,UUID revision,UUID publicationSet) {
    bounded(semanticId,"semanticId",2048,true);
    if(publicationSet==null)throw new IllegalArgumentException("SEM_REFERENCE_INVALID");
    var rows=db.sql("select "+DETAIL+"""
        ,coalesce(o.canonical_uri,a.semantic_id) canonical_uri,
        """+PUBLICATION_FIELDS+" "+PUBLICATION_JOINS+"""
        left join lateral (select canonical_uri from ouf_sem.external_semantic_origin x
          where x.artifact_id=a.artifact_id order by canonical_uri limit 1) o on true
        where m.publication_set_id=:p and m.semantic_id=:s
          and (m.revision_id=cast(:r as uuid) or (cast(:r as uuid) is null and a.artifact_type in ('DATATYPE','VALUE_MAP')))
          and
        """+VISIBLE_REFERENCE).param("p",publicationSet).param("r",revision).param("s",semanticId).query().listOfRows();
    if(rows.size()!=1)throw new NoSuchElementException("SEMANTIC_REFERENCE_NOT_FOUND");
    var row=JsonbRows.decode(json, rows.getFirst());
    boolean valueMap="VALUE_MAP".equals(row.get("artifact_type"));
    if (valueMap || "DATATYPE".equals(row.get("artifact_type"))) {
      try {
        String canonical=canonicalDefinition(json,row.get("definition"));
        row.put("definition",json.readValue(canonical,Map.class));
        row.put("definitionSha256",definitionSha256(canonical));
      } catch(JsonProcessingException impossible) {
        throw new IllegalStateException("SEM_READ_JSON_INVALID",impossible);
      }
    }
    if (references!=null) references.detail(row);
    revision=(UUID)row.get("revision_id");
    var dependencies=db.sql("""
        select dependency_type,dependency_role,target_semantic_id,target_revision_id
        from ouf_sem.semantic_dependency where source_revision_id=:r
        order by dependency_role,dependency_type,target_semantic_id limit 101
        """).param("r",revision).query().listOfRows();
    row.put("dependencies",dependencies.subList(0,Math.min(100,dependencies.size())));
    row.put("dependencies_partial",dependencies.size()>100);
    var snapshots=db.sql("""
        select snapshot_id,media_type,content_hash,statement_count,
          octet_length(content_bytes) byte_count,
          case when octet_length(content_bytes)<=8388608 then content_bytes end content_bytes
        from ouf_sem.revision_rdf_snapshot where revision_id=:r
        """).param("r",revision).query().listOfRows();
    if(!snapshots.isEmpty()) {
      var snapshot=snapshots.get(0);
      if(((Number)snapshot.get("byte_count")).longValue()>8388608)
        throw new IllegalArgumentException("SEM_READ_RDF_SIZE_LIMIT");
      byte[] bytes=(byte[])snapshot.get("content_bytes");
      String mediaType=(String)snapshot.get("media_type"),hash=snapshot.get("content_hash").toString().strip();
      var rdf=new PublishedRdfSnapshot();
      if(snapshot.get("snapshot_id")==null) {
        long count=((Number)snapshot.get("statement_count")).longValue();
        row.put("rdf_snapshot",rdf.project(bytes,mediaType,hash,count));
      } else {
        var projection=new LinkedHashMap<>(rdf.projectAdopted(bytes,mediaType,hash));
        projection.put("snapshot_id",snapshot.get("snapshot_id"));
        projection.put("byte_count",bytes.length);
        projection.put("content_path","/api/semantic/v1/publication-sets/"+publicationSet+"/artifacts/"+row.get("artifact_id"));
        row.put("rdf_snapshot",projection);
        int available=maxResultBytes-encodedSize(row);
        // A large graph still has an exact authorized representation at the pinned publication.
        if(available<0) {
          projection.put("statements",List.of());
          projection.put("partial",((Number)projection.get("statement_count")).longValue()>0);
          available=maxResultBytes-encodedSize(row);
        }
        if(4L*((bytes.length+2)/3)+20<=available)
          projection.put("content_base64",Base64.getEncoder().encodeToString(bytes));
      }
    }
    return boundedResult(row,valueMap?MAX_VALUE_MAP_RESULT_BYTES:maxResultBytes);
  }

  static String canonicalDefinition(ObjectMapper json,Object definition) throws JsonProcessingException {
    return json.writer(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .without(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT).writeValueAsString(definition);
  }

  static String definitionSha256(String canonical) {
    try {
      byte[] digest=java.security.MessageDigest.getInstance("SHA-256")
          .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch(java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static void bounded(String value,String name,int max,boolean required) {
    if((required && (value==null || value.isBlank())) ||
        (value!=null && (value.isBlank() || value.length()>max)))
      throw new IllegalArgumentException("SEM_READ_INPUT_INVALID:"+name);
  }
  private int encodedSize(Object result) {
    try {return json.writeValueAsBytes(result).length;}
    catch(JsonProcessingException e){throw new IllegalStateException("SEM_READ_JSON_INVALID",e);}
  }
  private <T> T boundedResult(T result) {
    return boundedResult(result,maxResultBytes);
  }
  private <T> T boundedResult(T result,int maxBytes) {
    if(encodedSize(result)>maxBytes)throw new IllegalArgumentException("SEM_READ_RESULT_TOO_LARGE");
    return result;
  }
}

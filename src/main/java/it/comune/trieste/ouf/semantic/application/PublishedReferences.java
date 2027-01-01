package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaRelease;
import org.apache.jena.vocabulary.RDF;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.adapters.discovery.ClassExpressions;
import it.comune.trieste.ouf.semantic.application.AssessmentRules.Match;
import it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import java.sql.*;
import java.util.*;
import org.apache.jena.rdf.model.Model;
import org.apache.jena.vocabulary.OWL;
import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.simple.JdbcClient;

/** One request, one admitted ontology. No assertion survives a release change. */
final class PublishedReferences {
  // Bind the revision, not just its IRI. V13 covers imports and historical
  // adoptions, including anonymous assertions absent from definition_json.
  static final String JOIN = " left join ouf_sem.revision_rdf_snapshot rdf on rdf.revision_id=r.revision_id ";
  static final String FIELDS = ",rdf.media_type rdf_media,rdf.content_hash rdf_hash,rdf.content_bytes rdf_bytes";
  private boolean references;
  void includeReferenceDefinitions() { references=true; }
  private final RowModelCatalog catalog;
  private final RowModelCatalog.Release release;
  private final TableOntology ontology;
  private final ObjectMapper json;
  private final RdfInterchangeCodec codec = new RdfInterchangeCodec(new SafeRdfParser());
  private final PublishedRdfSnapshot snapshots = new PublishedRdfSnapshot();
  private final Map<UUID,TableOntology.Term> terms = new LinkedHashMap<>() {
    @Override protected boolean removeEldestEntry(Map.Entry<UUID,TableOntology.Term> entry) {
      return size() > 128;
    }
  };

  PublishedReferences(RowModelCatalog catalog, TableOntology discovery, UUID publicationSet, ObjectMapper json) {
    this.json = json;
    this.catalog = catalog != null && catalog.live() ? catalog : null;
    release = this.catalog == null ? null : this.catalog.snapshot();
    if (release != null && publicationSet != null && !publicationSet.equals(release.view().catalog().publicationSetId()))
      throw new RowModelRemote.Stale();
    var table = release == null ? discovery : release.evaluator().table();
    ontology = table != null && table.discoveryDisabled() ? null : table;
  }

  void checkCurrent() {
    if (catalog != null && catalog.snapshot() != release) throw new RowModelCatalog.Temporary();
  }

  Match match(ResultSet row, String domain, String range) throws SQLException {
    if (domain == null && range == null) return Match.UNFILTERED;
    if (!AssessmentRules.propertyType(row.getString("artifact_type"))) return null;
    return AssessmentRules.match(ontology,term(row),domain,range);
  }

  TableOntology ontology() { return ontology; }

  private TableOntology.Term term(ResultSet row) throws SQLException {
    UUID revision = row.getObject("revision_id",UUID.class);
    var term = terms.get(revision);
    if (term == null) {
      String type = row.getString("artifact_type");
      String iri = row.getString("semantic_id");
      String hash = row.getString("rdf_hash");
      var source = new TableOntology.Release(row.getString("publication_set_id"), revision.toString(), hash, null);
      // The immutable RDF is authoritative even when the adoption also
      // projected some named references into the definition.
      Model model;
      if (hash != null) {
        model = snapshots.verifiedModel(row.getBytes("rdf_bytes"), row.getString("rdf_media"), hash);
      } else {
        try {
          var definition=json.readTree(row.getString("definition"));
          if (references && "RELATIONSHIP".equals(type)
              && ReferenceDefinitionV1.CONTRACT.equals(definition.path("contract").textValue())
              && revision.toString().equals(definition.path("revisionId").textValue())) {
            var view=(com.fasterxml.jackson.databind.node.ObjectNode)definition;
            view.putArray("domainRefs").add(definition.path("domain"));
            view.putArray("rangeRefs").add(definition.path("range"));
          }
          model = codec.nativeView(iri,type,null,null,definition);
        }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("SEM_READ_JSON_INVALID"); }
      }
      try { term = TableOntology.assertedTerm(model, iri, type, source); }
      finally { model.close(); }
      if (ontology != null) term = ontology.effective(term);
      terms.put(revision, term);
    }
    return term;
  }

  static ReferenceCandidates.Fact fact(String kind,String iri,JsonNode labels,JsonNode doc,Model rdf,
                                       String origin,ReferenceDefinitionV1 active) {
    if (active!=null) {
      var value=active.definition();
      return new ReferenceCandidates.Fact(value.path("iri").textValue(),"RELATIONSHIP",labels,
          ClassExpressions.named(Set.of(value.get("domain").asText())),
          ClassExpressions.named(Set.of(value.get("range").asText())),
          value.get("inverseIri").asText(),Set.of(),null,null,value.get("origin").asText(),active);
    }
    if (!ReferenceDefinitionV1.iri(iri) || ReferenceDefinitionV1.CONTRACT.equals(doc.path("contract").asText())) return null;
    if ("CLASS".equals(kind))
      return new ReferenceCandidates.Fact(iri,kind,labels,ClassExpressions.NONE,ClassExpressions.NONE,
          null,Set.of(),null,null,origin,null);
    if (!AssessmentRules.propertyType(kind) || doc.hasNonNull("vocabularyRef")) return null;
    var model=rdf==null?new RdfInterchangeCodec(new SafeRdfParser()).nativeView(iri,kind,null,null,doc):rdf;
    try {
      var term=TableOntology.assertedTerm(model,iri,kind,null);
      var subject=model.getResource(iri);
      if (subject.hasProperty(RDF.type,OWL.DeprecatedProperty)
          || subject.listProperties(org.apache.jena.vocabulary.OWL2.deprecated).toList().stream()
              .anyMatch(s->!s.getObject().isLiteral() || !"false".equals(s.getString()))) return null;
      if (RowModelIndex.propertyKind(term.rdfTypes(),false) && "PROPERTY".equals(kind))
        return new ReferenceCandidates.Fact(iri,kind,labels,term.domain(),term.range(),null,
            OntopiaRelease.namedAssertions(subject,OWL.equivalentProperty),null,null,origin,null);
      if (!RowModelIndex.propertyKind(term.rdfTypes(),true)) return null;
      var inverses=OntopiaRelease.namedAssertions(subject,OWL.inverseOf);
      String inverse=rdf==null?doc.path("inverseRef").textValue():inverses.size()==1?inverses.iterator().next():null;
      if (!ReferenceDefinitionV1.iri(inverse)) return null;
      Integer maxOut=subject.hasProperty(RDF.type,OWL.FunctionalProperty)?1:null;
      Integer maxIn=subject.hasProperty(RDF.type,OWL.InverseFunctionalProperty)?1:null;
      if (rdf==null && doc.hasNonNull("maxCardinality")) {
        var limit=doc.path("maxCardinality");
        if (!limit.isIntegralNumber() || !limit.canConvertToInt() || limit.intValue()<0) return null;
        maxOut=limit.intValue();
      }
      return new ReferenceCandidates.Fact(iri,"RELATIONSHIP",labels,term.domain(),term.range(),inverse,
          Set.of(),maxOut,maxIn,origin,null);
    } finally { if (rdf==null) model.close(); }
  }

  private static final String THING = OWL.Thing.getURI();

  private record Via(String ref, int distance) {
    static final Via UNFILTERED = new Via(null,0);
    static final Via UNRESTRICTED = new Via(null,Integer.MAX_VALUE);
  }

  private static final Comparator<Via> NEAREST = Comparator.comparingInt(Via::distance).thenComparing(Via::ref);

  private static Via applicable(String requested, Map<String,Integer> ancestors, ClassExpressions expression,
      boolean domain, boolean unions) {
    if (requested == null) return Via.UNFILTERED;
    var declarations = expression.declarations(unions);
    if (declarations == null) return null;
    if (declarations.isEmpty()) return domain ? Via.UNRESTRICTED : null;

    var actual = domain ? TableDiscovery.DataType.UNKNOWN : AssessmentRules.literalType(requested);
    Via nearest = null;
    for (var alternatives : declarations) {
      Via match = null;
      for (String ref : alternatives) {
        Integer distance = ancestors.get(ref);
        if (ref.equals(requested)) distance = 0;
        else if (actual == TableDiscovery.DataType.UNKNOWN && THING.equals(ref)) distance = Integer.MAX_VALUE - 1;
        else if (actual != TableDiscovery.DataType.UNKNOWN) {
          if (AssessmentRules.acceptsLiteral(actual, AssessmentRules.expectedLiteral(actual,ref,true))) distance = 1;
        }
        if (distance == null) continue;
        var via = new Via(ref,distance);
        if (match == null || NEAREST.compare(via,match) < 0) match = via;
      }
      if (match == null) return null;
      if (nearest == null || NEAREST.compare(match,nearest) < 0) nearest = match;
    }
    return nearest;
  }

  private static boolean names(String q, ClassExpressions expression) {
    var groups = expression.declarations();
    if (groups == null) return expression.named().stream().anyMatch(iri -> matchesName(q,iri));
    return groups.stream().flatMap(Set::stream).anyMatch(iri -> matchesName(q,iri));
  }

  private static boolean matchesName(String q, String iri) {
    int start = Math.max(iri.lastIndexOf(':'), Math.max(iri.lastIndexOf('/'), iri.lastIndexOf('#')))+1;
    return iri.equalsIgnoreCase(q) || iri.substring(start).equalsIgnoreCase(q);
  }

  // SQL provides the text order and stable database tie-breaks. Only a
  // tie on score needs reordering. Never truncate before checking assertions.
  List<Map<String,Object>> search(JdbcClient.StatementSpec query, String q, String domain, String range, int limit,
      Map<String,Map<String,Integer>> hierarchy, java.util.function.Predicate<UUID> visible) {
    record Hit(double score, Via domain, Via range, int position, Map<String,Object> details) {}
    var order = Comparator.comparingDouble(Hit::score).reversed()
        .thenComparingInt(h -> h.domain.distance()).thenComparingInt(h -> h.range.distance())
        .thenComparingInt(Hit::position);
    var domainAncestors = domain == null ? Map.<String,Integer>of() : hierarchy.getOrDefault(domain, Map.of());
    var rangeAncestors = range == null ? Map.<String,Integer>of() : hierarchy.getOrDefault(range, Map.of());
    var best = new ArrayList<Hit>();
    var mapper = new ColumnMapRowMapper();
    query.withFetchSize(16).query((ResultSetExtractor<Integer>) rows -> {
      int position = 0;
      while (rows.next()) {
        double score = rows.getDouble("score");
        if (best.size() == limit && score < best.getLast().score()) break;
        if (!visible.test(rows.getObject("artifact_id",UUID.class))) continue;
        boolean property = AssessmentRules.propertyType(rows.getString("artifact_type"));
        if (!property && (domain != null || range != null)) continue;
        var term = property ? term(rows) : null;
        if (!rows.getBoolean("lexical_match") && (term == null || !names(q,term.domain()) && !names(q,term.range()))) continue;
        var viaDomain = term == null ? Via.UNFILTERED : applicable(domain,domainAncestors,term.domain(),true,true);
        var viaRange = term == null ? Via.UNFILTERED : applicable(range,rangeAncestors,term.range(),false,term.objectProperty());
        if (viaDomain == null || viaRange == null) continue;
        var details = mapper.mapRow(rows, position);
        details.remove("rdf_bytes");
        details.remove("rdf_media");
        details.remove("rdf_hash");
        details.remove("lexical_match");
        if (term != null) {
          details.put("domainRefs",List.copyOf(term.domains()));
          details.put("rangeRefs",List.copyOf(term.ranges()));
          details.put("applicableVia",viaDomain.ref() == null ? viaRange.ref() : viaDomain.ref());
          if (domain != null && range != null) {
            var byRole = new LinkedHashMap<String,String>();
            byRole.put("domain",viaDomain.ref());
            byRole.put("range",viaRange.ref());
            details.put("applicableViaByRole",byRole);
          }
        }
        var hit = new Hit(score, viaDomain, viaRange, position++, details);
        best.add(-Collections.binarySearch(best, hit, order)-1, hit);
        if (best.size() > limit) best.removeLast();
      }
      return position; // JdbcClient rejects a null result.
    });
    return best.stream().map(Hit::details).toList();
  }
}

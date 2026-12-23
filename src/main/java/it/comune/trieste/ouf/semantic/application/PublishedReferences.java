package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.application.AssessmentRules.Match;
import it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import java.sql.*;
import java.util.*;
import org.apache.jena.rdf.model.Model;
import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.simple.JdbcClient;

/** One request, one admitted ontology. No assertion survives a release change. */
final class PublishedReferences {
  // Bind the revision, not just its IRI. V13 covers imports and historical
  // adoptions, including anonymous assertions absent from definition_json.
  static final String JOIN = " left join ouf_sem.revision_rdf_snapshot rdf on rdf.revision_id=r.revision_id ";
  static final String FIELDS = ",rdf.media_type rdf_media,rdf.content_hash rdf_hash,rdf.content_bytes rdf_bytes";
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
    String type = row.getString("artifact_type");
    if (!AssessmentRules.propertyType(type)) return null;
    UUID revision = row.getObject("revision_id",UUID.class);
    var term = terms.get(revision);
    if (term == null) {
      String iri = row.getString("semantic_id");
      String hash = row.getString("rdf_hash");
      var source = new TableOntology.Release(row.getString("publication_set_id"), revision.toString(), hash, null);
      // The immutable RDF is authoritative even when the adoption also
      // projected some named references into the definition.
      Model model;
      if (hash != null) {
        model = snapshots.verifiedModel(row.getBytes("rdf_bytes"), row.getString("rdf_media"), hash);
      } else {
        try { model = codec.nativeView(iri, type, null, null, json.readTree(row.getString("definition"))); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("SEM_READ_JSON_INVALID"); }
      }
      try { term = TableOntology.assertedTerm(model, iri, type, source); }
      finally { model.close(); }
      if (ontology != null) term = ontology.effective(term);
      terms.put(revision, term);
    }
    return AssessmentRules.match(ontology,term,domain,range);
  }

  // SQL provides the text order and stable database tie-breaks. Only a
  // tie on score needs reordering. Never truncate before checking assertions.
  List<Map<String,Object>> search(JdbcClient.StatementSpec query, String domain, String range, int limit) {
    record Hit(double score, Match match, int position, Map<String,Object> details) {}
    var order = Comparator.comparingDouble(Hit::score).reversed()
        .thenComparingInt(h -> h.match.domain()).thenComparingInt(h -> h.match.range())
        .thenComparingInt(Hit::position);
    var best = new ArrayList<Hit>();
    var mapper = new ColumnMapRowMapper();
    query.withFetchSize(16).query((ResultSetExtractor<Integer>) rows -> {
      int position = 0;
      while (rows.next()) {
        double score = rows.getDouble("score");
        if (best.size() == limit && score < best.getLast().score()) break;
        var match = match(rows, domain, range);
        if (match == null) continue;
        var details = mapper.mapRow(rows, position);
        details.remove("rdf_bytes");
        details.remove("rdf_media");
        details.remove("rdf_hash");
        var hit = new Hit(score, match, position++, details);
        best.add(-Collections.binarySearch(best, hit, order)-1, hit);
        if (best.size() > limit) best.removeLast();
      }
      return position; // JdbcClient rejects a null result.
    });
    checkCurrent();
    return best.stream().map(Hit::details).toList();
  }
}

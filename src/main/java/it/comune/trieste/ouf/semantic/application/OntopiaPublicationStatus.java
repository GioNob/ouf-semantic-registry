package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProperties;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaRelease;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OntopiaPublicationStatus {
  private static final int MAX_EXCLUDED = 10_000;
  private final JdbcTemplate db;
  @Value("${ouf.semantic.row-model.codelist-v3-enabled:false}")
  private boolean valuesV3;
  @Value("${ouf.semantic.column-meaning-enabled:false}")
  private boolean columns;
  private final boolean valuesV2;
  private final String manifest, scope, tenant;

  public OntopiaPublicationStatus(JdbcTemplate db, OntopiaMirrorProperties mirror, boolean enabled, String tenant) {
    this(db,mirror,enabled,tenant,false);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public OntopiaPublicationStatus(JdbcTemplate db, OntopiaMirrorProperties mirror,
      @Value("${ouf.semantic.ontopia-publication.enabled:false}") boolean enabled,
      @Value("${ouf.semantic.row-model.remote.tenant:}") String tenant,
      @Value("${ouf.semantic.row-model.codelist-v2-enabled:false}") boolean valuesV2) {
    this.valuesV2 = valuesV2;
    this.db = db;
    this.tenant = tenant;
    manifest = enabled && mirror.enabled() ? mirror.manifestSha256().strip().toLowerCase(Locale.ROOT) : null;
    scope = manifest == null ? null : RowModelJson.JSON.valueToTree(OntopiaRelease.namespaces(mirror)).toString();
  }

  private record Release(UUID set, String commit) {}

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String,Object> read() {
    if (manifest == null) return Map.of("status","DISABLED");
    // Match after selecting the latest OntoPiA release, so a rollback cannot confirm an old pin.
    var releases = db.query("""
        select publication_set_id,source_commit from (
          select r.* from ouf_sem.ontopia_release r join ouf_sem.semantic_publication_set using(publication_set_id)
          where status='PUBLISHED' order by publication_no desc limit 1
        ) latest where manifest_sha256=? and namespaces=?::jsonb
          and (not ? or admission_rules=?)
        """, (rs,i) -> new Release(rs.getObject(1,UUID.class),rs.getString(2)), manifest, scope,
        columns, OntopiaPublication.COLUMNS);
    if (releases.isEmpty()) return progress();
    var release = releases.getFirst();
    var counts = db.queryForMap("""
        select count(*) filter(where a.artifact_type='CLASS') as classes,
               count(*) filter(where a.artifact_type='PROPERTY') as properties,
               count(*) filter(where a.artifact_type='RELATIONSHIP') as relations
        from ouf_sem.ontopia_result r join ouf_sem.artifact_revision v using(revision_id)
        join ouf_sem.semantic_artifact a using(artifact_id)
        where r.publication_set_id=? and r.outcome in ('ADDED','CHANGED','UNCHANGED','RETAINED')
        """, release.set());
    // A confirmed deprecation retains its reason in the history.
    var excluded = db.query("""
        select semantic_id,reason from ouf_sem.ontopia_result
        where publication_set_id=? and (outcome in ('EXCLUDED','CONFLICT')
          or (outcome='RETIRED' and reason<>'REMOVED'))
        order by semantic_id collate "C" limit ?
        """, (rs,i) -> Map.of("iri",rs.getString(1),"reason",
            reason(rs.getString(2))),
        release.set(), MAX_EXCLUDED + 1);
    if (excluded.size() > MAX_EXCLUDED) throw new RowModelCatalog.Unavailable();
    // Only the latest release opens a warning. A clear definition or a proven
    // retirement closes it without changing the audit history of earlier sets.
    // Private consumer counts must not influence public order or truncation.
    var retained = db.query("""
        select h.semantic_id,coalesce(nullif(v.label_json->>'it',''),h.semantic_id),h.reason,
               h.revision_id,origin.manifest_sha256,v.definition_json #>> '{adoptionProvenance,sourceLocation}',
               v.definition_json #>> '{adoptionProvenance,fileSha256}'
        from ouf_sem.ontopia_result h join ouf_sem.artifact_revision v using(revision_id)
        join ouf_sem.ontopia_revision o using(revision_id)
        join ouf_sem.ontopia_release origin on origin.publication_set_id=o.publication_set_id
        where h.publication_set_id=? and h.outcome='RETAINED'
        order by h.semantic_id collate "C" limit ?
        """, (rs,i) -> Map.of("iri",rs.getString(1),"name",rs.getString(2),
            "reason",reason(rs.getString(3)),"revisionId",rs.getString(4),
            "manifestSha256",rs.getString(5),"sourceLocation",rs.getString(6),"fileSha256",rs.getString(7)),
        release.set(),MAX_EXCLUDED+1);
    var result = new LinkedHashMap<String,Object>();
    if (!retained.isEmpty()) {
      result.put("retained",retained.subList(0,Math.min(MAX_EXCLUDED,retained.size())));
      result.put("retainedTruncated",retained.size()>MAX_EXCLUDED);
    }
    if (valuesV3) result.put("codelistV3",CodelistV2Store.status(db,tenant,release.set(),true));
    if (valuesV2) result.put("codelistV2",CodelistV2Store.status(db,tenant,release.set()));
    result.putAll(Map.of("status","PUBLISHED","incidentOpen",!retained.isEmpty(),"commit",release.commit(),"manifestSha256",manifest,
        "classes",counts.get("classes"),"properties",counts.get("properties"),
        "relations",counts.get("relations"),"excluded",excluded));
    return result;
  }

  private Map<String,Object> progress() {
    var operation = RowModelCatalogAttempts.operation(tenant, OntopiaPublication.identity(manifest, scope, columns));
    var progress = db.query("""
        select state,next_at,rejected_pin,failing_since,now()
        from ouf_sem.ontopia_publication_attempt where operation_id=?
          and frame_generation=(select generation from ouf_sem.discovery_frame where state='ACTIVE')
        """, rs -> {
          if (!rs.next()) return null;
          return reservation(rs.getString(1),rs.getTimestamp(2).toInstant(),rs.getString(3),
              rs.getTimestamp(4).toInstant(),rs.getTimestamp(5).toInstant());
        }, operation);
    if (progress != null) return progress;

    return db.query("""
        select state,next_at,rejected_pin,attempts,deadline<=now() from ouf_sem.row_model_catalog_load where tenant_id=?
        """, rs -> {
          if (rs.next()) {
            String state = rs.getString(1);
            if ("PAUSED".equals(state) || "EXHAUSTED".equals(state))
              return Map.of("status","WAITING","reason","CATALOG_PAUSED","retryAt",rs.getTimestamp(2).toInstant().toString(),
                  "incidentOpen",rs.getInt(4)>=128 || rs.getBoolean(5) || "EXHAUSTED".equals(state));
            // BLOCKED is specific to the serialized RowModelCatalog.Pins. Backoff is tenant-wide.
            String rejected = rs.getString(3);
            if ("BLOCKED".equals(state) && rejected != null &&
                (rejected.equals("invalid") || rejected.endsWith("/invalid") || rejected.endsWith(", mirrorManifestSha256=" + manifest + "]")))
              return Map.of("status","REJECTED","reason","CATALOG_REJECTED");
          }
          return Map.of("status","PENDING");
        }, tenant);
  }

  // One V46 row per operation and generation, also during a retry. Admission
  // removes it atomically, so no poll, replica or restart can duplicate the incident.
  static Map<String,Object> reservation(String state, Instant next, String reason, Instant since, Instant now) {
    if ("ONTOPIA_ABNORMAL_LOSS".equals(reason) || "ONTOPIA_REMOVAL_UNPROVEN".equals(reason)
        || "ONTOPIA_AMBIGUOUS_IDENTITY".equals(reason))
      return Map.of("status","REJECTED","reason",reason,"incidentOpen",true);
    boolean open = !now.isBefore(since.plus(Duration.ofHours(24)));
    if ("BUILDING".equals(state)) {
      if (reason == null) return Map.of("status","PENDING","incidentOpen",open);
      return Map.of("status","REJECTED","reason",reason,"incidentOpen",open);
    }
    return Map.of("status",reason == null ? "WAITING" : "REJECTED",
        "reason",reason == null ? "PUBLICATION_PAUSED" : reason,"retryAt",next.toString(),"incidentOpen",open);
  }

  static String reason(String code) {
    return switch (code) {
      case "EXISTING_IDENTITY" -> "IRI già presente nel catalogo";
      case "PUBLISHED_IDENTITY" -> "Resta la revisione del Comune. OntoPiA propone lo stesso IRI";
      case "PUBLISHED_KIND_CONFLICT" -> "Resta la revisione del Comune. OntoPiA propone un tipo di termine diverso (classe o proprietà)";
      case "PUBLISHED_PROPERTY_CONFLICT" -> "Resta la revisione del Comune. OntoPiA propone un tipo di proprietà diverso";
      case "PUBLISHED_DATATYPE_CONFLICT" -> "Resta la revisione del Comune. OntoPiA propone un tipo di dato diverso";
      case "ONTOPIA_AMBIGUOUS_IDENTITY" -> "Tipo del termine o dichiarazione di deprecazione ambigui";
      case "ONTOPIA_REMOVAL_UNPROVEN" -> "La nuova copia non dimostra il ritiro del termine";
      case "ONTOPIA_TERM_TEXT_INVALID" -> "Testo del termine non rappresentabile nella nuova copia";
      case "ONTOPIA_TERM_RDF_INVALID" -> "Definizione RDF illeggibile nella nuova copia";
      case "CANDIDATE_METADATA_AMBIGUOUS" -> "Editore o licenza con più valori discordanti";
      case "CANDIDATE_METADATA_UNRESOLVED" -> "Editore o licenza non leggibili";
      case "DOMAIN_MISSING" -> "Dominio mancante";
      case "RANGE_MISSING" -> "Codominio mancante";
      case "DOMAIN_EXPRESSION_UNRESOLVED" -> "Dominio non risolto";
      case "RANGE_EXPRESSION_UNRESOLVED" -> "Codominio non risolto";
      case "DEPRECATED" -> "Termine deprecato";
      default -> "Termine non ammesso";
    };
  }
}

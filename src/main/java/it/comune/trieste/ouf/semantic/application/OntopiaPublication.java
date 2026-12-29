package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.JSON;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.domain.SafeRdfParser;
import it.comune.trieste.ouf.semantic.domain.DiscoveryText;
import java.util.*;
import org.apache.jena.vocabulary.OWL;
import org.springframework.jdbc.core.JdbcTemplate;

/** D-180 is a system publication, never a review decision. The catalog worker owns the transaction. */
final class OntopiaPublication {
  private final JdbcTemplate db;
  private final DiscoveryService discovery;
  private final OntopiaMirrorProperties config;
  private final String scope;
  private final boolean columns;
  static final String ORIGINAL = "D-180/v1", COLUMNS = "D-187/v1";

  OntopiaPublication(JdbcTemplate db, DiscoveryService discovery, OntopiaMirrorProperties config, String policy) {
    this(db, discovery, config, policy, false);
  }

  OntopiaPublication(JdbcTemplate db, DiscoveryService discovery, OntopiaMirrorProperties config, String policy,
                     boolean columns) {
    this.columns = columns;
    if (!"D-180".equals(policy) || !config.enabled()) throw new IllegalArgumentException("ONTOPIA_POLICY_REQUIRED");
    this.db = db;
    this.discovery = discovery;
    this.config = config;
    this.scope = JSON.valueToTree(OntopiaRelease.namespaces(config)).toString();
  }

  record Plan(UUID set, String manifest, String commit, String data, long generation, String conflicts,
              Set<UUID> removals, Map<UUID,String> retained) {
    Plan(UUID set, String manifest, String commit, String data, long generation) {
      this(set,manifest,commit,data,generation,"{}",Set.of(),Map.of());
    }
    Plan withConflicts(Map<String,String> reasons) {
      return reasons.isEmpty() ? this : new Plan(set,manifest,commit,data,generation,
          JSON.valueToTree(reasons).toString(),removals,retained);
    }
  }

  String identity() {
    return identity(config.manifestSha256().strip().toLowerCase(Locale.ROOT), scope, columns);
  }

  static String identity(String manifest, String scope, boolean columns) {
    return identity(manifest, scope) + (columns ? "\n" + COLUMNS : "");
  }

  static String identity(String manifest, String scope) { return manifest + "\n" + scope; }

  long checkFrame() { return discovery.requireActiveFrame(); }

  void boundTransaction() {
    db.execute("set local lock_timeout='3s'");
    db.execute("set local statement_timeout='120s'");
  }

  Plan prepare(RowModelCatalog.Pins pins, LiveCatalog.Head head, OntopiaMirrorProvider mirror) throws java.io.IOException {
    String hash = pins.mirrorManifestSha256();
    if (!hash.equals(OntopiaRelease.pin(mirror)) || !hash.equalsIgnoreCase(config.manifestSha256().strip()))
      throw new IllegalStateException("ONTOPIA_PIN_CHANGED");
    long generation = checkFrame();
    var prior = db.queryForList("""
        select manifest_sha256, admission_rules, frame_generation, namespaces::text as namespaces
        from ouf_sem.ontopia_release
        join ouf_sem.semantic_publication_set using(publication_set_id) order by publication_no desc limit 1
        """);
    if (!prior.isEmpty()) {
      var last = prior.getFirst();
      if (!JSON.readTree(scope).equals(JSON.readTree((String)last.get("namespaces"))))
        throw new IllegalStateException("ONTOPIA_SCOPE_CHANGED");
      long previous = ((Number)last.get("frame_generation")).longValue();
      if (generation < previous) throw new IllegalStateException("ONTOPIA_SUPERSEDED");
      if (hash.equals(last.get("manifest_sha256"))) {
        if (!columns || COLUMNS.equals(last.get("admission_rules"))) return null;
      } else if (db.queryForObject("select exists(select from ouf_sem.ontopia_release where manifest_sha256=?)",
          Boolean.class, hash) && (generation == previous || !discovery.namesPublicationMirror(mirror)))
        throw new IllegalStateException("ONTOPIA_SUPERSEDED");
    }
    // A replacement mount cannot serve the outgoing event for ACK. The new
    // complete publication supersedes that notice inside the outbox transaction.
    if (head.pending() && head.previous() != null && hash.equals(head.previous().mirror()))
      throw new RowModelCatalog.Temporary();
    var verified = OntopiaMirrorProvider.forCatalog(config, mirror);
    if (verified != mirror) throw new IllegalStateException("ONTOPIA_NOT_VERIFIED");
    var items = OntopiaRelease.prepare(mirror, columns);
    var invalid = new HashMap<String,String>();
    var data = payload(items,invalid);
    boolean unreadable = items.isEmpty() ? OntopiaRelease.unreadable(mirror)
        : items.size()==invalid.size() && invalid.values().stream().allMatch("ONTOPIA_TERM_RDF_INVALID"::equals);
    if (unreadable || items.isEmpty() && prior.isEmpty())
      throw new IllegalStateException("ONTOPIA_EMPTY_SCOPE");
    var removals = new HashSet<UUID>();
    var retained = new HashMap<UUID,String>();
    var defined = OntopiaRelease.defined(mirror);
    var active = db.queryForList("""
        with last_release as (
          select publication_set_id from ouf_sem.ontopia_release join ouf_sem.semantic_publication_set using(publication_set_id)
          where status='PUBLISHED' order by publication_no desc limit 1
        )
        select a.semantic_id,a.artifact_type,ar.revision_id,h.source_path,h.source_hash
        from ouf_sem.artifact_active_revision ar join ouf_sem.semantic_artifact a using(artifact_id)
        join ouf_sem.ontopia_revision o using(revision_id)
        left join ouf_sem.ontopia_result h on h.revision_id=ar.revision_id
          and h.publication_set_id=(select publication_set_id from last_release)
        """);
    for (var row : active) {
      String iri = (String)row.get("semantic_id");
      var item = items.get(iri);
      var revision = (UUID)row.get("revision_id");
      String problem = invalid.get(iri);
      if (OntopiaRelease.unreadable(mirror,iri)) problem = "ONTOPIA_TERM_RDF_INVALID";
      else if (item != null && !item.candidate().artifactType().equals(row.get("artifact_type")))
        problem = "ONTOPIA_AMBIGUOUS_IDENTITY";
      if (problem == null) {
        if (item != null && item.reason() == null) continue;
        if (OntopiaRelease.removalProven(mirror, (String)row.get("source_path"), (String)row.get("source_hash"),
            iri, item, defined)) {
          removals.add(revision);
          continue;
        }
        problem = item == null || "DEPRECATED".equals(item.reason()) ? "ONTOPIA_REMOVAL_UNPROVEN" : item.reason();
      }
      retained.put(revision,problem);
    }
    return new Plan(UUID.randomUUID(), hash, OntopiaRelease.commit(config, hash), data, generation,
        "{}",Set.copyOf(removals),Map.copyOf(retained));
  }

  static String payload(Map<String,OntopiaRelease.Item> items) {
    return payload(items,new HashMap<>());
  }

  private static String payload(Map<String,OntopiaRelease.Item> items, Map<String,String> invalid) {
    var rows = JSON.createArrayNode();
    items.forEach((iri, item) -> {
      var candidate = item.candidate();
      var row = rows.addObject().put("iri", iri).put("kind", candidate.artifactType()).put("reason", item.reason());
      row.put("source_path",item.sourceFile()).put("source_hash",item.fileHash());
      // Even a rejected definition must have a representable provenance row.
      if (!DiscoveryText.valid(item.sourceFile())) {
        invalid.put(iri,"ONTOPIA_TERM_TEXT_INVALID");
        row.remove("source_path");
        row.put("reason",invalid.get(iri));
        return;
      }
      if (item.reason() != null) return;
      try {
        describe(row,iri,item);
        if (DiscoveryText.valid(row)) return;
        invalid.put(iri,"ONTOPIA_TERM_TEXT_INVALID");
      } catch (SafeRdfParser.UnsafeRdf malformed) {
        invalid.put(iri,"ONTOPIA_TERM_RDF_INVALID");
      } catch (GovernanceService.Conflict metadata) {
        if (!"CANDIDATE_METADATA_AMBIGUOUS".equals(metadata.getMessage())
            && !"CANDIDATE_METADATA_UNRESOLVED".equals(metadata.getMessage())) throw metadata;
        invalid.put(iri,metadata.getMessage());
      }
      row.retain("iri","kind","source_path","source_hash").put("reason",invalid.get(iri));
    });
    return rows.toString();
  }

  private static void describe(com.fasterxml.jackson.databind.node.ObjectNode row, String iri, OntopiaRelease.Item item) {
    var candidate = item.candidate();
    if (candidate.content().length > SafeRdfParser.MAX_BYTES
        || candidate.ontologyProvenance().length > 65536)
      throw new SafeRdfParser.UnsafeRdf("RDF_SIZE_LIMIT");
    var model = new PublishedRdfSnapshot().verifiedModel(candidate.content(), candidate.mediaType(), digest(candidate.content()));
    try {
      var subject = model.getResource(iri);
      var definition = row.putObject("definition");
      if (!"CLASS".equals(candidate.artifactType())) {
        definition.set("domainRefs", JSON.valueToTree(item.domain().named()));
        if (subject.hasProperty(org.apache.jena.vocabulary.RDF.type, OWL.ObjectProperty))
          definition.set("rangeRefs", JSON.valueToTree(item.range().named()));
      }
      var proof = row.putObject("proof");
      if (!item.derivation().isEmpty()) {
        proof.set("derivation", JSON.valueToTree(item.derivation()));
        proof.set("domain", JSON.valueToTree(item.domain()));
        proof.set("range", JSON.valueToTree(item.range()));
        definition.set("derivation", proof.get("derivation"));
      }
      var companion = candidate.ontologyProvenance();
      var provenance = definition.putObject("adoptionProvenance").put("providerId", OntopiaMirrorProvider.ID)
          .put("canonicalUri", iri).put("sourceLocation", candidate.sourceLocation())
          .put("fileSha256", item.fileHash()).put("rdfSha256", digest(candidate.content()))
          .put("ontologySha256", digest(companion));
      row.put("ns", item.namespace()).put("localname", item.name()).put("statements", item.statements())
          .put("rdf", candidate.content()).put("companion", companion);
      row.set("labels", labels(candidate.labels(), item.copiedLabel(), item.name(), provenance));
      var metadata = CandidateAdoptionService.metadata(subject, companion, digest(companion));
      row.set("descriptions", JSON.valueToTree(metadata.descriptions()));
      provenance.put("publisher", metadata.publisher()).put("license", metadata.license())
          .put("licenseWarning", metadata.license() == null ? "licenza mancante" : null);
    } finally { model.close(); }
  }

  // The review page needs an Italian name. The verified copy may keep one that the term's own
  // statements do not carry. Without either, show the source name and say where it comes from.
  private static com.fasterxml.jackson.databind.JsonNode labels(Map<String,String> source, String copied, String name,
      com.fasterxml.jackson.databind.node.ObjectNode provenance) {
    var labels = new TreeMap<>(source);
    if (labels.getOrDefault("it", "").isBlank() && copied != null) {
      labels.put("it", copied);
      provenance.put("italianLabelSource", "ONTOPIA_COPY");
    } else if (labels.getOrDefault("it", "").isBlank()) {
      boolean english = !labels.getOrDefault("en", "").isBlank();
      labels.put("it", english ? labels.get("en") : name.replaceAll("[_-]+", " ")
          .replaceAll("(?<=[\\p{Ll}\\d])(?=\\p{Lu})|(?<=\\p{Lu})(?=\\p{Lu}\\p{Ll})", " ").strip());
      provenance.put("italianLabelSource", english ? "ENGLISH_LABEL" : "LOCAL_NAME");
    }
    return JSON.valueToTree(labels);
  }

  static String digest(byte[] bytes) {
    try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
    catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }

  Map<String,TableOntology.Proof> proofs(UUID set) {
    var proofs = new HashMap<String,TableOntology.Proof>();
    db.query("""
        select m.semantic_id,(o.proof || jsonb_build_object('revision',m.revision_id))::text,m.revision_id
        from ouf_sem.semantic_publication_member m join ouf_sem.ontopia_revision o using(revision_id)
        where m.publication_set_id=? and o.proof<>'{}'::jsonb
        """, rs -> {
          try {
            var proof = JSON.readValue(rs.getString(2), TableOntology.Proof.class);
            if (proof != null && proof.valid()) {
              if (columns || !proof.columnRule()) proofs.put(rs.getString(1), proof);
              return;
            }
          } catch (java.io.IOException malformed) { /* Discard this derivation only. */ }
          CatalogTerm.exclude(rs.getObject(3,UUID.class),"ONTOPIA_PROOF_INVALID");
        }, set);
    return Map.copyOf(proofs);
  }

  static boolean abnormalLoss(long used, long retired, long retained) {
    long affected = retired + retained;
    return affected >= 2 && affected * 4 > used;
  }

  // No network or RDF parsing while holding the publication fence.
  void publish(Plan plan, int attempts) {
    if (checkFrame() != plan.generation) throw new ArtifactService.Conflict(DiscoveryFrame.DENIED);
    db.update("""
        insert into ouf_sem.semantic_publication_set
        values (?,nextval('ouf_sem.publication_no_seq'),encode(sha256(convert_to(?,'UTF8')),'hex'),
                now(),'SYSTEM:ONTOPIA','BUILDING')
        """, plan.set, plan.set.toString());
    db.update("""
        insert into ouf_sem.ontopia_release(publication_set_id,manifest_sha256,source_commit,namespaces,
            frame_generation,policy_ref,actor,attempts,admission_rules)
        values (?,?,?,?::jsonb,?,'D-180','SYSTEM:ONTOPIA',?,?)
        """, plan.set, plan.manifest, plan.commit, scope, plan.generation, attempts, columns ? COLUMNS : ORIGINAL);
    db.update("""
        create temporary table d180_context on commit drop as
        select *,?::jsonb as retained from ouf_sem.ontopia_release where publication_set_id=?
        """, JSON.valueToTree(plan.retained).toString(), plan.set);
    db.update("""
        create temporary table d180_input on commit drop as
        select iri,kind,reason,source_path,source_hash,?::jsonb ->> iri as conflict_reason,ns,localname,statements,definition,proof,labels,descriptions,
               decode(rdf,'base64') rdf,decode(companion,'base64') companion
        from jsonb_to_recordset(?::jsonb) i(iri text,kind text,reason text,source_path text,source_hash text,ns text,localname text,
             statements bigint,definition jsonb,proof jsonb,labels jsonb,descriptions jsonb,rdf text,companion text)
        """, plan.conflicts, plan.data);
    if (plan.removals.size() + plan.retained.size() >= 2)
      db.execute("lock table ouf_sem.semantic_consumer_reference in share mode nowait");
    try {
      db.execute(new org.springframework.core.io.ClassPathResource("ontopia-publication.sql")
          .getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
      // Validate the actual locked delta before committing any effects, including the outbox.
      var retired = db.queryForList("select old_id from d180_delta where outcome='RETIRED'", UUID.class);
      var retained = db.queryForList("select old_id from d180_delta where outcome='RETAINED'", UUID.class);
      if (!plan.removals.containsAll(retired)) throw new IllegalStateException("ONTOPIA_REMOVAL_UNPROVEN");
      if (!plan.retained.keySet().equals(Set.copyOf(retained))) throw new RowModelCatalog.Temporary();
      if (retired.size() + retained.size() >= 2 && Boolean.TRUE.equals(db.queryForObject("""
          select count(*), count(*) filter(where outcome='RETIRED'), count(*) filter(where outcome='RETAINED')
          from d180_delta where consumer_count>0 and outcome in ('RETIRED','RETAINED','UNCHANGED','CHANGED')
          """, (rs,i) -> abnormalLoss(rs.getLong(1),rs.getLong(2),rs.getLong(3)))))
        throw new IllegalStateException("ONTOPIA_ABNORMAL_LOSS");
    } catch (java.io.IOException missing) {
      throw new IllegalStateException("ONTOPIA_SQL_MISSING", missing);
    }
  }
}

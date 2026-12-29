package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.JSON;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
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

  record Plan(UUID set, String manifest, String commit, String data, long generation, String conflicts) {
    Plan(UUID set, String manifest, String commit, String data, long generation) {
      this(set,manifest,commit,data,generation,"{}");
    }
    Plan withConflicts(Map<String,String> reasons) {
      return reasons.isEmpty() ? this : new Plan(set,manifest,commit,data,generation,JSON.valueToTree(reasons).toString());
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
    if (head.pending()) throw new RowModelCatalog.Temporary();
    var verified = OntopiaMirrorProvider.forCatalog(config, mirror);
    if (verified != mirror) throw new IllegalStateException("ONTOPIA_NOT_VERIFIED");
    var items = OntopiaRelease.prepare(mirror, columns);
    if (items.isEmpty() && prior.isEmpty()) throw new IllegalStateException("ONTOPIA_EMPTY_SCOPE");
    return new Plan(UUID.randomUUID(), hash, OntopiaRelease.commit(config, hash), payload(items), generation);
  }

  static String payload(Map<String,OntopiaRelease.Item> items) {
    var rows = JSON.createArrayNode();
    items.forEach((iri, item) -> {
      var candidate = item.candidate();
      var row = rows.addObject().put("iri", iri).put("kind", candidate.artifactType()).put("reason", item.reason());
      if (item.reason() != null) return;
      var model = new PublishedRdfSnapshot().verifiedModel(candidate.content(), candidate.mediaType(),
          digest(candidate.content()));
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
    });
    return rows.toString();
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
        select * from ouf_sem.ontopia_release where publication_set_id=?
        """, plan.set);
    db.update("""
        create temporary table d180_input on commit drop as
        select iri,kind,reason,?::jsonb ->> iri as conflict_reason,ns,localname,statements,definition,proof,labels,descriptions,
               decode(rdf,'base64') rdf,decode(companion,'base64') companion
        from jsonb_to_recordset(?::jsonb) i(iri text,kind text,reason text,ns text,localname text,
             statements bigint,definition jsonb,proof jsonb,labels jsonb,descriptions jsonb,rdf text,companion text)
        """, plan.conflicts, plan.data);
    try {
      db.execute(new org.springframework.core.io.ClassPathResource("ontopia-publication.sql")
          .getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    } catch (java.io.IOException missing) {
      throw new IllegalStateException("ONTOPIA_SQL_MISSING", missing);
    }
  }
}

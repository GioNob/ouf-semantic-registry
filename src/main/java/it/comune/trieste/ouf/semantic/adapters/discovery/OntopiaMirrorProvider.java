package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.application.GovernanceService;
import it.comune.trieste.ouf.semantic.application.NamespaceFilteredDiscoveryProvider;
import it.comune.trieste.ouf.semantic.application.RowModelCatalog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@EnableConfigurationProperties(OntopiaMirrorProperties.class)
public class OntopiaMirrorProvider implements NamespaceFilteredDiscoveryProvider,
    it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.HealthProbe {
  public static final String ID = "ONTOPIA_MIRROR";
  public static final String REJECTED = "ONTOPIA_SNAPSHOT_REJECTED";
  public static final String SNAPSHOT_UNAVAILABLE = "ONTOPIA_SNAPSHOT_UNAVAILABLE";
  private static final String LINEAGE = "https://w3id.org/ouf/semantic/provenance#";
  private final OntopiaMirrorProperties config;
  private final OntopiaSnapshot.Verified snapshot;
  private final OntopiaIndex index;
  private final boolean missing;
  private final String rejection;
  private final boolean unions;
  private final OntopiaHistoricalLabels.Sources labelSources;
  private volatile OntopiaMirrorProvider restored;

  public record LabelEvidence(String value, String predicate, String sourceRef, String fileSha256) {}

  /** Reuse only an identical, verified projection. The row-model has independent release pins. */
  public static OntopiaMirrorProvider forCatalog(OntopiaMirrorProperties config, OntopiaMirrorProvider discovery)
      throws IOException {
    var directory = config.snapshotDirectory();
    if (directory == null || directory.toString().isBlank()) throw new IllegalArgumentException();
    for (String file : List.of(OntopiaSnapshot.MANIFEST, OntopiaSnapshot.ARTIFACT)) {
      if (!Files.readAttributes(directory.resolve(file), java.nio.file.attribute.BasicFileAttributes.class)
          .isRegularFile()) throw new IOException("Invalid snapshot file");
    }
    if (discovery != null && discovery.index != null && config.equals(discovery.config)) {
      OntopiaSnapshot.verifyFiles(directory, discovery.snapshot);
      return discovery;
    }
    return new OntopiaMirrorProvider(config, discovery != null && discovery.unions);
  }

  public OntopiaMirrorProvider(OntopiaMirrorProperties config) { this(config, false); }

  /** Class unions are read only with the live catalog. The historical search stays unchanged. */
  @org.springframework.beans.factory.annotation.Autowired
  public OntopiaMirrorProvider(OntopiaMirrorProperties config,
      @org.springframework.beans.factory.annotation.Value("${ouf.semantic.row-model.live-catalog:false}") boolean live) {
    this(config, live, true);
  }

  private OntopiaMirrorProvider(OntopiaMirrorProperties config, boolean live, boolean report) {
    this.config = config;
    this.unions = live;
    OntopiaSnapshot.Verified verified = null;
    OntopiaIndex loaded = null;
    String rejected = null;
    var directory = config.snapshotDirectory();
    missing = config.enabled() && (directory == null || directory.toString().isBlank()
        || !Files.isRegularFile(directory) && Files.notExists(directory.resolve(OntopiaSnapshot.MANIFEST))
            && Files.notExists(directory.resolve(OntopiaSnapshot.ARTIFACT)));
    var sources = OntopiaHistoricalLabels.Sources.EMPTY;
    if (config.enabled() && !missing) {
      try {
        verified = OntopiaSnapshot.read(directory, config.manifestSha256());
        try {
          sources = OntopiaHistoricalLabels.read(directory, verified);
        } catch (IOException | RuntimeException error) {
          if (report) LoggerFactory.getLogger(OntopiaMirrorProvider.class).warn("ONTOPIA_HISTORICAL_LABEL_SOURCES_REJECTED");
        }
        loaded = new OntopiaIndex(verified, sources.labels());
      } catch (OntopiaSnapshot.TopConceptRebuildRequired error) {
        rejected = OntopiaSnapshot.REBUILD_REQUIRED;
      } catch (IOException | RuntimeException error) {
        rejected = REJECTED;
      }
    }
    if (report && rejected != null) LoggerFactory.getLogger(OntopiaMirrorProvider.class).warn("{}", rejected);
    snapshot = verified;
    index = loaded;
    rejection = rejected;
    labelSources = sources;
  }

  @Override public String providerId() { return ID; }
  @Override public String configurationIdentity(){
    if (REJECTED.equals(rejection)) return rejectedIdentity();
    return config.toString()+"|"+checkpointIdentity()+"|"+rejection;
  }
  public String rejectedIdentity() { return config+"|null|"+REJECTED; }
  public boolean verifiedAtStartup() { return index != null; }
  @Override public boolean enabled() { return config.enabled(); }

  public boolean awaitingRepair() { return REJECTED.equals(rejection) && restored == null; }

  @Override public void probe(Instant deadline) {
    if (!Instant.now().isBefore(deadline) || !verifyDiscoverySnapshot() || !Instant.now().isBefore(deadline))
      throw new BoundedGatewayClient.ProviderFailure(REJECTED);
  }

  /** Called outside the transaction, only after reserving a local health check. */
  boolean verifyDiscoverySnapshot() {
    if (!enabled() || missing) return false;
    if (awaitingRepair()) {
      var candidate = new OntopiaMirrorProvider(config, unions, false);
      if (candidate.index == null) return false;
      restored = candidate;
      return true;
    }
    var current = restored == null ? this : restored;
    if (current.index == null) return false;
    try {
      OntopiaSnapshot.verifyFiles(config.snapshotDirectory(), current.snapshot);
      return true;
    } catch (IOException | RuntimeException invalid) {
      return false;
    }
  }

  /** Exact identity is independent of the namespace filter and discovery ranking. */
  public boolean containsIri(String iri) {
    if (restored != null) return restored.containsIri(iri);
    if (!enabled() || !OntopiaSnapshot.admits(iri)) return false;
    if (rejection != null) throw new GovernanceService.Conflict(rejection);
    if (index == null) throw new RowModelCatalog.Unavailable();
    return index.contains(iri);
  }

  OntopiaIndex tableIndex() { return index; }
  boolean admits(String iri) { return config.admits(iri); }
  String tableSource(OntopiaIndex.Entry entry) {
    return OntopiaSnapshot.sourceLocation(config.provenanceBaseUrl(), snapshot.manifest().commit(),
        entry.definition().sourceFile());
  }
  String tableRelease() { return snapshot == null ? null : snapshot.manifestSha256(); }

  LabelEvidence historicalLabel(OntopiaIndex.Entry entry) {
    if (entry.italianLabel() != null) return null;
    var assertion = labelSources.labels().get(new OntopiaSnapshot.Key(entry.uri(), entry.definition().type()));
    if (assertion == null) return null;
    var manifest = snapshot.manifest();
    return new LabelEvidence(assertion.value(), assertion.predicate(),
        OntopiaSnapshot.sourceLocation(config.provenanceBaseUrl(), manifest.commit(), assertion.path()),
        manifest.files().get(assertion.path()));
  }

  /** Match a persisted candidate to the verified release before adding an assertion to its draft. */
  public LabelEvidence historicalLabel(String iri, String type, String source, String rdfHash, String companionHash) {
    if (restored != null) return restored.historicalLabel(iri, type, source, rdfHash, companionHash);
    if (labelSources.labels().isEmpty()) return null;
    var entry = verifiedEntry(iri, type, source, rdfHash, companionHash);
    return entry == null ? null : historicalLabel(entry);
  }

  public boolean verifiesCandidate(String iri, String type, String source, String rdfHash, String companionHash) {
    if (restored != null) return restored.verifiesCandidate(iri, type, source, rdfHash, companionHash);
    return verifiedEntry(iri, type, source, rdfHash, companionHash) != null;
  }

  private OntopiaIndex.Entry verifiedEntry(String iri, String type, String source, String rdfHash, String companionHash) {
    if (index == null || !admits(iri)) return null;
    var corpus = index.corpus(type);
    if (corpus == null) return null;
    return corpus.terms().stream().filter(entry -> entry.uri().equals(iri) && tableSource(entry).equals(source)
        && tableContentHash(entry).equals(rdfHash) && tableCompanionHash(entry).equals(companionHash)).findFirst().orElse(null);
  }

  /** The existing catalog generation also binds the configured ranking settings. */
  String catalogIdentity() {
    if (missing) return "missing:" + config.manifestSha256().strip().toLowerCase(Locale.ROOT);
    if (index == null) return null;
    String identity = snapshot.manifestSha256() + "\n" + index.sha256 + "\n" + config.ranking()
        + "\n" + String.join("\n", new TreeSet<>(config.namespacePrefixes()));
    return OntopiaSnapshot.sha256(identity.getBytes(StandardCharsets.UTF_8));
  }

  /** Discovery steps are reusable only with the same ranking and verified auxiliary inputs. */
  public String checkpointIdentity() {
    if (restored != null) return restored.checkpointIdentity();
    var catalog = catalogIdentity();
    if (catalog == null || missing) return catalog;
    var identity = new StringBuilder("ontopia-discovery-ranking-v3\n").append(catalog)
        .append('\n').append(config.maxCandidates()).append('\n').append(unions);
    labelSources.files().forEach((path, hash) -> identity.append('\n').append(hash).append(' ').append(path));
    return OntopiaSnapshot.sha256(identity.toString().getBytes(StandardCharsets.UTF_8));
  }

  @Override public FilteredResult searchWithNamespaceFilter(Query query) {
    if (restored != null) return restored.searchWithNamespaceFilter(query);
    if (!enabled()) return new FilteredResult(new SearchResult(List.of(), 0), 0);
    checkDeadline(query);
    if (missing) return empty(SNAPSHOT_UNAVAILABLE, "La release locale OntoPiA non è disponibile.");
    if (rejection != null) throw new BoundedGatewayClient.ProviderFailure(rejection);
    var corpus = index.corpus(query.artifactType());
    if (corpus == null) return empty(DiscoveryLexicalRanking.NO_CANDIDATE, "Il tipo richiesto è assente nella release locale.");
    var evidence = new DiscoveryLexicalRanking.Evidence(query, 16);
    OntopiaIndex.Profile profile = null;
    if (query.context().rowClass() != null && SchemaGovHLazy.dataColumn(query)) {
      String row = query.context().rowClassUri() == null
          ? index.resolve(query.context().rowClass(), config::admits)
          : index.resolve(query.context().rowClassUri().toString(), config::admits);
      if (row == null) return empty(DiscoveryLexicalRanking.NO_CANDIDATE, "Classe della riga assente o ambigua nella release locale.");
      profile = index.profile(row, config::admits, unions);
    }
    boolean classes = "CLASS".equals(query.artifactType());
    var literalIntent = OntopiaKeywords.words(query.intent());
    record Ranked(OntopiaIndex.Entry entry, DiscoveryLexicalRanking.Match match, boolean exact) {}
    var matches = new ArrayList<Ranked>();
    int excluded = 0, missingDomains = 0;
    for (var entry : corpus.matching(evidence.intent())) {
      checkDeadline(query);
      int hop = profile == null ? 0 : profile.hop(entry);
      boolean inScope = config.admits(entry.uri());
      boolean domainGap = entry.domainGap(unions) != null;
      if (profile != null && hop == 0 && !domainGap) continue;
      var match = DiscoveryLexicalRanking.score(evidence, entry.term(), corpus.weights(), config.ranking(), hop,
          index.sampleCoverage(entry, evidence.samples()));
      boolean exact = classes && !literalIntent.isEmpty() && entry.term().labels().stream()
          .anyMatch(label -> OntopiaKeywords.words(label.text()).equals(literalIntent));
      double threshold = config.ranking().threshold();
      if (exact) {
        double definitionCeiling = threshold + .10 * (1 - threshold);
        if (match.score() <= definitionCeiling) {
          double score = definitionCeiling + (1 - definitionCeiling) * (.01 + .99 * match.score());
          match = new DiscoveryLexicalRanking.Match(score, match.reason(), match.label());
        }
      } else if (classes && threshold < 1 && match.score() < threshold) {
        double definition = DiscoveryLexicalRanking.definitionMatch(evidence.intent(), entry.term(), corpus.weights());
        if (definition > 0) match = new DiscoveryLexicalRanking.Match(
            threshold + .10 * (1 - threshold) * definition,
            "CLASS_DEFINITION", match.label());
      }
      if (match.score() < threshold) continue;
      if (!inScope) excluded++;
      else if (profile != null && hop == 0) missingDomains++;
      else matches.add(new Ranked(entry, match, exact));
    }
    var candidates = matches.stream().sorted(Comparator.comparing(Ranked::exact)
        .thenComparingDouble(hit -> hit.match().score()).reversed()
        .thenComparing(hit -> hit.entry().uri())).limit(config.maxCandidates())
        .map(hit -> candidate(hit.entry(), hit.match())).toList();
    String domainGap = missingDomains == 0 ? "" : " Proprietà con dominio assente o non risolto: " + missingDomains + ".";
    var diagnostics = candidates.isEmpty() ? diagnostic(DiscoveryLexicalRanking.NO_CANDIDATE,
        "Nessun termine locale supera la soglia di pertinenza e i vincoli di classe." + domainGap)
        : missingDomains == 0 ? null : diagnostic("DOMAIN_EVIDENCE_INCOMPLETE", domainGap.strip());
    checkDeadline(query);
    return new FilteredResult(new SearchResult(candidates, 0, 0, 0, diagnostics), excluded);
  }

  private static FilteredResult empty(String code, String explanation) {
    return new FilteredResult(new SearchResult(List.of(), 0, 0, 0, diagnostic(code, explanation)), 0);
  }

  private static SearchDiagnostics diagnostic(String code, String explanation) {
    return new SearchDiagnostics(code, explanation, 0, List.of());
  }

  private static void checkDeadline(Query query) {
    if (Thread.currentThread().isInterrupted()) throw new BoundedGatewayClient.ProviderFailure("PROVIDER_INTERRUPTED");
    if (!Instant.now().isBefore(query.deadline())) throw new BoundedGatewayClient.ProviderFailure("PROVIDER_TIMEOUT");
  }

  private Candidate candidate(OntopiaIndex.Entry entry, DiscoveryLexicalRanking.Match match) {
    return candidate(entry, match.score(), List.of(match.reason()));
  }

  Candidate exact(OntopiaIndex.Entry entry) {
    return candidate(entry, 1, List.of("ASSERTED_CSV_PATH"));
  }

  private Candidate candidate(OntopiaIndex.Entry entry, double score, List<String> reasons) {
    var definition = entry.definition();
    String source = tableSource(entry);
    var labels = new TreeMap<String, String>();
    definition.labels().forEach((language, values) -> {
      if (!"it".equals(language) && !values.isEmpty()) labels.put(language, values.getFirst());
    });
    if (entry.italianLabel() != null) labels.put("it", entry.italianLabel());
    else {
      var historical = historicalLabel(entry);
      if (historical != null) labels.put("it", historical.value());
    }
    var gap = entry.domainGap(unions);
    var gaps = gap == null ? List.<String>of() : List.of(gap);
    return new Candidate(definition.uri(), source, definition.type().name(), "HIGH",
        score, reasons, gaps,
        definition.rdf().getBytes(StandardCharsets.UTF_8), "application/n-triples",
        companion(entry).getBytes(StandardCharsets.UTF_8), Map.copyOf(labels));
  }

  String tableContentHash(OntopiaIndex.Entry entry) {
    return OntopiaSnapshot.sha256(entry.definition().rdf().getBytes(StandardCharsets.UTF_8));
  }
  String tableCompanionHash(OntopiaIndex.Entry entry) {
    return OntopiaSnapshot.sha256(companion(entry).getBytes(StandardCharsets.UTF_8));
  }
  private String companion(OntopiaIndex.Entry entry) {
    var definition = entry.definition();
    var manifest = snapshot.manifest();
    String source = tableSource(entry);
    return triple(source, "providerId", ID) + triple(source, "commit", manifest.commit())
        + triple(source, "fileSha256", definition.fileSha256())
        + triple(source, "snapshotSha256", manifest.artifactSha256())
        + triple(source, "manifestSha256", snapshot.manifestSha256()) + triple(source, "indexSha256", index.sha256)
        + Objects.toString(definition.ontologyRdf(), "");
  }

  private static String triple(String source, String property, String value) {
    return "<" + source + "> <" + LINEAGE + property + "> \"" + value + "\" .\n";
  }
}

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
public class OntopiaMirrorProvider implements NamespaceFilteredDiscoveryProvider {
  public static final String ID = "ONTOPIA_MIRROR";
  public static final String SNAPSHOT_UNAVAILABLE = "ONTOPIA_SNAPSHOT_UNAVAILABLE";
  private static final String LINEAGE = "https://w3id.org/ouf/semantic/provenance#";
  private final OntopiaMirrorProperties config;
  private final OntopiaSnapshot.Verified snapshot;
  private final String structuralHash;
  private final OntopiaIndex index;
  private final boolean missing;
  private final String rejection;
  private final boolean unions;
  private final OntopiaHistoricalLabels.Sources labelSources;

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
          LoggerFactory.getLogger(OntopiaMirrorProvider.class).warn("ONTOPIA_HISTORICAL_LABEL_SOURCES_REJECTED");
        }
        loaded = new OntopiaIndex(verified, sources.labels());
      } catch (OntopiaSnapshot.TopConceptRebuildRequired error) {
        rejected = OntopiaSnapshot.REBUILD_REQUIRED;
      } catch (IOException | RuntimeException error) {
        rejected = "ONTOPIA_SNAPSHOT_REJECTED";
      }
    }
    if (rejected != null) LoggerFactory.getLogger(OntopiaMirrorProvider.class).warn("{}", rejected);
    snapshot = verified;
    structuralHash = verified == null ? null : verified.structuralHash();
    index = loaded;
    rejection = rejected;
    labelSources = sources;
  }

  @Override public String displayName() { return "Copia OntoPiA"; }
  @Override public String providerId() { return ID; }
  @Override public String configurationIdentity(){
    return config.toString()+"|"+checkpointIdentity()+"|"+rejection;
  }
  @Override public boolean enabled() { return config.enabled(); }

  /** Exact identity is independent of the namespace filter and discovery ranking. */
  public boolean containsIri(String iri) {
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
  OntopiaSnapshot.Verified snapshot() { return snapshot; }
  java.nio.file.Path snapshotDirectory() { return config.snapshotDirectory(); }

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
    if (labelSources.labels().isEmpty()) return null;
    var entry = verifiedEntry(iri, type, source, rdfHash, companionHash);
    return entry == null ? null : historicalLabel(entry);
  }

  public boolean verifiesCandidate(String iri, String type, String source, String rdfHash, String companionHash) {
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
    String identity = snapshot.manifestSha256() + "\n" + structuralHash + "\n" + config.ranking()
        + "\n" + String.join("\n", new TreeSet<>(config.namespacePrefixes()));
    return OntopiaSnapshot.sha256(identity.getBytes(StandardCharsets.UTF_8));
  }

  /** Discovery steps are reusable only with the same ranking and verified auxiliary inputs. */
  public String checkpointIdentity() {
    var catalog = catalogIdentity();
    if (catalog == null || missing) return catalog;
    var identity = new StringBuilder("ontopia-discovery-ranking-v4\n").append(catalog)
        .append('\n').append(config.maxCandidates()).append('\n').append(unions);
    labelSources.files().forEach((path, hash) -> identity.append('\n').append(hash).append(' ').append(path));
    return OntopiaSnapshot.sha256(identity.toString().getBytes(StandardCharsets.UTF_8));
  }

  @Override public FilteredResult searchWithNamespaceFilter(Query query) {
    if (!enabled()) return new FilteredResult(new SearchResult(List.of(), 0), 0);
    checkDeadline(query);
    if (missing) return empty(SNAPSHOT_UNAVAILABLE, "La release locale OntoPiA non è disponibile.");
    if (rejection != null) throw new BoundedGatewayClient.ProviderFailure(rejection);
    var corpus = index.corpus(query.artifactType());
    if (corpus == null) return empty(DiscoveryLexicalRanking.NO_CANDIDATE, "Il tipo richiesto è assente nella release locale.");
    var evidence = new DiscoveryLexicalRanking.Evidence(query, 16);
    OntopiaIndex.Profile profile = null;
    if (query.context().rowClass() != null && LiveCatalogHLazy.dataColumn(query)) {
      String row = query.context().rowClassUri() == null
          ? index.resolve(query.context().rowClass(), config::admits)
          : index.resolve(query.context().rowClassUri().toString(), config::admits);
      if (row == null) return empty(DiscoveryLexicalRanking.NO_CANDIDATE, "Classe della riga assente o ambigua nella release locale.");
      profile = index.profile(row, config::admits, unions);
    }
    var result = rank(query, corpus, evidence, profile, null);
    if (result.fetched().candidates().isEmpty() && "PROPERTY".equals(query.artifactType())) {
      var subject = index.split(evidence.intent(), profile, config::admits, unions);
      if (subject != null)
        return rank(query, corpus, evidence.withIntent(subject.property()), profile, subject);
    }
    return result;
  }

  private FilteredResult rank(Query query, OntopiaIndex.Corpus corpus, DiscoveryLexicalRanking.Evidence evidence,
      OntopiaIndex.Profile profile, OntopiaIndex.Subject subject) {
    boolean classes = "CLASS".equals(query.artifactType());
    var literalIntent = OntopiaKeywords.words(query.intent());
    record Ranked(OntopiaIndex.Entry entry, DiscoveryLexicalRanking.Match match, boolean exact) {}
    var matches = new ArrayList<Ranked>();
    int excluded = 0, missingDomains = 0, below = 0;
    for (var entry : corpus.matching(evidence.intent())) {
      checkDeadline(query);
      int hop = profile == null ? 0 : profile.hop(entry);
      boolean inScope = config.admits(entry.uri());
      boolean domainGap = entry.domainGap(unions) != null;
      if (profile != null && hop == 0 && !domainGap) continue;
      int subjectHop = subject == null ? 0 : subject.profile().hop(entry);
      if (subject != null && subjectHop == 0 && !domainGap) continue;
      var match = DiscoveryLexicalRanking.score(evidence, entry.term(), corpus.weights(), config.ranking(), profile == null ? subjectHop : hop,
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
      if (match.score() < threshold) {
        if (inScope) below++;
        continue;
      }
      if (subject != null) match = new DiscoveryLexicalRanking.Match(match.score(),
          match.reason() + "; SUBJECT:" + subject.uri(), match.label());
      if (!inScope) excluded++;
      else if (profile != null && hop == 0) missingDomains++;
      else matches.add(new Ranked(entry, match, exact));
    }
    var candidates = matches.stream().sorted(Comparator.comparing(Ranked::exact)
        .thenComparingDouble(hit -> hit.match().score()).reversed()
        .thenComparing(hit -> hit.entry().uri())).limit(config.maxCandidates())
        .map(hit -> candidate(hit.entry(), hit.match())).toList();
    String domainGap = missingDomains == 0 ? "" : " Proprietà con dominio assente o non risolto: " + missingDomains + ".";
    String explanation = below > 0 ? "Candidate locali scartate sotto soglia: " + below + "."
        : "Nessuna corrispondenza nella copia locale entro i vincoli di ricerca.";
    if (subject != null) explanation += " SUBJECT:" + subject.uri();
    var diagnostics = candidates.isEmpty() ? diagnostic(DiscoveryLexicalRanking.NO_CANDIDATE, explanation + domainGap)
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

  // Merged files can add the label of a narrower use. Prefer the one that says what the term is named.
  private static String ownLabel(OntopiaIndex.Entry entry, List<String> values) {
    return values.stream().min(Comparator
        .comparing((String text) -> !ItalianDiscoveryText.concepts(text).equals(entry.term().localName()))
        .thenComparingInt(String::length).thenComparing(Comparator.naturalOrder())).orElseThrow();
  }

  /** The Italian name kept by the verified copy when the term's own statements do not carry it. */
  static String copiedLabel(OntopiaIndex.Entry entry) {
    var values = entry.definition().labels().getOrDefault("it", List.of()).stream().filter(v -> !v.isBlank()).toList();
    return values.isEmpty() ? null : ownLabel(entry, values);
  }

  Candidate exact(OntopiaIndex.Entry entry) {
    return candidate(entry, 1, List.of("ASSERTED_CSV_PATH"));
  }

  public record Vocabulary(String title, Candidate copy) {}

  /** A vocabulary of the verified copy with its Italian title. Null when the copy holds no such title. */
  public Vocabulary vocabulary(String iri) {
    var corpus = index == null || !admits(iri) ? null : index.corpus(OntopiaSnapshot.Kind.VOCABULARY.name());
    if (corpus == null) return null;
    var entry = corpus.terms().stream().filter(e -> e.uri().equals(iri)).findFirst().orElse(null);
    if (entry == null) return null;
    var copy = exact(entry);
    // Several vocabularies are named only by dct:title, which the verified copy keeps among its labels.
    String title = copy.labels().getOrDefault("it", copiedLabel(entry));
    return title == null ? null : new Vocabulary(title, copy);
  }

  private Candidate candidate(OntopiaIndex.Entry entry, double score, List<String> reasons) {
    var definition = entry.definition();
    String source = tableSource(entry);
    var labels = new TreeMap<String, String>();
    definition.labels().forEach((language, values) -> {
      if (!"it".equals(language) && !values.isEmpty()) labels.put(language, ownLabel(entry, values));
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
        companion(entry).getBytes(StandardCharsets.UTF_8), Map.copyOf(labels),providerId(),displayName());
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
        + triple(source, "manifestSha256", snapshot.manifestSha256()) + triple(source, "indexSha256", structuralHash)
        + Objects.toString(definition.ontologyRdf(), "");
  }

  private static String triple(String source, String property, String value) {
    return "<" + source + "> <" + LINEAGE + property + "> \"" + value + "\" .\n";
  }
}

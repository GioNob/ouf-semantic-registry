package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import it.comune.trieste.ouf.authorization.PrincipalContext;
import java.util.*;

public final class RowModelRemote {
  public static final int LIMIT = 2 * 1024 * 1024;
  public static final class TooLarge extends RuntimeException {}
  public static class Stale extends RuntimeException {}
  public static final class PagesExpired extends Stale {
    public static final String CODE = "CODELIST_PAGES_EXPIRED";
  }
  static final class StaleEvidence extends Stale {}
  /** A column was verified under a policy, a pin or a mirror that is no longer the current one. It is verified again. */
  public static final class StaleProof extends Stale {
    /** The code that already asks for a new assessment of a column. */
    public static final String CODE = "SEM_ASSESS_BINDING_STALE";
  }

  /** The live permission is missing now. It can come back, unlike an explicit denial or a revoked pin. */
  public static sealed class NotPermitted extends SecurityException permits PolicyUnavailable {
    public final java.time.Duration retryAfter;
    public NotPermitted() { this(null); }
    NotPermitted(java.time.Duration retryAfter) { this.retryAfter = retryAfter; }
  }

  public static final class PolicyUnavailable extends NotPermitted {}

  @FunctionalInterface
  public interface Authority {
    void require(String sourceRef);
    default void requireDraft(String sourceRef) { require(sourceRef); }
    /** A proof belongs to one source: a refusal can name either of them. */
    default void requireArtifact(String digest, String sourceRef) { require(digest); }
    default DiscoveryAssessmentService.AuthorityGeneration generation() { return null; }
    default PrincipalContext actor() { return null; }
  }

  private final RowModelPins pins;
  private final RowModelCatalog catalog;
  private final RowModelGateway gateway;

  private final RowModelNegotiation negotiation;
  private final RowModelProofs proofs;
  private final RowModelCsvStore csv;
  private CodelistV2Exchange secondCodes, thirdCodes;

  private CodelistV2Exchange exchangeFor(JsonNode message) {
    return CodelistV2Contract.third(message) ? thirdCodes : secondCodes;
  }

  private boolean select(JsonNode request, String stage) {
    return CodelistV2Exchange.select(request,stage,secondCodes!=null,thirdCodes!=null);
  }

  void enable(CodelistV2Exchange exchange) {
    if (exchange.third) thirdCodes = exchange;
    else secondCodes = exchange;
  }
  public static void catalogProfile(byte[] input) {
    catalogProfile(input,true,true);
  }

  private static String catalogProfile(byte[] input, boolean enabled, boolean third) {
    if (input.length > LIMIT) throw new TooLarge();
    var message = read(input);
    require(message.has("extensions"),"CODELIST_NEGOTIATION");
    if (message.size()!=1) throw new UnsupportedProfile();
    String profile = CodelistV2Contract.third(message) ? CodelistV2Contract.THIRD : CodelistV2Contract.PROFILE;
    CodelistV2Contract.negotiate(message.put("stage","PIN"),"PIN",profile,enabled,third);
    return profile;
  }

  public static final class UnsupportedProfile extends IllegalArgumentException {
    public UnsupportedProfile() { super("CODELIST_VERSION_UNSUPPORTED"); }
  }

  public Object catalogResponse(Authority authority, byte[] input) {
    String profile = catalogProfile(input,secondCodes!=null,thirdCodes!=null);
    var view = catalog(authority);
    return new RowModelCatalog.ExchangeView(view.catalog(),CodelistEvidenceReader.generation(view),
        List.of(profile));
  }

  public RowModelRemote(RowModelCatalog catalog, RowModelGateway gateway) {
    this(catalog, gateway, new RowModelNegotiation(false, List.of()), null, null);
  }

  RowModelRemote(RowModelCatalog catalog, RowModelGateway gateway, RowModelNegotiation negotiation, RowModelProofs proofs,
      RowModelCsvStore csv) {
    this(catalog, gateway, negotiation, proofs, csv, null);
  }

  RowModelRemote(RowModelCatalog catalog, RowModelGateway gateway, RowModelNegotiation negotiation, RowModelProofs proofs,
      RowModelCsvStore csv, RowModelPins pins) {
    this.pins = pins;
    this.csv = csv;
    this.negotiation = negotiation;
    this.proofs = proofs;
    this.catalog = catalog;
    this.gateway = gateway;
  }

  public long verificationEpoch(String tenant, String scope, String cause) {
    if (!negotiation.codelistV1Enabled() || pins == null) throw new SecurityException();
    var release = catalog.snapshot();
    var epoch = proofs.sessions().epoch(tenant, scope, cause, negotiation);
    return release == catalog.snapshot() ? epoch : 0;
  }

  public long readerEpoch(Authority authority, boolean assessment) {
    if (!negotiation.csvReaderProofsV1() || pins == null) throw new SecurityException();
    authority.require(null);
    var release = catalog.snapshot();
    if (assessment && !csv.readerCapacity()) return 0;
    authority.require(null);
    return release == catalog.snapshot() ? release.revision().epoch() : 0;
  }

  public Object catalogResponse(Authority authority) {
    var view = catalog(authority);
    return negotiation.codelistV1Enabled() ? RowModelCatalog.exchangeView(view) : view;
  }

  public RowModelCatalog.View catalog(Authority authority) {
    authority.require(null);
    var view = catalog.snapshot().view();
    authority.require(null);
    return view;
  }

  public static final class TermNotInRelease extends RuntimeException {}
  public static final class InvalidRoots extends IllegalArgumentException {
    public InvalidRoots() { super("ROW_ROOTS"); }
  }

  public ObjectNode terms(byte[] input, Authority authority, SemanticReadService reads) {
    return releaseLookup(input, authority, reads, false);
  }

  public ObjectNode families(byte[] input, Authority authority, SemanticReadService reads) {
    return releaseLookup(input, authority, reads, true);
  }

  private static List<String> orderedIris(JsonNode values) {
    var ids = new ArrayList<String>(values.size());
    for (var term : values) {
      String iri = term.textValue();
      require(iri != null && iri.length() <= 2048 && java.net.URI.create(iri).isAbsolute()
          && (ids.isEmpty() || ids.getLast().compareTo(iri) < 0), "ROW_TERM_IRI");
      ids.add(iri);
    }
    return ids;
  }

  private ObjectNode releaseLookup(byte[] input, Authority authority, SemanticReadService reads, boolean families) {
    if (!negotiation.v2Enabled()) throw new SecurityException();
    authority.require(null);
    if (input.length > LIMIT) throw new TooLarge();
    var request = read(input);
    var terms = request.path("terms");
    require(request.size() == (families ? 4 : 3) && request.path("catalog").isObject() && request.path("generation").isTextual()
        && terms.isArray() && !terms.isEmpty() && terms.size() <= 512, "ROW_TERMS");
    var ids = orderedIris(terms);
    var roots = request.path("roots");
    if (families && (!roots.isArray() || roots.isEmpty() || roots.size() > 32)) throw new InvalidRoots();
    List<String> requested = families ? orderedIris(roots) : List.of();
    var release = catalog.snapshot();
    var view = release.view();
    if (!JSON.valueToTree(view.catalog()).equals(request.get("catalog"))
        || !wireGeneration(view).equals(request.get("generation").textValue())) throw new Stale();
    var rows = reads.releaseTerms(view.catalog().publicationSetId(), ids);
    var table = families ? release.evaluator().table() : null;
    var missing = families ? ids.stream().map(rows::get).filter(Objects::nonNull)
        .filter(row -> table.needsPublishedFamily(row.semanticId(), row.artifactType()))
        .map(SemanticReadService.ReleaseTerm::revisionId).toList() : List.<UUID>of();
    var published = missing.isEmpty() ? null : reads.familyDefinitions(view.catalog().publicationSetId(), missing);
    var result = JSON.<ObjectNode>valueToTree(view).put("generation",wireGeneration(view));
    var ordered = result.putArray(families ? "families" : "terms");
    for (String id : ids) {
      var row = rows.get(id);
      // Vocabularies of the national copy live in the sealed indexes, not among the published terms.
      if (row == null && (secondCodes != null || thirdCodes != null))
        row = (secondCodes != null ? secondCodes : thirdCodes).vocabulary(view,id);
      if (row == null) throw new TermNotInRelease();
      if (families) {
        var matches = table.familyRoots(id, row.artifactType(), requested, published);
        ordered.addObject().put("iri", id).set("roots", JSON.valueToTree(matches));
      } else ordered.add(JSON.valueToTree(row));
    }
    if (canonical(result).getBytes(UTF_8).length > LIMIT) throw new TooLarge();
    if (release != catalog.snapshot()) throw new Stale();
    authority.require(null);
    return result;
  }

  static String uuid(JsonNode node) {
    String value = node.asText("");
    require(UUID.fromString(value).toString().equals(value), "UUID_REQUIRED");
    return value;
  }

  public ObjectNode artifact(byte[] input, String tenant, Authority authority) {
    if (!negotiation.codelistV1Enabled() || !negotiation.v2Enabled()) throw new SecurityException();
    if (input.length > LIMIT) throw new TooLarge();
    var request = read(input);
    if (select(request,"CHECK")) {
      secondEnvelope(request,"artifact");
      require(!"localMap".equals(request.path("kind").asText()),"CODELIST_ARTIFACT");
    } else {
      if (input.length > 65536) throw new TooLarge();
      exchange(request,"artifact");
    }
    if (!tenant.equals(request.get("tenant").textValue())) throw new SecurityException();
    String digest = request.get("digest").asText(), source = request.get("sourceId").textValue();
    authority.requireArtifact(digest, source);
    var result = proofs.exchangeStore(csv).artifact(tenant, request);
    authority.requireArtifact(digest, source);
    return result;
  }

  public ObjectNode indexPage(byte[] body, String tenant, Authority authority) {
    if (!negotiation.v2Enabled()) throw new SecurityException();
    if (body.length > LIMIT) throw new TooLarge();
    var request = read(body);
    if (select(request,"CHECK")) {
      CodelistV2Contract.shape(request.get("indexRef"),"iri");
      String reference = request.get("indexRef").asText();
      authority.require(reference);
      var view = catalog.snapshot().view();
      var result = exchangeFor(request).index(tenant,view,request);
      authority.require(reference);
      var current = catalog.snapshot().view();
      if (!CodelistEvidenceReader.generation(view).equals(CodelistEvidenceReader.generation(current))) throw new Stale();
      return result;
    }
    if (negotiation.codelistV1Enabled() && body.length > 65536) throw new TooLarge();
    if (negotiation.codelistV1Enabled())
      exchange(request, request.path("ordinal").asInt() == -1 ? "manifestRequest" : "pageRequest");
    String ref = request.path("indexRef").textValue();
    String hash = request.path("indexHash").textValue();
    var page = request.path("ordinal");
    require(request.size() == 4 && JSON.createArrayNode().add(CODELIST).equals(request.get("extensions"))
        && ref != null && hash != null && page.isIntegralNumber() && page.canConvertToInt()
        && page.intValue() >= -1, "INDEX_REQUEST");
    authority.require(ref);
    var indexes = proofs.indexes();
    var result = negotiation.codelistV1Enabled() ? indexes.verifiedPage(tenant, ref, hash, page.intValue())
        : indexes.readPage(tenant, ref, hash, page.intValue());
    authority.require(ref);
    return result;
  }

  private java.util.function.Supplier<ObjectNode> prepareVerification(ObjectNode request, String tenant, Authority authority) {
    boolean second = select(request,"VERIFY");
    if (!negotiation.codelistV1Enabled() || pins == null) throw new SecurityException();
    CodelistEvidenceReader.validateRequest(request, tenant);
    var evidence = second ? CodelistV2Exchange.context(request) : request.path(request.has("context") ? "context" : "evidence");
    String id = request.get("sourceId").asText(), profile = evidence.get("profileHash").asText();
    UUID profileId = UUID.fromString(request.get("profileId").asText());
    int version = request.get("profileVersion").asInt();
    boolean collection = negotiation.collection(id, profile);
    if (collection != "FIRST_API_LOT".equals(evidence.get("basis").asText())
        || request.has("practiceRef") && !negotiation.csvReaderProofsV1()) throw new SecurityException();
    Runnable authorize = () -> {
      if (collection) authority.require(id);
      else authority.requireDraft(id);
    };
    authorize.run();
    if (collection) {
      var installed = negotiation.source(id, profile);
      if (!profileId.equals(installed.profileId()) || version != installed.profileVersion())
        throw new SecurityException();
    }
    proofs.sessions().remember(tenant, hash(evidence.get("sourceId")));
    return () -> reserveVerification(request, tenant, authority, authorize);
  }

  private ObjectNode reserveVerification(ObjectNode request, String tenant, Authority authority, Runnable authorize) {
    if (request.has("offset") && !proofs.exchangeStore(csv).checkPrefix(tenant,request))
      proofs.sessions().collectAgain(tenant,hash(request),request);
    var wire = request;
    if (request.has("context") && !request.has("offset")) request = proofs.exchangeStore(csv).assemble(tenant, request);
    String operation = hash(request);
    var sessions = proofs.sessions();
    var sealed = csv.sealVerification(operation, canonical(wire).getBytes(UTF_8), authority.actor());
    var claim = CodelistV2Contract.third(request)
        ? sessions.reserve(tenant,operation,hash(request.get("sourceId")),sealed,true,true)
        : CodelistV2Exchange.selected(request)
        ? sessions.reserve(tenant, operation, hash(request.get("sourceId")), sealed,true)
        : sessions.reserve(tenant, operation, hash(request.get("sourceId")), sealed);
    try {
      return executeVerification(request, authority, claim);
    } catch (StaleEvidence stale) {
      // Only a complete v1 exchange has a STALE abstention. Pages and v2/v3 use the conflict response.
      if (!request.has("evidence") || CodelistV2Exchange.selected(request)) throw stale;
      authorize.run();
      return CodelistVerification.abstain(request.get("evidence"), "STALE");
    }
  }

  void resumeVerification(String tenant, java.util.function.Function<PrincipalContext, Authority> authorize) {
    if (!negotiation.codelistV1Enabled()) return;
    var sessions = proofs.sessions();
    var pending = sessions.due(tenant,secondCodes!=null,thirdCodes!=null);
    if (pending == null) return;
    var claim = sessions.reserve(tenant, pending.operation());
    if ("DONE".equals(claim.state())) return;
    ObjectNode request;
    Authority authority;
    try {
      var job = csv.verification(pending.operation(), pending.sealed());
      request = read(job.request());
      if (select(request,"VERIFY") != pending.second())
        throw new UnsupportedProfile();
      CodelistEvidenceReader.validateRequest(request, tenant);
      authority = authorize.apply(job.actor());
      if (request.has("context") && !request.has("offset")) {
        if ("FIRST_API_LOT".equals(request.at("/context/basis").textValue()))
          authority.require(request.get("sourceId").textValue());
        else authority.requireDraft(request.get("sourceId").textValue());
        request = proofs.exchangeStore(csv).assemble(tenant, request);
      }
      require(hash(request).equals(pending.operation()), "CODELIST_OPERATION");
    } catch (RuntimeException failure) {
      throw pending.second() ? sessions.failedV2(claim,failure) : sessions.failed(claim, failure);
    }
    executeVerification(request, authority, claim);
  }

  private ObjectNode executeVerification(ObjectNode request, Authority authority, CodelistSessions.Claim claim) {
    String tenant = claim.tenant(), operation = claim.operation();
    var sessions = proofs.sessions();
    boolean second = CodelistV2Exchange.selected(request);
    var evidence = second ? CodelistV2Exchange.context(request) : request.path(request.has("context") ? "context" : "evidence");
    String id = request.get("sourceId").asText(), profile = evidence.get("profileHash").asText();
    UUID profileId = UUID.fromString(request.get("profileId").asText());
    int version = request.get("profileVersion").asInt();
    boolean collection = "FIRST_API_LOT".equals(evidence.path("basis").asText());
    Runnable authorize = () -> {
      if (collection) authority.require(id);
      else authority.requireDraft(id);
    };
    try (var window = sessions.callbackWindow(claim)) {
      authorize.run();
      if (collection != negotiation.collection(id, profile)) throw new SecurityException();
      if (collection) {
        var source = negotiation.source(id, profile);
        if (!source.profileId().equals(profileId) || source.profileVersion() != version) throw new SecurityException();
      }
      var release = catalog.snapshot();
      java.util.function.Supplier<RowModelPins.Pin> current = () ->
          pins.verification(tenant, profileId, version, id, profile, release, authority, collection, request);
      var pin = current.get();
      if (!second) claim = sessions.healthy(claim);
      var active = claim;
      boolean replay = "DONE".equals(active.state());
      Runnable fence = () -> {
        authorize.run();
        if (catalog.snapshot() != release) throw new Stale();
        pins.requireHead(pin.digest());
        if (!replay) sessions.check(active);
      };
      fence.run();
      var store = proofs.exchangeStore(csv);
      if (request.has("offset")) {
        if (second && !pin.digest().equals(current.get().digest())) throw new Stale();
        if (replay) store.append(tenant, request, true);
        else sessions.complete(active, () -> {
          fence.run();
          store.append(tenant, request, false);
        });
        return CodelistExchangeStore.ack(request);
      }
      ObjectNode result;
      if (second) {
        var codes = exchangeFor(request);
        var choices = codes.choices(tenant,release.view(),request.at("/proposal/target"));
        var binding = codes.binding(pin.digest(),choices);
        result = sessions.evaluate(active,binding,() -> CodelistV2Verification.evaluate(
            request.get("proposal"),request.get("evidence"),choices,codes.identities,fence,
            codes.third ? sessions.blocks(active,binding,csv) : null));
        if (result.has("receipt")) {
          var receipt = result.get("receipt");
          if (result.has("published")) CodelistV2Exchange.check(result.get("published"),receipt,codes.identities);
          else CodelistV2Exchange.negative(receipt);
          for (var key : evidence.properties())
            require(key.getValue().equals(receipt.get(key.getKey())),"CODELIST_CONTEXT");
          require(hash(request.get("evidence")).equals(receipt.get("evidenceHash").asText())
              && request.at("/proposal/field").equals(receipt.get("field")), "CODELIST_EVIDENCE");
        }
      } else {
        var binding = release.verificationBinding(negotiation, request.get("proposal"), pin.digest());
        result = sessions.evaluate(active, binding,
            () -> CodelistVerification.evaluate(request, release, negotiation, proofs.indexes(), fence));
      }
      result.remove("alternatives"); // pre-exchange checkpoints
      if (second) {
        require(select(result,"VERIFY") && request.get("extensions").equals(result.get("extensions")),CodelistV2Contract.VERSION);
        if (result.has("receipt")) require(CodelistV2Contract.third(request)==CodelistV2Contract.RECEIPT3.equals(
            result.at("/receipt/contract").textValue()),CodelistV2Contract.VERSION);
        // Keep internal diagnostics out of the public summary.
        CodelistV2Verification.prepareResponse(result,request.get("proposal"),request.get("evidence"));
      } else exchange(result, "verified");
      if (canonical(result).getBytes(UTF_8).length > LIMIT) throw new TooLarge();
      if (replay && result.has("receipt"))
        require(canonical(second ? result.deepCopy().retain("published","receipt") : result)
            .equals(canonical(proofs.load(tenant, pin.digest(), operation, null))),
            "CODELIST_RECONCILIATION");
      if (!pin.digest().equals(current.get().digest())) throw new Stale();
      fence.run();
      if (!replay) sessions.complete(active, () -> {
        pins.requireHead(pin.digest());
        if (result.has("receipt")) {
          proofs.save(active, pin.digest(), result);
          store.publish(active, result, request, release, negotiation);
        }
        fence.run();
      });
      authorize.run();
      if (catalog.snapshot() != release) throw new Stale();
      pins.requireHead(pin.digest());
      return result;
    } catch (RuntimeException failure) {
      throw second ? sessions.failedV2(claim, failure) : sessions.failed(claim, failure);
    }
  }

  public ObjectNode codelist(byte[] input, String tenant, Authority authority) {
    return prepareCodelist(input, tenant, authority).get();
  }

  public java.util.function.Supplier<ObjectNode> prepareCodelist(byte[] input, String tenant, Authority authority) {
    if (!negotiation.v2Enabled()) throw new SecurityException();
    if (input.length > LIMIT) throw new TooLarge();
    var request = read(input);
    if (request.has("contract") || request.has("proposal") || request.has("extensions")
        || negotiation.codelistV1Enabled() && request.has("context"))
      return prepareVerification(request, tenant, authority);
    return () -> legacyCodelist(request, tenant, authority);
  }

  private ObjectNode legacyCodelist(ObjectNode request, String tenant, Authority authority) {
    String id = request.path("sourceId").textValue(), profile = request.path("profileHash").textValue();
    if (id == null || id.isBlank() || profile == null) throw new SecurityException();
    boolean dynamic = pins != null && !negotiation.collection(id, profile);
    var installed = dynamic ? null : negotiation.source(id, profile);
    if (dynamic) authority.requireDraft(id);
    else authority.require(installed.sourceId());
    var release = catalog.snapshot();
    var pin = dynamic ? pins.codelist(tenant, id, profile, release, authority) : null;
    var source = dynamic ? pin.source() : installed;
    Runnable beforeProof = () -> {
      if (!dynamic) return;
      if (!pin.equals(pins.codelist(tenant, id, profile, release, authority))) throw new Stale();
      if (release != catalog.snapshot()) throw new Stale();
      pins.requireHead(pin.digest());
      authority.requireDraft(source.sourceId());
    };
    var result = new RowModelCodelist(release, source, tenant, proofs, dynamic ? pin.digest() : null, beforeProof)
        .evaluate(request, true);
    if (release != catalog.snapshot()) throw new Stale();
    if (dynamic) authority.requireDraft(source.sourceId());
    else authority.require(source.sourceId());
    if (canonical(result).getBytes(UTF_8).length > LIMIT) throw new TooLarge();
    return result;
  }

  public ObjectNode assess(byte[] input, String tenant, Authority authority) {
    if (input.length > LIMIT) throw new TooLarge();
    var command = read(input);
    var version = command.path("expectedVersion");
    var group = validateCommand(command);
    boolean indexed = extended(command.path("basis"));
    var basis = (ObjectNode) command.get("basis");
    if (!tenant.equals(basis.path("tenant").textValue())) throw new SecurityException();
    boolean second = V2.equals(basis.path("contract").textValue());
    if (second && !negotiation.v2Enabled()) throw new SecurityException();
    boolean dynamic = second && pins != null && "CSV".equals(basis.at("/source/mode").textValue());
    var source = second && !dynamic ? negotiation.check(basis) : null;
    String sourceRef = second ? basis.at("/source/sourceId").textValue() : uuid(basis.at("/source/unitProfileRef/profileId"));
    if (sourceRef == null || sourceRef.isBlank()) throw new SecurityException();
    // Admission on the selector can only reject. Pins reauthorizes the verified source before writing.
    if (dynamic) authority.requireDraft(sourceRef);
    else authority.require(sourceRef);
    require(!indexed || second, "CODELIST_NEGOTIATION");
    if (second) validate(basis, dynamic && negotiation.csvLocalKeyEnabled(), negotiation.codelistV1Enabled());
    access(basis, dynamic);
    var release = catalog.snapshot();
    if (!JSON.valueToTree(release.view().catalog()).equals(basis.get("catalog"))) throw new Stale();
    if (dynamic) return review(command, basis, release, authority, group);
    if (second && "CSV".equals(basis.at("/source/mode").asText()))
      for (var item : basis.path("evidence")) require(!CsvReaderBinding.MARKER.equals(item.path("id").asText()), CsvReaderProofs.BINDING);
    var head = indexed ? pins.verification(tenant, source.profileId(), source.profileVersion(), sourceRef,
        source.profileHash(), release, authority, true, null, codeProfile(basis)) : null;
    var membership = indexed ? pins.membership(command) : null;
    if (indexed) membership.check(head);
    if (indexed && !head.practice().toString().equals(command.get("practiceRef").asText())) throw new Stale();
    var codes = indexed ? new RowModelCodelist(release, source, tenant, proofs, head.digest(), () -> {})
        .negotiated(head.practice(), negotiation,exchangeFor(command)) : second ? new RowModelCodelist(release, source, tenant, proofs) : null;
    var document = canonical(basis).getBytes(UTF_8);
    RowModelAssessmentService.Receipt receipt;
    if (second && "CSV".equals(basis.at("/source/mode").textValue())) {
      var draft = new RowModelProfile(basis, Map.of());
      codes.attestations(draft);
      var binding = RowModelAssessmentService.binding(basis);
      receipt = RowModelCsv.assess(gateway, command, binding.profileHash(), draft, () -> {
        authority.require(sourceRef);
        if (release != catalog.snapshot()) throw new Stale();
      }, csv, release.view().generation(), hash(JSON.valueToTree(source)),
          columns -> release.evaluator().assess(document, release.manifest(), columns, codes));
    } else {
      receipt = release.evaluator().assess(document, release.manifest(), Map.of(), codes);
    }
    var body = callback(command, basis, release, receipt);

    if (release != catalog.snapshot()) throw new Stale();
    authority.require(sourceRef);
    if (indexed) {
      var current = pins.verification(tenant, source.profileId(), source.profileVersion(), sourceRef,
          source.profileHash(), release, authority, true, null, codeProfile(basis));
      membership.check(current);
      if (!head.digest().equals(current.digest())) throw new Stale();
    }
    if (indexed && release != catalog.snapshot()) throw new Stale();
    if (indexed) cite(command, receipt);
    byte[] response = gateway.attest(body);
    if (release != catalog.snapshot()) throw new Stale();
    authority.require(sourceRef);
    return acknowledge(response, version.longValue(), receipt.result().status().name(), false, codesV2(basis));
  }

  // Only an accepted model outlives its practice. Before that, the practice itself cites the proofs.
  private void cite(ObjectNode command, RowModelAssessmentService.Receipt receipt) {
    if (!receipt.result().status().approvable()) return;
    var refs = new TreeSet<String>();
    for (var leaf : command.at("/basis/plan/leaves"))
      if (indexed(leaf)) refs.add(leaf.at("/codelist/verification/assessmentRef").asText());
    proofs.cite(command.at("/basis/tenant").asText(), refs);
  }

  private RowModelGateway.Selectors validateCommand(ObjectNode command) {
    var version = command.path("expectedVersion");
    boolean indexed = extended(command.path("basis"));
    boolean readers = command.has("batchId") || command.has("expectedRevision");
    if (indexed && (select(command,"VERIFY") != codesV2(command.path("basis"))
        || !codeProfile(command.path("basis")).equals(command.at("/extensions/0").textValue())))
      throw new UnsupportedProfile();
    require((!indexed || negotiation.codelistV1Enabled() && pins != null)
        && (!readers || negotiation.csvReaderProofsV1() && command.has("batchId") && command.has("expectedRevision"))
        && command.size() == 4 + (indexed ? 1 : 0) + (readers ? 2 : 0) && command.get("basis") instanceof ObjectNode
        && version.isIntegralNumber() && version.canConvertToLong() && version.longValue() >= 0, "ASSESS_COMMAND");
    uuid(command.path("practiceRef"));
    var basis = (ObjectNode) command.get("basis");
    require(!basis.has("result") && uuid(command.path("analysisId")).equals(basis.path("analysisId").textValue()),
        "ASSESS_BASIS");
    if (readers) {
      require(pins != null && V2.equals(basis.path("contract").textValue())
          && "CSV".equals(basis.at("/source/mode").textValue()), CsvReaderProofs.BINDING);
    }
    return RowModelPins.modelSelectors(command);
  }

  private void access(ObjectNode basis, boolean dynamic) {
    boolean local = dynamic && RowModelLocalKey.present(basis.path("plan"));
    for (var leaf : basis.at("/plan/leaves")) {
      boolean policy = dynamic && RowModelLocalKey.POLICY.equals(leaf.path("policyRef").textValue());
      if (local && !policy) throw new SecurityException();
      String label = leaf.path("dataAccessLabel").asText();
      var reason = leaf.path("accessReason");
      boolean restricted = policy && "RESTRICTED".equals(label);
      if (!(Set.of("OPEN", "ANONYMOUS").contains(label) || restricted)
          || !reason.isTextual() || reason.textValue().isBlank()
          || restricted && RowModelValues.trim(reason.textValue()).isEmpty()) throw new SecurityException();
    }
    if (dynamic && RowModelLocalKey.governed(basis))
      require(RowModelLocalKey.knownDataset(basis, dynamic), "ROW_EXECUTION_PINS");
  }

  private String wireGeneration(RowModelCatalog.View view) {
    return negotiation.codelistV1Enabled() ? CodelistEvidenceReader.generation(view) : view.generation();
  }

  private byte[] callback(ObjectNode request, ObjectNode basis, RowModelCatalog.Release release,
      RowModelAssessmentService.Receipt receipt) {
    if (!receipt.generation().equals(release.view().generation())
        || !receipt.catalogHash().equals(release.view().catalog().hash())) throw new Stale();
    var model = basis.deepCopy();
    model.set("result", JSON.valueToTree(receipt.result()));
    validate(model, pins != null && negotiation.csvLocalKeyEnabled(), negotiation.codelistV1Enabled());
    var command = request.deepCopy();
    command.remove("basis");
    command.set("model", model);
    command.set("manifest", read(release.manifest()));
    command.put("generation", wireGeneration(release.view()));
    byte[] body = canonical(command).getBytes(UTF_8);
    if (body.length > LIMIT) throw new TooLarge();
    return body;
  }

  private static String practice(ObjectNode command, ObjectNode basis) {
    return hash(JSON.createArrayNode().add(basis.get("tenant")).add(command.get("practiceRef")));
  }

  private static String scope(String practice, ObjectNode command) {
    return hash(JSON.createArrayNode().add(practice).add(command.get("expectedVersion")));
  }

  private RowModelCsvStore.Review identity(ObjectNode command, ObjectNode basis, RowModelPins.Pin pin) {
    var binding = RowModelAssessmentService.binding(basis);
    var practice = practice(command, basis);
    long version = command.get("expectedVersion").longValue();
    var identity = JSON.createArrayNode().add(binding.profileHash()).add(command.get("analysisId"))
        .add(pin.asset().toString()).add(pin.fileHash());
    if (pin.proofs() != null) identity.add(command.get("batchId")).add(command.get("expectedRevision"));
    return new RowModelCsvStore.Review(practice, version, basis.get("revision").longValue(),
        binding.basisHash(), scope(practice, command), pin.digest(), hash(identity));
  }

  // What is being verified. Permissions are not part of it: every step checks the live ones. Nor is the length of a page:
  // up to 512 it was, and a verification already open must find itself again.
  private String intent(RowModelCsvStore.Review review, RowModelCatalog.Release release, int pageSize, RowModelPins.Pin pin) {
    String basisHash = review.basis();
    if (pin.proofs() != null) return CsvReaderRecovery.PREFIX + hash(JSON.createArrayNode().add(basisHash)
        .add(release.view().generation()).add(Math.min(pageSize, 512)).add(pin.digest()).add(pin.proofs().digest()).add(review.identity()));
    return RowModelCsvStore.intent(JSON.createArrayNode().add(basisHash)
        .add(release.view().generation()).add(Math.min(pageSize, 512)));
  }

  private ObjectNode review(ObjectNode command, ObjectNode basis, RowModelCatalog.Release release,
      Authority authority, RowModelGateway.Selectors group) {
    var binding = RowModelAssessmentService.binding(basis);
    var draft = new RowModelProfile(basis, Map.of());
    int pageSize = pins.pageSize(draft.rowCount, draft.columns.size());
    var pin = pins.model(command, release, authority);
    if (extended(basis) && pin.evidenceHashes() == null) throw new SecurityException();
    var generation = pin.proofs() == null ? null : authority.generation();
    var selections = CsvReaderBinding.bind(draft, pin, pins::receipt, generation,
        pin.proofs() == null ? null : release.evaluator().table().generation(), group,
        pin.proofs() != null && release.evaluator().table().columnRules());
    var review = identity(command, basis, pin);
    Runnable fence = () -> {
      if (release != catalog.snapshot()) throw new Stale();
      pins.requireHead(pin.digest());
      authority.requireDraft(pin.source().sourceId());
      if (generation != null && !generation.equals(authority.generation())) throw new StaleProof();
    };
    fence.run();
    var intent = intent(review, release, pageSize, pin);
    var tenant = basis.get("tenant").textValue();
    var progress = selections.isEmpty() ? csv.admit(tenant, review, intent, basis.at("/plan/change"))
        : csv.admit(tenant, review, intent, basis.at("/plan/change"), UUID.fromString(command.get("analysisId").textValue()));
    if (progress.phase() == RowModelCsvStore.Phase.ACKED) {
      fence.run();
      return read(progress.receipt().getBytes(UTF_8));
    }
    var claim = progress.claim();
    return csv.attempt(claim, () -> {
      byte[] body = progress.body();
      if (progress.phase() == RowModelCsvStore.Phase.READING) {
        fence.run();
        var codes = new RowModelCodelist(release, pin.source(), basis.get("tenant").asText(), proofs, pin.digest(), fence);
        if (extended(basis)) codes.negotiated(pin.practice(), negotiation,exchangeFor(command));
        codes.attestations(draft);
        var columns = RowModelCsv.evidence(gateway, command, binding.profileHash(), draft, fence, csv, claim, pageSize);
        fence.run();
        var evaluation = pin.proofs() != null
            ? RowModelCsv.assessPinned(basis, release, columns, codes, pin.proofs(), selections)
            : draft.localKey
            ? RowModelCsv.assessLocal(basis, release, columns, codes)
            : release.evaluator().assess(canonical(basis).getBytes(UTF_8), release.manifest(), columns, codes);
        body = callback(command, basis, release, evaluation);
        fence.run();
        cite(command, evaluation);
        csv.sending(claim, review, body, authority.actor());
      }
      return deliver(claim, review, body, authority, release);
    });
  }

  void deliverPending(java.util.function.Function<PrincipalContext, Authority> authorize) {
    if (!negotiation.v2Enabled() || pins == null) return;
    var pending = negotiation.csvReaderProofsV1() ? csv.due(negotiation.codelistV1Enabled(), true)
        : csv.due(negotiation.codelistV1Enabled());
    if (pending == null) return;
    csv.attempt(pending.claim(), () -> deliver(pending.claim(), pending.review(), pending.body(),
        authorize.apply(pending.actor()), catalog.snapshot()));
  }

  private ObjectNode deliver(RowModelCsvStore.Claim claim, RowModelCsvStore.Review review, byte[] body,
      Authority authority, RowModelCatalog.Release release) {
    var command = read(body);
    var basis = (ObjectNode) command.remove("model");
    if (extended(basis) || RowModelLocalKey.present(basis.path("plan")))
      validate(basis, negotiation.csvLocalKeyEnabled(), negotiation.codelistV1Enabled());
    var result = basis.remove("result");
    command.set("basis", basis);
    command.remove("manifest");
    var generation = command.remove("generation").asText();
    var group = validateCommand(command);
    var source = basis.at("/source/sourceId").asText();
    authority.requireDraft(source);
    access(basis, true);
    var draft = new RowModelProfile(basis, Map.of());
    var pageSize = pins.pageSize(draft.rowCount, draft.columns.size());
    var current = pins.model(command, release, authority);
    if (codesV2(basis)) {
      var codes = new RowModelCodelist(release,current.source(),basis.get("tenant").asText(),proofs,current.digest(),() -> {})
          .negotiated(current.practice(),negotiation,exchangeFor(command));
      for (var leaf : draft.leaves.values()) if (indexedV2(leaf)) codes.reconcile(basis,draft,leaf);
    }
    var policy = current.proofs() == null ? null : authority.generation();
    CsvReaderBinding.bind(draft, current, pins::receipt, policy,
        current.proofs() == null ? null : release.evaluator().table().generation(), group,
        current.proofs() != null && release.evaluator().table().columnRules());
    if (!generation.equals(wireGeneration(release.view())) || !JSON.valueToTree(release.view().catalog()).equals(basis.get("catalog"))
        || !claim.inherited() && !claim.pin().equals(intent(review, release, pageSize, current))
        || !review.equals(identity(command, basis, current))) throw new Stale();
    Runnable fence = () -> {
      if (release != catalog.snapshot()) throw new Stale();
      pins.requireHead(review.pin());
      if (policy != null && !policy.equals(authority.generation())) throw new StaleProof();
      authority.requireDraft(source);
    };
    fence.run();
    var response = gateway.attest(body, () -> {
      csv.beforeSend(claim, review);
      fence.run();
    });
    fence.run();
    var ack = acknowledge(response, review.version(), result.get("status").asText(), true, codesV2(basis));
    authority.requireDraft(source);
    csv.acknowledge(claim, review, canonical(ack));
    return ack;
  }

  private static ObjectNode acknowledge(byte[] response, long version, String expectedState, boolean strict,
      boolean joint) {
    try {
      if (response==null || response.length==0) throw new RowModelGateway.Rejected();
      if (response.length>LIMIT) throw new TooLarge();
      var ack = read(response);
      var next = ack.path("next");
      if (ack.size() != 4 || next.size() != 5
          || !"ouf.next-step.v1".equals(next.path("contract").textValue())
          || !"DONE".equals(next.path("action").textValue())
          || !"ROW_MODEL_RECORDED".equals(next.path("reasonCode").textValue())
          || !"SUCCEEDED".equals(next.path("outcome").textValue())
          || !next.path("userMessage").isTextual() || next.get("userMessage").asText().isBlank()
          || !ack.path("version").isIntegralNumber()
          || ack.get("version").longValue() < version
          || strict && ack.get("version").longValue() != version + 1
          || !expectedState.equals(ack.path("state").textValue())
          || !ack.path("receiptRef").isTextual() || ack.get("receiptRef").textValue().isBlank())
        throw new RowModelGateway.Rejected();
      if (strict) uuid(ack.get("receiptRef"));
      ack.remove("next");
      return ack;
    } catch (IllegalArgumentException | RowModelGateway.Rejected invalid) {
      if (joint) throw new RowModelGateway.Unavailable(java.time.Duration.ZERO,"MALFORMED_RESPONSE","ATTEST");
      throw new RowModelGateway.Rejected();
    }
  }
}

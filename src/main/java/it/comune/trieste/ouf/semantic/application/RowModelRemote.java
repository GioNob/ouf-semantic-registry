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
  public static final class Stale extends RuntimeException {}

  /** The live permission is missing now. It can come back, unlike an explicit denial or a revoked pin. */
  public static final class NotPermitted extends SecurityException {
    public final java.time.Duration retryAfter;
    public NotPermitted() { this(null); }
    NotPermitted(java.time.Duration retryAfter) { this.retryAfter = retryAfter; }
  }

  @FunctionalInterface
  public interface Authority {
    void require(String sourceRef);
    default void requireDraft(String sourceRef) { require(sourceRef); }
    default PrincipalContext actor() { return null; }
  }

  private final RowModelPins pins;
  private final RowModelCatalog catalog;
  private final RowModelGateway gateway;

  private final RowModelNegotiation negotiation;
  private final RowModelProofs proofs;
  private final RowModelCsvStore csv;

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

  public RowModelCatalog.View catalog(Authority authority) {
    authority.require(null);
    var view = catalog.snapshot().view();
    authority.require(null);
    return view;
  }

  public static final class TermNotInRelease extends RuntimeException {}

  public ObjectNode terms(byte[] input, Authority authority, SemanticReadService reads) {
    if (!negotiation.v2Enabled()) throw new SecurityException();
    authority.require(null);
    if (input.length > LIMIT) throw new TooLarge();
    var request = read(input);
    var terms = request.path("terms");
    require(request.size() == 3 && request.path("catalog").isObject() && request.path("generation").isTextual()
        && terms.isArray() && !terms.isEmpty() && terms.size() <= 512, "ROW_TERMS");
    var ids = new ArrayList<String>(terms.size());
    for (var term : terms) {
      String iri = term.textValue();
      require(iri != null && iri.length() <= 2048 && java.net.URI.create(iri).isAbsolute()
          && (ids.isEmpty() || ids.getLast().compareTo(iri) < 0), "ROW_TERM_IRI");
      ids.add(iri);
    }
    var release = catalog.snapshot();
    var view = release.view();
    if (!JSON.valueToTree(view.catalog()).equals(request.get("catalog"))
        || !view.generation().equals(request.get("generation").textValue())) throw new Stale();
    var rows = reads.releaseTerms(view.catalog().publicationSetId(), ids);
    var result = JSON.<ObjectNode>valueToTree(view);
    var ordered = result.putArray("terms");
    for (String id : ids) {
      var row = rows.get(id);
      if (row == null) throw new TermNotInRelease();
      ordered.add(JSON.valueToTree(row));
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

  public ObjectNode codelist(byte[] input, String tenant, Authority authority) {
    if (!negotiation.v2Enabled()) throw new SecurityException();
    if (input.length > LIMIT) throw new TooLarge();
    var request = read(input);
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
    require(command.size() == 4 && command.get("basis") instanceof ObjectNode
        && version.isIntegralNumber() && version.longValue() >= 0, "ASSESS_COMMAND");
    uuid(command.path("practiceRef"));
    var basis = (ObjectNode) command.get("basis");
    require(!basis.has("result") && uuid(command.path("analysisId")).equals(basis.path("analysisId").textValue()),
        "ASSESS_BASIS");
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
    if (second) validate(basis, dynamic && negotiation.csvLocalKeyEnabled());
    access(basis, dynamic);
    var release = catalog.snapshot();
    if (!JSON.valueToTree(release.view().catalog()).equals(basis.get("catalog"))) throw new Stale();
    if (dynamic) return review(command, basis, release, authority);
    var codes = second ? new RowModelCodelist(release, source, tenant, proofs) : null;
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
    byte[] response = gateway.attest(body);
    if (release != catalog.snapshot()) throw new Stale();
    authority.require(sourceRef);
    return acknowledge(response, version.longValue(), receipt.result().status().name(), false);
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

  private byte[] callback(ObjectNode request, ObjectNode basis, RowModelCatalog.Release release,
      RowModelAssessmentService.Receipt receipt) {
    if (!receipt.generation().equals(release.view().generation())
        || !receipt.catalogHash().equals(release.view().catalog().hash())) throw new Stale();
    var model = basis.deepCopy();
    model.set("result", JSON.valueToTree(receipt.result()));
    validate(model, pins != null && negotiation.csvLocalKeyEnabled());
    var command = request.deepCopy();
    command.remove("basis");
    command.set("model", model);
    command.set("manifest", read(release.manifest()));
    command.put("generation", receipt.generation());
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
    return new RowModelCsvStore.Review(practice, version, basis.get("revision").longValue(),
        binding.basisHash(), scope(practice, command), pin.digest(), hash(JSON.createArrayNode().add(binding.profileHash())
            .add(command.get("analysisId")).add(pin.asset().toString()).add(pin.fileHash())));
  }

  // What is being verified. Permissions are not part of it: every step checks the live ones.
  private String intent(String basisHash, RowModelCatalog.Release release, int pageSize) {
    return RowModelCsvStore.intent(JSON.createArrayNode().add(basisHash)
        .add(release.view().generation()).add(pageSize));
  }

  private ObjectNode review(ObjectNode command, ObjectNode basis, RowModelCatalog.Release release,
      Authority authority) {
    var binding = RowModelAssessmentService.binding(basis);
    var draft = new RowModelProfile(basis, Map.of());
    int pageSize = pins.pageSize(draft.rowCount, draft.columns.size());
    var pin = pins.model(command, release, authority);
    var review = identity(command, basis, pin);
    Runnable fence = () -> {
      if (release != catalog.snapshot()) throw new Stale();
      pins.requireHead(pin.digest());
      authority.requireDraft(pin.source().sourceId());
    };
    fence.run();
    var progress = csv.admit(basis.get("tenant").textValue(), review,
        intent(binding.basisHash(), release, pageSize), basis.at("/plan/change"));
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
        codes.attestations(draft);
        var columns = RowModelCsv.evidence(gateway, command, binding.profileHash(), draft, fence, csv, claim, pageSize);
        fence.run();
        var evaluation = draft.localKey
            ? RowModelCsv.assessLocal(basis, release, columns, codes)
            : release.evaluator().assess(canonical(basis).getBytes(UTF_8), release.manifest(), columns, codes);
        body = callback(command, basis, release, evaluation);
        fence.run();
        csv.sending(claim, review, body, authority.actor());
      }
      return deliver(claim, review, body, authority, release);
    });
  }

  void deliverPending(java.util.function.Function<PrincipalContext, Authority> authorize) {
    if (!negotiation.v2Enabled() || pins == null) return;
    var pending = csv.due();
    if (pending == null) return;
    csv.attempt(pending.claim(), () -> deliver(pending.claim(), pending.review(), pending.body(),
        authorize.apply(pending.actor()), catalog.snapshot()));
  }

  private ObjectNode deliver(RowModelCsvStore.Claim claim, RowModelCsvStore.Review review, byte[] body,
      Authority authority, RowModelCatalog.Release release) {
    var command = read(body);
    var basis = (ObjectNode) command.remove("model");
    if (RowModelLocalKey.present(basis.path("plan"))) validate(basis, negotiation.csvLocalKeyEnabled());
    var result = basis.remove("result");
    command.set("basis", basis);
    command.remove("manifest");
    var generation = command.remove("generation").asText();
    var source = basis.at("/source/sourceId").asText();
    authority.requireDraft(source);
    access(basis, true);
    var draft = new RowModelProfile(basis, Map.of());
    var pageSize = pins.pageSize(draft.rowCount, draft.columns.size());
    if (!generation.equals(release.view().generation()) || !JSON.valueToTree(release.view().catalog()).equals(basis.get("catalog"))
        || !claim.inherited() && !claim.pin().equals(intent(review.basis(), release, pageSize))
        || !review.equals(identity(command, basis, pins.model(command, release, authority)))) throw new Stale();
    Runnable fence = () -> {
      if (release != catalog.snapshot()) throw new Stale();
      pins.requireHead(review.pin());
      authority.requireDraft(source);
    };
    fence.run();
    var response = gateway.attest(body, () -> {
      csv.beforeSend(claim, review);
      fence.run();
    });
    fence.run();
    var ack = acknowledge(response, review.version(), result.get("status").asText(), true);
    authority.requireDraft(source);
    csv.acknowledge(claim, review, canonical(ack));
    return ack;
  }

  private static ObjectNode acknowledge(byte[] response, long version, String expectedState, boolean strict) {
    try {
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
    } catch (IllegalArgumentException invalid) {
      throw new RowModelGateway.Rejected();
    }
  }
}

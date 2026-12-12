package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.util.*;

public final class RowModelRemote {
  public static final int LIMIT = 2 * 1024 * 1024;
  public static final class TooLarge extends RuntimeException {}
  public static final class Stale extends RuntimeException {}

  @FunctionalInterface
  public interface Authority {
    void require(String sourceRef);
    default String policyPin() { return ""; }
  }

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

  static String uuid(JsonNode node) {
    String value = node.asText("");
    require(UUID.fromString(value).toString().equals(value), "UUID_REQUIRED");
    return value;
  }

  public ObjectNode codelist(byte[] input, String tenant, Authority authority) {
    if (!negotiation.v2Enabled()) throw new SecurityException();
    if (input.length > LIMIT) throw new TooLarge();
    var request = read(input);
    var source = negotiation.source(request.path("sourceId").textValue(), request.path("profileHash").textValue());
    authority.require(source.sourceId());
    var release = catalog.snapshot();
    var result = new RowModelCodelist(release, source, tenant, proofs).evaluate(request, true);
    if (release != catalog.snapshot()) throw new Stale();
    authority.require(source.sourceId());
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
    var source = second ? negotiation.check(basis) : null;
    String sourceRef = second ? source.sourceId() : uuid(basis.at("/source/unitProfileRef/profileId"));
    authority.require(sourceRef);
    if (second) validate(basis);
    for (var leaf : basis.at("/plan/leaves")) {
      if (!Set.of("OPEN", "ANONYMOUS").contains(leaf.path("dataAccessLabel").asText())
          || !leaf.path("accessReason").isTextual() || leaf.get("accessReason").textValue().isBlank())
        throw new SecurityException();
    }
    var release = catalog.snapshot();
    if (!JSON.valueToTree(release.view().catalog()).equals(basis.get("catalog"))) throw new Stale();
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
      }, csv, release.view().generation(), hash(JSON.valueToTree(List.of(source, authority.policyPin()))),
          columns -> release.evaluator().assess(document, release.manifest(), columns, codes));
    } else {
      receipt = release.evaluator().assess(document, release.manifest(), Map.of(), codes);
    }
    if (!receipt.generation().equals(release.view().generation())
        || !receipt.catalogHash().equals(release.view().catalog().hash())) throw new Stale();
    var model = basis.deepCopy();
    model.set("result", JSON.valueToTree(receipt.result()));
    validate(model);
    command.remove("basis");
    command.set("model", model);
    command.set("manifest", read(release.manifest()));
    command.put("generation", receipt.generation());
    byte[] body = canonical(command).getBytes(UTF_8);
    if (body.length > LIMIT) throw new TooLarge();

    if (release != catalog.snapshot()) throw new Stale();
    authority.require(sourceRef);
    byte[] response = gateway.attest(body);
    if (release != catalog.snapshot()) throw new Stale();
    authority.require(sourceRef);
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
          || ack.get("version").longValue() < version.longValue()
          || !receipt.result().status().name().equals(ack.path("state").textValue())
          || !ack.path("receiptRef").isTextual() || ack.get("receiptRef").textValue().isBlank())
        throw new RowModelGateway.Rejected();
      ack.remove("next");
      return ack;
    } catch (IllegalArgumentException invalid) {
      throw new RowModelGateway.Rejected();
    }
  }
}

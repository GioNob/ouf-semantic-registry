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
  public interface Authority { void require(String profileId); }

  private final RowModelCatalog catalog;
  private final RowModelGateway gateway;

  private final RowModelNegotiation negotiation;
  private final RowModelProofs proofs;

  public RowModelRemote(RowModelCatalog catalog, RowModelGateway gateway) {
    this(catalog, gateway, new RowModelNegotiation(false, List.of()), null);
  }

  RowModelRemote(RowModelCatalog catalog, RowModelGateway gateway, RowModelNegotiation negotiation, RowModelProofs proofs) {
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
    var source = negotiation.source(request.path("sourceId").asText());
    authority.require(source.profileId().toString());
    var release = catalog.snapshot();
    var result = new RowModelCodelist(release, source, tenant, proofs).evaluate(request, true);
    if (release != catalog.snapshot()) throw new Stale();
    authority.require(source.profileId().toString());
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
    String profile = uuid(basis.at("/source/unitProfileRef/profileId"));
    authority.require(profile);
    boolean second = V2.equals(basis.path("contract").textValue());
    if (second) {
      negotiation.check(basis);
      validate(basis);
    }
    for (var leaf : basis.at("/plan/leaves")) {
      if (!Set.of("OPEN", "ANONYMOUS").contains(leaf.path("dataAccessLabel").asText())
          || !leaf.path("accessReason").isTextual() || leaf.get("accessReason").textValue().isBlank())
        throw new SecurityException();
    }
    var release = catalog.snapshot();
    if (!JSON.valueToTree(release.view().catalog()).equals(basis.get("catalog"))) throw new Stale();
    var codes = second ? new RowModelCodelist(release, negotiation.source(basis.at("/source/sourceId").asText()),
        tenant, proofs) : null;
    Map<String, List<String>> columns = Map.of();
    if (second && "CSV".equals(basis.at("/source/mode").textValue())) {
      var draft = new RowModelProfile(basis, Map.of());
      codes.attestations(draft);
      var binding = RowModelAssessmentService.binding(basis);
      columns = RowModelCsv.readPages(gateway, command, binding.profileHash(), draft, () -> {
        authority.require(profile);
        if (release != catalog.snapshot()) throw new Stale();
      });
    }
    var receipt = release.evaluator().assess(canonical(basis).getBytes(UTF_8), release.manifest(), columns, codes);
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
    authority.require(profile);
    byte[] response = gateway.attest(body);
    if (release != catalog.snapshot()) throw new Stale();
    authority.require(profile);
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

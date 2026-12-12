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

  public RowModelRemote(RowModelCatalog catalog, RowModelGateway gateway) {
    this.catalog = catalog;
    this.gateway = gateway;
  }

  public RowModelCatalog.View catalog(Authority authority) {
    authority.require(null);
    var view = catalog.snapshot().view();
    authority.require(null);
    return view;
  }

  private static String uuid(JsonNode node) {
    String value = node.asText("");
    require(UUID.fromString(value).toString().equals(value), "UUID_REQUIRED");
    return value;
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
    for (var leaf : basis.at("/plan/leaves")) {
      if (!Set.of("OPEN", "ANONYMOUS").contains(leaf.path("dataAccessLabel").asText())
          || !leaf.path("accessReason").isTextual() || leaf.get("accessReason").textValue().isBlank())
        throw new SecurityException();
    }
    var release = catalog.snapshot();
    if (!JSON.valueToTree(release.view().catalog()).equals(basis.get("catalog"))) throw new Stale();
    var receipt = release.evaluator().assess(canonical(basis).getBytes(UTF_8), release.manifest(), Map.of());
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
      if (ack.size() != 3 || !ack.path("version").isIntegralNumber()
          || ack.get("version").longValue() < version.longValue()
          || !ack.path("state").isTextual() || ack.get("state").textValue().isBlank()
          || !ack.path("receiptRef").isTextual() || ack.get("receiptRef").textValue().isBlank())
        throw new RowModelGateway.Rejected();
      return ack;
    } catch (IllegalArgumentException invalid) {
      throw new RowModelGateway.Rejected();
    }
  }
}

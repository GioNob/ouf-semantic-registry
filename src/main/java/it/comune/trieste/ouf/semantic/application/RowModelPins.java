package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.RowModelRemote.uuid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Onboarding owns the head. The local high-water mark cannot authorize a read. */
public final class RowModelPins {
  public record Selection(RowModelCatalog.View view, TableOntology ontology, String pinHash) {}
  record Pin(RowModelNegotiation.Source source, String digest, UUID practice, UUID asset, String fileHash,
      long version, JsonNode evidenceHashes) {
    Pin(RowModelNegotiation.Source source, String digest, UUID practice, UUID asset, String fileHash) {
      this(source, digest, practice, asset, fileHash, 0, null);
    }
  }
  private record Locator(UUID profile, int version, UUID practice) {}
  private final String tenant;
  private final RowModelCatalog catalog;
  private final RowModelGateway gateway;
  private final JdbcTemplate db;
  private final Clock clock;
  private final RowModelLimits limits;

  RowModelPins(String tenant, RowModelCatalog catalog, RowModelGateway gateway, JdbcTemplate db, Clock clock) {
    this(tenant, catalog, gateway, db, clock, RowModelLimits.CONTRACT);
  }

  RowModelPins(String tenant, RowModelCatalog catalog, RowModelGateway gateway, JdbcTemplate db, Clock clock,
      RowModelLimits limits) {
    this.limits = limits;
    this.tenant = tenant;
    this.catalog = catalog;
    this.gateway = gateway;
    this.db = db;
    this.clock = clock;
  }

  boolean live() { return catalog.live(); }

  int pageSize(long rows, int width) {
    limits.check(rows, width);
    return limits.pageRows();
  }

  private void tenant(String actual) {
    if (!tenant.equals(actual)) throw new SecurityException();
  }

  public RowModelCatalog.View current(String actual) {
    tenant(actual);
    return catalog.snapshot().view();
  }

  void requireHead(String digest) {
    var rows = db.queryForList("""
        select pin_hash from ouf_sem.row_model_pin_locator where tenant_id=? and pin_hash=? for share
        """, String.class, tenant, digest);
    if (rows.size() != 1) throw new RowModelRemote.Stale();
  }

  public Selection discovery(String actual, TableDiscovery.Profile profile, String catalogHash) {
    tenant(actual);
    var release = catalog.snapshot();
    if (!release.view().catalog().hash().equals("sha256:" + catalogHash)) throw new RowModelRemote.Stale();
    UUID id = UUID.fromString(profile.profileId());
    if (!id.toString().equals(profile.profileId())) throw new SecurityException();
    var pin = fetch(id, profile.profileVersion(), release, false, () -> {}, candidate -> {
      var source = candidate.source();
      if (!source.profileHash().equals("sha256:" + profile.profileDigest())
          || !source.schemaHash().equals("sha256:" + profile.schemaHash())
          || !source.unitRef().equals(profile.unitRef())) throw new SecurityException();
    });
    if (release != catalog.snapshot()) throw new RowModelRemote.Stale();
    return new Selection(release.view(), release.evaluator().table(), pin.digest());
  }

  Pin model(ObjectNode command, RowModelCatalog.Release release, RowModelRemote.Authority authority) {
    var basis = command.path("basis");
    tenant(basis.path("tenant").textValue());
    var ref = basis.at("/source/unitProfileRef");
    require(ref.path("profileVersion").canConvertToInt(), "PROFILE_VERSION");
    // Onboarding persists the assess command before dispatch, including HTTP re-entry after PAUSED.
    return fetch(UUID.fromString(uuid(ref.path("profileId"))), ref.get("profileVersion").intValue(), release, true,
        () -> authority.requireDraft(basis.at("/source/sourceId").textValue()), pin -> {
      if (!pin.practice().toString().equals(command.path("practiceRef").textValue())
          || !pin.fileHash().equals(basis.at("/source/observed/fileHash").textValue())) throw new SecurityException();
      new RowModelNegotiation(true, List.of(pin.source())).check(basis);
      authority.requireDraft(pin.source().sourceId());
    });
  }

  Pin codelist(String actual, String sourceId, String profileHash, RowModelCatalog.Release release,
      RowModelRemote.Authority authority) {
    tenant(actual);
    var selectors = db.query("""
        select profile_id,profile_version,practice_ref from ouf_sem.row_model_pin_locator
        where tenant_id=? and source_id=? and profile_hash=?
        """, (rs, i) -> new Locator(rs.getObject(1, UUID.class), rs.getInt(2), rs.getObject(3, UUID.class)),
        tenant, sourceId, profileHash);
    if (selectors.size() != 1) throw new SecurityException();
    var selector = selectors.getFirst();
    return fetch(selector.profile(), selector.version(), release, false, () -> authority.requireDraft(sourceId), pin -> {
      if (!pin.practice().equals(selector.practice()) || !sourceId.equals(pin.source().sourceId())
          || !profileHash.equals(pin.source().profileHash())) throw new SecurityException();
      authority.requireDraft(pin.source().sourceId());
    });
  }

  Pin verification(String actual, UUID profile, int version, String id, String hash, RowModelCatalog.Release release,
      RowModelRemote.Authority authority, boolean collection) {
    tenant(actual);
    Runnable check = () -> {
      if (collection) authority.require(id);
      else authority.requireDraft(id);
    };
    return fetch(profile, version, release, true, check, pin -> {
      if (!id.equals(pin.source().sourceId()) || !hash.equals(pin.source().profileHash())
          || collection != "collection:0".equals(pin.source().unitRef()) || pin.evidenceHashes() == null)
        throw new SecurityException();
      check.run();
    }, collection);
  }

  private Pin fetch(UUID profile, int version, RowModelCatalog.Release release, boolean durable, Runnable admission,
      java.util.function.Consumer<Pin> verify) {
    return fetch(profile, version, release, durable, admission, verify, false);
  }

  private Pin fetch(UUID profile, int version, RowModelCatalog.Release release, boolean durable, Runnable admission,
      java.util.function.Consumer<Pin> verify, boolean collection) {
    byte[] raw = gateway.pin(profile, version, admission, durable);
    if (raw == null || raw.length == 0) throw new RowModelGateway.Rejected();
    if (raw.length > RowModelRemote.LIMIT) throw new RowModelRemote.TooLarge();
    var pin = read(raw);
    tenant(pin.path("tenant").textValue());
    var ref = pin.path("unitProfileRef");
    var serial = pin.path("version");
    // Onboarding adds the frozen column-access policy only to practices created with it.
    boolean governed = pin.has("accessPolicyRef");
    String digest = hash(pin);
    boolean codes = pin.has("extensions");
    if (codes) {
      require(JSON.createArrayNode().add(CODELIST).equals(pin.get("extensions"))
          && pin.path("evidenceHashes").isArray() && "DRAFT".equals(pin.path("practiceState").textValue()),
          "CODELIST_PIN");
      if (!pin.has("classifications")) pin.putArray("classifications");
    }
    require(pin.size() == (governed ? 17 : 16) + (codes ? 3 : 0) - (collection ? 2 : 0)
        && (!governed || RowModelLocalKey.POLICY.equals(pin.get("accessPolicyRef").textValue())) && ref.isObject() && ref.size() == 4
        && profile.toString().equals(ref.path("profileId").textValue())
        && ref.path("profileVersion").isIntegralNumber() && ref.get("profileVersion").longValue() == version
        && (collection ? "collection:0" : "table:0").equals(ref.path("unitRef").textValue())
        && (collection ? codes && !pin.has("assetId") && !pin.has("fileHash")
            : pin.path("fileHash").asText().matches("sha256:[a-f0-9]{64}"))
        && serial.isIntegralNumber() && serial.longValue() > 0
        && pin.path("eligibleFrom").isTextual() && pin.path("state").isTextual(), "ROW_MODEL_PIN");
    var asset = collection ? null : UUID.fromString(uuid(pin.path("assetId")));
    var practice = UUID.fromString(uuid(pin.path("practiceRef")));
    var fields = ((ObjectNode) ref).deepCopy();
    for (String name : List.of("sourceId", "profileHash", "contracts", "classifications", "sharedLists", "points")) {
      var value = pin.path(name);
      require(name.equals("sourceId") || name.equals("profileHash") ? value.isTextual() : value.isArray(), "PIN_FIELD");
      fields.set(name, value);
    }
    RowModelNegotiation.Source source;
    try {
      source = JSON.treeToValue(fields, RowModelNegotiation.Source.class);
      // Reject scalar coercion, including in the nested governed proofs.
      sameTypes(fields, JSON.valueToTree(source));
      if (Instant.parse(pin.path("eligibleFrom").textValue()).isAfter(clock.instant())) throw new RowModelRemote.NotPermitted();
    } catch (com.fasterxml.jackson.core.JsonProcessingException | DateTimeException invalid) {
      throw new IllegalArgumentException("ROW_MODEL_PIN");
    }
    new RowModelNegotiation(true, List.of(source)).source(source.sourceId(), source.profileHash());
    var candidate = new Pin(source, digest, practice, asset, pin.path("fileHash").textValue(),
        serial.longValue(), pin.get("evidenceHashes"));
    // Discovery seeds the first codelist selector before VERIFYING. Never seed from another release.
    boolean active = "ACTIVE".equals(pin.get("state").textValue());
    if (active && (!JSON.valueToTree(release.view().catalog()).equals(pin.get("catalog"))
        || !release.view().generation().equals(pin.path("generation").textValue()))) throw new RowModelRemote.Stale();
    verify.accept(candidate);
    // Persist revocations too. A late ACTIVE response must never move the head back.
    if (db.update("""
        insert into ouf_sem.row_model_pin_locator as h
        (tenant_id,source_id,profile_hash,profile_id,profile_version,practice_ref,pin_version,pin_hash)
        values (?,?,?,?,?,?,?,?)
        on conflict (tenant_id,profile_id,profile_version) do update
          set pin_version=excluded.pin_version,pin_hash=excluded.pin_hash
        where h.source_id=excluded.source_id and h.profile_hash=excluded.profile_hash
          and h.practice_ref=excluded.practice_ref and (h.pin_version<excluded.pin_version
          or (h.pin_version=excluded.pin_version and h.pin_hash=excluded.pin_hash))
        """, tenant, source.sourceId(), source.profileHash(), profile, version, practice, serial.longValue(), digest) != 1)
      throw new RowModelRemote.Stale();
    if (!active) throw new SecurityException();
    return candidate;
  }

  private static void sameTypes(JsonNode raw, JsonNode decoded) {
    if (raw.isObject()) raw.properties().forEach(e -> sameTypes(e.getValue(), decoded.path(e.getKey())));
    else if (raw.isArray()) {
      require(decoded.isArray() && raw.size() == decoded.size(), "PIN_ARRAY");
      for (int i = 0; i < raw.size(); i++) {
        require(!raw.get(i).isNull(), "PIN_ELEMENT");
        sameTypes(raw.get(i), decoded.get(i));
      }
    } else require(raw.equals(decoded), "PIN_TYPE");
  }
}

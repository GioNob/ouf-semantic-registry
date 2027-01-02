package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.RowModelRemote.uuid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.RowModelIndex;
import it.comune.trieste.ouf.semantic.adapters.discovery.TableOntology;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Onboarding owns the head. The local high-water mark cannot authorize a read. */
public final class RowModelPins {
  public record Selection(RowModelCatalog.View view, TableOntology ontology, String pinHash, CsvReaderProofs proofs,
                          RowModelIndex codelists, CsvDiscoveryProfile csv) {
    public Selection(RowModelCatalog.View view, TableOntology ontology, String pinHash, CsvReaderProofs proofs,
        RowModelIndex codelists) {
      this(view,ontology,pinHash,proofs,codelists,null);
    }
    public Selection(RowModelCatalog.View view, TableOntology ontology, String pinHash, CsvReaderProofs proofs) {
      this(view, ontology, pinHash, proofs, null);
    }
    public Selection(RowModelCatalog.View view, TableOntology ontology, String pinHash) {
      this(view, ontology, pinHash, null);
    }
  }
  record Pin(RowModelNegotiation.Source source, String digest, UUID practice, UUID asset, String fileHash,
      long version, JsonNode evidenceHashes, CsvReaderProofs proofs, CsvDiscoveryProfile csv) {
    Pin(RowModelNegotiation.Source source, String digest, UUID practice, UUID asset, String fileHash,
        long version, JsonNode evidenceHashes, CsvReaderProofs proofs) {
      this(source,digest,practice,asset,fileHash,version,evidenceHashes,proofs,null);
    }
    Pin(RowModelNegotiation.Source source, String digest, UUID practice, UUID asset, String fileHash,
        long version, JsonNode evidenceHashes) {
      this(source, digest, practice, asset, fileHash, version, evidenceHashes, null);
    }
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
  private final boolean readers, exchangeEnabled;

  RowModelPins(String tenant, RowModelCatalog catalog, RowModelGateway gateway, JdbcTemplate db, Clock clock) {
    this(tenant, catalog, gateway, db, clock, RowModelLimits.CONTRACT);
  }

  RowModelPins(String tenant, RowModelCatalog catalog, RowModelGateway gateway, JdbcTemplate db, Clock clock,
      RowModelLimits limits) {
    this(tenant, catalog, gateway, db, clock, limits, false);
  }

  RowModelPins(String tenant, RowModelCatalog catalog, RowModelGateway gateway, JdbcTemplate db, Clock clock,
      RowModelLimits limits, boolean readers) {
    this(tenant, catalog, gateway, db, clock, limits, readers, false);
  }

  RowModelPins(String tenant, RowModelCatalog catalog, RowModelGateway gateway, JdbcTemplate db, Clock clock,
      RowModelLimits limits, boolean readers, boolean exchangeEnabled) {
    this.exchangeEnabled = exchangeEnabled;
    this.readers = readers;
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

  JsonNode receipt(UUID id, String hash) {
    var rows = db.queryForList("""
        select binding::text from ouf_sem.discovery_assessment a
        join ouf_sem.csv_reader_practice p on p.pin_hash=a.binding->>'pinHash'
          and p.batch_id=a.analysis_id and p.scope_ref=a.scope_ref
          and p.batch_id=a.binding #>> '{request,analysisId}'
          and to_jsonb(p.expected_revision)=a.binding #> '{request,expectedRevision}'
        where assess_ref=? and binding_hash=? and verdict='FIT'
        """, String.class, id, hash);
    require(rows.size() == 1, CsvReaderProofs.BINDING);
    return read(rows.getFirst().getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
      if (candidate.csv()!=null && profile.equals(candidate.csv().profile())) return;
      var source = candidate.source();
      if (!source.profileHash().equals("sha256:" + profile.profileDigest())
          || !source.schemaHash().equals("sha256:" + profile.schemaHash())
          || !source.unitRef().equals(profile.unitRef())) throw new SecurityException();
    }, true);
    if (release != catalog.snapshot()) throw new RowModelRemote.Stale();
    var csv=pin.csv()!=null && profile.equals(pin.csv().profile()) ? pin.csv() : null;
    return new Selection(release.view(), release.evaluator().table(), pin.digest(), csv==null ? pin.proofs() : csv.proofs(),
        live() && exchangeEnabled && pin.evidenceHashes() != null ? release.evaluator().second() : null, csv);
  }

  record Membership(RowModelGateway.Selectors group, Map<String,String> attestations) {
    void check(Pin pin) {
      if (pin.evidenceHashes() == null || !strings(pin.evidenceHashes()).containsAll(attestations.values()))
        throw new SecurityException();
    }
  }

  /** GONE is a certain answer. A refusal can also be a grant that is missing for a while: only its duration counts. */
  enum Citation { CITED, GONE, DENIED, UNREACHABLE }

  /** Asks the owner whether the practice still cites this verification. It neither moves the head nor grants anything. */
  Citation cites(UUID profile, int version, String profileName, RowModelGateway.Selectors selectors,
      String practice, String attestation) {
    boolean second = !CODELIST.equals(profileName);
    try {
      byte[] raw = second ? gateway.verificationPinV2(profile, version, () -> {}, selectors)
          : gateway.verificationPin(profile, version, () -> {}, selectors);
      if (raw == null || raw.length == 0 || raw.length > RowModelRemote.LIMIT) return Citation.UNREACHABLE;
      var pin = document(read(raw)).head();
      var hashes = pin.path("evidenceHashes");
      if (!tenant.equals(pin.path("tenant").textValue()) || !pin.path("state").isTextual() || !hashes.isArray()
          || !profile.toString().equals(pin.at("/unitProfileRef/profileId").textValue())
          || pin.at("/unitProfileRef/profileVersion").asInt() != version) return Citation.UNREACHABLE;
      if (!JSON.createArrayNode().add(profileName).equals(pin.get("extensions"))
          || (selectors != null) != pin.has("typedColumns")
          || practice == null || !practice.equals(pin.path("practiceRef").textValue()))
        return Citation.UNREACHABLE;
      stableDigest(pin);
      String state = pin.get("state").textValue();
      boolean closed = "REVOKED".equals(state) || "CLOSED".equals(state);
      // The exchange schema describes ACTIVE pins. Check the same envelope for a terminal state.
      var envelope = closed ? pin.deepCopy().put("state","ACTIVE") : pin;
      String kind = "collection:0".equals(pin.at("/unitProfileRef/unitRef").textValue()) ? "pinApi" : "pinCsv";
      if (second) secondEnvelope(envelope, kind);
      else exchange(envelope, kind);
      if (closed) return Citation.GONE;
      return strings(hashes).contains(attestation) ? Citation.CITED : Citation.GONE;
    } catch (RowModelGateway.Rejected refused) {
      return Citation.DENIED;
    } catch (RowModelGateway.Unavailable waiting) {
      if (!waiting.retryAfter.isZero()) throw waiting;
      return List.of("HTTP_403","HTTP_404").contains(Objects.toString(waiting.getMessage(), ""))
          ? Citation.DENIED : Citation.UNREACHABLE;
    } catch (RuntimeException unknown) { return Citation.UNREACHABLE; }
  }

  Membership membership(ObjectNode command) {
    var values = new HashMap<String,String>();
    RowModelGateway.Selectors group = null;
    for (var leaf : command.at("/basis/plan/leaves")) if (indexed(leaf)) {
      var ref = leaf.at("/codelist/verification");
      var entries = db.query("""
          select attestation,batch_id,expected_revision from ouf_sem.codelist_receipt
          where tenant_id=? and assessment_ref=? and receipt_hash=? and receipt->>'practiceRef'=?
            and receipt->>'analysisId'=? and receipt->>'sourceId'=? and attestation is not null
          """, (rs,i) -> new Membership(rs.getString(2) == null ? null :
              new RowModelGateway.Selectors(UUID.fromString(uuid(command.path("practiceRef"))), rs.getString(2),
                  UUID.fromString(uuid(command.path("analysisId"))), rs.getInt(3)),
              Map.of(ref.path("assessmentRef").asText(),rs.getString(1))),
          tenant, UUID.fromString(uuid(ref.path("assessmentRef"))), ref.path("receiptHash").textValue(),
          command.path("practiceRef").asText(), command.path("analysisId").asText(),
          command.at("/basis/source/sourceId").asText());
      if (entries.isEmpty() && Boolean.FALSE.equals(db.queryForObject("""
          select exists(select from ouf_sem.codelist_receipt where tenant_id=? and assessment_ref=?)
          """, Boolean.class, tenant, UUID.fromString(uuid(ref.path("assessmentRef")))))) throw new RowModelRemote.StaleProof();
      if (entries.size() != 1) throw new SecurityException();
      var entry = entries.getFirst();
      if (!values.isEmpty() && !Objects.equals(group, entry.group())) throw new SecurityException();
      group = entry.group();
      values.putAll(entry.attestations());
    }
    return new Membership(group, values);
  }

  Pin model(ObjectNode command, RowModelCatalog.Release release, RowModelRemote.Authority authority) {
    var basis = command.path("basis");
    tenant(basis.path("tenant").textValue());
    var ref = basis.at("/source/unitProfileRef");
    require(ref.path("profileVersion").canConvertToInt(), "PROFILE_VERSION");
    var links = (exchangeEnabled || codesV2(basis)) && extended(basis) ? membership(command) : null;
    var group = modelSelectors(command);
    if (group != null && (!readers || !command.get("analysisId").equals(basis.get("analysisId")))
        || links != null && !Objects.equals(group, links.group())) throw new SecurityException();
    // Onboarding persists the assess command before dispatch, including HTTP re-entry after PAUSED.
    return fetch(UUID.fromString(uuid(ref.path("profileId"))), ref.get("profileVersion").intValue(), release, true,
        () -> authority.requireDraft(basis.at("/source/sourceId").textValue()), pin -> {
      if (!pin.practice().toString().equals(command.path("practiceRef").textValue())
          || !pin.fileHash().equals(basis.at("/source/observed/fileHash").textValue())) throw new SecurityException();
      if (links != null) links.check(pin);
      new RowModelNegotiation(true, List.of(pin.source())).check(basis);
      require((group != null) == (pin.proofs() != null), CsvReaderProofs.BINDING);
      if (pin.proofs() != null) pin.proofs().checkSource(basis.path("source"));
      authority.requireDraft(pin.source().sourceId());
    }, false, links != null, group, codeProfile(basis), !extended(basis));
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
    return verification(actual, profile, version, id, hash, release, authority, collection, null);
  }

  Pin verification(String actual, UUID profile, int version, String id, String hash, RowModelCatalog.Release release,
      RowModelRemote.Authority authority, boolean collection, ObjectNode request) {
    return verification(actual,profile,version,id,hash,release,authority,collection,request,
        request == null ? CODELIST : request.at("/extensions/0").asText());
  }

  Pin verification(String actual, UUID profile, int version, String id, String hash, RowModelCatalog.Release release,
      RowModelRemote.Authority authority, boolean collection, ObjectNode request, String profileName) {
    var selectors = selectors(request);
    if (selectors != null && (collection || !readers)) throw new SecurityException();
    tenant(actual);
    Runnable check = () -> {
      if (collection) authority.require(id);
      else authority.requireDraft(id);
    };
    return fetch(profile, version, release, true, check, pin -> {
      if (!id.equals(pin.source().sourceId()) || !hash.equals(pin.source().profileHash())
          || collection != "collection:0".equals(pin.source().unitRef()) || pin.evidenceHashes() == null)
        throw new SecurityException();
      if (request != null && CodelistV2Exchange.selected(request)) CodelistV2Exchange.verify(request,pin,release.view());
      else if (request != null) CodelistEvidenceReader.verify(request, pin, release.view());
      check.run();
    }, collection, true, selectors, profileName);
  }

  static RowModelGateway.Selectors modelSelectors(ObjectNode command) {
    if (!command.has("batchId") && !command.has("expectedRevision")) return null;
    require(command.has("practiceRef"), CsvReaderProofs.BINDING);
    return selectors(command);
  }

  static RowModelGateway.Selectors selectors(ObjectNode request) {
    if (request == null || !request.has("practiceRef")) return null;
    var revision = request.path("expectedRevision");
    require(revision.isIntegralNumber() && revision.canConvertToInt() && revision.intValue() >= 0
        && request.path("batchId").isTextual() && request.path("batchId").asText().matches("[0-9a-f]{64}"), CsvReaderProofs.BINDING);
    return new RowModelGateway.Selectors(UUID.fromString(uuid(request.path("practiceRef"))),
        request.path("batchId").textValue(), UUID.fromString(uuid(request.path("analysisId"))),
        revision.intValue());
  }

  private record Document(ObjectNode head,CsvDiscoveryProfile csv,CsvReaderProofs proofs) {}

  // Only the authenticated Onboarding response can supply these projections.
  // Bind them to one practice before any path interprets the technical head.
  private Document document(ObjectNode raw) {
    if (!raw.has("pin") && !raw.has("csvPin") && !raw.has("csvSource") && !raw.has("codelistSummaries"))
      return new Document(raw,null,null);
    require(raw.size()==3+(raw.has("codelistSummaries")?1:0) && raw.path("pin").isObject()
        && raw.path("csvPin").isObject() && raw.path("csvSource").isObject(), CsvDiscoveryProfile.INVALID);
    var head=(ObjectNode)raw.get("pin");
    tenant(head.path("tenant").textValue());
    require("table:0".equals(head.at("/unitProfileRef/unitRef").textValue()),CsvDiscoveryProfile.INVALID);
    var csv=CsvDiscoveryProfile.read((ObjectNode)raw.get("csvPin"),raw.get("csvSource"),head,limits);
    if (raw.has("codelistSummaries"))
      csv.checkSummaries(raw.get("codelistSummaries"),head.at("/extensions/0").asText(""));
    var proofs=csv.proofs()==null ? null : CsvReaderProofs.from(head,limits);
    if (proofs!=null)
      require(proofs.projection("sha256:"+csv.profile().profileDigest())
          .equals(csv.proofs().transport()),CsvReaderProofs.MISMATCH);
    return new Document(head,csv,proofs);
  }

  static String stableDigest(ObjectNode pin) {
    var stable = pin.deepCopy();
    var hashes = stable.remove("evidenceHashes");
    require(hashes != null && hashes.isArray() && hashes.size() <= 4096, "CODELIST_HASHES");
    String previous = "";
    for (var item : hashes) {
      require(item.isTextual() && item.textValue().matches("sha256:[0-9a-f]{64}")
          && previous.compareTo(item.textValue()) < 0, "CODELIST_HASH_ORDER");
      previous = item.textValue();
    }
    return hash(stable);
  }

  private Pin fetch(UUID profile, int version, RowModelCatalog.Release release, boolean durable, Runnable admission,
      java.util.function.Consumer<Pin> verify) {
    return fetch(profile, version, release, durable, admission, verify, false, false, null);
  }

  // A search, or a model without vocabularies, does not use the codelist exchange: it accepts whichever known profile
  // the practice froze.
  private Pin fetch(UUID profile, int version, RowModelCatalog.Release release, boolean durable, Runnable admission,
      java.util.function.Consumer<Pin> verify, boolean search) {
    return fetch(profile, version, release, durable, admission, verify, false, false, null, CODELIST, search);
  }

  private Pin fetch(UUID profile, int version, RowModelCatalog.Release release, boolean durable, Runnable admission,
      java.util.function.Consumer<Pin> verify, boolean collection, boolean technical,
      RowModelGateway.Selectors selectors) {
    return fetch(profile,version,release,durable,admission,verify,collection,technical,selectors,CODELIST);
  }

  private Pin fetch(UUID profile, int version, RowModelCatalog.Release release, boolean durable, Runnable admission,
      java.util.function.Consumer<Pin> verify, boolean collection, boolean technical,
      RowModelGateway.Selectors selectors, String profileName) {
    return fetch(profile,version,release,durable,admission,verify,collection,technical,selectors,profileName,false);
  }

  private Pin fetch(UUID profile, int version, RowModelCatalog.Release release, boolean durable, Runnable admission,
      java.util.function.Consumer<Pin> verify, boolean collection, boolean technical,
      RowModelGateway.Selectors selectors, String profileName, boolean search) {
    boolean second = !CODELIST.equals(profileName);
    boolean third = CodelistV2Contract.THIRD.equals(profileName);
    byte[] raw = second ? gateway.verificationPinV2(profile,version,admission,selectors)
        : technical || selectors != null ? gateway.verificationPin(profile, version, admission, selectors)
        : gateway.pin(profile, version, admission, durable);
    if (raw!=null && raw.length > RowModelRemote.LIMIT) throw new RowModelRemote.TooLarge();
    ObjectNode response;
    try {
      if (raw==null || raw.length==0) throw new IllegalArgumentException();
      response = read(raw);
    } catch (IllegalArgumentException malformed) {
      if (second) throw new RowModelGateway.Unavailable(Duration.ZERO,"MALFORMED_RESPONSE","PIN");
      if (raw==null || raw.length==0) throw new RowModelGateway.Rejected();
      throw malformed;
    }
    // Keep the technical locator, its digest and all revocation fences identical across both projections.
    var document=document(response);
    var pin=document.head();
    if (second && (!pin.has("extensions") || !pin.has("tenant")))
      throw new RowModelGateway.Unavailable(Duration.ZERO,"MALFORMED_RESPONSE","PIN");
    tenant(pin.path("tenant").textValue());
    var ref = pin.path("unitProfileRef");
    var serial = pin.path("version");
    // Onboarding adds the frozen column-access policy only to practices created with it.
    boolean governed = pin.has("accessPolicyRef");
    if (technical) {
      if (CodelistV2Exchange.select(pin,"PIN",second && !third,third) != second) throw new RowModelRemote.UnsupportedProfile();
      if (second) {
        try { secondEnvelope(pin,collection ? "pinApi" : "pinCsv"); }
        catch (IllegalArgumentException malformed) {
          throw new RowModelGateway.Unavailable(Duration.ZERO,"MALFORMED_RESPONSE","PIN");
        }
      } else exchange(pin, collection ? "pinApi" : "pinCsv");
      require((selectors != null) == pin.has("typedColumns"), "CODELIST_TYPED_PIN");
    }
    boolean negotiated = technical || exchangeEnabled && pin.has("extensions");
    String digest = negotiated ? stableDigest(pin) : hash(pin);
    boolean typed = pin.has("typedColumns") || pin.has("readerProofs");
    require(!typed || readers && !collection, "CSV_TYPED_NOT_NEGOTIATED");
    boolean codes = pin.has("extensions");
    if (codes) {
      var frozen = pin.at("/extensions/0").asText();
      var expected = search && List.of(CodelistV2Contract.PROFILE,CodelistV2Contract.THIRD).contains(frozen)
          ? frozen : profileName;
      require(JSON.createArrayNode().add(expected).equals(pin.get("extensions"))
          && pin.path("evidenceHashes").isArray() && "DRAFT".equals(pin.path("practiceState").textValue()),
          "CODELIST_PIN");
      if (!pin.has("classifications")) pin.putArray("classifications");
    }
    require(pin.size() == (governed ? 17 : 16) + (typed ? 2 : 0) + (codes ? 3 : 0) - (collection ? 2 : 0)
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
        serial.longValue(), codes ? pin.get("evidenceHashes") : null,
        document.proofs()!=null ? document.proofs() : typed ? CsvReaderProofs.from(pin,limits) : null,
        search ? document.csv() : null);
    // Discovery seeds the first codelist selector before VERIFYING. Never seed from another release.
    boolean active = "ACTIVE".equals(pin.get("state").textValue());
    if (active && (!JSON.valueToTree(release.view().catalog()).equals(pin.get("catalog"))
        || !(negotiated ? CodelistEvidenceReader.generation(release.view()) : release.view().generation())
            .equals(pin.path("generation").textValue()))) throw new RowModelRemote.Stale();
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
          or (h.pin_version=excluded.pin_version and (h.pin_hash=excluded.pin_hash or h.pin_hash=?)))
        """, tenant, source.sourceId(), source.profileHash(), profile, version, practice, serial.longValue(), digest,
        negotiated ? hash(pin) : digest) != 1)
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

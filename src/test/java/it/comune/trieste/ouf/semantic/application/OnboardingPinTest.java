package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.RowModelPins.Citation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;

class OnboardingPinTest {
  private final RowModelGateway gateway=mock(RowModelGateway.class);
  private final JdbcTemplate db=mock(JdbcTemplate.class);
  private ObjectNode envelope,head;
  private RowModelPins pins;
  private RowModelCatalog.Release release;
  private UUID profile;
  private static final String ATTESTATION="sha256:"+"f".repeat(64);

  @BeforeEach void fixture() throws Exception {
    // Onboarding b9d8bcd6, byte for byte.
    var bytes=getClass().getResourceAsStream("/contracts/csv-chat-v1.json").readAllBytes();
    assertEquals("0b52b169b830d35ba83bc55179a49215439b4391276104b687e8a689c712da38",
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    for(var entry:read(bytes).required("cases"))
      if("PIN_SEMANTIC".equals(entry.path("route").asText()) && "mixed".equals(entry.path("variant").asText()))
        envelope=(ObjectNode)entry.required("expected");
    head=(ObjectNode)envelope.required("pin");
    profile=UUID.fromString(head.at("/unitProfileRef/profileId").asText());
    var catalog=mock(RowModelCatalog.class);
    var view=new RowModelCatalog.View(JSON.treeToValue(head.get("catalog"),RowModelCatalog.Catalog.class),head.get("generation").asText());
    release=new RowModelCatalog.Release(null,view,null,mock(RowModelAssessmentService.class));
    when(catalog.snapshot()).thenReturn(release);
    when(db.update(anyString(),any(Object[].class))).thenReturn(1);
    when(gateway.pin(eq(profile),eq(1),any(),eq(false))).thenAnswer(i->JSON.writeValueAsBytes(envelope));
    when(gateway.verificationPinV2(eq(profile),eq(1),any(),any())).thenAnswer(i->JSON.writeValueAsBytes(envelope));
    pins=new RowModelPins("tenant-test",catalog,gateway,db,Clock.fixed(Instant.parse("2026-03-01T00:00:00Z"),
        ZoneOffset.UTC),RowModelLimits.CONTRACT,true,true);
  }

  private RowModelPins.Citation cites(RowModelGateway.Selectors group) {
    return pins.cites(profile,1,CodelistV2Contract.THIRD,group,head.path("practiceRef").asText(),ATTESTATION);
  }

  @Test void citationChecksPropagateAnExplicitHoldToTheRetentionWorker() {
    var hold=new RowModelGateway.Unavailable(Duration.ofHours(6),"PROVIDER_HTTP_429","PIN");
    doThrow(hold).when(gateway).verificationPinV2(eq(profile),eq(1),any(),any());
    assertSame(hold,assertThrows(RowModelGateway.Unavailable.class,()->cites(null)));
  }

  @Test void mixedProjectionKeepsTheTechnicalDigestAndSelectorFence() {
    var reduced=CsvDiscoveryProfile.read((ObjectNode)envelope.get("csvPin"),envelope.get("csvSource"),head,RowModelLimits.CONTRACT);
    var found=pins.discovery("tenant-test",reduced.profile(),release.view().catalog().hash().substring(7));
    assertEquals(RowModelPins.stableDigest(head),found.pinHash());
    assertEquals(reduced.proofs().digest(),found.proofs().digest());
    var group=new RowModelGateway.Selectors(UUID.fromString(head.get("practiceRef").asText()),"a".repeat(64),UUID.randomUUID(),0);
    assertEquals(UNREACHABLE,cites(null));
    assertEquals(GONE,cites(group));
    head.withArray("evidenceHashes").add(ATTESTATION);
    assertEquals(CITED,cites(group));
    envelope=head;
    assertEquals(CITED,cites(group));
  }

  private RowModelPins.Pin verifyHead() {
    return pins.verification("tenant-test",profile,1,head.get("sourceId").asText(),head.get("profileHash").asText(),
        release,id->{},false,null,CodelistV2Contract.THIRD);
  }

  private void withoutReaders() {
    head.remove(List.of("typedColumns","readerProofs"));
    ((ObjectNode)envelope.get("csvPin")).remove("typedColumns");
    envelope.set("csvSource",envelope.at("/csvSource/source"));
  }

  @Test void technicalWithoutSelectorsUsesTheSameHeadAsBareAndChecksEvidence() {
    withoutReaders();
    var digest=verifyHead().digest();
    assertEquals(GONE,cites(null));
    head.withArray("evidenceHashes").add(ATTESTATION);
    assertEquals(CITED,cites(null));
    assertEquals(digest,verifyHead().digest());
    envelope=head;
    assertEquals(digest,verifyHead().digest());
    head.withArray("evidenceHashes").add(ATTESTATION);
    assertEquals(UNREACHABLE,cites(null));
    assertThrows(RowModelGateway.Unavailable.class,this::verifyHead);
  }

  @Test void partialMixedOrForeignEnvelopeNeverAuthorizesOrAdvances() {
    withoutReaders();
    var valid=envelope;
    for(String field:List.of("pin","csvPin","csvSource","tenant","extensions","evidenceHashes","codelistSummaries")) {
      envelope=valid.deepCopy();
      if(envelope.has(field)) envelope.remove(field); else envelope.put(field,"extra");
      assertThrows(RuntimeException.class,this::verifyHead,field);
      assertEquals(UNREACHABLE,cites(null),field);
    }
    envelope=valid;
    ((ObjectNode)envelope.get("csvPin")).put("practiceRef",UUID.randomUUID().toString());
    assertThrows(RuntimeException.class,this::verifyHead);
    assertEquals(UNREACHABLE,cites(null));
    verifyNoInteractions(db);
  }

  @Test void firstExchangeAndTerminalStatesUseTheSameProjectionRules() {
    withoutReaders();
    head.putArray("extensions").add(CODELIST);
    ((ObjectNode)envelope.get("csvPin")).putArray("extensions").add(CODELIST);
    head.withArray("evidenceHashes").add(ATTESTATION);
    when(gateway.verificationPin(eq(profile),eq(1),any(),isNull())).thenAnswer(i->JSON.writeValueAsBytes(envelope));
    var practice=head.get("practiceRef").asText();
    var pin=pins.verification("tenant-test",profile,1,head.get("sourceId").asText(),head.get("profileHash").asText(),
        release,id->{},false);
    assertEquals(RowModelPins.stableDigest(head),pin.digest());
    assertEquals(CITED,pins.cites(profile,1,CODELIST,null,practice,ATTESTATION));
    assertEquals(UNREACHABLE,pins.cites(profile,1,CODELIST,null,UUID.randomUUID().toString(),ATTESTATION));
    for(String state:List.of("CLOSED","REVOKED")) {
      head.put("state",state);
      ((ObjectNode)envelope.get("csvPin")).put("state",state);
      assertEquals(GONE,pins.cites(profile,1,CODELIST,null,practice,ATTESTATION));
    }
  }
}

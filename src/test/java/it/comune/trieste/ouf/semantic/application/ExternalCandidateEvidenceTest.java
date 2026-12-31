package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.DiscoveryAssessmentService.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExternalCandidateEvidenceTest {
  static final String PROVIDER="catalog-a", NAME="Catalogo sintetico A", IRI="https://v.invalid/ns/colore";
  static final String ROW="https://v.invalid/ns/Oggetto";
  static final String RDF="""
      @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
      <https://v.invalid/ns/colore> a <http://www.w3.org/2002/07/owl#DatatypeProperty> ;
        rdfs:domain <https://v.invalid/ns/Oggetto> ; rdfs:range <http://www.w3.org/2001/XMLSchema#string> ;
        rdfs:label "Colore"@it ; rdfs:comment "Colore dell'oggetto."@it ;
        <http://purl.org/dc/terms/publisher> <https://v.invalid/publisher> .
      """;
  static ObjectNode fixture() throws Exception {
    return (ObjectNode)JSON.readTree(Path.of("src/test/resources/discovery/external-v2.json").toFile());
  }
  static Context context(String word) throws Exception {
    return new Context(null,List.of(),null,List.of(word),List.of("oggetto"),true,
        JSON.treeToValue(((ObjectNode)fixture().get("receipt")).put("tenantId","tenant-a"),MeaningOrigin.class));
  }

  @Test void contractBindsCanonicalDocuments() throws Exception {
    var f=fixture();
    var meta=(ObjectNode)f.get("metadata");
    assertThat(meta.remove("evidenceHash")).isEqualTo(f.at("/receipt/evidenceHash"));
    assertThat(hash(meta)).isEqualTo(f.at("/receipt/evidenceHash").asText());
    var table=f.get("tableContext");
    assertThat(hash(table.get("targetProfile"))).isEqualTo("sha256:"+table.path("targetContextDigest").asText());
    assertThat(hash(f.at("/inputs/profile"))).isEqualTo("sha256:"+table.at("/profile/profileDigest").asText());
    assertThat(hash(f.at("/inputs/catalog"))).isEqualTo("sha256:"+table.path("catalogHash").asText());
    assertThat(hash(f.at("/inputs/schema"))).isEqualTo(meta.at("/unitProfileRef/schemaHash").asText());
    assertThat(hash(f.at("/inputs/keyBasis")).substring(7)).isEqualTo(f.at("/request/idempotencyKey").asText().substring(6));
    assertThat(hash(f.at("/inputs/analysisBasis")).substring(7)).isEqualTo(f.at("/assessment/analysisId").asText());
    assertThat(JSON.treeToValue(f.get("adoptionContext"),CurrentContext.class).catalogHash()).isEqualTo(table.path("catalogHash").asText());
  }

  private static CandidateEvidence evidence(String rdf) {
    return new CandidateEvidence(IRI,"PROPERTY",PROVIDER,IRI,"text/turtle",DiscoveryJobService.hash(rdf),null);
  }

  private static TableOntology.Term verify(String rdf,String provider,String digest) {
    return ExternalCandidateEvidence.verify(evidence(rdf),rdf.getBytes(StandardCharsets.UTF_8),null,
        JSON.valueToTree(List.of(Map.of("providerId",provider,"providerName",NAME,"providerTrust","HIGH",
            "sourceLocation",IRI,"rdfSha256",digest))),NAME,"HIGH");
  }

  @Test void syntheticRdfRequiresThePrimaryDeclarationAndExactBytes() {
    var hash=DiscoveryJobService.hash(RDF);
    assertThat(verify(RDF,PROVIDER,hash).domains()).containsExactly(ROW);
    assertThat(verify(RDF,"catalog-b",hash)).isNull();
    assertThat(verify(RDF,PROVIDER,"0".repeat(64))).isNull();
    assertThatThrownBy(()->ExternalCandidateEvidence.verify(evidence(RDF),(RDF+" ").getBytes(StandardCharsets.UTF_8),
        null,JSON.valueToTree(List.of(Map.of("providerId",PROVIDER,"providerName",NAME,"providerTrust","HIGH",
            "sourceLocation",IRI,"rdfSha256",hash))),NAME,"HIGH")).hasMessage("SEM_READ_RDF_SNAPSHOT_MISMATCH");
    for(var bad:List.of(RDF.replace("DatatypeProperty","Class"),RDF.replace("/colore","/altro"),
        RDF.replace("publisher","other")))
      assertThat(verify(bad,PROVIDER,DiscoveryJobService.hash(bad))).isNull();
  }

  @Test void rulesAndCsvPathNeedTheVerifiedTerminal(@TempDir Path temp) throws Exception {
    var f=fixture();
    var q=JSON.treeToValue(f.get("assessment"),AssessRequest.class);
    var context=JSON.treeToValue(f.get("tableContext"),AssessContext.class);
    var ontology=mock(TableOntology.class);
    when(ontology.live()).thenReturn(true);
    when(ontology.hasClass(ROW)).thenReturn(true);
    when(ontology.subclassProof(eq(ROW),anyString())).thenAnswer(call->ROW.equals(call.getArgument(1))?List.of():null);
    var term=verify(RDF,PROVIDER,DiscoveryJobService.hash(RDF));
    assertThat(AssessmentRules.evaluate(ontology,q,context,term,false).gaps()).contains("CANDIDATE_RELEASE_UNPROVEN");
    assertThat(AssessmentRules.evaluate(ontology,q,context,term,true).verdict()).isEqualTo(Verdict.FIT);
    for(var bad:List.of(RDF.replace("Oggetto","Altro"),RDF.replace("#string","#integer"),
        RDF.replace("rdfs:domain","rdfs:seeAlso"),RDF.replace("rdfs:range","rdfs:seeAlso"))){
      var wrong=verify(bad,PROVIDER,DiscoveryJobService.hash(bad));
      assertThat(AssessmentRules.evaluate(ontology,q,context,wrong,true).verdict()).isNotEqualTo(Verdict.FIT);
    }
    var real=new TableOntology(RowModelMirror.load(temp.resolve("mirror"),LiveCatalogTest.TURTLE),true);
    var row="https://w3id.org/italia/onto/Orbite/Occultazione";
    assertThat(real.csvTerms(row,List.of(IRI),null)).isEmpty();
    assertThat(real.csvTerms(row,List.of(IRI),null,term,false)).extracting(CsvTerm::role)
        .containsExactly("ROW_CLASS","COLUMN");
    assertThat(real.csvTerms(row,List.of(IRI,IRI),null,term,false)).isEmpty();
  }

  @Test void localAndMirrorRespectResidualPolicy(@TempDir Path temp) throws Exception {
    var generic=context("numero");
    var specific=context("latitudine");
    var hit=List.<Map<String,Object>>of(Map.of("type","PROPERTY","labels",Map.of("it","Numero")));
    assertThat(DiscoverySourcePolicy.adequate(generic,hit)).isFalse();
    assertThat(DiscoverySourcePolicy.adequate(specific,hit)).isFalse();
    var mirror=RowModelMirror.homonym(temp.resolve("mirror"));
    var candidate=mirror.search(new Query("PROPERTY","latitudine",List.of("it"),Instant.MAX,specific)).getFirst();
    assertThat(candidate.labels()).containsValue("latitudine");
    var homonym=List.<Map<String,Object>>of(Map.of("type",candidate.artifactType(),"labels",candidate.labels()));
    assertThat(DiscoverySourcePolicy.adequate(specific,homonym)).isFalse();
    assertThat(DiscoverySourcePolicy.adequate(Context.EMPTY,homonym)).isTrue();
    assertThat(DiscoverySourcePolicy.adequate(Context.EMPTY,hit)).isTrue();
  }

  @Test void reloadedContextAndFrameAreRequiredForTheRealRdf() throws Exception {
    var sources=mock(DiscoveryService.class);
    when(sources.configurationDigest()).thenReturn("frame");
    when(sources.requireActiveFrame()).thenReturn(7L);
    when(sources.admitsExternal(PROVIDER,NAME,"HIGH",IRI)).thenReturn(true);
    var binding=JSON.createObjectNode().put("frameDigest","frame").put("frameGeneration",7);
    binding.putArray("admittedProviderIds").add(PROVIDER);
    binding.set("discoveryContext",JSON.readTree(JSON.writeValueAsBytes(context("colore"))));
    var provenance=JSON.valueToTree(List.of(Map.of("providerId",PROVIDER,"providerName",NAME,"providerTrust","HIGH",
        "sourceLocation",IRI,"rdfSha256",DiscoveryJobService.hash(RDF))));
    binding.put("residualHash",hash(binding.get("discoveryContext")));
    java.util.function.Supplier<ExternalCandidateEvidence> load=()->ExternalCandidateEvidence.read(sources,evidence(RDF),
        binding,provenance,NAME,"HIGH",RDF.getBytes(StandardCharsets.UTF_8),null);
    assertThat(load.get().term().iri()).isEqualTo(IRI);
    binding.put("frameGeneration",8);
    assertThat(load.get()).isNull();
    binding.put("frameGeneration",7);
    ((ObjectNode)binding.get("discoveryContext")).remove("origin");
    assertThat(load.get()).isNull();
  }

  @Test void admissionKeepsGenericAndSpecificHitsWithoutAssumingFit() throws Exception {
    var live=mock(LiveCatalogProvider.class);
    when(live.providerId()).thenReturn(PROVIDER);
    when(live.enabled()).thenReturn(true);
    when(live.eligible(any())).thenReturn(true);
    when(live.configurationIdentity()).thenReturn(PROVIDER);
    var service=spy(new DiscoveryService(null,List.of(live),null,JSON,null));
    doReturn(2L).when(service).requireActiveFrame();
    var hits=List.of(new DiscoveryLocalCatalog.Hit(UUID.randomUUID(),UUID.randomUUID(),"urn:hit",UUID.randomUUID()));
    assertThat(service.requestPolicy(context("numero"),hits))
        .containsEntry("localMatches",hits).containsEntry("admittedProviderIds",List.of(PROVIDER));
    assertThat(service.requestPolicy(context("colore"),hits))
        .containsEntry("localMatches",hits).containsEntry("admittedProviderIds",List.of(PROVIDER));
  }

  @Test void dispatchDoesNotCacheAFormerGrant() throws Exception {
    var context=context("colore");
    var owner=mock(MeaningAuthority.class);
    when(owner.current("scope",context)).thenReturn(MeaningAuthority.State.CURRENT,
        MeaningAuthority.State.WAIT,MeaningAuthority.State.REVOKED);
    MeaningAuthority.require(owner,"scope",context);
    assertThatThrownBy(()->MeaningAuthority.require(owner,"scope",context)).hasMessage("MEANING_VERIFICATION_UNAVAILABLE");
    assertThatThrownBy(()->MeaningAuthority.require(owner,"scope",context)).hasMessage("MEANING_ORIGIN_DENIED");
    assertThatThrownBy(()->MeaningAuthority.require(null,"scope",context)).hasMessage("MEANING_ORIGIN_DENIED");
  }
  @Test void proofPreservesFullSizeUnicodePropertyAndLabel(){
    var iri=IRI+"x".repeat(2048-IRI.length());
    var label=new String(Character.toChars(0x20000)).repeat(90);
    var rdf=RDF.replace(IRI,iri).replace("\"Colore\"","\""+label+"\"");
    var candidate=new CandidateEvidence(iri,"PROPERTY",PROVIDER,iri,"text/turtle",DiscoveryJobService.hash(rdf),null);
    var display=ExternalCandidateEvidence.display(candidate,rdf.getBytes(java.nio.charset.StandardCharsets.UTF_8),NAME);
    assertThat(display.label()).isEqualTo(label);
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.PublishedBatchSearch.*;
import static it.comune.trieste.ouf.semantic.application.PublishedHierarchyTest.*;
import static it.comune.trieste.ouf.semantic.application.TableDiscovery.*;
import static org.assertj.core.api.Assertions.*;

import it.comune.trieste.ouf.authorization.PrincipalContext;
import it.comune.trieste.ouf.semantic.IsolatedDiscoveryContext;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import it.comune.trieste.ouf.semantic.api.ArtifactApi.CreateArtifact;
import it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation;
import it.comune.trieste.ouf.semantic.domain.RdfInterchangeCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.apache.jena.vocabulary.XSD;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"ouf.semantic.discovery-worker.enabled=false", "ouf.semantic.review-batch.enabled=true",
    "ouf.semantic.row-model.live-catalog=false", "ouf.semantic.providers.schema-gov.enabled=false",
    "ouf.authorization.ths.public-origin=https://ths.example.test"})
@Transactional
class PublishedHierarchyRuntimeTest extends IsolatedDiscoveryContext {
  private static final String TENANT = "tenant-a", ACTOR = "mapper";
  private static final PrincipalContext HUMAN = new PrincipalContext(ACTOR,TENANT,PrincipalContext.ActorType.HUMAN,
      "gateway","1","issuer","audience",Set.of("ouf.semantic.discovery"));
  private static final DiscoveryAssessmentService.AuthorityGeneration AUTH =
      new DiscoveryAssessmentService.AuthorityGeneration("fixture",1,"b".repeat(64));
  @Autowired JdbcTemplate db;
  @Autowired PublishedBatchSearch historical;
  @Autowired SemanticReadService historicalReads;
  @Autowired CandidateAdoptionService adoption;
  @Autowired ProposalCommandService commands;
  @Autowired GovernanceService governance;
  @Autowired PlatformTransactionManager transactions;
  @Autowired RdfInterchangeCodec codec;
  @Autowired com.fasterxml.jackson.databind.ObjectMapper json;
  private UUID set;

  private static String key() { return UUID.randomUUID().toString(); }
  private static UUID id(Object value) { return UUID.fromString(value.toString()); }
  private record Member(String iri, UUID revision, UUID publication) {}

  private Member publish(String iri, UUID revision) {
    var validation = commands.validate(TENANT,ACTOR,key(),revision,0);
    assertThat(validation).as(iri).containsEntry("status","PASS");
    var review = commands.review(TENANT,ACTOR,"HUMAN",key(),revision,0,id(validation.get("validation_run_id")),HASH);
    var decision = governance.decide(id(review.get("challengeId")),"APPROVED","reviewer","HUMAN","fixture",HASH);
    set = id(governance.publish(revision,id(decision.get("decisionId")),key(),
        (String) review.get("targetContentHash"),ACTOR,"HUMAN",HASH).get("publicationSetId"));
    return new Member(iri,revision,set);
  }

  private Member create(CreateArtifact body) {
    var receipt = commands.create(TENANT,ACTOR,"HUMAN",key(),body,HASH);
    return publish(body.semanticId(),id(receipt.get("revisionId")));
  }

  private Member adopt(TableOntology table, String name) {
    var scope = SemanticDiscoveryDelegation.jobSubject(HUMAN,json);
    var ref = adoption.capture(table.csvCandidate(NS+name,"PROPERTY"),scope,Instant.now().plusSeconds(600));
    var receipt = commands.adopt(HUMAN,key(),ref.requestId(),ref.candidateId());
    var revision = id(receipt.get("revisionId"));
    assertThat(db.queryForObject("select definition_json::text from ouf_sem.artifact_revision where revision_id=?",
        String.class,revision)).doesNotContain("domainRefs","rangeRefs");
    return publish(NS+name,revision);
  }

  private DiscoveryAssessmentService verifier(TableOntology table) {
    var service = new DiscoveryAssessmentService(JdbcClient.create(db),json,
        new ReviewBatchProperties(true,10,Duration.ofMinutes(15),100),table,codec);
    service.configure(transactions,Optional.empty());
    return service;
  }

  private boolean fits(DiscoveryAssessmentService service, Member member, String row, String value, DataType type)
      throws Exception {
    var leaf = ("\0"+member.revision()+member.publication()).getBytes(StandardCharsets.US_ASCII);
    var catalog = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(leaf));
    var target = new TargetProfile(0,"row",type,1L,0L,type==DataType.IRI ? value : null);
    var context = new AssessContext(new Profile("id",1,"table:0",HASH,HASH),catalog,row,HASH,target,null,
        new CatalogMembership(1,List.of()));
    var request = new AssessRequest(HASH,1L,new CandidateRef(null,null,member.revision()),
        new Target(0,"row",List.of(member.iri()),new Transform("IDENTITY",1,json.createObjectNode())));
    return service.assess(HUMAN,AUTH,() -> AUTH,request,context).verdict() == Verdict.FIT;
  }

  private Result result(PublishedBatchSearch search, String row, String value, int limit) {
    return search.search(List.of(intent(row,value)),limit,ignored -> true,set).results().getFirst();
  }

  private static String property(String name, String domain, String range) {
    return "x:"+name+" a owl:ObjectProperty ; rdfs:label \"Segnale\"@it ; rdfs:isDefinedBy x: ; "
        +"rdfs:domain "+domain+" ; rdfs:range "+range+" .\n";
  }

  @Test void historicalSnapshotsAndNativeViewsAgreeWithReceipts(@TempDir Path temp) throws Exception {
    var ttl = new StringBuilder(TREE);
    var refs = List.of("x:Child","x:Parent","x:Root","owl:Thing","x:Other","x:Absent","x:Parent, x:Other");
    for (int i=0; i<refs.size(); i++) {
      ttl.append(property("p"+(9-i),refs.get(i),"x:Child"));
      ttl.append(property("r"+(9-i),"x:Parent",refs.get(i)));
    }
    ttl.append(property("mixedDomain","x:Parent, [ a owl:Class ]","x:Child"));
    ttl.append(property("mixedRange","x:Parent","x:Child, [ a owl:Class ]"));
    var provider = RowModelMirror.load(temp.resolve("mirror"),ttl.toString());
    var table = new TableOntology(provider,true);
    var service = verifier(table);
    var properties = new ArrayList<Member>();
    for (int i=0; i<refs.size(); i++) {
      properties.add(adopt(table,"p"+(9-i)));
      properties.add(adopt(table,"r"+(9-i)));
    }
    properties.add(adopt(table,"mixedDomain"));
    properties.add(adopt(table,"mixedRange"));
    for (String name : List.of("Child","Parent"))
      create(new CreateArtifact(NS+name,"CLASS",NS,name,"owner","authority","1.0.0",Map.of("it",name),Map.of()));
    var child = NS+"Child";
    var parent = NS+"Parent";
    properties.add(create(new CreateArtifact(NS+"generic","PROPERTY",NS,"generic","owner","authority","1.0.0",
        Map.of("it","Segnale"),Map.of("domainRefs",List.of(parent),"rangeRefs",List.of(child)))));
    for (var type : List.of(XSD.integer,XSD.decimal)) {
      var name = type.getLocalName();
      properties.add(create(new CreateArtifact(NS+name,"PROPERTY",NS,name,"owner","authority","1.0.0",
          Map.of("it","Segnale"),Map.of("domainRefs",List.of(parent),"datatype",type.getURI()))));
    }

    assertThat(result(historical,child,null,8).hits()).isEmpty();
    assertThat(result(historical,parent,child,8).hits()).extracting(Hit::semanticId).containsExactly(NS+"generic");
    assertThat(historicalReads.search("segnale","ACTIVE",8,"PROPERTY",NS,parent,child))
        .extracting(r -> r.get("semantic_id")).containsExactlyInAnyOrder(
            NS+"generic",NS+"p8",NS+"r9",NS+"p6",NS+"r6");
    var legacy = verifier(new TableOntology(provider,false));
    var unresolved = properties.stream().filter(m -> m.iri().equals(NS+"p4")).findFirst().orElseThrow();
    assertThat(fits(legacy,unresolved,child,child,DataType.IRI)).isTrue();
    assertThat(fits(service,unresolved,child,child,DataType.IRI)).isFalse();

    live(db,table).run(context -> {
      var search = context.getBean(PublishedBatchSearch.class);
      var reads = context.getBean(SemanticReadService.class);
      var values = Map.of(child,DataType.IRI,parent,DataType.IRI,NS+"Root",DataType.IRI,NS+"Other",DataType.IRI,
          XSD.integer.getURI(),DataType.INTEGER,XSD.decimal.getURI(),DataType.DECIMAL);
      for (String row : List.of(child,parent,NS+"Root",NS+"Other")) {
        for (var value : values.entrySet()) {
          // d63bf74 filters exact named references, even if RDF assessment disagrees.
          var exact = row.equals(parent) && value.getKey().equals(child) ? List.of(NS+"generic") : List.<String>of();
          assertThat(result(historical,row,value.getKey(),8).hits()).extracting(Hit::semanticId)
              .containsExactlyElementsOf(exact);
          var expected = new ArrayList<String>();
          for (var term : properties)
            if (fits(service,term,row,value.getKey(),value.getValue())) expected.add(term.iri());
          for (var pin : Arrays.asList(null,set)) {
            var hits = search.search(List.of(intent(row,value.getKey())),8,ignored -> true,pin).results().getFirst().hits();
            assertThat(hits).as("%s / %s / %s",row,value,pin).extracting(Hit::semanticId)
                .containsExactlyInAnyOrderElementsOf(expected);
          }
          // Consultation also uses generic RDF properties and named ancestors
          // asserted by the mirror even when it has no definition for that ancestor.
          if (!row.equals(NS+"Other") && value.getKey().equals(child)) {
            expected.add(NS+"generic");
            expected.add(NS+"r4");
            if (row.equals(child)) expected.add(NS+"p4");
          }
          var details = reads.search("segnale","ACTIVE",16,"PROPERTY",NS,row,value.getKey());
          assertThat(details).allSatisfy(r -> assertThat(r).doesNotContainKeys("rdf_hash","rdf_media","rdf_bytes"))
              .extracting(r -> r.get("semantic_id")).containsExactlyInAnyOrderElementsOf(expected);
        }
      }
      var limited = result(search,child,child,2);
      assertThat(limited.hasMore()).isTrue();
      assertThat(limited.state()).isEqualTo(State.AMBIGUOUS);
      assertThat(limited.hits()).extracting(Hit::semanticId).containsExactly(NS+"p9",NS+"p8");
      assertThat(result(search,child,child,8).hits()).extracting(Hit::semanticId)
          .containsExactly(NS+"p9",NS+"p8",NS+"r9",NS+"r8",NS+"r7",NS+"r6",NS+"p7",NS+"p6");
      assertThat(reads.search("segnale","ACTIVE",30,"PROPERTY",NS,child,null))
          .extracting(r -> r.get("semantic_id")).contains(NS+"mixedRange").doesNotContain(NS+"mixedDomain");
      assertThat(reads.search("segnale","ACTIVE",30,"PROPERTY",NS,null,child))
          .extracting(r -> r.get("semantic_id")).contains(NS+"mixedDomain").doesNotContain(NS+"mixedRange");
      for (String q : List.of(NS+"Root","Root"))
        assertThat(reads.search(q,"ACTIVE",30,"PROPERTY",NS,child,null)).anySatisfy(r ->
            assertThat(r).containsEntry("semantic_id",NS+"p7").containsEntry("applicableVia",NS+"Root")
                .containsEntry("domainRefs",List.of(NS+"Root")).containsEntry("rangeRefs",List.of(child)));
      assertThat(result(search,child,XSD.integer.getURI(),8).hits()).extracting(Hit::semanticId)
          .containsExactly(NS+"integer",NS+"decimal");
    });
  }

  @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="mirror.dir", matches=".+")
  void measureFullPublishedCatalog() throws Exception {
    var provider = fullMirror();
    var ontology = new TableOntology(provider,true);
    var intents = new ArrayList<Intent>();
    var terms = MirrorTerms.all(provider).filter(t -> !t.artifactType().equals("RELATIONSHIP"))
        .sorted(Comparator.comparing(t -> t.artifactType())).toList();
    assertThat(terms).hasSize(2193);
    // Native load fixture. Create classes first so validation can resolve their references.
    for (var term : terms) {
      var iri = term.canonicalUri();
      var definition = new HashMap<String,Object>();
      if ("PROPERTY".equals(term.artifactType())) {
        var property = ontology.property(iri);
        var domains = property.domains().stream().filter(ontology::hasClass).sorted().toList();
        definition.put("domainRefs",domains);
        var label = term.labels().get("it");
        if (label != null && !label.isBlank() && domains.size()==1 && intents.size()<64)
          intents.add(new Intent("i"+intents.size(),normalize(label),List.of("it"),
              new Filter(ArtifactType.PROPERTY,null,domains.getFirst(),null)));
      }
      int split = Math.max(iri.lastIndexOf('/'),iri.lastIndexOf('#'))+1;
      create(new CreateArtifact(iri,term.artifactType(),iri.substring(0,split),iri.substring(split),
          "owner","authority","1.0.0",new HashMap<>(term.labels()),definition));
    }
    assertThat(intents).hasSize(64);
    live(db,ontology).run(context -> {
      var search = context.getBean(PublishedBatchSearch.class);
      for (var service : List.of(historical,search)) {
        var times = new long[21];
        for (int pass = -1; pass < times.length; pass++) {
          long start = System.nanoTime();
          var response = service.search(intents,8,ignored -> true,set);
          if (pass >= 0) times[pass] = System.nanoTime()-start;
          assertThat(response.results()).hasSize(64).allSatisfy(r -> assertThat(r.hits()).hasSizeBetween(1,8));
        }
        Arrays.sort(times);
        System.out.printf(Locale.ROOT,"Published: live=%b artifacts=%d intents=%d p50=%.3f ms p95=%.3f ms%n",
            service==search,terms.size(),intents.size(),times[10]/1e6,times[19]/1e6);
      }
    });
  }
}

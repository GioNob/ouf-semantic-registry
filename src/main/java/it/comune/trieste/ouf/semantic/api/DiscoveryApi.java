package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.semantic.application.DiscoveryService;
import it.comune.trieste.ouf.semantic.application.DiscoveryJobService;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletRequest;

@RestController @RequestMapping("/api/semantic/v1/discovery-requests")
public class DiscoveryApi {
  private final DiscoveryService service;private final DiscoveryJobService jobs;private final List<SemanticDiscoveryProvider> providers;private final TrustedActorResolver actors;
  public DiscoveryApi(DiscoveryService service,DiscoveryJobService jobs,TrustedActorResolver actors){
    this.service=service;this.jobs=jobs;this.providers=service.providers();this.actors=actors;
  }
  public record Request(String requestedArtifactType,String intent,List<String> preferredLanguages,String idempotencyKey,
                        List<String> meaningTerms,List<String> classTerms,List<String> sampleValues,
                        String rowClass,String description){}
  public record Adoption(String semanticId,String namespace,String localName,String ownerRef,String authorityRef){}
  @SemanticCapability("ouf.semantic.discovery") @PostMapping
  Map<String,Object> create(@RequestBody Request r,HttpServletRequest request){
    return jobs.request(r.requestedArtifactType(),r.intent(),r.preferredLanguages()==null?List.of():r.preferredLanguages(),
        actors.actor(request).subject(),r.idempotencyKey(),
        new SemanticDiscoveryProvider.Context(r.rowClass(),r.sampleValues(),r.description(),r.meaningTerms(),r.classTerms()));
  }
  @SemanticCapability("ouf.semantic.discovery") @GetMapping("/{id}") Map<String,Object> status(@PathVariable UUID id,HttpServletRequest request){return jobs.status(id,actors.actor(request).subject());}
  @SemanticCapability("ouf.semantic.discovery") @GetMapping("/{id}/candidates") List<Map<String,Object>> candidates(@PathVariable UUID id,HttpServletRequest request){return jobs.candidates(id,actors.actor(request).subject());}
  @SemanticCapability("ouf.semantic.propose") @PostMapping("/{requestId}/candidates/{candidateId}:adopt") Map<String,Object> adopt(@PathVariable UUID requestId,@PathVariable UUID candidateId,@RequestBody Adoption r,HttpServletRequest request){UUID artifact=service.adopt(requestId,candidateId,r.semanticId(),r.namespace(),r.localName(),r.ownerRef(),r.authorityRef(),actors.actor(request).subject());return Map.of("artifactId",artifact,"status","DRAFT");}
  @SemanticCapability("ouf.semantic.discovery") @GetMapping("/providers") Map<String,Object> providers(HttpServletRequest request){
    String actor=actors.actor(request).subject();
    var entries=providers.stream()
        .map(p->{
          var state=jobs.providerStatus(p.providerId(),p.enabled(),actor);
          state.put("name",p.displayName());
          state.put("order",p.order());
          return state;
        }).toList();
    var issue=service.catalogIssue();
    return issue==null?Map.of("providers",entries):Map.of("providers",entries,"liveCatalogs",issue);
  }
}

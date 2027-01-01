package it.comune.trieste.ouf.semantic.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import it.comune.trieste.ouf.semantic.application.ArtifactService;
import it.comune.trieste.ouf.semantic.application.OntopiaPublicationStatus;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;

@RestController
@RequestMapping("/api/semantic/v1")
public class ArtifactApi {
  private final ArtifactService service;private final TrustedActorResolver actors;
  private final OntopiaPublicationStatus publication;
  public ArtifactApi(ArtifactService service, TrustedActorResolver actors, OntopiaPublicationStatus publication) {
    this.service = service;
    this.actors = actors;
    this.publication = publication;
  }

  @SemanticCapability(value="ouf.semantic.read", challenge=true)
  @GetMapping("/ontopia/publication")
  ResponseEntity<Map<String,Object>> publication() {
    return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(publication.read());
  }

  public record CreateArtifact(@NotBlank String semanticId,
      @Pattern(regexp="CLASS|PROPERTY|RELATIONSHIP|VOCABULARY|CONCEPT|ONTOLOGY|DATATYPE|VALUE_MAP") String artifactType,
      @NotBlank String namespace, @NotBlank String localName, @NotBlank String ownerRef,
      @NotBlank String authorityRef, @NotBlank String semanticVersion,
      Map<String,Object> labels, Map<String,Object> definition) {}
  public record PatchRevision(Map<String,Object> labels, Map<String,Object> definition, String semanticVersion) {
    public PatchRevision(Map<String,Object> labels,Map<String,Object> definition){this(labels,definition,null);}
  }

  @SemanticCapability("ouf.semantic.propose") @PostMapping("/artifacts")
  ResponseEntity<Map<String,Object>> create(@Valid @RequestBody CreateArtifact command,HttpServletRequest request,@RequestHeader HttpHeaders headers) {
    var actor=actors.actor(request);var result=service.create(command,actor.subject(),actor.type(),correlation(headers));
    return ResponseEntity.created(URI.create("/api/semantic/v1/artifacts/"+result.get("artifactId"))).eTag(result.get("etag").toString()).body(result);
  }
  @SemanticCapability("ouf.semantic.read") @GetMapping("/artifacts/{id}") Map<String,Object> get(@PathVariable UUID id,HttpServletRequest request) {
    if (service.referencesEnabled() && (request.getParameter("version")!=null || request.getParameter("definitionHash")!=null))
      return service.historical(id,request.getParameter("version"),request.getParameter("definitionHash"));
    var result=service.get(id);
    if(!"ACTIVE".equals(result.get("status")))requireDraftRead(request);
    return result;
  }
  @SemanticCapability("ouf.semantic.search") @GetMapping("/search") List<Map<String,Object>> search(@RequestParam String q,@RequestParam(defaultValue="ACTIVE") String status,@RequestParam(defaultValue="20") int limit,@RequestParam(required=false) String type,@RequestParam(required=false) String namespace,@RequestParam(required=false) String domain,@RequestParam(required=false) String range,HttpServletRequest request) {
    if(!"ACTIVE".equals(status))requireDraftRead(request);
    return service.search(q,status,limit,type,namespace,domain,range,DiscoveryVisibility.forRequest(request));
  }
  @SemanticCapability("ouf.semantic.propose") @PatchMapping("/revisions/{id}") ResponseEntity<Map<String,Object>> patch(@PathVariable UUID id,@RequestHeader("If-Match") String etag,@Valid @RequestBody PatchRevision patch,HttpServletRequest request,@RequestHeader HttpHeaders headers) {
    var actor=actors.actor(request);var result=service.patch(id,etag,patch,actor.subject(),actor.type(),correlation(headers)); return ResponseEntity.ok().eTag(result.get("etag").toString()).body(result);
  }
  private void requireDraftRead(HttpServletRequest request){var actor=actors.actor(request);if(!actor.capabilities().contains("ouf.semantic.propose")&&!actor.capabilities().contains("ouf.semantic.review"))throw new it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden("SEM_DRAFT_READ_REQUIRED");}
  private static String correlation(HttpHeaders h){return java.util.Optional.ofNullable(h.getFirst("X-Correlation-Id")).filter(x->!x.isBlank()).orElseGet(()->UUID.randomUUID().toString());}
}

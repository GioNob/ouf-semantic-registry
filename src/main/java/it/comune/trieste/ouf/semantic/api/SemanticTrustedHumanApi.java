package it.comune.trieste.ouf.semantic.api;

import it.comune.trieste.ouf.semantic.application.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/trusted-human/v1/semantic-approval-challenges")
public class SemanticTrustedHumanApi {
  private static final List<MediaType> DECISION_MEDIA_TYPES =
      List.of(MediaType.APPLICATION_JSON, MediaType.parseMediaType("application/*+json"));
  private final GovernanceService governance;private final ChangeGovernanceService changes;private final TrustedActorResolver actors;
  private final ReviewBatchGovernance batches;
  private final com.fasterxml.jackson.databind.ObjectMapper json;
  private final org.springframework.validation.Validator validator;
  public SemanticTrustedHumanApi(GovernanceService governance,ChangeGovernanceService changes,TrustedActorResolver actors,
      ReviewBatchGovernance batches,com.fasterxml.jackson.databind.ObjectMapper json,
      @org.springframework.beans.factory.annotation.Qualifier("mvcValidator") org.springframework.validation.Validator validator){this.validator=validator;this.batches=batches;this.json=json;this.governance=governance;this.changes=changes;this.actors=actors;}
  public record DecisionRequest(@Pattern(regexp="APPROVED|REJECTED") String decision){}
  public record PublishRequest(UUID approvalDecisionId,@Pattern(regexp="[0-9a-f]{64}") String contentHash){}
  public record MigrationDecisionRequest(@Pattern(regexp="APPROVED|REJECTED") String decision){}
  @GetMapping("/{id}") Map<String,Object> card(@PathVariable UUID id,HttpServletRequest request){var actor=human(request);actors.require(actor,"ouf.semantic.review");return batches.isBatch(id,()->tenant(request))?batches.card(id):governance.card(id);}
  @PostMapping("/{id}/decision") Map<String,Object> decide(@PathVariable UUID id,HttpServletRequest request,
      @RequestHeader HttpHeaders headers) throws java.io.IOException,org.springframework.validation.BindException,HttpMediaTypeNotSupportedException {
    if(batches.isBatch(id,()->tenant(request))) {
      if(request.getContentLengthLong()>61440) throw new IllegalArgumentException("SEM_REQUEST_INVALID");
      byte[] bytes=request.getInputStream().readNBytes(61441);
      if(bytes.length>61440) throw new IllegalArgumentException("SEM_REQUEST_INVALID");
      com.fasterxml.jackson.databind.JsonNode node;
      try {
        node=json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(bytes);
      } catch(com.fasterxml.jackson.core.JsonProcessingException invalid) {throw new IllegalArgumentException("SEM_REQUEST_INVALID");}
      if(node==null || !node.isObject()) throw new IllegalArgumentException("SEM_REQUEST_INVALID");
      var decision=batches.parse(node);
      var actor=human(request);
      if(decision.items().stream().anyMatch(row->!"APPROVED".equals(row.decision())))
        actors.require(actor,"ouf.semantic.reject");
      if(decision.items().stream().anyMatch(row->"APPROVED".equals(row.decision()))) {
        actors.require(actor,"ouf.semantic.approve");actors.require(actor,"ouf.semantic.publish");
      }
      return batches.decide(id,decision,actor.subject(),actor.type(),actors.authorizationDecisionRef(request),correlation(headers));
    }
    requireSingleDecisionJson(request,headers);
    DecisionRequest body;
    try {
      body=json.readValue(request.getInputStream(),DecisionRequest.class);
      if(body==null) throw new org.springframework.http.converter.HttpMessageNotReadableException("Required decision body",
          new org.springframework.http.server.ServletServerHttpRequest(request));
    } catch(com.fasterxml.jackson.core.JsonProcessingException invalid) {
      throw new org.springframework.http.converter.HttpMessageNotReadableException("Invalid decision body",invalid,
          new org.springframework.http.server.ServletServerHttpRequest(request));
    }
    var errors=new org.springframework.validation.BeanPropertyBindingResult(body,"decisionRequest");
    validator.validate(body,errors);
    if(errors.hasErrors()) throw new org.springframework.validation.BindException(errors);
    var choice=body.decision();
    var actor=human(request);
    actors.require(actor,"APPROVED".equals(choice)?"ouf.semantic.approve":"ouf.semantic.reject");
    return governance.decide(id,choice,actor.subject(),actor.type(),actors.authorizationDecisionRef(request),correlation(headers));
  }
  private static void requireSingleDecisionJson(HttpServletRequest request,HttpHeaders headers)
      throws HttpMediaTypeNotSupportedException,java.io.IOException {
    MediaType type;
    try {
      type=headers.getContentType();
    } catch(InvalidMediaTypeException invalid) {
      throw new HttpMediaTypeNotSupportedException(invalid.getMessage());
    }
    if(type==null) {
      if(request.getInputStream().read()==-1) return;
      type=MediaType.APPLICATION_OCTET_STREAM;
    }
    for(var supported:DECISION_MEDIA_TYPES) if(supported.includes(type)) return;
    throw new HttpMediaTypeNotSupportedException(type,DECISION_MEDIA_TYPES,HttpMethod.POST);
  }
  private static String tenant(HttpServletRequest request) {
    return it.comune.trieste.ouf.authorization.OwnerAuthorization.bind(request).principal().tenantId();
  }
  @PostMapping("/{id}/publish") Map<String,Object> publish(@PathVariable UUID id,@Valid @RequestBody(required=false) PublishRequest body,@RequestHeader(value="Idempotency-Key",required=false) String key,HttpServletRequest request,@RequestHeader HttpHeaders headers){var actor=human(request);actors.require(actor,"ouf.semantic.publish");
    batches.isBatch(id,()->tenant(request));
    batches.rejectPublish(id);
    if(body==null || key==null) throw new IllegalArgumentException("PUBLICATION_INTENT_REQUIRED");
    Map<String,Object> card=governance.card(id);return governance.publish((UUID)card.get("revision_id"),body.approvalDecisionId(),key,body.contentHash(),actor.subject(),actor.type(),correlation(headers));}
  @PostMapping("/revisions/{id}:deprecate") Map<String,Object> deprecate(@PathVariable UUID id,HttpServletRequest request,@RequestHeader HttpHeaders headers){var actor=human(request);actors.require(actor,"ouf.semantic.deprecate");return governance.lifecycle(id,"DEPRECATED",actor.subject(),actor.type(),actors.authorizationDecisionRef(request),correlation(headers));}
  @PostMapping("/artifacts/{id}:retire") Map<String,Object> retire(@PathVariable UUID id,HttpServletRequest request,@RequestHeader HttpHeaders headers){var actor=human(request);actors.require(actor,"ouf.semantic.deprecate");return governance.lifecycle(governance.retiredRevision(id),"RETIRED",actor.subject(),actor.type(),actors.authorizationDecisionRef(request),correlation(headers));}
  @GetMapping("/migration-proposals/{id}") Map<String,Object> migrationCard(@PathVariable UUID id,HttpServletRequest request){var actor=human(request);actors.require(actor,"ouf.semantic.review");return changes.proposal(id);}
  @PostMapping("/migration-proposals/{id}/decision") Map<String,Object> migrationDecision(@PathVariable UUID id,@Valid @RequestBody MigrationDecisionRequest body,HttpServletRequest request){var actor=human(request);actors.require(actor,"ouf.semantic.migration.decide");return changes.decide(id,body.decision(),actor.subject(),actor.type(),actors.authorizationDecisionRef(request));}
  private TrustedActorResolver.Actor human(HttpServletRequest request){var actor=actors.actor(request);if(!"HUMAN".equals(actor.type()))throw new GovernanceService.Forbidden("HUMAN_IDENTITY_REQUIRED");return actor;}
  private static String correlation(HttpHeaders h){return Optional.ofNullable(h.getFirst("X-Correlation-Id")).filter(x->!x.isBlank()).orElseGet(()->UUID.randomUUID().toString());}
}

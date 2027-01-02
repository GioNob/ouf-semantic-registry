package it.comune.trieste.ouf.semantic.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import it.comune.trieste.ouf.authorization.OwnerAuthorization;
import it.comune.trieste.ouf.authorization.ServletAuthorization;
import it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden;
import it.comune.trieste.ouf.semantic.application.ProposalCommandService;
import it.comune.trieste.ouf.semantic.application.ProposalObservation;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.*;

@RestController @RequestMapping("/api/semantic/v1/proposal-commands")
public class ProposalCommandApi {
  private final ProposalCommandService service;
  private final TrustedActorResolver actors;
  private final ProposalObservation observations;
  private final it.comune.trieste.ouf.semantic.application.ReviewBatchObservation batches;
  public ProposalCommandApi(ProposalCommandService service,TrustedActorResolver actors,ProposalObservation observations,
      it.comune.trieste.ouf.semantic.application.ReviewBatchObservation batches){
    this.batches=batches;
    this.service=service;this.actors=actors;this.observations=observations;
  }
  public record Create(@NotBlank String semanticId,
      @NotNull @Pattern(regexp="CLASS|PROPERTY|RELATIONSHIP|VOCABULARY|CONCEPT|ONTOLOGY|DATATYPE|VALUE_MAP") String artifactType,
      @NotBlank String namespace,@NotBlank String localName,@NotBlank String ownerRef,
      @NotBlank String authorityRef,@NotBlank String semanticVersion,Map<String,Object> labels,
      Object definition,@Size(max=49152) String rdfTurtle,String mediaType,JsonNode rationale) {
    @SuppressWarnings("unchecked")
    public ArtifactApi.CreateArtifact artifact(){
      if ("VALUE_MAP".equals(artifactType)) {
        if (!(definition instanceof Map<?,?>) || rdfTurtle!=null || mediaType!=null)
          throw new IllegalArgumentException("SEMANTIC_VALUE_MAP_INVALID");
      } else if (definition!=null && !(definition instanceof Map<?,?>)) {
        throw new IllegalArgumentException("SEM_REQUEST_INVALID");
      }
      return new ArtifactApi.CreateArtifact(semanticId,artifactType,namespace,localName,ownerRef,authorityRef,
          semanticVersion,labels,(Map<String,Object>)definition);
    }
    SourceColumn sourceColumn(){
      if(rationale==null) return null;
      if(!"VALUE_MAP".equals(artifactType)) throw new IllegalArgumentException("SEM_REQUEST_INVALID");
      if(!rationale.isObject()) throw invalidValueMap();
      if(rationale.isEmpty()) return null;
      JsonNode column=rationale.get("sourceColumn");
      if(rationale.size()!=1 || column==null || !column.isObject()) throw invalidValueMap();
      String fieldName=column.path("fieldName").textValue();
      JsonNode source=column.get("sourceId");
      if(!validText(fieldName) || fieldName.isEmpty() || fieldName.codePointCount(0,fieldName.length())>256
          || column.size()!=(source==null?1:2) || (source!=null && !validText(source.textValue())))
        throw invalidValueMap();
      return new SourceColumn(fieldName,source==null?null:source.textValue());
    }
    private static boolean validText(String value){
      return value!=null && value.indexOf(0)<0 && StandardCharsets.UTF_8.newEncoder().canEncode(value);
    }
    private static IllegalArgumentException invalidValueMap(){
      return new IllegalArgumentException("SEMANTIC_VALUE_MAP_INVALID");
    }
  }
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record SourceColumn(String fieldName,String sourceId){}
  public record Adopt(UUID requestId,UUID candidateId,UUID assessRef,String analysisId){}
  @SemanticCapability("ouf.semantic.discovery.adopt") @PostMapping("/adopt")
  public Map<String,Object> adopt(@Valid @RequestBody Adopt body,
      @RequestHeader("Idempotency-Key") String key,HttpServletRequest request){
    if(!(request.getAttribute(SemanticProposalReceiptFilter.VERIFIED) instanceof SemanticProposalReceiptVerifier.Verified verified))
      throw new it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden("SEM_PROPOSAL_RECEIPT_INVALID");
    var owner=ServletAuthorization.resolve(request);
    var principal=owner.principal();
    if(!principal.equals(verified.principal().context()))
      throw new Forbidden("SEM_PROPOSAL_RECEIPT_INVALID");
    requireAdoption(request,owner,verified.analysisId());
    if(body.assessRef()!=null) {
      return service.adoptAssessed(principal,key,body.analysisId(),body.assessRef(),verified.tableContext(),
          TableDiscoveryDelegation.pinned(request),()->TableDiscoveryDelegation.active(request));
    }
    return service.adopt(principal,key,body.requestId(),body.candidateId());
  }
  private static void requireAdoption(HttpServletRequest request,ServletAuthorization.Context owner,String analysisId) {
    try {
      TableDiscoveryDelegation.requireAnalysisAdoption(request,owner,analysisId);
    } catch(SecurityException denied) {
      throw new Forbidden("SEM_CAPABILITY_REQUIRED:ouf.semantic.discovery.adopt");
    }
  }
  public record Validate(@NotNull UUID revisionId,@NotNull @Min(0) Long expectedRowVersion){}
  @com.fasterxml.jackson.annotation.JsonTypeInfo(use=com.fasterxml.jackson.annotation.JsonTypeInfo.Id.NAME,
      include=com.fasterxml.jackson.annotation.JsonTypeInfo.As.EXISTING_PROPERTY,property="batchAction",visible=true,
      defaultImpl=SingleReview.class)
  @com.fasterxml.jackson.annotation.JsonSubTypes({
      @com.fasterxml.jackson.annotation.JsonSubTypes.Type(value=Review.class,names={"ADD","REMOVE","SUBMIT","RESUBMIT"})
  })
  public sealed interface ReviewBody permits Review,SingleReview {}
  public record SingleReview(@NotNull UUID revisionId,@NotNull @Min(0) Long expectedRowVersion,
      @NotNull UUID validationRunId) implements ReviewBody {
    @com.fasterxml.jackson.annotation.JsonAnySetter
    public void unknown(String field,Object value) {
      if(Set.of("batchAction","reviewContextRef","reviewBatchId","item","itemsOffset",
          "requireComplete","expectedItemCount","expectedBatchVersion","expectedItems").contains(field))
        throw new IllegalArgumentException("SEM_REQUEST_INVALID");
    }
  }
  public static final class BatchRowVersion extends com.fasterxml.jackson.databind.JsonDeserializer<Long> {
    @Override public Long deserialize(com.fasterxml.jackson.core.JsonParser parser,com.fasterxml.jackson.databind.DeserializationContext context)
        throws java.io.IOException {
      if(!parser.hasToken(com.fasterxml.jackson.core.JsonToken.VALUE_NUMBER_INT))
        return context.reportInputMismatch(Long.class,"Expected an integer row version.");
      return parser.getLongValue();
    }
  }
  public record Item(@NotNull UUID revisionId,@Min(0)
      @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=BatchRowVersion.class) Long expectedRowVersion,UUID validationRunId) {
    @com.fasterxml.jackson.annotation.JsonAnySetter
    public void unknown(String field,Object value){throw new IllegalArgumentException("SEM_REQUEST_INVALID");}
  }
  // Jackson invokes the null provider for missing record components as well.
  // Only an absent manifest may select the legacy, splittable path.
  public static final class ExpectedItems extends com.fasterxml.jackson.databind.JsonDeserializer<List<Item>> {
    @Override public List<Item> getAbsentValue(com.fasterxml.jackson.databind.DeserializationContext context) { return null; }
    @Override public List<Item> getNullValue(com.fasterxml.jackson.databind.DeserializationContext context) {
      return List.of();
    }
    @Override public List<Item> deserialize(com.fasterxml.jackson.core.JsonParser parser,
        com.fasterxml.jackson.databind.DeserializationContext context) throws java.io.IOException {
      if(!parser.isExpectedStartArrayToken()) return context.reportInputMismatch(List.class,"Expected an array of members.");
      var items=new ArrayList<Item>();
      while(parser.nextToken()!=com.fasterxml.jackson.core.JsonToken.END_ARRAY) {
        if(items.size()>=4096 || !parser.isExpectedStartObjectToken())
          return context.reportInputMismatch(List.class,"Invalid review batch members.");
        items.add(context.readValue(parser,Item.class));
      }
      return List.copyOf(items);
    }
  }
  public record Review(UUID revisionId,@Min(0) Long expectedRowVersion,UUID validationRunId,String batchAction,
      @Pattern(regexp="[a-f0-9]{64}") String reviewContextRef,UUID reviewBatchId,@Valid Item item,
      @com.fasterxml.jackson.annotation.JsonProperty(access=com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY) String commandKey,
      // Absent extensions must not change the stored request hash of a legacy command.
      @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode requireComplete,
      @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode expectedItemCount,
      @JsonInclude(JsonInclude.Include.NON_NULL) JsonNode expectedBatchVersion,
      @JsonInclude(JsonInclude.Include.NON_NULL) @Valid
      @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using=ExpectedItems.class)
      List<Item> expectedItems) implements ReviewBody {
    public Review(UUID revisionId,Long expectedRowVersion,UUID validationRunId,String batchAction,String reviewContextRef,UUID reviewBatchId,Item item) {
      this(revisionId,expectedRowVersion,validationRunId,batchAction,reviewContextRef,reviewBatchId,item,null,null,null,null,null);
    }
    @com.fasterxml.jackson.annotation.JsonAnySetter
    public void unknown(String field,Object value) {
      if(batchAction!=null && !"analysisId".equals(field)) throw new IllegalArgumentException("SEM_REQUEST_INVALID");
    }
    public void validateShape() {
      boolean valid;
      if(batchAction==null) valid=revisionId!=null && expectedRowVersion!=null && validationRunId!=null &&
          reviewContextRef==null && reviewBatchId==null && item==null;
      else valid=revisionId==null && expectedRowVersion==null && validationRunId==null && reviewContextRef!=null && reviewContextRef.matches("[a-f0-9]{64}")
          && switch(batchAction) {
            case "ADD" -> reviewBatchId==null && item!=null && item.revisionId()!=null &&
                item.expectedRowVersion()!=null && item.expectedRowVersion()>=0 && item.validationRunId()!=null;
            case "REMOVE" -> reviewBatchId==null && item!=null && item.revisionId()!=null &&
                item.expectedRowVersion()==null && item.validationRunId()==null;
            case "SUBMIT","RESUBMIT" -> reviewBatchId!=null && item==null;
            default -> false;
          };
      if(!valid || !validManifest()) throw new IllegalArgumentException("SEM_REQUEST_INVALID");
    }
    private boolean validManifest() {
      if(expectedItems==null && requireComplete==null && expectedItemCount==null && expectedBatchVersion==null) return true;
      if(!"SUBMIT".equals(batchAction) && !"RESUBMIT".equals(batchAction) || expectedItems==null
          || expectedItems.isEmpty() || expectedItems.size()>4096
          || requireComplete!=null && (!requireComplete.isBoolean() || !requireComplete.booleanValue())
          || expectedItemCount!=null && (!expectedItemCount.isIntegralNumber() || !expectedItemCount.canConvertToInt()
              || expectedItemCount.intValue()!=expectedItems.size())
          || expectedBatchVersion!=null && (!expectedBatchVersion.isTextual() ||
              !expectedBatchVersion.textValue().matches("[a-f0-9]{64}"))) return false;
      var ids=new HashSet<UUID>();
      return expectedItems.stream().allMatch(i->i!=null && i.revisionId()!=null && ids.add(i.revisionId())
          && i.expectedRowVersion()!=null && i.expectedRowVersion()>=0 && i.validationRunId()!=null);
    }
  }
  public record Read(@Pattern(regexp="[A-Za-z0-9_:.-]{1,128}") String commandKey,
      @Pattern(regexp="[a-f0-9]{64}") String expectedVersion,Boolean includeState,
      @Pattern(regexp="[a-f0-9]{64}") String reviewContextRef,UUID reviewBatchId,JsonNode itemsOffset) {
    @com.fasterxml.jackson.annotation.JsonAnySetter
    public void unknown(String field,Object value) {
      if(commandKey==null && !"analysisId".equals(field)) throw new IllegalArgumentException("SEM_REQUEST_INVALID");
    }
    int offset() {
      if((commandKey==null?0:1)+(reviewContextRef==null?0:1)+(reviewBatchId==null?0:1)!=1
          || includeState!=null && commandKey==null || itemsOffset!=null &&
          (reviewBatchId==null || !itemsOffset.isIntegralNumber() || !itemsOffset.canConvertToInt() ||
             itemsOffset.intValue()<0 || itemsOffset.intValue()>4095)) throw new IllegalArgumentException("SEM_REQUEST_INVALID");
      return itemsOffset==null?0:itemsOffset.intValue();
    }
  }
  @SemanticCapability("ouf.semantic.propose") @PostMapping("/create")
  public Map<String,Object> create(@Valid @RequestBody Create body,
      @RequestHeader("Idempotency-Key") String key,HttpServletRequest request,@RequestHeader HttpHeaders headers){
    var actor=actors.actor(request);
    var artifact=body.artifact();
    var sourceColumn=body.sourceColumn();
    if(body.rdfTurtle()!=null||body.mediaType()!=null)
      return withObservation(service.createImported(tenant(request),actor.subject(),actor.type(),key,artifact,body.rdfTurtle(),body.mediaType(),correlation(headers)));
    return withObservation(service.create(tenant(request),actor.subject(),actor.type(),key,artifact,sourceColumn,correlation(headers)));
  }
  @SemanticCapability("ouf.semantic.review.prepare") @PostMapping("/validate")
  public Map<String,Object> validate(@Valid @RequestBody Validate body,
      @RequestHeader("Idempotency-Key") String key,HttpServletRequest request){
    var actor=actors.actor(request);
    return withObservation(service.validate(tenant(request),actor.subject(),key,body.revisionId(),body.expectedRowVersion()));
  }
  @SemanticCapability("ouf.semantic.approval.request") @PostMapping("/review")
  public Map<String,Object> review(@Valid @RequestBody ReviewBody requestBody,
      @RequestHeader("Idempotency-Key") String key,HttpServletRequest request,@RequestHeader HttpHeaders headers){
    var actor=actors.actor(request);
    if(requestBody instanceof Review body) {
      body.validateShape();
      if(body.commandKey()!=null && !key.equals(body.commandKey())) throw new IllegalArgumentException("PROPOSAL_KEY_INVALID");
      var receipt=service.reviewBatch(tenant(request),actor.subject(),actor.type(),key,body,correlation(headers));
      return batches.read(tenant(request),actor.subject(),null,UUID.fromString(receipt.get("reviewBatchId").toString()),0,null);
    }
    actors.require(actor,"ouf.semantic.review.prepare");
    var body=(SingleReview)requestBody;
    var response=withObservation(service.review(tenant(request),actor.subject(),actor.type(),key,body.revisionId(),
        body.expectedRowVersion(),body.validationRunId(),correlation(headers)));
    response.put("expiresAt",response.get("expires_at"));
    return response;
  }
  @SemanticCapability("ouf.semantic.proposal.read") @PostMapping("/read")
  public Map<String,Object> read(@Valid @RequestBody Read body,HttpServletRequest request){
    var actor=actors.actor(request);
    if(!"HUMAN".equals(actor.type()))throw new it.comune.trieste.ouf.semantic.application.GovernanceService.Forbidden("SEM_HUMAN_REQUIRED");
    String tenant=tenant(request);
    int offset=body.offset();
    if(body.commandKey()==null) {
      actors.require(actor,"ouf.semantic.approval.request");
      return batches.read(tenant,actor.subject(),body.reviewContextRef(),body.reviewBatchId(),offset,body.expectedVersion());
    }
    var receipt=service.receiptIdentity(tenant,actor.subject(),body.commandKey());
    if("ADOPT".equals(receipt.operation()) || receipt.assessRef()!=null) {
      var owner=ServletAuthorization.resolve(request);
      String analysisId=receipt.assessRef()==null?null:service.receiptAnalysis(owner.principal(),receipt.assessRef());
      requireAdoption(request,owner,analysisId);
    } else {
      actors.require(actor,switch(receipt.operation()){case "VALIDATE"->"ouf.semantic.review.prepare";case "REVIEW"->"ouf.semantic.approval.request";default->"ouf.semantic.propose";});
    }
    if(receipt.reviewBatchId()!=null)
      return batches.read(tenant,actor.subject(),null,receipt.reviewBatchId(),0,body.expectedVersion());
    var current=observations.current(receipt.revisionId());
    if(current.get("version").equals(body.expectedVersion())) {
      var unchanged=new LinkedHashMap<String,Object>();
      for(String field:List.of("version","state","allowedActions","pollAfterSeconds"))
        if(current.containsKey(field))unchanged.put(field,current.get(field));
      unchanged.put("changed",false);
      return unchanged;
    }
    var result=new LinkedHashMap<>(service.receipt(tenant,actor.subject(),body.commandKey()));
    result.putAll(current);
    result.put("changed",true);
    return result;
  }
  private Map<String,Object> withObservation(Map<String,Object> receipt) {
    var revision=ProposalCommandService.receiptRevision(receipt.getOrDefault("revisionId",receipt.get("revision_id")));
    var result=new LinkedHashMap<>(receipt);
    result.putAll(observations.current(revision));
    return result;
  }
  private static String tenant(HttpServletRequest request){return OwnerAuthorization.bind(request).principal().tenantId();}
  private static String correlation(HttpHeaders h){return Optional.ofNullable(h.getFirst("X-Correlation-ID")).filter(x->!x.isBlank()).orElseGet(()->UUID.randomUUID().toString());}
}

package it.comune.trieste.ouf.semantic.api;

import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.authorization.*;
import it.comune.trieste.ouf.semantic.application.DiscoveryJobService;
import it.comune.trieste.ouf.semantic.application.DiscoveryService.CandidatePosition;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Delegated discovery jobs only. Adoption uses the proposal command channel. */
@RestController
@RequestMapping("/api/internal/v1/semantic/discovery")
public class SemanticDiscoveryMcpApi {
  private static final int CANDIDATE_PAGE_BYTES=4096;
  private static final int SINGLE_CANDIDATE_PAGE_BYTES=16384;
  private static final String CURSOR_SPACE="A".repeat(DiscoveryCandidateCursor.ENCODED_SIZE);
  private static final int DEFAULT_PAGE_LIMIT=16;
  private static final int MAX_PAGE_LIMIT=64;
  private static final String CANDIDATES="ouf.semantic.discovery.candidates";
  private final SemanticDiscoveryDelegation receipts;
  private final DiscoveryJobService jobs;
  private final ObjectMapper json;
  private final DiscoveryCandidateCursor cursors;
  public SemanticDiscoveryMcpApi(SemanticDiscoveryDelegation receipts,DiscoveryJobService jobs,ObjectMapper json) {
    this.receipts=receipts;this.jobs=jobs;
    this.json=json.copy().enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    this.cursors=new DiscoveryCandidateCursor(receipts);
  }
  private record Input(JsonNode arguments,String actor,PrincipalContext principal,boolean verifiedTerms,
      it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.MeaningOrigin origin) {}
  private Input input(byte[] raw,HttpServletRequest request,String capability,String operation,Set<String> keys) {
    var receipt=receipts.verified(request.getHeader("X-OUF-Semantic-Discovery-Receipt"),request.getRequestURI(),capability,raw);
    var principal=receipt.principal();
    request.setAttribute(ServletAuthorization.TRUSTED_PRINCIPAL,new TrustedPrincipal(principal));
    if(!CANDIDATES.equals(capability))authorize(request,capability,principal,null);
    try {
      var e=json.readTree(raw);var a=e.required("Arguments");
      if(!capability.equals(e.required("CapabilityID").asText())||!("capability://"+capability).equals(e.required("GatewayBindingRef").asText())
          ||!"semantic".equals(e.required("Owner").asText())||!operation.equals(e.required("OperationClass").asText())||!a.isObject())throw new IllegalArgumentException();
      for(var fields=a.fieldNames();fields.hasNext();)if(!keys.contains(fields.next()))throw new IllegalArgumentException();
      // Namespace delegated jobs by trusted issuer, tenant and subject, never caller-supplied identity.
      // Native subject-only job history is preserved and cannot alias this bridge's namespace.
      return new Input(a,SemanticDiscoveryDelegation.jobSubject(principal,json),principal,receipt.verifiedTerms(),receipt.origin());
    }catch(Exception e){
      if(CANDIDATES.equals(capability))authorize(request,capability,principal,null);
      throw invalid();
    }
  }
  @PostMapping("/request") public Object create(@RequestBody byte[] raw,HttpServletRequest request) {
    var in=input(raw,request,"ouf.semantic.discovery","COMMAND",Set.of("requestedArtifactType","intent","preferredLanguages",
        "idempotencyKey","rowClass","sampleValues","description","meaningTerms","classTerms"));
    var a=in.arguments();var langs=a.required("preferredLanguages");
    if(!langs.isArray()||langs.size()>5)throw invalid();
    var languages=new ArrayList<String>();
    for(var language:langs){if(!language.isTextual())throw invalid();languages.add(language.textValue());}
    String type=text(a,"requestedArtifactType"),intent=text(a,"intent"),key=text(a,"idempotencyKey");
    if(in.origin()!=null){
      if(!"PROPERTY".equals(type) || !key.matches("batch:[0-9a-f]{64}") || !a.has("meaningTerms")
          || a.has("rowClass") || a.has("description") || a.has("sampleValues"))throw invalid();
      var words=terms(a,"meaningTerms");
      var classes=terms(a,"classTerms");
      if(words.isEmpty() || java.util.stream.Stream.concat(words.stream(),classes.stream())
          .anyMatch(w->!java.text.Normalizer.isNormalized(w,java.text.Normalizer.Form.NFC)))throw invalid();
      var context=new Context(null,List.of(),null,words,classes,true,in.origin());
      if(!String.join(" ",context.meaningTerms()).equals(a.get("intent").textValue())
          || !it.comune.trieste.ouf.semantic.adapters.discovery.MeaningTerms.eligible(context,3))throw invalid();
      return jobs.request(type,intent,languages,in.actor(),key,context);
    }
    if(!a.has("meaningTerms") && !a.has("classTerms") && !a.has("rowClass") && !a.has("sampleValues") && !a.has("description"))
      return jobs.request(type,intent,languages,in.actor(),key);
    String rowClass=a.has("rowClass")?text(a,"rowClass"):null;
    String description=a.has("description")?text(a,"description"):null;
    var values=new ArrayList<String>();
    if(a.has("sampleValues")){
      var samples=a.get("sampleValues");
      if(!samples.isArray() || samples.size()>8)throw invalid();
      for(var value:samples){if(!value.isTextual())throw invalid();values.add(value.textValue());}
    }
    return jobs.request(type,intent,languages,in.actor(),key,new Context(rowClass,values,description,
        terms(a,"meaningTerms"),terms(a,"classTerms"),in.verifiedTerms()));
  }
  private static List<String> terms(JsonNode args,String key){
    if(!args.has(key))return List.of();
    var items=args.get(key);
    if(!items.isArray() || items.size()>3)throw invalid();
    var terms=new ArrayList<String>();
    for(var item:items){if(!item.isTextual())throw invalid();terms.add(item.textValue());}
    return terms;
  }
  @PostMapping("/status") public Object status(@RequestBody byte[] raw,HttpServletRequest request) {
    var in=input(raw,request,"ouf.semantic.discovery.status","READ",Set.of("requestId"));
    return jobs.status(id(in.arguments()),in.actor());
  }
  @PostMapping("/candidates") public Object candidates(@RequestBody byte[] raw,HttpServletRequest request) {
    var in=input(raw,request,CANDIDATES,"READ",Set.of("requestId","includeState","projection","limit","cursor"));
    var a=in.arguments();
    var includeState=a.get("includeState");
    boolean paged=a.has("limit") || a.has("cursor") || a.has("projection");
    if(!paged)authorize(request,CANDIDATES,in.principal(),null);
    if(includeState!=null && !includeState.isBoolean())throw invalid();
    var id=id(a);
    if(paged)return candidatePage(in,id,request,includeState);
    return includeState!=null && includeState.booleanValue()
        ?jobs.candidatesWithState(id,in.actor()):jobs.candidates(id,in.actor());
  }

  private static AuthorizationPolicy.AuthorizationDecision authorize(HttpServletRequest request,String capability,
      PrincipalContext principal,UUID id) {
    return TrustedActorResolver.requireOn(request,OwnerAuthorization.bind(request),capability,
        new ResourceContext("semantic.DiscoveryApi",id==null?null:id.toString(),principal.tenantId(),null,Map.of("module","SEMANTIC")));
  }

  private Object candidatePage(Input in,UUID id,HttpServletRequest request,JsonNode includeState) {
    var a=in.arguments();
    var principal=in.principal();
    var decision=authorize(request,CANDIDATES,principal,id);
    byte[] binding=serialized(List.of(id,in.actor(),principal.actorType(),principal.servicePrincipalId(),
        principal.audience(),principal.authenticationContextRef(),new TreeSet<>(principal.scopes()),
        new TreeSet<>(principal.claims().externalRoleRefs()),decision.decisionRef(),decision.permittedDetailLevel(),
        new TreeMap<>(decision.resourceScope())));
    var limitNode=a.get("limit");
    if(limitNode!=null && (!limitNode.isIntegralNumber() || !limitNode.canConvertToInt()
        || limitNode.intValue()<1 || limitNode.intValue()>MAX_PAGE_LIMIT))throw invalid();
    int limit=limitNode==null?DEFAULT_PAGE_LIMIT:limitNode.intValue();
    var projection=a.get("projection");
    if(projection!=null && (!projection.isTextual() || !"COMPACT".equals(projection.textValue())))throw invalid();
    Instant now=Instant.now();
    var continuation=a.has("cursor")?cursors.decode(text(a,"cursor"),binding,now):null;
    var options=continuation==null?new DiscoveryCandidateCursor.Options(projection!=null,includeState!=null && includeState.booleanValue())
        :continuation.options();
    if((projection!=null && !options.compact()) ||
        (includeState!=null && includeState.booleanValue()!=options.includeState()))
      throw new IllegalArgumentException("SEM_DISCOVERY_CURSOR_INVALID");
    var page=jobs.candidatePage(id,in.actor(),limit,options.compact(),continuation==null?null:continuation.position());
    var response=new LinkedHashMap<String,Object>();
    var items=new ArrayList<Map<String,Object>>();
    var adoptable=new ArrayList<UUID>();
    response.put("requestId",id);
    response.put("state",page.state());
    response.put("candidateCount",page.candidateCount());
    if(page.continuationRequestId()!=null)response.put("continuationRequestId",page.continuationRequestId());
    if(!page.missingProviderIds().isEmpty())response.put("missingProviderIds",page.missingProviderIds());
    if(page.reasonCode()!=null)response.put("reasonCode",page.reasonCode());
    if(!page.sourceProviderIds().isEmpty())response.put("sourceProviderIds",page.sourceProviderIds());
    response.put("candidates",items);
    if(options.includeState()) {
      response.put("recoveryState",page.recoveryState());
      response.put("adoptableCandidateIds",adoptable);
      boolean poll=switch(page.state()){
        case PENDING,RUNNING -> switch(page.recoveryState()){
          case ACTIVE,RETRY_WAIT -> true;
          default -> false;
        };
        default -> false;
      };
      response.put("allowedActions",List.of(poll?"POLL_DISCOVERY":"NONE"));
      if(poll)response.put("pollAfterSeconds",page.pollAfterSeconds());
    }
    UUID last=null;
    boolean more=false;
    var rows=page.candidates();
    for(int i=0;i<Math.min(limit,rows.size());i++) {
      var item=new LinkedHashMap<>(rows.get(i));
      var candidate=(UUID)item.get(options.compact()?"candidateId":"candidate_id");
      boolean available=options.compact()?"AVAILABLE".equals(item.get("state")):item.remove("adopted_artifact_id")==null;
      items.add(item);
      if(page.state()!=DiscoveryJobService.State.SUCCEEDED){
        available=false;
        if(options.compact())item.put("state","PENDING");
      }
      if(options.includeState() && available)adoptable.add(candidate);
      more=i+1<rows.size();
      completePage(response,options,adoptable,more?CURSOR_SPACE:null);
      int bytes=serialized(response).length;
      if(options.compact() && items.size()==1 && bytes>SINGLE_CANDIDATE_PAGE_BYTES)
        throw new IllegalStateException("SEM_DISCOVERY_PAGE_TOO_LARGE");
      boolean oversized=bytes>CANDIDATE_PAGE_BYTES;
      if(oversized && items.size()>1) {
        items.removeLast();
        if(options.includeState() && available)adoptable.removeLast();
        more=true;
        break;
      }
      last=candidate;
      if(oversized)break;
    }
    if(more) {
      Instant deadline=continuation==null?DiscoveryCandidateCursor.deadline(now,page.evidenceExpiresAt()):continuation.position().expiresAt();
      String next=cursors.encode(new DiscoveryCandidateCursor.Continuation(
          new CandidatePosition(page.evidenceVersion(),last,deadline),options),binding);
      completePage(response,options,adoptable,next);
    }
    return response;
  }

  private static void completePage(Map<String,Object> response,DiscoveryCandidateCursor.Options options,
      List<UUID> adoptable,String cursor) {
    if(cursor==null)response.remove("nextCursor");
    else response.put("nextCursor",cursor);
    if(options.includeState() && response.get("state")==DiscoveryJobService.State.SUCCEEDED)response.put("allowedActions",List.of(adoptable.isEmpty()?"NONE":"ADOPT_CANDIDATE"));
  }

  private byte[] serialized(Object value) {
    try {return json.writeValueAsBytes(value);}
    catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new IllegalStateException("SEM_DISCOVERY_PAGE_SERIALIZATION_FAILED",e);}
  }
  private static UUID id(JsonNode a){String value=text(a,"requestId");if(!value.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))throw invalid();return UUID.fromString(value);}
  private static String text(JsonNode a,String key){if(!a.hasNonNull(key)||!a.get(key).isTextual())throw invalid();return a.get(key).textValue();}
  private static IllegalArgumentException invalid(){return new IllegalArgumentException("SEM_DISCOVERY_ARGUMENTS_INVALID");}
  @ExceptionHandler(SecurityException.class) ResponseEntity<?> denied(){return ResponseEntity.status(403).body(Map.of("code","SEM_DISCOVERY_RECEIPT_OR_POLICY_DENIED"));}
}

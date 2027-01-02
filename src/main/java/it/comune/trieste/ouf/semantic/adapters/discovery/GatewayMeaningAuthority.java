package it.comune.trieste.ouf.semantic.adapters.discovery;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.MeaningAuthority;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.MeaningOrigin;
import java.io.IOException;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="ouf.semantic.csv-external-discovery-v2-enabled",havingValue="true")
final class GatewayMeaningAuthority implements MeaningAuthority {
  private static final String CONTRACT="MeaningAuthorityV1";
  private static final ObjectMapper JSON=new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  private final Optional<RowModelGatewayClient> gateway;

  GatewayMeaningAuthority(Optional<RowModelGatewayClient> gateway){this.gateway=gateway;}

  @Override public java.util.List<String> configurationIdentity(){
    return gateway.map(RowModelGatewayClient::meaningIdentity).orElseGet(java.util.List::of);
  }

  @Override public State current(String scope,Context context){
    var origin=context.origin();
    if(origin==null)throw new SecurityException();
    if(gateway.isEmpty())return State.WAIT;
    var request=JSON.createObjectNode().put("contract",CONTRACT).put("tenantId",origin.tenantId())
        .put("operationId",origin.operationId().toString()).put("classificationGeneration",origin.classificationGeneration())
        .put("evidenceHash",origin.evidenceHash());
    try {
      var response=gateway.get().meaningAuthority(origin.tenantId(),JSON.writeValueAsBytes(request));
      var headers=response.headers();
      var decision=ProviderFailurePolicy.verification(response.statusCode(),headers);
      if(decision.kind()==ProviderFailurePolicy.Kind.TRANSIENT)return waiting(decision.retryAfter());
      var types=headers.allValues("Content-Type");
      if(response.statusCode()!=200 || types.size()!=1 || headers.firstValue("Content-Encoding").isPresent()
          || !"application/json".equalsIgnoreCase(types.getFirst().split(";",2)[0].strip()))throw new SecurityException();
      return accept(response.body(),origin);
    }catch(Temporary wait){
      throw wait;
    }catch(RowModelGateway.Unavailable wait){
      return waiting(wait.retryAfter);
    }catch(InterruptedException stopped){
      Thread.currentThread().interrupt();
      return State.WAIT;
    }catch(Exception failure){
      var decision=ProviderFailurePolicy.exception(failure);
      if(decision.kind()==ProviderFailurePolicy.Kind.TRANSIENT)return waiting(decision.retryAfter());
      if(decision.kind()==ProviderFailurePolicy.Kind.INTERRUPTED)return State.WAIT;
      throw new SecurityException();
    }
  }

  private static State waiting(java.time.Duration delay){
    if(delay.isZero())return State.WAIT;
    throw new Temporary(delay);
  }

  private static State accept(byte[] bytes,MeaningOrigin origin) throws IOException {
    var doc=JSON.readTree(bytes);
    var generation=doc.path("classificationGeneration");
    if(!doc.isObject() || doc.size()!=5 || !CONTRACT.equals(doc.path("contract").textValue())
        || !origin.operationId().toString().equals(doc.path("operationId").textValue())
        || !generation.isIntegralNumber() || !generation.canConvertToLong()
        || generation.longValue()!=origin.classificationGeneration()
        || !origin.evidenceHash().equals(doc.path("evidenceHash").textValue()))throw new SecurityException();
    return switch(doc.path("state").asText()){
      case "CURRENT" -> State.CURRENT;
      case "STALE" -> State.STALE;
      case "REVOKED" -> State.REVOKED;
      default -> throw new SecurityException();
    };
  }
}

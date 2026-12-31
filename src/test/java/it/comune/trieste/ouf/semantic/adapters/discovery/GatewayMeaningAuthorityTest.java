package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import it.comune.trieste.ouf.semantic.application.MeaningAuthority;
import it.comune.trieste.ouf.semantic.application.RowModelRemoteProperties;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.*;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class GatewayMeaningAuthorityTest {
  private final ObjectMapper json=new ObjectMapper();
  private final URI base=URI.create("https://gateway.invalid/api/internal/v2/onboarding/row-model/");
  private final MeaningOrigin origin=new MeaningOrigin("MCP_ONBOARDING_METADATA_V2",UUID.randomUUID(),3,
      "CSV_D235_RESIDUAL_V1","sha256:"+"a".repeat(64),"tenant-a");
  private final Context context=new Context(null,List.of(),null,List.of("test"),List.of(),true,origin);
  private final HttpClient iam=mock(HttpClient.class),http=mock(HttpClient.class);
  private final Clock clock=mock(Clock.class);
  private final Instant start=Instant.now();
  private final List<HttpRequest> calls=new ArrayList<>();
  private final String current="""
      {"contract":"MeaningAuthorityV1","operationId":"%s","classificationGeneration":3,"evidenceHash":"%s","state":"CURRENT"}
      """.formatted(origin.operationId(),origin.evidenceHash());
  private MeaningAuthority authority;
  private int issued;
  private int status=200;
  private String body=current,hint;
  private boolean expires;

  @BeforeEach void setup(@TempDir Path temp) throws Exception {
    var secret=Files.writeString(temp.resolve("key"),"fixture");
    if(Files.getFileStore(secret).supportsFileAttributeView("posix"))
      Files.setPosixFilePermissions(secret,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    var settings=new RowModelRemoteProperties("tenant-a","owner",temp,temp,base.resolve("attest"),
        base.resolve("catalog-changed"),URI.create("https://iam.invalid/token"),"service",secret);
    var gateway=new RowModelGatewayClient(settings,json,true);
    var tokens=getField(gateway,"evidence");
    setField(tokens,"http",iam);
    setField(tokens,"clock",clock);
    when(clock.instant()).thenReturn(start);
    setField(gateway,"http",http);
    when(iam.sendAsync(any(),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any())).thenAnswer(call->
        CompletableFuture.completedFuture(response(200,("""
            {"access_token":"token-%d","token_type":"Bearer","expires_in":60,"scope":"ouf.onboarding.row-model.evidence.read"}
            """).formatted(++issued).getBytes(UTF_8))));
    when(http.sendAsync(any(),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any())).thenAnswer(call->{
      calls.add(call.getArgument(0));
      if(expires)when(clock.instant()).thenReturn(start.plusSeconds(61));
      var info=mock(HttpResponse.ResponseInfo.class);
      when(info.statusCode()).thenReturn(status);
      var sink=call.<HttpResponse.BodyHandler<byte[]>>getArgument(1).apply(info);
      sink.onSubscribe(mock(Flow.Subscription.class));
      sink.onNext(List.of(ByteBuffer.wrap(body.getBytes(UTF_8))));
      sink.onComplete();
      return sink.getBody().thenApply(bytes->response(status,bytes)).toCompletableFuture();
    });
    authority=new GatewayMeaningAuthority(Optional.of(gateway));
  }

  private HttpResponse<byte[]> response(int code,byte[] bytes){
    HttpResponse<byte[]> response=mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(code);
    when(response.body()).thenReturn(bytes);
    var headers=new HashMap<String,List<String>>();
    headers.put("Content-Type",List.of("application/json"));
    if(hint!=null)headers.put("Retry-After",List.of(hint));
    when(response.headers()).thenReturn(HttpHeaders.of(headers,(n,v)->true));
    var tls=mock(SSLSession.class);
    var cert=mock(java.security.cert.X509Certificate.class);
    when(tls.getLocalCertificates()).thenReturn(new java.security.cert.X509Certificate[]{cert});
    when(response.sslSession()).thenReturn(Optional.of(tls));
    return response;
  }

  private void check(){MeaningAuthority.require(authority,"opaque",context);}
  private void denied(){assertThatThrownBy(this::check).hasMessage("MEANING_ORIGIN_DENIED");}
  private void waiting(){assertThatThrownBy(this::check).hasMessage("MEANING_VERIFICATION_UNAVAILABLE");}

  @Test void onlyOneSwitchAndNoV1Traffic(){
    MeaningAuthority.require(authority,"opaque",Context.EMPTY);
    var runner=new ApplicationContextRunner().withUserConfiguration(GatewayMeaningAuthority.class);
    String flag="ouf.semantic.csv-external-discovery-v2-enabled=";
    runner.run(c->assertThat(c).doesNotHaveBean(MeaningAuthority.class));
    runner.withPropertyValues(flag+"false","ouf.semantic.row-model.v2-enabled=true")
        .run(c->assertThat(c).doesNotHaveBean(MeaningAuthority.class));
    runner.withPropertyValues(flag+"true").run(c->{
      assertThat(c).hasSingleBean(MeaningAuthority.class);
      authority=c.getBean(MeaningAuthority.class);
      waiting();
    });
    verifyNoInteractions(iam,http);
  }

  @Test void tenantMismatchCannotRequestCredentials(){
    var other=new MeaningOrigin(origin.termsOrigin(),origin.operationId(),3,origin.searchPolicy(),origin.evidenceHash(),"other");
    var request=new Context(null,List.of(),null,List.of("test"),List.of(),true,other);
    assertThatThrownBy(()->MeaningAuthority.require(authority,"opaque",request)).hasMessage("MEANING_ORIGIN_DENIED");
    verifyNoInteractions(iam,http);
  }

  @Test void issuerHintSurvivesWithoutGatewayCall(){
    hint="120";
    doReturn(CompletableFuture.completedFuture(response(503,new byte[0]))).when(iam).sendAsync(any(),any());
    assertThatThrownBy(this::check).hasMessage("MEANING_VERIFICATION_UNAVAILABLE")
        .hasFieldOrPropertyWithValue("retrySeconds",120L);
    verifyNoInteractions(http);
  }

  @Test void closedRequestAndNoCachedDecision() throws Exception {
    check();
    body=current.replace("CURRENT","REVOKED");
    denied();
    body=current.replace("CURRENT","STALE");
    assertThatThrownBy(this::check).hasMessage("MEANING_METADATA_STALE");
    assertThat(calls).hasSize(3);
    for(var request:calls){
      assertThat(request.uri()).isEqualTo(base.resolve("meaning-metadata/current"));
      assertThat(request.method()).isEqualTo("POST");
      assertThat(request.headers().allValues("Authorization")).containsExactly("Bearer token-1");
      assertThat(request.headers().allValues("Content-Type")).containsExactly("application/json");
      var copy=new java.io.ByteArrayOutputStream();
      request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>(){
        public void onSubscribe(Flow.Subscription s){s.request(Long.MAX_VALUE);}
        public void onNext(ByteBuffer b){while(b.hasRemaining())copy.write(b.get());}
        public void onComplete(){}
        public void onError(Throwable error){throw new AssertionError(error);}
      });
      assertThat(json.readTree(copy.toByteArray())).isEqualTo(
          json.readTree(current.replace("\"state\":\"CURRENT\"","\"tenantId\":\"tenant-a\"")));
    }
  }

  @Test void closedResponseAndByteBound(){
    body=current+" ".repeat(1024-current.getBytes(UTF_8).length);
    check();
    body+=" ";
    denied();
    for(var invalid:List.of(current.replace(origin.operationId().toString(),UUID.randomUUID().toString()),
        current.replace(":3,",":4,"),current.replace(":3,",":\"3\","),current.replace(":3,",":3.0,"),
        current.replace(origin.evidenceHash(),"sha256:"+"b".repeat(64)),current.replace("V1","V2"),
        current.replace("CURRENT","WAIT"),current.replace("{","{\"extra\":true,"),
        current.replace("{","{\"state\":\"CURRENT\","),current+"{}","{}")){
      body=invalid;
      denied();
    }
  }

  @ParameterizedTest @ValueSource(ints={408,425,429,500,503,599})
  void transientWithAndWithoutHint(int code){
    status=code;
    waiting();
    hint="invalid";
    waiting();
    hint="7200";
    assertThatThrownBy(this::check).hasMessage("MEANING_VERIFICATION_UNAVAILABLE")
        .hasFieldOrPropertyWithValue("retrySeconds",7200L);
    assertThat(calls).hasSize(3);
  }

  @ParameterizedTest @ValueSource(ints={400,401,403,404,409,302})
  void permanentEvenWithRetryAfter(int code){
    status=code;
    hint="60";
    denied();
    assertThat(calls).hasSize(1);
  }

  @ParameterizedTest @ValueSource(ints={401,403})
  void expiredInTransitRefreshesOnNextAttempt(int code){
    status=code;
    expires=true;
    waiting();
    assertThat(calls).hasSize(1);
    status=200;
    check();
    assertThat(calls.getLast().headers().allValues("Authorization")).containsExactly("Bearer token-2");
  }

  @Test void unavailableIssuerThenGatewayTimeout(){
    doReturn(CompletableFuture.failedFuture(new java.net.ConnectException())).when(iam).sendAsync(any(),any());
    waiting();
    assertThat(calls).isEmpty();
    doReturn(CompletableFuture.completedFuture(response(200,("""
        {"access_token":"new","token_type":"Bearer","expires_in":60,"scope":"ouf.onboarding.row-model.evidence.read"}
        """).getBytes(UTF_8)))).when(iam).sendAsync(any(),any());
    doReturn(CompletableFuture.failedFuture(new HttpTimeoutException("timeout"))).when(http).sendAsync(any(),any());
    waiting();
  }
}

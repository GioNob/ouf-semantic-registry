package it.comune.trieste.ouf.fixture;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;

class SchemaGovFixtureApiTest {
  @Test void catalogIdentityIsBoundToBothResponsesAndOnlyFetchAttestsSubjectScope(){
    for(boolean fetch:new boolean[]{false,true}){
      var body=new byte[]{1,2};
      var response=SchemaGovFixtureApi.response(
          new SchemaGovProxy.ProxyResponse(body,fetch?"text/turtle":"application/json"),fetch);
      assertThat(response.getBody()).isEqualTo(body);
      var headers=response.getHeaders();
      assertThat(headers.get("X-OUF-Catalog")).containsExactly("public");
      assertThat(headers.get("X-OUF-Authority")).containsExactly("HIGH");
      if(fetch)assertThat(headers.get("X-OUF-RDF-Scope")).containsExactly("OUTGOING_ASSERTED_SUBJECT_TRIPLES");
      else assertThat(headers.containsKey("X-OUF-RDF-Scope")).isFalse();
    }
  }
}

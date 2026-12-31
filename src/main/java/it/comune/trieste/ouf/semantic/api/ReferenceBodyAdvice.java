package it.comune.trieste.ouf.semantic.api;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import it.comune.trieste.ouf.semantic.application.ReferenceDefinitionV1;
import java.io.*;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.MethodParameter;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/** Detect duplicate names before MVC collapses definition into Map. */
@ControllerAdvice(assignableTypes={ArtifactApi.class,ProposalCommandApi.class})
@ConditionalOnProperty(name="ouf.semantic.reference-definitions.enabled",havingValue="true")
class ReferenceBodyAdvice extends RequestBodyAdviceAdapter {
  private static final ObjectReader STRICT=new ObjectMapper().reader()
      .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  @Override public boolean supports(MethodParameter parameter, Type target,
      Class<? extends HttpMessageConverter<?>> converter) {
    return target==ProposalCommandApi.Create.class || target==ArtifactApi.CreateArtifact.class || target==ArtifactApi.PatchRevision.class;
  }

  @Override public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter,
      Type target, Class<? extends HttpMessageConverter<?>> converter) throws IOException {
    byte[] body=input.getBody().readAllBytes();
    var type=input.getHeaders().getContentType();
    if (type==null || !MediaType.APPLICATION_JSON.includes(type)
        || type.getCharset()!=null && !StandardCharsets.UTF_8.equals(type.getCharset()))
      throw ReferenceDefinitionV1.arguments();
    try {
      var root=STRICT.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString());
      if (root==null || !root.isObject() || root.has("definition") && !root.get("definition").isObject())
        throw ReferenceDefinitionV1.arguments();
      if (target==ProposalCommandApi.Create.class &&
          "ReferenceDefinitionV1".equals(root.at("/definition/contract").textValue())) {
        var fields=java.util.List.of("semanticId","artifactType","namespace","localName","ownerRef",
            "authorityRef","semanticVersion");
        if (body.length>65536 || root.size()!=fields.size()+2 || !root.path("labels").isObject()
            || fields.stream().anyMatch(field->!root.path(field).isTextual())) throw ReferenceDefinitionV1.arguments();
      }
    } catch (IOException malformed) { throw ReferenceDefinitionV1.arguments(); }
    return new HttpInputMessage() {
      public HttpHeaders getHeaders() { return input.getHeaders(); }
      public InputStream getBody() { return new ByteArrayInputStream(body); }
    };
  }
}

@org.springframework.web.bind.annotation.RestControllerAdvice(assignableTypes={
    ArtifactApi.class,ProposalCommandApi.class,ValidationApi.class,GovernanceApi.class,ChangeGovernanceApi.class})
@ConditionalOnProperty(name="ouf.semantic.reference-definitions.enabled",havingValue="true")
@org.springframework.core.annotation.Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE)
class ReferenceDatabaseErrors implements RowModelDatabaseErrors {}

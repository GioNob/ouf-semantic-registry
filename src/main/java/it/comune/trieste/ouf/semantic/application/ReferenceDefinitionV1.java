package it.comune.trieste.ouf.semantic.application;

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

/** The published document and its hash. The approval hash covers the whole revision separately. */
public record ReferenceDefinitionV1(String definitionHash, JsonNode definition) {
  static final String CONTRACT = "ReferenceDefinitionV1";
  static final String INVALID = "REFERENCE_DEFINITION_INVALID";
  static final String PROFILE = "REFERENCE_PROFILE_INVALID";
  static final String CONFLICT = "REFERENCE_VERSION_CONFLICT";
  private static final Set<String> EDITABLE = Set.of("contract","origin","iri","inverseIri","domain","range",
      "maxOut","maxIn","profiles");

  public static final class Invalid extends RuntimeException {
    public final String reason;
    Invalid(String code, String reason) { super(code); this.reason = reason; }
    public int status() {
      return switch (getMessage()) {
        case "REFERENCE_ARGUMENTS" -> 400;
        case CONFLICT, "REFERENCE_CURSOR_STALE" -> 409;
        default -> 422;
      };
    }
  }

  public static Invalid arguments() {
    return new Invalid("REFERENCE_ARGUMENTS","Verifica campi, tipi e formato del documento JSON.");
  }

  static Invalid invalid(String reason) { return new Invalid(INVALID,reason); }

  public static ObjectNode read(byte[] bytes) {
    try { return RowModelJson.read(bytes); }
    catch (IllegalArgumentException bad) { throw arguments(); }
  }

  public record Selector(UUID definitionId, long version) {
    public static Selector parse(byte[] bytes) {
      try { return parse(new ByteArrayInputStream(bytes)); }
      catch (IOException invalid) { throw arguments(); }
    }

    public static Selector parse(InputStream input) throws IOException {
      // Stream the two fields without accepting duplicate names, a BOM or a second document.
      var node=RowModelJson.JSON.createObjectNode();
      try (var parser=RowModelJson.JSON.createParser(new InputStreamReader(input,StandardCharsets.UTF_8.newDecoder()))) {
        if (parser.nextToken()!=JsonToken.START_OBJECT)
          throw arguments();
        while (parser.nextToken()==JsonToken.FIELD_NAME) {
          String name=parser.currentName();
          var token=parser.nextToken();
          if ("definitionId".equals(name) && token==JsonToken.VALUE_STRING)
            node.put(name,parser.getText());
          else if ("version".equals(name) && token==JsonToken.VALUE_NUMBER_INT)
            node.put(name,parser.getLongValue());
          else throw arguments();
        }
        if (parser.currentToken()!=JsonToken.END_OBJECT || parser.nextToken()!=null) throw arguments();
      } catch (com.fasterxml.jackson.core.JsonProcessingException | java.nio.charset.CharacterCodingException bad) {
        throw arguments();
      }
      if (node.size()!=2 || !uuid(node.path("definitionId")) || !positive(node.path("version"))) throw arguments();
      return new Selector(UUID.fromString(node.get("definitionId").textValue()), node.get("version").longValue());
    }
  }

  private static boolean uuid(JsonNode node) {
    return node.isTextual() && node.textValue().matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        && !node.textValue().equals(new UUID(0,0).toString());
  }

  private static boolean positive(JsonNode node) {
    return node.isIntegralNumber() && node.canConvertToLong() && node.longValue()>0
        && node.longValue()<=9_007_199_254_740_991L;
  }

  static ReferenceDefinitionV1 materialize(Map<String,Object> editable, UUID id, int version, UUID revision) {
    if (editable==null || !EDITABLE.containsAll(editable.keySet())) throw arguments();
    ObjectNode node = RowModelJson.JSON.valueToTree(editable);
    return check(node.put("definitionId",id.toString()).put("version",version).put("revisionId",revision.toString()));
  }

  static boolean iri(String value) {
    return ColumnMeaning.iri(value) && value.codePointCount(0,value.length())<=256;
  }

  static ReferenceDefinitionV1 check(JsonNode node) {
    if (!CONTRACT.equals(node.path("contract").textValue()) || !uuid(node.path("definitionId"))
        || !uuid(node.path("revisionId")) || !positive(node.path("version")))
      throw invalid("Contratto, identità o versione della revisione non validi.");
    if (!Set.of("ouf","ontopia").contains(node.path("origin").asText("")))
      throw invalid("Indica la provenienza della relazione.");
    for (String field : List.of("iri","inverseIri","domain","range")) {
      String iri = node.path(field).textValue();
      if (!iri(iri))
        throw invalid("Serve un IRI assoluto di massimo 256 caratteri per " + field + ".");
    }
    for (String field : List.of("maxOut","maxIn")) {
      var n = node.path(field);
      if (!n.isNull() && !(n.isIntegralNumber() && n.canConvertToInt() && n.intValue()>=0))
        throw invalid("Per " + field + " indica null oppure un intero da 0 a 2147483647.");
    }
    var profiles = node.path("profiles");
    if (!profiles.isArray() || profiles.isEmpty() || profiles.size()>32)
      throw invalid("Indica da 1 a 32 profili di confronto.");
    if (node.size()!=EDITABLE.size()+3) throw arguments();
    var ids = new HashSet<String>();
    for (var profile : profiles) {
      if (!ids.add(ReferenceProfile.parse(profile).id()))
        throw new Invalid(PROFILE,"Gli identificativi dei profili devono essere distinti.");
    }
    return new ReferenceDefinitionV1(RowModelJson.hash(node),node);
  }

  // This is only the Semantic part of §4.9. O and U compare the selected profile
  // and the rest of the binding, and must also verify a governed succession.
  boolean compatible(ReferenceDefinitionV1 next, String id) {
    for (String field : List.of("definitionId","domain","range","maxOut","maxIn"))
      if (!definition.get(field).equals(next.definition.get(field))) return false;
    for (var p : definition.get("profiles"))
      if (id.equals(p.get("id").textValue()))
        for (var q : next.definition.get("profiles")) if (p.equals(q)) return true;
    return false;
  }
}

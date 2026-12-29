package it.comune.trieste.ouf.semantic.domain;

import com.fasterxml.jackson.databind.JsonNode;

/** PostgreSQL UTF-8 text and jsonb both require Unicode scalar values other than NUL. */
public final class DiscoveryText {
  private DiscoveryText() {}

  public static boolean valid(String text) {
    return text == null || text.codePoints().noneMatch(c -> c == 0 || c >= 0xd800 && c <= 0xdfff);
  }

  public static boolean valid(JsonNode node) {
    if (node.isTextual()) return valid(node.textValue());
    if (node.isObject()) {
      var names = node.fieldNames();
      while (names.hasNext()) if (!valid(names.next())) return false;
    }
    for (var child : node) if (!valid(child)) return false;
    return true;
  }


  // Adoption projects publisher, license, descriptions and asserted references
  // from these bytes later. Check decoded RDF values, including escaped NUL.
  public static void requireRepresentable(org.apache.jena.rdf.model.Model model) {
    var statements=model.listStatements();
    try {
      while(statements.hasNext()){
        var statement=statements.nextStatement();
        var object=statement.getObject();
        boolean ok=valid(statement.getSubject().getURI()) && valid(statement.getPredicate().getURI());
        if(object.isLiteral()){
          var literal=object.asLiteral();
          ok=ok && valid(literal.getLexicalForm()) && valid(literal.getLanguage()) && valid(literal.getDatatypeURI());
        }else if(object.isURIResource())ok=ok && valid(object.asResource().getURI());
        if(!ok)throw new SafeRdfParser.UnsafeRdf("RDF_TEXT_INVALID");
      }
    } finally {statements.close();}
  }
}

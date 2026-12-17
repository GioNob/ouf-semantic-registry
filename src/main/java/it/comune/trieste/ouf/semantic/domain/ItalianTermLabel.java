package it.comune.trieste.ouf.semantic.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Comparator;
import java.util.regex.Pattern;
import org.apache.jena.rdf.model.*;
import org.apache.jena.vocabulary.RDFS;
import org.apache.jena.vocabulary.SKOS;

/** Italian display label, read from the exact subject in an asserted RDF graph. */
public final class ItalianTermLabel {
  private static final Pattern EDGE_SPACE = Pattern.compile("^\\p{IsWhite_Space}+|\\p{IsWhite_Space}+$");

  private ItalianTermLabel() {}

  public static boolean present(JsonNode labels) {
    var italian = labels.path("it");
    return italian.isTextual() && !EDGE_SPACE.matcher(italian.textValue()).replaceAll("").isEmpty();
  }

  public static String select(Resource subject, String kind) {
    String label = select(subject, RDFS.label);
    if (label == null && ("CONCEPT".equals(kind) || "VOCABULARY".equals(kind))) {
      label = select(subject, SKOS.prefLabel);
    }
    return label;
  }

  public static String select(Resource subject, Property predicate) {
    var labels = subject.listProperties(predicate);
    try {
      return labels.toList().stream().map(Statement::getObject).filter(RDFNode::isLiteral)
          .map(RDFNode::asLiteral).filter(label -> "it".equalsIgnoreCase(label.getLanguage()))
          .map(Literal::getLexicalForm).map(value -> EDGE_SPACE.matcher(value).replaceAll(""))
          .filter(value -> !value.isEmpty() && value.indexOf('\0') < 0)
          .min(Comparator.comparingInt((String value) -> value.codePointCount(0, value.length()))
              .thenComparing(Comparator.naturalOrder())).orElse(null);
    } finally {
      labels.close();
    }
  }
}

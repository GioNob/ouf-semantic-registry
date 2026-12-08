
package it.comune.trieste.ouf.semantic.adapters.discovery;

import static it.comune.trieste.ouf.semantic.adapters.discovery.SchemaGovProvider.sparqlLiteral;
import static java.util.stream.Collectors.joining;

import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.riot.out.NodeFmtLib;

/** Named-graph variants of the four OntoPiA spike templates. */
final class SchemaGovSparql {
  static final String OWL="http://www.w3.org/2002/07/owl#";
  static final String RDFS="http://www.w3.org/2000/01/rdf-schema#";
  static final String SKOS="http://www.w3.org/2004/02/skos/core#";
  static final String PREFIXES="PREFIX rdfs: <"+RDFS+">\nPREFIX owl: <"+OWL+">\nPREFIX skos: <"+SKOS+">\n";
  private final SchemaGovProperties config;

  SchemaGovSparql(SchemaGovProperties config){this.config=config;}

  String text(List<ItalianDiscoveryText.Group> groups,String types,boolean dataColumn,boolean bif){
    return PREFIXES+"""
        SELECT ?resource ?t ?p ?label ?rng ?score WHERE {
          GRAPH %s {
            VALUES ?t { %s }
            ?resource a ?t ; ?p ?label .
            FILTER(isLiteral(?label))
            FILTER(?p IN (rdfs:label, rdfs:comment, skos:prefLabel, skos:definition))
            %s
            %s
            OPTIONAL { ?resource rdfs:range ?rng . FILTER(isIRI(?rng)) }
          }
        } ORDER BY DESC(?score) ?resource ?p ?label ?rng LIMIT 400
        """.formatted(graph(),types,scope("?resource",dataColumn),
          fullText("?label",ItalianDiscoveryText.searchAlternatives(groups),bif,"?score",true));
  }

  String properties(String rowClass,String namespace,boolean dataColumn){
    return PREFIXES+"""
        SELECT ?p ?t (MIN(?hop) AS ?h)
          (GROUP_CONCAT(DISTINCT STR(?l); separator=" || ") AS ?labels)
          (SAMPLE(?c) AS ?comment) (SAMPLE(?r) AS ?rng) WHERE {
          GRAPH %s {
            { %s rdfs:subClassOf* ?d . ?p rdfs:domain ?d . BIND(1 AS ?hop) }
            UNION { ?p rdfs:domain owl:Thing . BIND(3 AS ?hop) }
            UNION { ?p a ?t . %s BIND(1 AS ?hop) }
            UNION {
              { { %s rdfs:subClassOf* ?d0 . ?p0 rdfs:domain ?d0 }
                UNION { ?p0 rdfs:domain owl:Thing } }
              ?p0 rdfs:range ?d . FILTER(isIRI(?d) && ?d != owl:Thing)
              ?p rdfs:domain ?d . BIND(2 AS ?hop)
            }
            UNION {
              { { %s rdfs:subClassOf* ?d1 . ?q rdfs:domain ?d1 }
                UNION {
                  { { %s rdfs:subClassOf* ?d2 . ?q0 rdfs:domain ?d2 }
                    UNION { ?q0 rdfs:domain owl:Thing } }
                  ?q0 rdfs:range ?d3 . FILTER(isIRI(?d3) && ?d3 != owl:Thing)
                  ?q rdfs:domain ?d3
                } }
              ?p rdfs:subPropertyOf ?q . BIND(2 AS ?hop)
            }
            ?p a ?t . VALUES ?t { owl:ObjectProperty owl:DatatypeProperty }
            %s
            OPTIONAL { ?p rdfs:label ?l . FILTER(LANG(?l) IN ("it", "en", "")) }
            OPTIONAL { ?p rdfs:comment ?c . FILTER(LANG(?c) = "it") }
            OPTIONAL { ?p rdfs:range ?r . FILTER(isIRI(?r)) }
          }
        } GROUP BY ?p ?t ORDER BY ?p ?t LIMIT 2001
        """.formatted(graph(),iri(rowClass),prefix("?p",List.of(namespace),false),
          iri(rowClass),iri(rowClass),iri(rowClass),scope("?p",dataColumn));
  }

  String classes(String namespace,boolean dataColumn){
    return PREFIXES+"""
        SELECT ?k (GROUP_CONCAT(DISTINCT STR(?l); separator=" || ") AS ?labels)
          (SAMPLE(?c) AS ?comment) WHERE {
          GRAPH %s {
            ?k a owl:Class .
            %s
            %s
            OPTIONAL { ?k rdfs:label ?l . FILTER(LANG(?l) IN ("it", "en", "")) }
            OPTIONAL { ?k rdfs:comment ?c . FILTER(LANG(?c) = "it") }
          }
        } GROUP BY ?k ORDER BY ?k LIMIT 2001
        """.formatted(graph(),prefix("?k",List.of(namespace),false),scope("?k",dataColumn));
  }

  String values(List<String> values,boolean bif){
    // Numeric notation can match even when the sample has no full-text token.
    String text=fullText("?lab",ItalianDiscoveryText.sampleAlternatives(values),bif,"",false);
    String labels=Stream.concat(values.stream().map(v->ItalianDiscoveryText.stripAccents(v.toLowerCase(Locale.ROOT)
        .replace('_',' '))),values.stream().map(v->v.toLowerCase(Locale.ROOT)))
        .distinct().map(SchemaGovProvider::sparqlLiteral).collect(joining(", "));
    String raw=values.stream().map(SchemaGovProvider::sparqlLiteral).collect(joining(", "));
    return PREFIXES+"""
        SELECT ?x ?kind ?scheme ?lab ?ct WHERE {
          GRAPH %s {
            { ?x skos:prefLabel ?lab ; skos:inScheme ?scheme .
              %s
              FILTER(LCASE(STR(?lab)) IN (%s))
              BIND("concept" AS ?kind)
              ?x a ?ct . %s FILTER(?ct != skos:Concept)
            }
            UNION {
              ?x skos:notation ?lab ; skos:inScheme ?scheme .
              FILTER(STR(?lab) IN (%s))
              BIND("notation" AS ?kind)
              ?x a ?ct . %s FILTER(?ct != skos:Concept)
            }
            UNION {
              ?x a owl:Class ; rdfs:label ?lab .
              %s
              BIND("class" AS ?kind)
              %s
            }
          }
        } ORDER BY ?kind ?x ?lab LIMIT 200
        """.formatted(graph(),text,labels,scope("?ct",true),raw,scope("?ct",true),text,scope("?x",true));
  }

  String graph(){return iri(config.hLazy().graph().toString());}

  String scope(String variable,boolean dataColumn){
    String allow="FILTER(isIRI("+variable+")) "+prefix(variable,config.namespacePrefixes(),true);
    return dataColumn && !config.hLazy().metadataPrefixes().isEmpty()
        ?allow+" FILTER(!("+startsWith(variable,config.hLazy().metadataPrefixes(),false)+"))":allow;
  }

  private static String prefix(String variable,List<String> prefixes,boolean hasLocalPart){
    return "FILTER("+startsWith(variable,prefixes,hasLocalPart)+")";
  }

  private static String startsWith(String variable,List<String> prefixes,boolean hasLocalPart){
    String string="STR("+variable+")";
    return prefixes.stream().map(p->{
      String literal=sparqlLiteral(p);
      String starts="STRSTARTS("+string+", "+literal+")";
      return hasLocalPart?"("+starts+" && STRLEN("+string+") > STRLEN("+literal+"))":starts;
    }).collect(joining(" || "));
  }

  static String fullText(String literal,List<List<ItalianDiscoveryText.Word>> alternatives,
      boolean bif,String score,boolean weighted){
    if(alternatives.isEmpty())return "FILTER(false)";
    String labelWeight=weighted?" * IF(?p IN (rdfs:label, skos:prefLabel), 3, 1)":"";
    if(bif){
      String expression=alternatives.stream().map(alt->alt.size()==1?alt.getFirst().bif():
          "("+alt.stream().map(ItalianDiscoveryText.Word::bif).collect(joining(" AND "))+")").collect(joining(" OR "));
      return literal+" bif:contains "+sparqlLiteral(expression)+" OPTION (score ?textScore) ."
          +(score.isEmpty()?"":" BIND(?textScore"+labelWeight+" AS "+score+")");
    }
    String hits=alternatives.stream().map(alt->"IF("+tokenMatch("?normalizedText",List.of(alt))+", 1, 0)")
        .collect(joining(" + "));
    String target=score.isEmpty()?"?portableMatches":score;
    return "BIND("+normalizedText(literal)+" AS ?normalizedText) BIND(("+hits+")"+labelWeight+" AS "+target+") FILTER("+target+" > 0)";
  }

  static String normalizedText(String literal){
    String normalized="LCASE(REPLACE(REPLACE(STR("+literal+"),\"([A-Z])([A-Z][a-z])\",\"$1 $2\"),"
        +"\"([a-z0-9])([A-Z])\",\"$1 $2\"))";
    for(String vowels:List.of("àáâäa","èéêëe","ìíîïi","òóôöo","ùúûüu")){
      normalized="REPLACE("+normalized+", "+sparqlLiteral("["+vowels.substring(0,4)+"]")+", "
          +sparqlLiteral(vowels.substring(4))+")";
    }
    return normalized;
  }

  static String tokenMatch(String normalized,List<List<ItalianDiscoveryText.Word>> alternatives){
    return alternatives.stream().map(alt->alt.stream()
        .map(word->"REGEX("+normalized+", "+sparqlLiteral(word.pattern())+")").collect(joining(" && ","(",")")))
        .collect(joining(" || ","(",")"));
  }

  static String iri(String value){return NodeFmtLib.strNT(NodeFactory.createURI(value));}
}

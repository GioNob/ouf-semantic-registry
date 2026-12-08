package it.comune.trieste.ouf.semantic.adapters.discovery;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import org.apache.jena.query.Dataset;
import org.apache.jena.query.Query;
import org.apache.jena.query.QueryExecutionFactory;
import org.apache.jena.query.QueryFactory;
import org.apache.jena.query.QueryParseException;
import org.apache.jena.query.ResultSetFormatter;

final class JenaSparqlFixture {
  private JenaSparqlFixture() {}

  static String readQuery(HttpExchange exchange) throws IOException {
    String form=new String(exchange.getRequestBody().readAllBytes(),UTF_8);
    String query=form.split("&",2)[0];
    return query.startsWith("query=")?URLDecoder.decode(query.substring("query=".length()),UTF_8):"";
  }

  static void select(HttpExchange exchange,Dataset dataset) throws IOException {
    try(exchange){
      Query query;
      try {
        query=QueryFactory.create(readQuery(exchange));
      } catch(QueryParseException invalid){
        reply(exchange,400,"text/plain; charset=UTF-8",
            "Virtuoso 37000 Error SP030: SPARQL compiler, syntax error".getBytes(UTF_8));
        return;
      }
      try(var execution=QueryExecutionFactory.create(query,dataset)){
        var response=new ByteArrayOutputStream();
        ResultSetFormatter.outputAsJSON(response,execution.execSelect());
        reply(exchange,200,"application/sparql-results+json",response.toByteArray());
      }
    }
  }

  static void reply(HttpExchange exchange,int status,String mediaType,byte[] body) throws IOException {
    exchange.getResponseHeaders().add("Content-Type",mediaType);
    exchange.sendResponseHeaders(status,body.length);
    exchange.getResponseBody().write(body);
  }
}

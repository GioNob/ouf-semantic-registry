package it.comune.trieste.ouf.semantic.adapters.discovery;

import java.net.URI;
import java.time.*;
import java.util.List;
import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.*;

final class CatalogFixture {
  static final LiveCatalogProperties.HLazy DEFAULT=new LiveCatalogProperties.HLazy(
      URI.create("https://catalog.example/graph"),Duration.ofHours(24),6,
      List.of("https://w3id.org/italia/onto/ADMS/"),4.5,5,LiveCatalogProperties.Scoring.DEFAULT);

  static LiveCatalogProperties config(URI base,String search,String fetch,Duration connect,Duration timeout,
      int bytes,int candidates,List<String> prefixes){
    return config(base,search,fetch,connect,timeout,bytes,candidates,prefixes,DEFAULT);
  }

  static LiveCatalogProperties config(URI base,String search,String fetch,Duration connect,Duration timeout,
      int bytes,int candidates,List<String> prefixes,LiveCatalogProperties.HLazy settings){
    return new LiveCatalogProperties("first","Primo","HIGH",1,"sparql-v1",base,search,fetch,"latitudine",
        prefixes.getFirst()+"CLV/lat",prefixes,settings,connect,timeout,65536,bytes,candidates,3,2,2);
  }

  static Query query(String type,String text,List<String> languages){
    return query(type,text,languages,Instant.now().plusSeconds(120),Context.EMPTY);
  }
  static Query query(String type,String text,List<String> languages,Instant deadline){
    return query(type,text,languages,deadline,Context.EMPTY);
  }
  static Query query(String type,String text,List<String> languages,Instant deadline,Context local){
    return new Query(type,text,languages,deadline,context(text,local));
  }
  static Context terms(String text){
    return context(text,Context.EMPTY);
  }

  static Context context(String text,Context local){
    return new Context(local.rowClass(),local.sampleValues(),local.description(),List.of(text.split(" ")),
        local.rowClass()==null?List.of():List.of("istituzione","scolastica"),true);
  }
}

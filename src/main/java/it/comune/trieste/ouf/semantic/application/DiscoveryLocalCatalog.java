package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider.Context;
import java.util.*;
import java.util.function.Predicate;
import org.springframework.stereotype.Service;

/** Published terms have revision IDs. They must never be offered for adoption again. */
@Service
public class DiscoveryLocalCatalog {
  public interface Visibility extends Predicate<UUID> {}
  public record Hit(UUID artifactId,UUID revisionId,String semanticId,UUID publicationSetId) {}
  private final SemanticReadService reads;
  private final Visibility visible;

  public DiscoveryLocalCatalog(SemanticReadService reads,Visibility visible){
    this.reads=reads;
    this.visible=visible;
  }

  List<Hit> search(String type,String intent,Context context){
    return lookup(type,intent,context,null).hits();
  }

  record Lookup(List<Hit> hits,boolean truncated) {}
  Lookup lookup(String type,String intent,Context context,UUID publicationSet){
    boolean coverage=publicationSet!=null;
    String text=context.meaningTerms().isEmpty()?intent:String.join(" ",context.meaningTerms());
    if(text.length()>256 || text.isBlank())return new Lookup(List.of(),true);
    String domain=Set.of("PROPERTY","RELATIONSHIP").contains(type)?context.rowClass():null;
    String term=text.replace('_',' ').strip();
    var rows=coverage ? reads.search(term,"ACTIVE",33,type,null,domain,null,id->true,publicationSet)
        : reads.search(term,"ACTIVE",32,type,null,domain,null);
    var hits=rows.stream().limit(32)
        .filter(row->exact(row,term))
        .filter(row->visible.test((UUID)row.get("artifact_id")))
        .limit(coverage?11:10).map(row->new Hit((UUID)row.get("artifact_id"),(UUID)row.get("revision_id"),
            (String)row.get("semantic_id"),(UUID)row.get("publication_set_id"))).toList();
    return new Lookup(hits.stream().limit(10).toList(),rows.size()>32 || hits.size()>10);
  }

  private static boolean exact(Map<String,Object> row,String term){
    if(term.equalsIgnoreCase((String)row.get("local_name")) || term.equalsIgnoreCase((String)row.get("semantic_id")))return true;
    return row.get("label") instanceof Map<?,?> labels && labels.values().stream().anyMatch(v->v instanceof String label && term.equalsIgnoreCase(label));
  }

  public boolean visible(Hit hit){return visible.test(hit.artifactId());}
}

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
    String text=context.meaningTerms().isEmpty()?intent:String.join(" ",context.meaningTerms());
    if(text.length()>256 || text.isBlank())return List.of();
    String domain=Set.of("PROPERTY","RELATIONSHIP").contains(type)?context.rowClass():null;
    String term=text.replace('_',' ').strip();
    return reads.search(term,"ACTIVE",32,type,null,domain,null).stream()
        .filter(row->exact(row,term))
        .filter(row->visible.test((UUID)row.get("artifact_id")))
        .limit(10).map(row->new Hit((UUID)row.get("artifact_id"),(UUID)row.get("revision_id"),
            (String)row.get("semantic_id"),(UUID)row.get("publication_set_id"))).toList();
  }

  private static boolean exact(Map<String,Object> row,String term){
    if(term.equalsIgnoreCase((String)row.get("local_name")) || term.equalsIgnoreCase((String)row.get("semantic_id")))return true;
    return row.get("label") instanceof Map<?,?> labels && labels.values().stream().anyMatch(v->v instanceof String label && term.equalsIgnoreCase(label));
  }

  public boolean visible(Hit hit){return visible.test(hit.artifactId());}
}

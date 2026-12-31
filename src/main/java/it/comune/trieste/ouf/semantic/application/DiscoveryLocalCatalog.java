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
    return lookup(type,intent,context,false).hits();
  }

  record Lookup(List<Hit> hits,boolean truncated) {}
  Lookup lookup(String type,String intent,Context context,boolean coverage){
    String text=context.meaningTerms().isEmpty()?intent:String.join(" ",context.meaningTerms());
    if(text.length()>256 || text.isBlank())return new Lookup(List.of(),true);
    String domain=Set.of("PROPERTY","RELATIONSHIP").contains(type)?context.rowClass():null;
    String term=text.replace('_',' ').strip();
    var rows=reads.search(term,"ACTIVE",coverage?33:32,type,null,domain,null);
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

  // A published exact label is still only a fallback if it names a generic measure.
  private static final class Residual {
    static final Set<String> GENERIC=load();
    private static Set<String> load(){
      try(var stream=DiscoveryLocalCatalog.class.getResourceAsStream("/discovery/csv-d235-residual-v1.txt")){
        if(stream==null)throw new IllegalStateException(DiscoveryRecovery.INVALID);
        var words=new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).lines().toList();
        if(words.isEmpty())throw new IllegalStateException(DiscoveryRecovery.INVALID);
        return Set.copyOf(words);
      }catch(java.io.IOException invalid){throw new IllegalStateException(DiscoveryRecovery.INVALID);}
    }
  }

  static boolean specific(Context context){
    return context.origin()==null || !Residual.GENERIC.contains(String.join(" ",context.meaningTerms()).toLowerCase(Locale.ROOT));
  }

  public boolean visible(Hit hit){return visible.test(hit.artifactId());}
}

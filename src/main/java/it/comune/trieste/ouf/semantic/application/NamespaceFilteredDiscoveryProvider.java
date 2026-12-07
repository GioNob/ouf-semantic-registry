package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import it.comune.trieste.ouf.semantic.ports.DiscoveryTraffic;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A provider that can report fetches suppressed by its namespace policy. */
public interface NamespaceFilteredDiscoveryProvider extends SemanticDiscoveryProvider {
  record FilteredResult(SearchResult fetched, int namespaceExcluded, Map<String,Integer> excludedNamespaces) {
    public FilteredResult(SearchResult fetched, int namespaceExcluded) {
      this(fetched, namespaceExcluded, Map.of());
    }

    public FilteredResult {
      if(namespaceExcluded<0)throw new IllegalArgumentException("negative exclusion count");
      excludedNamespaces=Collections.unmodifiableMap(new LinkedHashMap<>(excludedNamespaces));
    }
  }

  static void countNamespace(Map<String,Integer> counts,String namespace,int count) {
    if(counts.size()<10 || counts.containsKey(namespace)){
      counts.merge(namespace,count,Math::addExact);
    }
  }

  FilteredResult searchWithNamespaceFilter(Query query);

  default FilteredResult searchWithNamespaceFilter(Query query, DiscoveryTraffic traffic) {
    return searchWithNamespaceFilter(query);
  }

  @Override
  default SearchResult searchWithExclusions(Query query) {
    return searchWithNamespaceFilter(query).fetched();
  }

  @Override
  default List<Candidate> search(Query query) {
    return searchWithExclusions(query).candidates();
  }
}

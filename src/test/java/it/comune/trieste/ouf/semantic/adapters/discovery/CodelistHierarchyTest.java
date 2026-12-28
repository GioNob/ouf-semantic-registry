package it.comune.trieste.ouf.semantic.adapters.discovery;

import it.comune.trieste.ouf.semantic.adapters.discovery.CodelistValues.Member;
import it.comune.trieste.ouf.semantic.application.CodelistIndexStore;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CodelistHierarchyTest {
  private static Member row(String iri, String... parents) {
    return new Member(iri,List.of(),List.of(),List.of(),List.of(parents),List.of(),List.of());
  }

  @Test void reverseTraversalMatchesEveryUpwardWalk() {
    var random = new Random(560);
    for (int sample = 0; sample < 40; sample++) {
      var rows = new TreeMap<String,Member>();
      for (var member : List.of(row("root"),row("a","b","root"),row("b","a"),
          row("blocked","a"),row("alternate","a","root","missing"),row("self","self"),
          row("scheme","root"),row("below","scheme")))
        rows.put(member.iri(),member);
      for (int i = 0; i < 32; i++) {
        var parents = new TreeSet<String>();
        int count = random.nextInt(5);
        for (int j = 0; j < count; j++) parents.add("n" + random.nextInt(35));
        if (random.nextBoolean()) parents.add("alternate");
        rows.put("n"+i,row("n"+i,parents.toArray(String[]::new)));
      }
      CodelistHierarchy.classify(rows,rows.keySet());
      var source = CodelistIndexStore.direct("scheme",List.copyOf(rows.values()));
      var branches = new TreeSet<>(rows.keySet());
      branches.add("missing");
      var expected = new HashMap<String,Set<String>>();
      for (var member : source.members())
        expected.put(member.iri(),CodelistHierarchy.branches(source,member));
      for (String branch : branches) {
        var selected = CodelistHierarchy.inBranch(source,branch);
        for (String iri : rows.keySet())
          assertEquals(expected.get(iri).contains(branch),selected.test(iri),sample+" "+branch+" "+iri);
      }
    }
  }

  @Test void chainRequiresOnlyOneScanAndOneRootLookup() {
    for (int size : List.of(64,512,4096)) {
      var chain = new ArrayList<Member>();
      chain.add(row("0"));
      for (int i = 1; i < size; i++) chain.add(row(""+i,""+(i-1)));
      var counted = new AbstractList<Member>() {
        int visits;
        public int size() { return chain.size(); }
        public Member get(int index) { visits++; return chain.get(index); }
      };
      var source = mock(CodelistIndexStore.Direct.class);
      when(source.manifest()).thenReturn(new CodelistIndexStore.Manifest("scheme","IRI_UTF16",size,0,List.of()));
      when(source.members()).thenReturn(counted);
      when(source.member(anyString())).thenAnswer(call -> chain.get(Integer.parseInt(call.getArgument(0,String.class))));
      var selected = CodelistHierarchy.inBranch(source,"0");
      for (var member : chain) assertTrue(selected.test(member.iri()));
      assertEquals(size,counted.visits);
      verify(source,times(1)).member(anyString());
    }
  }
}

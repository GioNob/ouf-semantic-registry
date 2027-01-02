package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static it.comune.trieste.ouf.semantic.application.ColumnMeaning.*;
import static it.comune.trieste.ouf.semantic.application.RowModelJson.JSON;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.*;

class ColumnMeasureTest {
  static final String L0 = "https://w3id.org/italia/onto/l0/";
  static final ColumnLexicon.Generics GENERICS = new ColumnLexicon.Generics(L0+"name",L0+"identifier");
  static final UUID SET = UUID.fromString("12345678-1234-4234-8234-123456789abc");

  static Map<String,ColumnIndex.Term> project(Map<String,OntopiaRelease.Item> plan) {
    return project(plan,property -> List.of());
  }

  /** The index of the vocabularies, bound to the same proofs as the publication. */
  static Map<String,ColumnIndex.Term> project(Map<String,OntopiaRelease.Item> plan,OntopiaMirrorProvider provider) {
    var proofs = new HashMap<String,TableOntology.Proof>();
    plan.forEach((iri,item) -> { if (item.reason()==null && !item.derivation().isEmpty())
      proofs.put(iri,new TableOntology.Proof(id(iri),item.domain(),item.range(),item.derivation())); });
    return project(plan,new RowModelIndex(provider).forV2(proofs)::schemes);
  }

  private static UUID id(String iri) {
    return UUID.nameUUIDFromBytes(iri.getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  private static Map<String,ColumnIndex.Term> project(Map<String,OntopiaRelease.Item> plan,
      java.util.function.Function<String,List<RowModelIndex.Scheme>> schemes) {
    var visible = new HashSet<String>();
    plan.forEach((iri,item) -> { if (item.reason()==null) visible.add(iri); });
    var terms = new HashMap<String,ColumnIndex.Term>();
    var snapshots = new PublishedRdfSnapshot();
    for (String iri : visible) {
      var item = plan.get(iri);
      var c = item.candidate();
      var id = id(iri);
      var proof = item.derivation().isEmpty() ? null :
          new TableOntology.Proof(id,item.domain(),item.range(),item.derivation());
      var model = snapshots.verifiedModel(c.content(),c.mediaType(),
          digest(c.content()));
      try {
        var labels = new HashMap<>(c.labels());
        if (item.copiedLabel()!=null) labels.putIfAbsent("it",item.copiedLabel());
        var term = ColumnIndex.project(iri,id,"1.0.0",c.artifactType(),labels,model,proof,visible,schemes);
        if (term!=null) terms.put(iri,term);
      } finally { model.close(); }
    }
    return terms;
  }

  private static String digest(byte[] bytes) {
    try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
    catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
  }

  static Intent intent(String title) {
    return new Intent("i",title,List.of("it","en"),TableDiscovery.DataType.STRING,Shape.UNCERTAIN,false,null);
  }

  private static long used() {
    System.gc();
    return Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory();
  }

  @Test void wholePublication() throws Exception {
    var dir = System.getProperty("column.mirror.dir");
    Assumptions.assumeTrue(dir!=null && Files.isDirectory(Path.of(dir)));
    var provider = new OntopiaMirrorProvider(RowModelMirror.settings(Path.of(dir)),true);
    var plan = OntopiaRelease.prepare(provider,true);
    long before=used(), start=System.nanoTime();
    var terms = project(plan,provider);
    var index = new ColumnIndex(terms,GENERICS);
    long elapsed=System.nanoTime()-start, heap=used()-before;
    java.lang.ref.Reference.reachabilityFence(plan);
    java.lang.ref.Reference.reachabilityFence(provider);
    assertThat(plan.get(GENERICS.name()).reason()).isNull();
    assertThat(plan.get(GENERICS.identifier()).reason()).isNull();
    var largest = index.nodes.entrySet().stream().filter(e -> e.getKey().size()==1)
        .max(Comparator.comparingLong(e -> count(index,e.getValue(),3))).orElseThrow();
    var batch = new ArrayList<Intent>();
    for (int i=0;i<8;i++) {
      var leaves = largest.getValue().leaves();
      var title = leaves.get(i%leaves.size()).property().label(List.of("it"));
      batch.add(new Intent("i"+i,title,List.of("it","en"),TableDiscovery.DataType.STRING,Shape.UNCERTAIN,false,null));
    }
    var request = new Request(SET,largest.getKey().iterator().next(),3,5,batch);
    System.out.printf("D187 terms=%d subjects=%d index_ms=%d heap_delta=%d walks=%d%n",
        terms.size(),index.nodes.size(),elapsed/1000000,heap,count(index,largest.getValue(),3));
    for (int i=0;i<5;i++) {
      start=System.nanoTime();
      var response = index.search(request);
      int size=JSON.writeValueAsBytes(response).length;
      long ms=(System.nanoTime()-start)/1000000;
      System.out.printf("D187 batch_ms=%d bytes=%d complete=%s%n",ms,size,response.results().getFirst().complete());
      assertThat(ms).isLessThan(1000);
    }
    var counts = new TreeMap<String,Integer>();
    terms.values().forEach(t -> t.forms().words().forEach(w -> counts.merge(w,1,Integer::sum)));
    var frequent = counts.entrySet().stream().sorted(Map.Entry.<String,Integer>comparingByValue().reversed())
        .limit(8).map(Map.Entry::getKey).toList();
    batch.clear();
    for (String word : frequent)
      batch.add(new Intent("c"+batch.size(),word,List.of("it"),TableDiscovery.DataType.STRING,Shape.UNCERTAIN,false,null));
    var dense = new Request(SET,request.rowClassRef(),3,5,List.copyOf(batch));
    start=System.nanoTime();
    var result=index.search(dense);
    int bytes=JSON.writeValueAsBytes(result).length;
    long ms=(System.nanoTime()-start)/1000000;
    System.out.printf("D187 frequent_ms=%d bytes=%d incomplete=%d%n",ms,bytes,
        result.results().stream().filter(r -> !r.complete()).count());
    assertThat(ms).isLessThan(1000);
    if (System.getProperty("column.dev.input")!=null) compare(index);
  }

  private static long count(ColumnIndex index,ColumnIndex.Node node,int depth) {
    long n=1;
    if (depth>0) for (var edge : node.edges()) n+=count(index,index.nodes.get(edge.targets()),depth-1);
    return n;
  }

  // Optional local harness. Each input holds only the row IRI, the title and, if known, the shape of the values.
  private static void compare(ColumnIndex index) throws Exception {
    int absent=0,incomplete=0;
    try (var writer=Files.newBufferedWriter(Path.of(System.getProperty("column.dev.output")))) {
      for (String line : Files.readAllLines(Path.of(System.getProperty("column.dev.input")))) {
        var pair=JSON.readTree(line);
        String root=pair.get(0).asText();
        if (!index.nodes.containsKey(Set.of(root))) { absent++; writer.write("[]"); }
        else {
          var known=pair.size()<3 ? Shape.UNCERTAIN : Shape.valueOf(pair.get(2).asText());
          var intent=new Intent("i",pair.get(1).asText(),List.of("it","en"),TableDiscovery.DataType.STRING,known,false,
              known==Shape.INTEGER ? CsvReaderProofs.INTEGER : known==Shape.DATE ? CsvReaderProofs.DATE : null);
          var request=new Request(SET,root,3,5,List.of(intent));
          var r=index.search(request).results().getFirst();
          if (!r.complete()) incomplete++;
          writer.write(JSON.writeValueAsString(r.hits().stream().map(Hit::path).toList()));
        }
        writer.newLine();
      }
    }
    System.out.printf("D187 absent=%d incomplete=%d%n",absent,incomplete);
  }
}

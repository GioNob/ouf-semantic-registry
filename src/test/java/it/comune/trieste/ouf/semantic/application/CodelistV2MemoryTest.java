package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelJson.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.node.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.*;
import java.lang.management.ManagementFactory;
import java.lang.ref.Reference;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.*;

/** Many vocabularies for one property, inside a part of the heap that is never exceeded. */
class CodelistV2MemoryTest {
  static String name(int n) {
    var text = new StringBuilder("Castel ");
    for (long x=n*7919L+13;x>0;x/=26) text.append((char)('a'+x%26));
    return text.append(" di Sopra").toString();
  }

  /** The sealed vocabularies of one property, as the database keeps them. */
  static final class Stored extends JdbcTemplate {
    final CodelistV2ExchangeTest f = new CodelistV2ExchangeTest();
    final Map<UUID,ObjectNode> manifests = new LinkedHashMap<>();
    final Map<UUID,List<byte[]>> pages = new HashMap<>();
    final Map<UUID,String> degraded = new HashMap<>();
    int reads;

    Stored(int vocabularies, int concepts) throws Exception {
      f.useThird();
      for (int v=0;v<vocabularies;v++) {
        var sample = new CodelistV2SelectionTest();
        sample.manifest.put("contract","ouf.codelist.manifest.v3").put("schemeIri","urn:test:scheme:"+v)
            .put("indexRef","urn:test:index:"+v);
        for (int n=0;n<concepts;n++) {
          var c = sample.concept(n);
          c.withArray("labels").addObject().put("kind","PREF").put("language","it").put("value",name(n+v*concepts));
          c.withArray("labels").addObject().put("kind","ALT").put("language","it").put("value","Comune di "+name(n+v*concepts));
          c.withArray("identifiers").addObject().put("value","ID"+n+"-"+v)
              .putObject("identifierType").put("predicate","urn:test:kind").put("value","id");
        }
        for (var page : sample.pages) ((ObjectNode)page).put("contract","ouf.codelist.page.v3");
        CodelistV2SelectionTest.seal(sample.base);
        var id = new UUID(451,v);
        manifests.put(id,sample.manifest);
        var bytes = new ArrayList<byte[]>();
        for (var page : sample.pages) bytes.add(JSON.writeValueAsBytes(page));
        pages.put(id,bytes);
      }
      ((ObjectNode)f.fixture.proposal.get("target")).put("schemeIri","urn:test:scheme:"+(vocabularies-1));
      var eval = mock(RowModelAssessmentService.class);
      var index = mock(RowModelIndex.class);
      var live = mock(LiveCatalog.class);
      when(eval.second()).thenReturn(index);
      when(index.schemes("p")).thenReturn(manifests.values().stream()
          .map(m -> new RowModelIndex.Scheme("r",m.get("schemeIri").asText(),"title")).toList());
      when(live.vocabularies(any(),eq("p"))).thenReturn(TableOntology.Vocabularies.ANY);
      when(f.catalog.snapshot()).thenReturn(new RowModelCatalog.Release(null,f.view,null,eval,null,live));
    }

    private static ResultSet row(Object... columns) throws SQLException {
      var row = mock(ResultSet.class,withSettings().stubOnly());
      for (int i=0;i<columns.length;i++) {
        if (columns[i] instanceof String s) when(row.getString(i+1)).thenReturn(s);
        if (columns[i] instanceof byte[] b) when(row.getBytes(i+1)).thenReturn(b);
        if (columns[i] instanceof Integer n) when(row.getInt(i+1)).thenReturn(n);
        if (columns[i] instanceof UUID id) when(row.getObject(i+1,UUID.class)).thenReturn(id);
      }
      return row;
    }

    @Override public <T> List<T> query(PreparedStatementCreator sql, RowMapper<T> mapper) {
      try {
        var rows = new ArrayList<T>();
        for (var one : manifests.entrySet()) {
          var m = one.getValue();
          String reason = degraded.get(one.getKey());
          rows.add(mapper.mapRow(row("DONE",m.get("extractionProfileHash").asText(),m.get("schemeIri").asText(),
              reason==null ? "READY" : "DEGRADED",reason,one.getKey(),m.get("indexHash").asText(),
              JSON.writeValueAsBytes(m)),rows.size()));
        }
        return rows;
      } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    /** Every page, or the only one that is asked. */
    @Override public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
      assertTrue(sql.contains("codelist_v2_page"),sql);
      try {
        var all = pages.get((UUID)args[0]);
        var rows = new ArrayList<T>();
        for (int i=0;i<all.size();i++) if (args.length==1 || args[1].equals(i)) {
          reads++;
          rows.add(mapper.mapRow(args.length==1 ? row(i,all.get(i)) : row(all.get(i)),rows.size()));
        }
        return rows;
      } catch (SQLException impossible) { throw new IllegalStateException(impossible); }
    }

    @Override public int update(String sql, Object... args) {
      for (var arg : args) if (arg instanceof UUID id) degraded.put(id,"INTEGRITY");
      return 1;
    }

    CodelistV2Indexes.Selection select(CodelistV2Store store) { return store.select(f.tenant,f.view,"p","r",true); }

    ObjectNode verify(CodelistV2Store store) {
      return CodelistV2Verification.evaluate(f.fixture.proposal,f.fixture.evidence,select(store),
          CodelistV2Identities.NONE,() -> {});
    }

    void column(Function<Integer,String> cell, int size) {
      f.fixture.observations.removeAll();
      for (int i=0;i<size;i++) f.fixture.observe(cell.apply(i),1);
    }
  }

  @Test void aPageIsReadAloneAndADamagedOneIsToldAsItIs() throws Exception {
    var db = new Stored(3,600);
    var store = new CodelistV2Store(db,db.f.tenant,db.f.catalog,1);
    var ready = db.select(store).ready();
    var id = new UUID(451,1);
    for (int i=0;i<3;i++) assertEquals(read(db.pages.get(id).get(i)),ready.get(1).page(i));
    assertEquals(3,db.reads);
    assertThrows(IllegalArgumentException.class,() -> ready.get(1).page(3));
    assertTrue(db.degraded.isEmpty());
    var pages = db.pages.get(id);
    pages.set(1,pages.get(0));
    assertThrows(IllegalArgumentException.class,() -> ready.get(1).page(1));
    assertEquals(Map.of(id,"INTEGRITY"),db.degraded);
    assertEquals(0,store.memory.peak());
  }

  /** The verification that finds the damage does not stop for ever: the next attempt compares the others. */
  @Test void aDamagedVocabularyIsCountedAtTheNextAttempt() throws Exception {
    var db = new Stored(3,600);
    var store = new CodelistV2Store(db,db.f.tenant,db.f.catalog,512L<<20);
    db.column(i -> name(i+1200),20);
    var clean = db.verify(store);
    assertEquals(20,clean.at("/receipt/distinct/positive").asInt());
    int reads = db.reads;
    assertEquals(clean.at("/published/rule"),db.verify(store).at("/published/rule"));
    assertEquals(reads,db.reads);
    store.memory.clear();
    assertEquals(0,store.memory.bytes());
    var pages = db.pages.get(new UUID(451,0));
    pages.set(1,pages.get(0));
    var wait = assertThrows(RowModelCatalog.Temporary.class,() -> db.verify(store));
    assertEquals("CATALOG",RowModelFailure.exchangeRetry(wait).dependency());
    var result = db.verify(store);
    assertEquals(1,result.at("/summary/degraded/INTEGRITY").asInt());
    assertEquals(clean.at("/published/rule"),result.at("/published/rule"));
  }

  @Test void whatNeverFitsWaitsWithItsReasonUntilTheLimitGrows() throws Exception {
    var db = new Stored(2,600);
    db.column(i -> name(i+600),20);
    var store = new CodelistV2Store(db,db.f.tenant,db.f.catalog,512L<<20);
    db.verify(store);
    long both = store.memory.peak();
    store.memory.clear();
    // One vocabulary at a time is enough, the largest alone is not.
    var small = new CodelistV2Store(db,db.f.tenant,db.f.catalog,both/8);
    var wait = assertThrows(CodelistWait.class,() -> db.verify(small));
    assertTrue(CodelistMemory.tooLarge(wait));
    assertEquals(900,wait.retrySeconds());
    for (var retry : List.of(RowModelFailure.exchangeRetry(wait),RowModelFailure.readerRetry(wait)))
      assertEquals(new RowModelFailure.Retry("SEM_CODELIST_MEMORY_LIMIT",Duration.ofSeconds(900)),retry);
    assertEquals(new RowModelFailure.Retry("SEM_CODELIST_MEMORY_BUSY",Duration.ofSeconds(5)),
        RowModelFailure.readerRetry(new CodelistWait(null)));
    assertTrue(small.memory.peak()<=both/8);
    assertTrue(db.degraded.isEmpty());
    assertEquals(20,db.verify(new CodelistV2Store(db,db.f.tenant,db.f.catalog,both)).at("/receipt/distinct/positive").asInt());
  }

  @Test void theLimitIsAPartOfTheHeap() throws Exception {
    var db = new Stored(1,300);
    db.column(i -> name(i),20);
    for (double wrong : new double[]{0,1,-1,Double.NaN})
      assertThrows(IllegalArgumentException.class,() -> new CodelistV2Store(db,db.f.tenant,db.f.catalog,Long.MAX_VALUE,wrong));
    var store = new CodelistV2Store(db,db.f.tenant,db.f.catalog,Long.MAX_VALUE,1e-6);
    assertTrue(CodelistMemory.tooLarge(assertThrows(CodelistWait.class,() -> db.verify(store))));
  }

  private static long heap() throws Exception {
    for (int i=0;i<4;i++) { System.gc(); Thread.sleep(30); }
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  /** The engine fills itself cell by cell: here with every interval that it keeps and the bounds of long cells. */
  @Test void theWeightCoversTheHeapReallyTaken() throws Exception {
    for (boolean third : List.of(true,false)) for (int size : new int[]{700,4000}) {
      var f = new CodelistV2SelectionTest();
      f.proposal.put("contract",third ? "ouf.codelist.proposal.v3" : "ouf.codelist.proposal.v2");
      f.observe(name(1),1);
      long json = 0;
      for (int n=0;n<size;n++) {
        var c = f.concept(n);
        c.withArray("labels").addObject().put("kind","PREF").put("language","it").put("value",name(n));
        c.withArray("labels").addObject().put("kind","ALT").put("language","it").put("value","Comune \u00e0 "+name(n)+" "+n);
        c.withArray("identifiers").addObject().put("value","ID"+n).putObject("identifierType")
            .put("predicate","urn:test:kind").put("value","id");
        ((ObjectNode)c.at("/intervals/0")).put("from",(1860+n%80)+"-01-01");
      }
      var texts = new ArrayList<byte[]>();
      for (var page : f.pages) for (var c : page.get("concepts")) texts.add(JSON.writeValueAsBytes(c));
      for (var text : texts) json += text.length;
      f.pages.removeAll();
      long base = heap();
      var entries = new CodelistV2Entries();
      for (var text : texts) entries.add(read(text));
      var values = List.copyOf(entries.values);
      long weight = entries.bytes;
      entries = null;
      long vocabulary = heap()-base;
      var search = CodelistV2Verification.of(f.proposal,f.evidence);
      long before = heap();
      var room = new long[1];
      var work = search.prepare(f.manifest,values,bytes -> room[0] = bytes);
      CodelistV3Resolver engine = null;
      if (third) {
        var rule = JSON.createObjectNode();
        for (var key : List.of("field","target","validity")) rule.set(key,f.proposal.get(key));
        ((ObjectNode)rule.get("validity")).remove("date");
        ((ObjectNode)rule.get("validity")).put("field","day");
        rule.putObject("combination").putArray("ignoreEmpty");
        for (var route : work.candidates()) rule.withArray("routes").add(route.spec);
        engine = new CodelistV3Resolver(rule,work.entries());
        for (int year=1860;year<1960;year+=3) for (int n=0;n<50;n++)
          engine.apply(Map.of("code",name(n*7+year)+" "+year,"day",year+"-06-01"));
        engine.apply(Map.of("code","x".repeat(5000),"day","1990-06-01"));
      }
      long taken = heap()-before;
      System.out.printf("CODELIST_MEMORY third=%s concepts=%d json=%d entries=%d weight=%d work=%d weight=%d%n",
          third,size,json,vocabulary,weight,taken,room[0]);
      Reference.reachabilityFence(engine);
      Reference.reachabilityFence(work);
      Reference.reachabilityFence(values);
      Reference.reachabilityFence(texts);
      long noise = 1<<20;
      assertTrue(vocabulary<=weight+noise && taken<=room[0]+noise,"third "+third+" "+size);
      assertTrue(weight<=2*vocabulary+noise && room[0]<=3*taken+8*noise,"third "+third+" "+size);
    }
  }

  /** args: vocabularies, concepts of each. */
  public static void main(String[] args) throws Exception {
    int count = Integer.parseInt(args[0]), concepts = Integer.parseInt(args[1]);
    var db = new Stored(count,concepts);
    var store = new CodelistV2Store(db,db.f.tenant,db.f.catalog,512L<<20);
    db.column(i -> name(i+(count-1)*concepts),20);
    var result = db.verify(store);
    if (result.at("/receipt/distinct/positive").asInt()!=20) throw new IllegalStateException(result.path("summary").toString());
    System.out.println("DONE vocabularies="+count);
    System.exit(0);
  }

  /** Before, the selection kept every vocabulary at once and this heap was not enough. */
  @Test void aSmallHeapComparesManyVocabularies(@TempDir Path dir) throws Exception {
    var options = dir.resolve("options");
    Files.writeString(options,"-cp \""+System.getProperty("java.class.path").replace("\\","/")+"\"\n");
    var process = new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xmx320m",
        "-XX:+UseSerialGC","-XX:+ExitOnOutOfMemoryError","-Djava.io.tmpdir="+dir,"@"+options,
        CodelistV2MemoryTest.class.getName(),"45","2000")
        .redirectErrorStream(true).redirectOutput(dir.resolve("out").toFile()).start();
    try {
      assertTrue(process.waitFor(150,TimeUnit.SECONDS),"stuck");
      var out = Files.readString(dir.resolve("out"),StandardCharsets.UTF_8);
      assertEquals(0,process.exitValue(),out);
      assertTrue(out.contains("DONE vocabularies=45"),out);
    } finally { process.destroyForcibly().waitFor(); }
  }
}

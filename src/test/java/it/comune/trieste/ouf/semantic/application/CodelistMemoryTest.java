package it.comune.trieste.ouf.semantic.application;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The states of CodelistMemory, as in the other modules that have the same class. */
class CodelistMemoryTest {
  private static CodelistMemory memory(long limit,Duration turn){return new CodelistMemory(()->limit,turn);}

  @Test void concurrentLoadsNeverExceedTheLimitAndAllEnd()throws Exception{
    var memory=memory(1000,Duration.ofMillis(5));
    var alive=new AtomicInteger();
    var loads=new AtomicInteger();
    var random=new Random(450);
    try(var pool=Executors.newFixedThreadPool(8)){
      var all=new ArrayList<Future<?>>();
      for(int i=0;i<400;i++){
        int key=random.nextInt(12),weight=100+key*40;
        all.add(pool.submit(()->memory.use(key,charge->{
          loads.incrementAndGet();
          charge.expect(5000);
          for(int part=1;part<=4;part++)charge.upTo(weight*part/4);
          assertTrue(memory.bytes()<=1000);
          return weight;
        },value->{
          assertEquals(weight,(int)value);
          alive.incrementAndGet();
          return value;
        })));
      }
      for(var one:all)one.get(60,TimeUnit.SECONDS);
    }
    assertEquals(400,alive.get());
    assertTrue(loads.get()>12);
    assertTrue(memory.peak()<=1000,"peak "+memory.peak());
  }

  @Test void whatIsBeingReadLeavesOnlyAtTheEndOfTheCall()throws Exception{
    var memory=memory(100,Duration.ofMillis(1));
    var reading=new CountDownLatch(1);
    var release=new CountDownLatch(1);
    try(var pool=Executors.newFixedThreadPool(2)){
      var first=pool.submit(()->memory.use("a",charge->{charge.upTo(80);return "a";},value->{
        reading.countDown();
        try{release.await();}catch(InterruptedException stopped){throw new IllegalStateException();}
        return value;
      }));
      reading.await();
      Thread.sleep(5);
      var second=pool.submit(()->memory.use("b",charge->{charge.upTo(60);return "b";},value->value));
      Thread.sleep(100);
      assertFalse(second.isDone());
      assertEquals(80,memory.bytes());
      release.countDown();
      assertEquals("a",first.get(5,TimeUnit.SECONDS));
      assertEquals("b",second.get(5,TimeUnit.SECONDS));
    }
    assertEquals(60,memory.bytes());
    assertEquals(80,memory.peak());
  }

  @Test void twoVocabulariesThatDoNotFitTogetherTakeTurns(){
    var memory=memory(100,Duration.ofMillis(300));
    var loads=new AtomicInteger();
    long end=System.nanoTime()+Duration.ofMillis(1500).toNanos();
    int cells=0;
    while(System.nanoTime()<end){
      String key=cells++%2==0?"a":"b";
      memory.use(key,charge->{charge.upTo(60);loads.incrementAndGet();return key;},value->value);
    }
    assertTrue(loads.get()>=3 && loads.get()<=7,"loads "+loads.get());
  }

  @Test void aFailedLoadGivesEverythingBack(){
    var memory=memory(100,Duration.ofMillis(1));
    for(int i=0;i<3;i++)assertThrows(IllegalStateException.class,()->memory.use("a",charge->{
      charge.expect(90);
      charge.upTo(50);
      throw new IllegalStateException();
    },value->value));
    assertEquals(0,memory.bytes());
    // A forecast is not a weight, and does not refuse what fits.
    memory.use("a",charge->{charge.expect(1000);charge.upTo(50);return "a";},value->value);
    assertEquals(50,memory.bytes());
    // What a loader borrows must fit with what it makes.
    var refused=assertThrows(CodelistWait.class,()->memory.use("b",charge->memory.use("a",none->"a",value->{
      charge.upTo(60);
      return "b";
    }),value->value));
    assertTrue(CodelistMemory.tooLarge(refused));
    assertEquals("b",memory.use("b",charge->memory.use("a",none->"a",value->{charge.upTo(50);return "b";}),value->value));
    assertEquals(100,memory.bytes());
  }

  @Test void lightValuesNeverPushTheLimit(){
    var memory=memory(100,Duration.ofMillis(300));
    memory.use("heavy",charge->{charge.upTo(80);return "a";},value->value);
    for(int i=0;i<50;i++)memory.keep(i,"light "+i,10);
    assertEquals(100,memory.bytes());
    assertTrue(memory.resident("heavy"));
    assertEquals("light 49",memory.get(49));
    assertNull(memory.get(0));
  }
}

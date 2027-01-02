package it.comune.trieste.ouf.semantic.application;

import it.comune.trieste.ouf.semantic.ports.SemanticDiscoveryProvider;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix="ouf.semantic.discovery-worker",name="enabled",havingValue="true",matchIfMissing=true)
public class DiscoveryWorker {
  private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(DiscoveryWorker.class);
  // Only the poller holding running may update this flag.
  private boolean frameDenied;
  @Autowired private StartupDatabase database;
  private final DiscoveryService service;
  private final int batchSize;
  private final AtomicBoolean running=new AtomicBoolean();
  private final AtomicBoolean localRunning=new AtomicBoolean();
  private final java.util.concurrent.ExecutorService background=java.util.concurrent.Executors
      .newSingleThreadExecutor(Thread.ofVirtual().name("discovery-catalogs").factory());
  public DiscoveryWorker(DiscoveryService service){this(service,8);}
  @Autowired
  public DiscoveryWorker(DiscoveryService service,
      @Value("${ouf.semantic.discovery-worker.batch-size:8}") int batchSize){
    if(batchSize<1 || batchSize>32)throw new IllegalArgumentException("SEM_DISCOVERY_BATCH_SIZE_INVALID");
    this.service=service;this.batchSize=batchSize;
  }
  @Scheduled(fixedDelayString="${ouf.semantic.discovery-worker.fixed-delay:2s}")
  public void poll(){
    if(Thread.currentThread().isInterrupted() || database!=null && !database.started())return;
    var providers=service.providers();
    boolean live=providers.stream().anyMatch(p->p instanceof SemanticDiscoveryProvider.GatewayCatalog && p.enabled());
    if(!live){
      if(running.compareAndSet(false,true))batch();
      return;
    }
    // Keep scheduler capacity for the mirror and selfcheck even while a probe
    // or an earlier catalog round is in flight. Never queue another live batch.
    if(providers.stream().anyMatch(p->DiscoverySourcePolicy.mirror(p) && p.enabled())
        && localRunning.compareAndSet(false,true)){
      try{
        for(int i=0;i<batchSize && !Thread.currentThread().isInterrupted();i++)
          if(service.executeMirrorOne()==0)break;
      }catch(ArtifactService.Conflict conflict){
        if(!DiscoveryFrame.DENIED.equals(conflict.getMessage()))throw conflict;
      }finally{localRunning.set(false);}
    }
    if(!running.compareAndSet(false,true))return;
    try{
      background.execute(()->{
        try{batch();}
        catch(RuntimeException failure){
          log.error("SEM_DISCOVERY_BATCH_INTERRUPTED errorClass={}",failure.getClass().getName());
        }
      });
    }catch(java.util.concurrent.RejectedExecutionException stopped){running.set(false);}
  }

  @jakarta.annotation.PreDestroy
  void stop(){background.shutdownNow();}

  private void batch(){
    try{
      for(int claimed=0;claimed<batchSize && !Thread.currentThread().isInterrupted();claimed++){
        int count=service.executeOne();
        frameDenied=false;
        if(count==0)break;
      }
    }catch(ArtifactService.Conflict conflict){
      if(!DiscoveryFrame.DENIED.equals(conflict.getMessage()))throw conflict;
      if(!frameDenied)log.error("Discovery worker paused: {}",DiscoveryFrame.DENIED);
      frameDenied=true;
    }finally{running.set(false);}
  }
}

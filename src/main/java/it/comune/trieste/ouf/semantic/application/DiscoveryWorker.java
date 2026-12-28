package it.comune.trieste.ouf.semantic.application;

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
  public DiscoveryWorker(DiscoveryService service){this(service,8);}
  @Autowired
  public DiscoveryWorker(DiscoveryService service,
      @Value("${ouf.semantic.discovery-worker.batch-size:8}") int batchSize){
    if(batchSize<1 || batchSize>32)throw new IllegalArgumentException("SEM_DISCOVERY_BATCH_SIZE_INVALID");
    this.service=service;this.batchSize=batchSize;
  }
  @Scheduled(fixedDelayString="${ouf.semantic.discovery-worker.fixed-delay:2s}")
  public void poll(){
    if(database!=null && !database.started())return;
    if(!running.compareAndSet(false,true))return;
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

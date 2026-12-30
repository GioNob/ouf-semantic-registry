package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import it.comune.trieste.ouf.semantic.adapters.discovery.LiveCatalogProvider;
import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class DiscoveryWorkerTest {
  @Test void slowCatalogCannotHoldTheSchedulerOrLaunchTwoRemoteBatches() throws Exception {
    var service=mock(DiscoveryService.class);
    var catalog=mock(LiveCatalogProvider.class);
    when(catalog.enabled()).thenReturn(true);
    var mirror=mock(OntopiaMirrorProvider.class);
    when(mirror.enabled()).thenReturn(true);
    when(mirror.providerId()).thenReturn(OntopiaMirrorProvider.ID);
    when(service.providers()).thenReturn(List.of(catalog,mirror));
    var entered=new CountDownLatch(1);
    var release=new CountDownLatch(1);
    var released=new CountDownLatch(1);
    when(service.executeOne()).thenAnswer(call->{
      entered.countDown();
      try{release.await(10,TimeUnit.SECONDS);}
      finally{released.countDown();}
      return 0;
    });
    var worker=new DiscoveryWorker(service);
    try(var scheduler=Executors.newSingleThreadExecutor()){
      try{
        var first=scheduler.submit(worker::poll);
        assertThat(entered.await(3,TimeUnit.SECONDS)).isTrue();
        first.get(2,TimeUnit.SECONDS);
        scheduler.submit(worker::poll).get(2,TimeUnit.SECONDS);
        verify(service,times(1)).executeOne();
        verify(service,times(2)).executeMirrorOne();
      }finally{
        release.countDown();
        try{assertThat(released.await(3,TimeUnit.SECONDS)).isTrue();}
        finally{worker.stop();}
      }
    }
  }

  @Test void interruptedBatchLogsOnlyExceptionClass(CapturedOutput output) {
    var service=mock(DiscoveryService.class);
    var catalog=mock(LiveCatalogProvider.class);
    when(catalog.enabled()).thenReturn(true);
    when(service.providers()).thenReturn(List.of(catalog));
    when(service.executeOne()).thenThrow(new IllegalStateException("private detail"));
    var worker=new DiscoveryWorker(service);
    try{
      worker.poll();
      org.awaitility.Awaitility.await().untilAsserted(()->assertThat(output.getAll())
          .contains("SEM_DISCOVERY_BATCH_INTERRUPTED errorClass=java.lang.IllegalStateException"));
      assertThat(output.getAll()).doesNotContain("private detail");
    }finally{worker.stop();}
  }

  @Test void logsOncePerDenialAndPropagatesOtherConflicts(CapturedOutput output) {
    var service=mock(DiscoveryService.class);
    var denied=new ArtifactService.Conflict(DiscoveryFrame.DENIED);
    when(service.executeOne()).thenThrow(denied,denied).thenReturn(0)
        .thenThrow(denied,new ArtifactService.Conflict("OTHER"));
    var worker=new DiscoveryWorker(service);
    worker.poll();
    worker.poll();
    assertThat(output.getAll()).containsOnlyOnce(DiscoveryFrame.DENIED);
    worker.poll();
    worker.poll();
    assertThat(output.getAll().split(DiscoveryFrame.DENIED,-1)).hasSize(3);
    assertThatThrownBy(worker::poll).hasMessage("OTHER");
  }
}

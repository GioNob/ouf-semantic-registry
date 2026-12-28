package it.comune.trieste.ouf.semantic.application;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class DiscoveryWorkerTest {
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

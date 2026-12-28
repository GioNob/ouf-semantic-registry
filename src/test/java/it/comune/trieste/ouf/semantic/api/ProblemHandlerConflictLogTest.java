package it.comune.trieste.ouf.semantic.api;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import it.comune.trieste.ouf.semantic.application.*;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;

class ProblemHandlerConflictLogTest {
  @Test void conflictsLogOnlyCodesAndCorrelation() {
    var logger = (Logger) LoggerFactory.getLogger(ProblemHandler.class);
    var logs = new ListAppender<ILoggingEvent>();
    logs.start();
    logger.addAppender(logs);
    try {
      var request = new MockHttpServletRequest();
      request.setAttribute(RequestObservabilityFilter.CORRELATION_ATTRIBUTE, "corr-1");
      var handler = new ProblemHandler();
      handler.governanceConflict(new GovernanceService.Conflict("SEM_ASSESS_BINDING_STALE", "PUBLISHED_DEFINITION_DIFFERS"), request);
      handler.conflict(new ArtifactService.Conflict("DT-VERSION"), request);
      handler.conflict(new ArtifactService.Conflict("valore riservato"), request);
      assertThat(ProblemHandler.rowConflict(new RowModelRemote.Stale()).getStatusCode().value()).isEqualTo(409);
      assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
          "semantic conflict code=SEM_ASSESS_BINDING_STALE reason=PUBLISHED_DEFINITION_DIFFERS correlationId=corr-1",
          "semantic conflict code=DT-VERSION reason=- correlationId=corr-1",
          "semantic conflict code=UNCODED reason=- correlationId=corr-1",
          "semantic conflict kind=Stale correlationId=null");
    } finally {
      logger.detachAppender(logs);
    }
  }
}

package it.comune.trieste.ouf.semantic.application;

import static it.comune.trieste.ouf.semantic.application.RowModelCatalog.*;

import it.comune.trieste.ouf.semantic.adapters.discovery.OntopiaMirrorProvider;
import it.comune.trieste.ouf.semantic.ports.RowModelGateway;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.time.*;

/** Driven only by the catalog scheduler, after admission. Never owns the serving state. */
final class OntopiaPublicationWorker {
  enum Phase { PENDING, WAITING_FOR_FRAME, WAITING_FOR_ACK, FOLLOWING, PREPARING, PUBLISHING,
               PAUSED, REJECTED, PUBLISHED }

  private final LiveCatalog live;
  private final OntopiaPublication publisher;
  private final OntopiaMirrorProvider discovery;
  private final RowModelCatalogAttempts loads;
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(OntopiaPublicationWorker.class);
  private volatile Phase phase = Phase.PENDING;
  private volatile String cause;
  String cause() { return phase == Phase.REJECTED || phase == Phase.PAUSED ? cause : null; }

  private void failed(Throwable failure) {
    cause = RowModelFailure.code(failure);
    log.warn("OntoPiA publication not ready cause={} next={}",cause,next);
  }
  private Instant next = Instant.EPOCH;
  private int storageFailures;

  OntopiaPublicationWorker(LiveCatalog live, RowModelCatalogAttempts loads, OntopiaMirrorProvider discovery) {
    this.live = live;
    this.publisher = live.publisher;
    this.discovery = discovery;
    this.loads = loads;
  }

  Phase phase() { return phase; }

  Release advance(RowModelCatalog catalog, Release ready) {
    try {
      switch (phase) {
        case PUBLISHED -> { return ready; }
        case REJECTED, PAUSED -> { if (loads.now().isBefore(next)) return ready; }
        case WAITING_FOR_ACK -> { if (live.latest().pending()) return ready; }
        case PENDING, FOLLOWING, WAITING_FOR_FRAME -> { }
        case PREPARING, PUBLISHING -> { return ready; }
      }
      cause = null;
      // A successor may start before D-141 activation. Reserve only after binding its frame.
      long generation = publisher.checkFrame();
      var identity = publisher.identity();
      var budget = loads.publication(identity, generation);
      var ticket = budget.begin(identity);
      storageFailures = 0;
      return run(catalog, ready, budget, ticket, generation);
    } catch (Rejected refused) {
      next = refused.next;
      phase = Phase.REJECTED;
    } catch (Temporary busy) {
      next = busy.next;
      phase = next.equals(Instant.EPOCH) ? Phase.FOLLOWING : Phase.PAUSED;
    } catch (ArtifactService.Conflict denied) {
      next = RowModelCatalogAttempts.retryAt(loads.now(), RowModelFailure.DELAYS.length);
      phase = DiscoveryFrame.DENIED.equals(denied.getMessage()) ? Phase.WAITING_FOR_FRAME : Phase.REJECTED;
    } catch (RuntimeException unavailable) {
      // The store itself is unreachable. Leave any outstanding durable lease intact.
      boolean temporary = RowModelFailure.temporaryDatabase(unavailable);
      storageFailures = temporary ? Math.min(storageFailures + 1, RowModelFailure.DELAYS.length)
          : RowModelFailure.DELAYS.length;
      next = RowModelCatalogAttempts.retryAt(loads.now(), storageFailures);
      failed(unavailable);
      phase = temporary ? Phase.PAUSED : Phase.REJECTED;
    }
    return ready;
  }

  private Release run(RowModelCatalog catalog, Release ready, RowModelCatalogAttempts budget,
                      RowModelCatalogAttempts.Attempt ticket, long generation) {
    try {
      var head = live.latest();
      boolean staged = catalog.staging(ready);
      if (head.pending() && !staged) return waitFor(budget, ticket, ready, Phase.WAITING_FOR_ACK);
      if (staged ? !catalog.matchesStage(head) : head.previous() == null || head.previous().epoch() != ready.pins().epoch()
          || head.set() != null && !head.set().equals(ready.view().catalog().publicationSetId()))
        return waitFor(budget, ticket, ready, Phase.FOLLOWING);
      phase = Phase.PREPARING;
      var plan = publisher.prepare(ready.installed(), head, discovery);
      if (plan == null) {
        if (staged) {
          var result = catalog.admitStage(budget, ticket, ready, head);
          phase = Phase.PUBLISHED;
          return result;
        }
        budget.publish(ticket, () -> {
          live.fence(head);
          if (publisher.checkFrame() != generation) throw new ArtifactService.Conflict(DiscoveryFrame.DENIED);
        });
        phase = Phase.PUBLISHED;
        return ready;
      }
      if (plan.generation() != generation) return waitFor(budget, ticket, ready, Phase.WAITING_FOR_FRAME);
      phase = Phase.PUBLISHING;
      var result = catalog.publish(budget, ticket, ready, head, plan);
      phase = Phase.PUBLISHED;
      return result;
    } catch (IOException | RuntimeException failure) {
      if (failure instanceof ArtifactService.Conflict && DiscoveryFrame.DENIED.equals(failure.getMessage()))
        return waitFor(budget, ticket, ready, Phase.WAITING_FOR_FRAME);
      boolean transientFailure = failure instanceof Temporary || failure instanceof NoSuchFileException
          || failure instanceof RowModelGateway.Unavailable || RowModelFailure.transientDatabase(failure);
      if (failure instanceof RowModelGateway.Unavailable gateway)
        next = budget.failed(ticket, null, loads.now().plus(gateway.retryAfter));
      else if (failure instanceof Temporary wait && !wait.next.equals(Instant.EPOCH))
        next = budget.failed(ticket, null, wait.next);
      else next = budget.failed(ticket, transientFailure ? null : rejection(failure));
      failed(failure);
      phase = transientFailure ? Phase.PAUSED : Phase.REJECTED;
      return ready;
    }
  }

  private Release waitFor(RowModelCatalogAttempts budget, RowModelCatalogAttempts.Attempt ticket, Release ready, Phase wait) {
    budget.withdraw(ticket);
    phase = wait;
    return ready;
  }

  private static String rejection(Exception failure) {
    return switch (failure.getMessage()) {
      case "ONTOPIA_SCOPE_CHANGED", "ONTOPIA_SUPERSEDED", "ONTOPIA_EMPTY_SCOPE",
           "ONTOPIA_NOT_VERIFIED", "ONTOPIA_PIN_CHANGED", "ONTOPIA_REMOVAL_UNPROVEN", "ONTOPIA_ABNORMAL_LOSS", "ONTOPIA_AMBIGUOUS_IDENTITY" -> failure.getMessage();
      case null, default -> "ONTOPIA_REJECTED";
    };
  }
}

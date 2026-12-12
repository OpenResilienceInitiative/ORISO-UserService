package de.caritas.cob.userservice.api.workflow.supervisionretention.service;

import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Database steps of the supervision retention job (#1117), each in its own transaction.
 *
 * <p>Kept apart from {@link SupervisionRetentionService} so a row delete runs in its own
 * transaction after the side room purge has succeeded, never around the Synapse call. {@code
 * REQUIRES_NEW} enforces that regardless of the caller, as {@code TeamDiscussionPurgeWriter} does.
 */
@Component
@RequiredArgsConstructor
public class SupervisionRetentionWriter {

  /** A session in one of these states has ended: the case is done, archived or rejected. */
  static final List<SessionStatus> ENDED =
      List.of(SessionStatus.DONE, SessionStatus.IN_ARCHIVE, SessionStatus.REJECTED);

  private final @NonNull SessionSupervisorRepository repository;

  /**
   * Stamps the rows of newly ended sessions with {@code seenAt}, and clears the stamp of rows whose
   * session runs again. The session records no archive date, so the first nightly run that sees the
   * session ended starts the period: at most one day later than the actual end. Dearchiving clears
   * the stamp at once ({@code SessionArchiveService}), so a case reopened and ended again between
   * two runs does not keep its older stamp.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void recordSessionEnds(LocalDateTime seenAt) {
    repository.clearSessionEndSeen(ENDED);
    repository.markSessionEndSeen(ENDED, seenAt);
  }

  /** Deletes the given supervision rows, with their notes. */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void deleteRows(Collection<Long> ids) {
    repository.deleteAllByIdInBatch(ids);
  }
}

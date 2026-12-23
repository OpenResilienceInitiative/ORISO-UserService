package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.SessionDataRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.SessionTopicRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.service.TeamDiscussionPurgeService;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Slf4j
@RequiredArgsConstructor
abstract class DeleteRoomsAndSessionAction {

  protected final @NonNull SessionRepository sessionRepository;
  protected final @NonNull SessionDataRepository sessionDataRepository;
  protected final @NonNull CaseHandoverRequestRepository caseHandoverRequestRepository;
  protected final @NonNull SessionSupervisorRepository sessionSupervisorRepository;
  protected final @NonNull SessionTopicRepository sessionTopicRepository;
  protected final @NonNull TeamDiscussionRepository teamDiscussionRepository;
  protected final @NonNull TeamDiscussionPurgeService teamDiscussionPurgeService;
  protected final @NonNull CallIdentityErasure callIdentityErasure;
  protected final @NonNull MatrixSynapseService matrixSynapseService;

  void deleteSessionData(Session session, List<DeletionWorkflowError> workflowErrors) {
    try {
      var sessionData = this.sessionDataRepository.findBySessionId(session.getId());
      this.sessionDataRepository.deleteAll(sessionData);
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      workflowErrors.add(
          DeletionWorkflowError.builder()
              .deletionSourceType(ASKER)
              .deletionTargetType(DeletionTargetType.DATABASE)
              .identifier(String.valueOf(session.getId()))
              .reason("Unable to delete session data from session")
              .timestamp(nowInUtc())
              .build());
    }
  }

  void deleteCaseHandoverRequests(Session session, List<DeletionWorkflowError> workflowErrors) {
    try {
      this.caseHandoverRequestRepository.deleteAllBySessionId(session.getId());
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      workflowErrors.add(
          DeletionWorkflowError.builder()
              .deletionSourceType(ASKER)
              .deletionTargetType(DeletionTargetType.DATABASE)
              .identifier(String.valueOf(session.getId()))
              .reason("Unable to delete case handover requests for session")
              .timestamp(nowInUtc())
              .build());
    }
  }

  /**
   * ADR-049: a supervision room quotes the chat, so it goes with the session. Rows of removed
   * supervisors count too. The rows are the only record of the rooms: they, and the session, stay
   * until every room is gone.
   *
   * @return whether the rooms are gone; otherwise the session must stay for the next run
   */
  boolean deleteSessionSupervisors(Session session, List<DeletionWorkflowError> workflowErrors) {
    if (!purgeSupervisionRooms(session)) {
      workflowErrors.add(
          DeletionWorkflowError.builder()
              .deletionSourceType(ASKER)
              .deletionTargetType(DeletionTargetType.USER_CONTENT)
              .identifier(String.valueOf(session.getId()))
              .reason("Unable to purge supervision Matrix room for session")
              .timestamp(nowInUtc())
              .build());
      return false;
    }
    try {
      this.sessionSupervisorRepository.deleteAllBySessionId(session.getId());
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      workflowErrors.add(
          DeletionWorkflowError.builder()
              .deletionSourceType(ASKER)
              .deletionTargetType(DeletionTargetType.DATABASE)
              .identifier(String.valueOf(session.getId()))
              .reason("Unable to delete supervisors for session")
              .timestamp(nowInUtc())
              .build());
    }
    return true;
  }

  private boolean purgeSupervisionRooms(Session session) {
    try {
      return this.sessionSupervisorRepository.findBySessionId(session.getId()).stream()
          .map(SessionSupervisor::getMatrixRoomId)
          // Rows older than ADR-008 name the client room, which the caller decides about.
          .filter(roomId -> isNotBlank(roomId) && !roomId.equals(session.getMatrixRoomId()))
          .distinct()
          // Every room is tried: one that cannot be purged must not keep the others readable.
          .map(this::purgeSupervisionRoom)
          .toList()
          .stream()
          .allMatch(Boolean::booleanValue);
    } catch (RuntimeException e) {
      log.error("UserService delete workflow error: ", e);
      return false;
    }
  }

  private boolean purgeSupervisionRoom(String roomId) {
    try {
      return this.matrixSynapseService.purgeRoom(roomId);
    } catch (RuntimeException e) {
      log.error("UserService delete workflow error: ", e);
      return false;
    }
  }

  void deleteSessionTopics(Session session, List<DeletionWorkflowError> workflowErrors) {
    try {
      this.sessionTopicRepository.deleteAllBySessionId(session.getId());
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      workflowErrors.add(
          DeletionWorkflowError.builder()
              .deletionSourceType(ASKER)
              .deletionTargetType(DeletionTargetType.DATABASE)
              .identifier(String.valueOf(session.getId()))
              .reason("Unable to delete topics for session")
              .timestamp(nowInUtc())
              .build());
    }
  }

  /**
   * Removes the team discussion attached to the session, Matrix room included (#1118). The lookup
   * failing is reported as a database error; purge failures are reported by {@link
   * TeamDiscussionPurgeService} itself.
   */
  void deleteTeamDiscussion(Session session, List<DeletionWorkflowError> workflowErrors) {
    try {
      this.teamDiscussionRepository
          .findBySessionId(session.getId())
          .ifPresent(
              discussion -> this.teamDiscussionPurgeService.purge(discussion, workflowErrors));
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      workflowErrors.add(
          DeletionWorkflowError.builder()
              .deletionSourceType(ASKER)
              .deletionTargetType(DeletionTargetType.DATABASE)
              .identifier(String.valueOf(session.getId()))
              .reason("Unable to delete team discussion for session")
              .timestamp(nowInUtc())
              .build());
    }
  }

  /**
   * #1627: the call observations and ends of the session have no foreign key on it and would
   * otherwise stay until the call retention; its call bindings go with the session row.
   *
   * <p>The delete joins the caller's transaction, so the observations go with the session or stay
   * with it. A failed delete marks that transaction rollback-only: inside one, the failure is
   * rethrown, so the caller's transaction rolls back as a whole (session and observations stay for
   * the next run) and its own error handling applies, instead of the commit failing later with an
   * UnexpectedRollbackException. Without a transaction, the failure is recorded and the session
   * stays.
   *
   * @return whether they were deleted. Otherwise the session must stay: once its row is gone, no
   *     later run finds them by it. The failure counts as uncleared user content, so the account
   *     row stays as well and the next run retries.
   */
  boolean deleteCallObservations(Session session, List<DeletionWorkflowError> workflowErrors) {
    try {
      this.callIdentityErasure.eraseSessionCalls(List.of(session.getId()));
      return true;
    } catch (RuntimeException e) {
      if (TransactionSynchronizationManager.isActualTransactionActive()) {
        throw e;
      }
      log.error("UserService delete workflow error: ", e);
      workflowErrors.add(
          DeletionWorkflowError.builder()
              .deletionSourceType(ASKER)
              .deletionTargetType(DeletionTargetType.USER_CONTENT)
              .identifier(String.valueOf(session.getId()))
              .reason("Unable to delete call observations for session")
              .timestamp(nowInUtc())
              .build());
      return false;
    }
  }

  protected boolean deleteSession(Session session, List<DeletionWorkflowError> workflowErrors) {
    try {
      this.sessionRepository.delete(session);
      return true;
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      workflowErrors.add(
          DeletionWorkflowError.builder()
              .deletionSourceType(ASKER)
              .deletionTargetType(DeletionTargetType.DATABASE)
              .identifier(String.valueOf(session.getId()))
              .reason("Unable to delete session")
              .timestamp(nowInUtc())
              .build());
      return false;
    }
  }

  boolean performSessionDeletion(Session session, List<DeletionWorkflowError> workflowErrors) {
    return performSessionDeletion(session, workflowErrors, false);
  }

  /**
   * @param keepSessionOnChildFailure when true, a failed child step leaves the session row in
   *     place, so a later run can retry the cleanup
   * @return whether the session row was deleted
   */
  boolean performSessionDeletion(
      Session session,
      List<DeletionWorkflowError> workflowErrors,
      boolean keepSessionOnChildFailure) {

    int errorsBefore = workflowErrors.size();
    deleteSessionData(session, workflowErrors);
    boolean supervisionGone = deleteSessionSupervisors(session, workflowErrors);
    deleteSessionTopics(session, workflowErrors);
    deleteCaseHandoverRequests(session, workflowErrors);
    deleteTeamDiscussion(session, workflowErrors);
    if (!supervisionGone
        || !deleteCallObservations(session, workflowErrors)
        || (keepSessionOnChildFailure && workflowErrors.size() > errorsBefore)) {
      return false;
    }
    return deleteSession(session, workflowErrors);
  }
}

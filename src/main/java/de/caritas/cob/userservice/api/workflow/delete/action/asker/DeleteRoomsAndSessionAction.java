package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.SessionDataRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionTopicRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.service.SupervisionRoomPurge;
import de.caritas.cob.userservice.api.workflow.delete.service.TeamDiscussionPurgeService;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RequiredArgsConstructor
abstract class DeleteRoomsAndSessionAction {

  protected final @NonNull SessionRepository sessionRepository;
  protected final @NonNull SessionDataRepository sessionDataRepository;
  protected final @NonNull CaseHandoverRequestRepository caseHandoverRequestRepository;
  protected final @NonNull SupervisionRoomPurge supervisionRoomPurge;
  protected final @NonNull SessionTopicRepository sessionTopicRepository;
  protected final @NonNull TeamDiscussionRepository teamDiscussionRepository;
  protected final @NonNull TeamDiscussionPurgeService teamDiscussionPurgeService;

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
   * Deletes the session's supervision with it, side room included (#1117): the room is purged on
   * Synapse first, the rows go only once the purge is complete.
   *
   * @return false while a side room is not purged yet or the rows could not be deleted; the session
   *     must then be kept, whatever the caller's policy for other child steps
   */
  boolean deleteSessionSupervisors(Session session, List<DeletionWorkflowError> workflowErrors) {
    try {
      return this.supervisionRoomPurge.purgeForSession(session, workflowErrors);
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
   *     place, so a later run can retry the cleanup. A supervision that is not deleted yet always
   *     keeps the session row.
   * @return whether the session row was deleted
   */
  boolean performSessionDeletion(
      Session session,
      List<DeletionWorkflowError> workflowErrors,
      boolean keepSessionOnChildFailure) {

    int errorsBefore = workflowErrors.size();
    // #1117: first, as the step most likely to need a retry (Synapse still purging a side room).
    // Until it is done nothing else of the session is touched, and the session row is never
    // deleted while supervision rows, the only pointer to a side room, are kept.
    if (!deleteSessionSupervisors(session, workflowErrors)) {
      return false;
    }
    deleteSessionData(session, workflowErrors);
    deleteSessionTopics(session, workflowErrors);
    deleteCaseHandoverRequests(session, workflowErrors);
    deleteTeamDiscussion(session, workflowErrors);
    if (keepSessionOnChildFailure && workflowErrors.size() > errorsBefore) {
      return false;
    }
    return deleteSession(session, workflowErrors);
  }
}

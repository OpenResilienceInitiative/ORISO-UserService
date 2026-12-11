package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.SessionDataRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.SessionTopicRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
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
  protected final @NonNull SessionSupervisorRepository sessionSupervisorRepository;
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

  void deleteSessionSupervisors(Session session, List<DeletionWorkflowError> workflowErrors) {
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
   *     place, so a later run can retry the cleanup
   * @return whether the session row was deleted
   */
  boolean performSessionDeletion(
      Session session,
      List<DeletionWorkflowError> workflowErrors,
      boolean keepSessionOnChildFailure) {

    int errorsBefore = workflowErrors.size();
    deleteSessionData(session, workflowErrors);
    deleteSessionSupervisors(session, workflowErrors);
    deleteSessionTopics(session, workflowErrors);
    deleteCaseHandoverRequests(session, workflowErrors);
    // The team discussion purge cannot be rolled back (Matrix room, own transaction): skip it
    // when an earlier step failed and the session is kept for a retry.
    if (keepSessionOnChildFailure && workflowErrors.size() > errorsBefore) {
      return false;
    }
    deleteTeamDiscussion(session, workflowErrors);
    if (keepSessionOnChildFailure && workflowErrors.size() > errorsBefore) {
      return false;
    }
    return deleteSession(session, workflowErrors);
  }
}

package de.caritas.cob.userservice.api.facade.assignsession;

import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.facade.EmailNotificationFacade;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.SessionAssignmentChatGateway;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.SessionOwnerLock;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.List;
import java.util.Objects;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Facade to encapsulate the steps for accepting an enquiry and/or assigning a session to a
 * consultant.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class AssignSessionFacade {

  private final @NonNull SessionService sessionService;
  private final @NonNull SessionAssignmentChatGateway sessionAssignmentChatGateway;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull EmailNotificationFacade emailNotificationFacade;
  private final @NonNull SessionToConsultantVerifier sessionToConsultantVerifier;
  private final @NonNull UnauthorizedMembersProvider unauthorizedMembersProvider;

  /**
   * ADR-008 "Supervision (auto-assigned)": a case that changes hands must pick up the NEW
   * counsellor's standing supervisor. Until now only the enquiry-accept path did, so every
   * reassignment silently left the case unsupervised.
   */
  private final @NonNull SessionSupervisorFacade sessionSupervisorFacade;

  /** FE#2494 *4: Teamberatung colleagues kept in the room read, only the new owner writes. */
  private final @NonNull de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService
      teamSessionReadOnly;

  /**
   * ORISO-Frontend#2934: the advice seeker is told when an in-progress case changes counsellor,
   * with the same card and event as a takeover.
   */
  private final @NonNull CaseHandoverService caseHandoverService;

  private final @NonNull SessionOwnerLock ownerWrites;

  /**
   * Assigns the given {@link Session} session to the given {@link Consultant}. Removes consultants
   * from the Matrix room when they no longer have the right to view this session.
   */
  public void assignSession(
      Session session, Consultant consultantToAssign, Consultant authConsultant) {
    var consultantSessionDTO =
        ConsultantSessionDTO.builder().consultant(consultantToAssign).session(session).build();
    sessionToConsultantVerifier.verifyPreconditionsForAssignment(consultantSessionDTO);

    var promote = sessionAssignmentChatGateway.prepareAssignment(session, consultantToAssign);
    var initialStatus = session.getStatus();
    boolean acceptsEnquiry = initialStatus == SessionStatus.NEW;
    Consultant previousOwner = session.getConsultant();
    var assignment =
        sessionService.updateConsultantAndStatusForSession(
            session,
            consultantToAssign,
            acceptsEnquiry ? SessionStatus.IN_PROGRESS : initialStatus);
    if (!ownerWrites.runIfCurrent(session, promote)) {
      // Compensation itself checks the ownership revision. Never undo a subsequent handover.
      sessionService.compensateConsultantAssignment(
          session.getId(), assignment, previousOwner, initialStatus, false);
      throw new InternalServerErrorException("Could not complete the room assignment");
    }
    removeUnauthorizedMembersFromGroups(session, consultantToAssign, authConsultant);
    if (!authenticatedUser.isAdviceSeeker()) {
      sendEmailForConsultantChange(session, consultantToAssign);
    }
    // The case now belongs to consultantToAssign, so layer their standing supervision on top.
    // Never throws (see the facade's contract): a supervision problem must degrade to "this case
    // is unsupervised", never to "the reassignment failed". This method is not transactional, so
    // the direct call is safe here — the handover paths need an after-commit hook instead.
    sessionSupervisorFacade.attachStandingSupervisorIfAssigned(session.getId(), consultantToAssign);
    // FE#2494 *4: accepting an enquiry makes the team colleagues readers. A reassignment keeps the
    // case as it is: only a case that is already read-only is enforced again for the new owner.
    if (acceptsEnquiry) {
      teamSessionReadOnly.enforceAfterCommit(session.getId());
    } else {
      teamSessionReadOnly.reenforceAfterCommitIfMarked(session.getId());
    }
    if (changesOwnerOfCaseInProgress(acceptsEnquiry, previousOwner, consultantToAssign)) {
      caseHandoverService.notifyClientOfReassignment(session, consultantToAssign);
    }
  }

  /** A first assignment of an enquiry is not a change, and neither is the same owner again. */
  private static boolean changesOwnerOfCaseInProgress(
      boolean acceptsEnquiry, Consultant previousOwner, Consultant newOwner) {
    return !acceptsEnquiry
        && previousOwner != null
        && previousOwner.getId() != null
        && !Objects.equals(previousOwner.getId(), newOwner.getId());
  }

  private void removeUnauthorizedMembersFromGroups(
      Session session, Consultant consultant, Consultant consultantToKeep) {
    var memberIds = sessionAssignmentChatGateway.findMemberIds(session.getMatrixRoomId());
    removeUnauthorizedMembersFromGroup(session, consultant, memberIds, consultantToKeep);
  }

  private void removeUnauthorizedMembersFromGroup(
      Session session, Consultant consultant, List<String> memberIds, Consultant consultantToKeep) {
    var consultantsToRemove =
        unauthorizedMembersProvider.obtainConsultantsToRemove(
            session.getMatrixRoomId(), session, consultant, memberIds, consultantToKeep);

    sessionAssignmentChatGateway.removeConsultants(session, consultant, consultantsToRemove);
  }

  private void sendEmailForConsultantChange(Session session, Consultant consultant) {
    if (!authenticatedUser.getUserId().equals(consultant.getId())) {
      emailNotificationFacade.sendAssignEnquiryEmailNotification(
          session,
          consultant,
          authenticatedUser.getUserId(),
          session.getUser().getUsername(),
          TenantContext.getCurrentTenantData());
    }
  }
}

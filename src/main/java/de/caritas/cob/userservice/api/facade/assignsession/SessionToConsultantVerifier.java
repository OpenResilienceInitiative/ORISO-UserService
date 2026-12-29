package de.caritas.cob.userservice.api.facade.assignsession;

import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.service.LogService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Verifier class to check input {@link Session} and {@link Consultant} data to be valid for session
 * assignments.
 */
@Service
@RequiredArgsConstructor
public class SessionToConsultantVerifier {

  private final @NonNull SessionToConsultantConditionProvider conditionProvider;
  private final @NonNull MembersOnlyChatAccess membersOnlyChatAccess;

  /** verifies if {@link Session} is not already in progress. */
  public void verifySessionIsNotInProgress(ConsultantSessionDTO consultantSessionDTO) {
    membersOnlyChatAccess.requireAccess(
        consultantSessionDTO.getSession(), consultantSessionDTO.getConsultant());
    if (this.conditionProvider.isSessionInProgress(consultantSessionDTO.getSession())) {
      var message =
          String.format(
              "Session %s is already assigned to a consultant and cannot be accepted by consultant %s.",
              consultantSessionDTO.getSession().getId().toString(),
              consultantSessionDTO.getConsultant().getId());

      throw new ConflictException(message, LogService::logAssignSessionFacadeWarning);
    }
  }

  /** verifies necessary input data of {@link Session} and {@link Consultant}. */
  public void verifyPreconditionsForAssignment(
      ConsultantSessionDTO consultantSessionDTO, boolean skipSameConsultantAssignmentVerification) {
    if (consultantSessionDTO.getSession().getStatus() == Session.SessionStatus.REJECTED) {
      throw new ConflictException("Rejected enquiry cannot be assigned");
    }
    // A members-only chat is handed to nobody who is not in it: assigning its case would invite
    // the colleague into the room and take the others out.
    membersOnlyChatAccess.requireAccess(
        consultantSessionDTO.getSession(), consultantSessionDTO.getConsultant());
    // Not even to a participant: the assignment would take every other selected colleague out of
    // the room. The case follows the chat's own ownership transfer, removal and leave.
    if (membersOnlyChatAccess.concerns(consultantSessionDTO.getSession())) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.MEMBERS_ONLY_CHAT_STOP_REQUIRED, HttpStatus.CONFLICT);
    }
    verifyIfSessionIsAlreadyAssignedToConsultant(
        consultantSessionDTO, skipSameConsultantAssignmentVerification);

    if (REGISTERED.equals(consultantSessionDTO.getSession().getRegistrationType())) {
      verifyIfConsultantIsAssignedToAgencyOrTopic(consultantSessionDTO);
    }
    if (ANONYMOUS.equals(consultantSessionDTO.getSession().getRegistrationType())) {
      verifyIfConsultantHasConsultingTypeOfSession(consultantSessionDTO);
    }
  }

  public void verifyPreconditionsForAssignment(ConsultantSessionDTO consultantSessionDTO) {
    verifyPreconditionsForAssignment(consultantSessionDTO, false);
  }

  private void verifyIfSessionIsAlreadyAssignedToConsultant(
      ConsultantSessionDTO consultantSessionDTO, boolean skipSameConsultantAssignmentVerification) {

    if (this.conditionProvider.hasSessionNoConsultant(consultantSessionDTO.getSession())) {
      return;
    }

    if (this.conditionProvider.isNewSession(consultantSessionDTO.getSession())) {
      var message =
          String.format(
              "Session %s is already assigned to a consultant and cannot be accepted by consultant %s.",
              consultantSessionDTO.getSession().getId().toString(),
              consultantSessionDTO.getConsultant().getId());

      throw new ConflictException(message, LogService::logAssignSessionFacadeWarning);
    }

    if (!skipSameConsultantAssignmentVerification
        && this.conditionProvider.isSessionAlreadyAssignedToConsultant(
            consultantSessionDTO.getConsultant(), consultantSessionDTO.getSession())) {
      var message =
          String.format(
              "Session %s is already assigned to this consultant. Assignment to consultant %s is not possible.",
              consultantSessionDTO.getSession().getId().toString(),
              consultantSessionDTO.getConsultant().getId());

      throw new ConflictException(message, LogService::logAssignSessionFacadeWarning);
    }
  }

  private void verifyIfConsultantIsAssignedToAgencyOrTopic(
      ConsultantSessionDTO consultantSessionDTO) {
    var consultant = consultantSessionDTO.getConsultant();
    var session = consultantSessionDTO.getSession();

    if (!this.conditionProvider.isSessionsAgencyNotAvailableInConsultantAgencies(
        consultant, session)) {
      return;
    }

    // Only an anonymous-style enquiry is offered by topic across centres. An ordinary enquiry
    // stays with its centre until it is accepted (#1050); once in progress, a colleague with the
    // topic may take it over as before.
    if ((session.isAnonymousStyle() || this.conditionProvider.isSessionInProgress(session))
        && this.conditionProvider.isConsultantAssignedToSessionTopic(consultant, session)) {
      return;
    }

    var message =
        String.format(
            "Neither agency %s nor the main topic of session %s is assigned to consultant %s.",
            String.valueOf(session.getAgencyId()),
            String.valueOf(session.getId()),
            consultant.getId());

    throw new ForbiddenException(message, LogService::logAssignSessionFacadeWarning);
  }

  private void verifyIfConsultantHasConsultingTypeOfSession(
      ConsultantSessionDTO consultantSessionDTO) {
    if (this.conditionProvider.isSessionsConsultingTypeNotAvailableForConsultant(
        consultantSessionDTO.getConsultant(), consultantSessionDTO.getSession())) {
      var message =
          String.format(
              "Consulting type %s of session %s is not available for consultant %s.",
              consultantSessionDTO.getSession().getConsultingTypeId(),
              consultantSessionDTO.getSession().getId().toString(),
              consultantSessionDTO.getConsultant().getId());

      throw new ForbiddenException(message, LogService::logAssignSessionFacadeWarning);
    }
  }
}

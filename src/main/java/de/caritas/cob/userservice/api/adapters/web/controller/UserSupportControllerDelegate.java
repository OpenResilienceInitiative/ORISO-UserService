package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.adapters.web.dto.ReassignmentNotificationDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDataDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.facade.EmailNotificationFacade;
import de.caritas.cob.userservice.api.service.ConsultantImportService;
import de.caritas.cob.userservice.api.service.SessionDataService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.tenant.ServingTenant;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class UserSupportControllerDelegate {

  private final @NonNull SessionService sessionService;
  private final @NonNull ConsultantImportService consultantImportService;
  private final @NonNull EmailNotificationFacade emailNotificationFacade;
  private final @NonNull SessionDataService sessionDataService;
  private final @NonNull ServingTenant servingTenant;

  ResponseEntity<Void> importConsultants() {
    consultantImportService.startImport();
    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> sendReassignmentNotification(
      ReassignmentNotificationDTO reassignmentNotificationDTO) {
    return servingTenant.supply(
        tenantOfConversation(reassignmentNotificationDTO.getMatrixRoomId()),
        () -> notifyAboutReassignment(reassignmentNotificationDTO));
  }

  /**
   * An advice seeker may confirm in a conversation at another Träger than their own
   * (ORISO-Frontend#3066); its mails are that Träger's. Read as the caller, so only a conversation
   * they may see counts.
   */
  private Long tenantOfConversation(String matrixRoomId) {
    try {
      var session = sessionService.getSessionByMatrixRoomId(matrixRoomId);
      return session == null ? null : session.getTenantId();
    } catch (NotFoundException notVisible) {
      return null;
    }
  }

  private ResponseEntity<Void> notifyAboutReassignment(
      ReassignmentNotificationDTO reassignmentNotificationDTO) {
    if (isTrue(reassignmentNotificationDTO.getIsConfirmed())) {
      emailNotificationFacade.sendReassignConfirmationNotification(
          reassignmentNotificationDTO, TenantContext.getCurrentTenantData());
    } else {
      emailNotificationFacade.sendReassignRequestNotification(
          reassignmentNotificationDTO.getMatrixRoomId(), TenantContext.getCurrentTenantData());
    }

    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> updateSessionData(Long sessionId, SessionDataDTO sessionDataDTO) {
    sessionDataService.saveSessionData(sessionId, sessionDataDTO);
    return new ResponseEntity<>(HttpStatus.OK);
  }
}

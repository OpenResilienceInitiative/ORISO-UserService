package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import de.caritas.cob.userservice.api.adapters.web.dto.ReassignmentNotificationDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDataDTO;
import de.caritas.cob.userservice.api.facade.EmailNotificationFacade;
import de.caritas.cob.userservice.api.service.ConsultantImportService;
import de.caritas.cob.userservice.api.service.SessionDataService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.tenant.ServingTenant;
import de.caritas.cob.userservice.api.tenant.TenantData;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class UserSupportControllerDelegateTest {

  private static final String MATRIX_ROOM_ID = "!room-id:matrix.example";
  private static final String CONSULTANT_ID = "consultant-id";
  private static final String ASKER_ID = "asker-id";
  private static final UUID CONSULTANT_UUID =
      UUID.fromString("11111111-1111-1111-1111-111111111111");

  @Mock private SessionService sessionService;
  @Mock private ConsultantImportService consultantImportService;
  @Mock private EmailNotificationFacade emailNotificationFacade;
  @Mock private SessionDataService sessionDataService;
  @Mock private de.caritas.cob.userservice.api.admin.service.tenant.TenantService tenantService;

  private UserSupportControllerDelegate delegate;

  @org.junit.jupiter.api.BeforeEach
  void setUp() {
    delegate =
        new UserSupportControllerDelegate(
            sessionService,
            consultantImportService,
            emailNotificationFacade,
            sessionDataService,
            new ServingTenant(tenantService));
  }

  @Test
  void importConsultantsShouldStartImportAndReturnOk() {
    var response = delegate.importConsultants();

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(consultantImportService).startImport();
  }

  @Test
  void sendReassignmentNotificationShouldSendConfirmationWhenConfirmed() {
    var reassignmentNotification =
        new ReassignmentNotificationDTO(MATRIX_ROOM_ID, CONSULTANT_UUID)
            .fromConsultantName("Consultant")
            .isConfirmed(true);

    var response = delegate.sendReassignmentNotification(reassignmentNotification);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(emailNotificationFacade)
        .sendReassignConfirmationNotification(reassignmentNotification, null);
    verify(emailNotificationFacade, never())
        .sendReassignRequestNotification(any(), any(TenantData.class));
  }

  @Test
  void sendReassignmentNotificationShouldSendRequestWhenNotConfirmed() {
    var reassignmentNotification =
        new ReassignmentNotificationDTO(MATRIX_ROOM_ID, CONSULTANT_UUID).isConfirmed(false);

    var response = delegate.sendReassignmentNotification(reassignmentNotification);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(emailNotificationFacade).sendReassignRequestNotification(MATRIX_ROOM_ID, null);
    verify(emailNotificationFacade, never())
        .sendReassignConfirmationNotification(any(), any(TenantData.class));
  }

  @Test
  void sendReassignmentNotificationShouldSendRequestWhenConfirmationIsNull() {
    var reassignmentNotification = new ReassignmentNotificationDTO(MATRIX_ROOM_ID, CONSULTANT_UUID);

    var response = delegate.sendReassignmentNotification(reassignmentNotification);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(emailNotificationFacade).sendReassignRequestNotification(MATRIX_ROOM_ID, null);
    verify(emailNotificationFacade, never())
        .sendReassignConfirmationNotification(any(), any(TenantData.class));
  }

  /** ORISO-Frontend#3066: mails about a conversation are sent in the Träger it belongs to. */
  @Test
  void sendReassignmentNotificationShouldRunInTheTenantOfTheConversation() {
    var session = new de.caritas.cob.userservice.api.model.Session();
    session.setTenantId(8L);
    org.mockito.Mockito.lenient()
        .when(sessionService.getSessionByMatrixRoomId(MATRIX_ROOM_ID))
        .thenReturn(session);
    org.mockito.Mockito.lenient()
        .when(tenantService.getRestrictedTenantData(8L))
        .thenReturn(
            new de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO()
                .subdomain("other"));
    var notification =
        new ReassignmentNotificationDTO(MATRIX_ROOM_ID, CONSULTANT_UUID).isConfirmed(true);
    var used = org.mockito.ArgumentCaptor.forClass(TenantData.class);

    de.caritas.cob.userservice.api.tenant.TenantContext.setCurrentTenant(7L);
    try {
      delegate.sendReassignmentNotification(notification);
      assertThat(de.caritas.cob.userservice.api.tenant.TenantContext.getCurrentTenant())
          .isEqualTo(7L);
    } finally {
      de.caritas.cob.userservice.api.tenant.TenantContext.clear();
    }

    verify(emailNotificationFacade).sendReassignConfirmationNotification(any(), used.capture());
    assertThat(used.getValue().getTenantId()).isEqualTo(8L);
  }

  @Test
  void sendReassignmentNotificationShouldRestoreTheTenantWhenTheDispatchThrows() {
    var session = new de.caritas.cob.userservice.api.model.Session();
    session.setTenantId(8L);
    org.mockito.Mockito.when(sessionService.getSessionByMatrixRoomId(MATRIX_ROOM_ID))
        .thenReturn(session);
    org.mockito.Mockito.when(tenantService.getRestrictedTenantData(8L))
        .thenReturn(
            new de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO()
                .subdomain("other"));
    org.mockito.Mockito.doThrow(new IllegalStateException("mail"))
        .when(emailNotificationFacade)
        .sendReassignRequestNotification(any(), any(TenantData.class));
    var notification = new ReassignmentNotificationDTO(MATRIX_ROOM_ID, CONSULTANT_UUID);

    de.caritas.cob.userservice.api.tenant.TenantContext.setCurrentTenant(7L);
    try {
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> delegate.sendReassignmentNotification(notification))
          .isInstanceOf(IllegalStateException.class);
      assertThat(de.caritas.cob.userservice.api.tenant.TenantContext.getCurrentTenant())
          .isEqualTo(7L);
    } finally {
      de.caritas.cob.userservice.api.tenant.TenantContext.clear();
    }
  }

  @Test
  void updateSessionDataShouldSaveDataAndReturnOk() {
    var sessionData = new SessionDataDTO().age("17").state("8");

    var response = delegate.updateSessionData(1L, sessionData);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(sessionDataService).saveSessionData(1L, sessionData);
  }
}

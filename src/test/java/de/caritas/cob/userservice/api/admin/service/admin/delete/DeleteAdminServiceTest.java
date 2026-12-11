package de.caritas.cob.userservice.api.admin.service.admin.delete;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.port.out.AdminAgencyRepository;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.IdentityAccountRemover;
import de.caritas.cob.userservice.api.port.out.InviteEmailDeliveryRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class DeleteAdminServiceTest {

  private final String VALID_ADMIN_ID = "164be67d-4d1b-4d80-bb6b-0ee057a1c59e";

  @InjectMocks private DeleteAdminService deleteAdminService;
  @Mock private AdminRepository adminRepository;
  @Mock private AdminAgencyRepository adminAgencyRepository;
  @Mock private IdentityAccountRemover identityAccountRemover;
  @Mock private DeletionAuditService deletionAuditService;
  @Mock private InviteEmailDeliveryRepository inviteEmailDeliveryRepository;

  @Mock
  private de.caritas.cob.userservice.api.service.contactperson.ContactPersonReferences
      contactPersonReferences;

  /** ORISO-Admin#1534: a deleted agency admin is no longer anybody's contact person or deputy. */
  @Test
  void deleteAgencyAdmin_Should_removeTheAdminFromEveryContactPerson() {
    deleteAdminService.deleteAgencyAdmin(VALID_ADMIN_ID);

    verify(contactPersonReferences).forgetAdmin(VALID_ADMIN_ID);
  }

  /** ORISO-Admin#1534: a deleted tenant admin is no longer anybody's contact person or deputy. */
  @Test
  void deleteTenantAdmin_Should_removeTheAdminFromEveryContactPerson() {
    deleteAdminService.deleteTenantAdmin(VALID_ADMIN_ID);

    verify(contactPersonReferences).forgetAdmin(VALID_ADMIN_ID);
  }

  /** UserService#1026: the stored invite mails of a deleted admin do not outlive the account. */
  @Test
  void deleteAgencyAdmin_Should_removeTheStoredInviteMails_BeforeTheIdentityAccount() {
    deleteAdminService.deleteAgencyAdmin(VALID_ADMIN_ID);

    var order = inOrder(inviteEmailDeliveryRepository, identityAccountRemover);
    order.verify(inviteEmailDeliveryRepository).deleteByInviteAccountUserId(VALID_ADMIN_ID);
    order.verify(identityAccountRemover).deleteUser(VALID_ADMIN_ID);
  }

  /** The identity-provider call cannot be rolled back, so the local cleanup runs before it. */
  @Test
  void deleteTenantAdmin_Should_removeTheStoredInviteMails_BeforeTheIdentityAccount() {
    deleteAdminService.deleteTenantAdmin(VALID_ADMIN_ID);

    var order = inOrder(inviteEmailDeliveryRepository, identityAccountRemover);
    order.verify(inviteEmailDeliveryRepository).deleteByInviteAccountUserId(VALID_ADMIN_ID);
    order.verify(identityAccountRemover).deleteUser(VALID_ADMIN_ID);
  }

  /** A failed invite-mail cleanup stops the deletion before anything irreversible happens. */
  @Test
  void deleteAgencyAdmin_Should_StopBeforeTheIdentityAccount_When_TheInviteMailCleanupFails() {
    org.mockito.Mockito.doThrow(new IllegalStateException("db"))
        .when(inviteEmailDeliveryRepository)
        .deleteByInviteAccountUserId(VALID_ADMIN_ID);

    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalStateException.class, () -> deleteAdminService.deleteAgencyAdmin(VALID_ADMIN_ID));

    verify(identityAccountRemover, never()).deleteUser(any());
    verify(adminRepository, never()).deleteById(any());
    verify(contactPersonReferences, never()).forgetAdmin(any());
    verify(deletionAuditService, never()).recordAsCurrentActor(any(), any(), any(), any());
  }

  @Test
  void deleteTenantAdmin_Should_StopBeforeTheIdentityAccount_When_TheInviteMailCleanupFails() {
    org.mockito.Mockito.doThrow(new IllegalStateException("db"))
        .when(inviteEmailDeliveryRepository)
        .deleteByInviteAccountUserId(VALID_ADMIN_ID);

    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalStateException.class, () -> deleteAdminService.deleteTenantAdmin(VALID_ADMIN_ID));

    verify(identityAccountRemover, never()).deleteUser(any());
    verify(adminRepository, never()).deleteById(any());
    verify(contactPersonReferences, never()).forgetAdmin(any());
    verify(deletionAuditService, never()).recordAsCurrentActor(any(), any(), any(), any());
  }

  @Test
  public void deleteAgencyAdmin_Should_deleteAdminAndRelation_When_adminIdIsProvided() {
    // given
    // when
    deleteAdminService.deleteAgencyAdmin(VALID_ADMIN_ID);

    // then
    verify(adminAgencyRepository).deleteByAdminId(VALID_ADMIN_ID);
    verify(identityAccountRemover).deleteUser(VALID_ADMIN_ID);
    verify(adminRepository).deleteById(VALID_ADMIN_ID);
  }

  @Test
  void deleteAgencyAdmin_Should_LeaveAnExecutedDeletionLogEntry_AfterTheAdminIsGone() {
    when(adminRepository.findById(VALID_ADMIN_ID))
        .thenReturn(Optional.of(adminOfTenant(7L, Admin.AdminType.AGENCY)));

    deleteAdminService.deleteAgencyAdmin(VALID_ADMIN_ID);

    var order = inOrder(adminRepository, deletionAuditService);
    order.verify(adminRepository).deleteById(VALID_ADMIN_ID);
    order
        .verify(deletionAuditService)
        .recordAsCurrentActor(
            DeletionAuditTargetType.AGENCY_ADMIN,
            VALID_ADMIN_ID,
            7L,
            DeletionAuditOutcome.EXECUTED);
  }

  @Test
  void deleteTenantAdmin_Should_LeaveAnExecutedDeletionLogEntry_AfterTheAdminIsGone() {
    when(adminRepository.findById(VALID_ADMIN_ID))
        .thenReturn(Optional.of(adminOfTenant(3L, Admin.AdminType.TENANT)));

    deleteAdminService.deleteTenantAdmin(VALID_ADMIN_ID);

    var order = inOrder(adminRepository, deletionAuditService);
    order.verify(adminRepository).deleteById(VALID_ADMIN_ID);
    order
        .verify(deletionAuditService)
        .recordAsCurrentActor(
            DeletionAuditTargetType.TENANT_ADMIN,
            VALID_ADMIN_ID,
            3L,
            DeletionAuditOutcome.EXECUTED);
  }

  @Test
  void deleteTenantAdmin_Should_StillLogTheDeletion_When_TheAdminRowIsAlreadyUnknown() {
    deleteAdminService.deleteTenantAdmin(VALID_ADMIN_ID);

    verify(deletionAuditService)
        .recordAsCurrentActor(
            DeletionAuditTargetType.TENANT_ADMIN,
            VALID_ADMIN_ID,
            null,
            DeletionAuditOutcome.EXECUTED);
  }

  @Test
  void deleteAgencyAdmin_Should_NotLog_When_TheIdentityRemovalFails() {
    org.mockito.Mockito.doThrow(new IllegalStateException("keycloak"))
        .when(identityAccountRemover)
        .deleteUser(VALID_ADMIN_ID);

    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalStateException.class, () -> deleteAdminService.deleteAgencyAdmin(VALID_ADMIN_ID));

    verify(deletionAuditService, never()).recordAsCurrentActor(any(), any(), any(), any());
  }

  private static Admin adminOfTenant(Long tenantId, Admin.AdminType type) {
    var admin = new Admin();
    admin.setTenantId(tenantId);
    admin.setType(type);
    return admin;
  }
}

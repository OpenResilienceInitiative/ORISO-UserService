package de.caritas.cob.userservice.api.admin.service.admin.delete;

import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.port.out.AdminAgencyRepository;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.IdentityAccountRemover;
import de.caritas.cob.userservice.api.port.out.InviteEmailDeliveryRepository;
import de.caritas.cob.userservice.api.service.contactperson.ContactPersonReferences;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Deletes agency and tenant admins. Admins have no safeguarding window: the deletion is executed at
 * once, and leaves an {@code EXECUTED} entry in the deletion log. The row deletion and the
 * contact-person cleanup share one transaction; the identity-provider call cannot be rolled back.
 * The log entry is best effort and written only after that transaction commits (see {@link
 * DeletionAuditService}).
 *
 * <p>Only an existing admin of the addressed kind is deleted (#1481). The identity-provider account
 * is removed by id, and a counsellor, an advice seeker or an admin of the other kind has an id too:
 * for any of them the call answers 404 and touches nothing.
 */
@Service
@RequiredArgsConstructor
public class DeleteAdminService {

  private final @NonNull AdminRepository adminRepository;
  private final @NonNull AdminAgencyRepository adminAgencyRepository;
  private final @NonNull IdentityAccountRemover identityAccountRemover;
  private final @NonNull DeletionAuditService deletionAuditService;
  private final @NonNull ContactPersonReferences contactPersonReferences;
  private final @NonNull InviteEmailDeliveryRepository inviteEmailDeliveryRepository;

  @Transactional
  public void deleteAgencyAdmin(String adminId) {
    var tenantId = existingAdmin(adminId, Admin.AdminType.AGENCY).getTenantId();
    this.adminAgencyRepository.deleteByAdminId(adminId);
    forgetInviteMails(adminId);
    this.identityAccountRemover.deleteUser(adminId);
    this.adminRepository.deleteById(adminId);
    this.contactPersonReferences.forgetAdmin(adminId);
    logExecuted(DeletionAuditTargetType.AGENCY_ADMIN, adminId, tenantId);
  }

  @Transactional
  public void deleteTenantAdmin(String adminId) {
    var tenantId = existingAdmin(adminId, Admin.AdminType.TENANT).getTenantId();
    forgetInviteMails(adminId);
    this.identityAccountRemover.deleteUser(adminId);
    this.adminRepository.deleteById(adminId);
    this.contactPersonReferences.forgetAdmin(adminId);
    logExecuted(DeletionAuditTargetType.TENANT_ADMIN, adminId, tenantId);
  }

  /**
   * Deletes a read-only statistics account (ORISO-UserService#1666). Only an admin of exactly that
   * type is found here, so this path can never remove a Träger or Beratungsstelle admin.
   */
  @Transactional
  public void deleteStatisticsReader(String adminId) {
    var admin =
        this.adminRepository
            .findByIdAndType(adminId, Admin.AdminType.STATISTICS)
            .orElseThrow(
                () ->
                    new de.caritas.cob.userservice.api.exception.httpresponses.NoContentException(
                        "Statistics reader not found"));
    this.identityAccountRemover.deleteUser(adminId);
    this.adminRepository.deleteById(adminId);
    logExecuted(DeletionAuditTargetType.STATISTICS_READER, adminId, admin.getTenantId());
  }

  /**
   * The stored invite mails of the admin do not outlive the account (UserService#1026). Runs before
   * the identity-provider call, which cannot be rolled back.
   */
  private void forgetInviteMails(String adminId) {
    this.inviteEmailDeliveryRepository.deleteByInviteAccountUserId(adminId);
  }

  /** Read before the row is gone; only the tenant id is kept from it, no personal data. */
  private Admin existingAdmin(String adminId, Admin.AdminType type) {
    return this.adminRepository
        .findByIdAndType(adminId, type)
        .orElseThrow(
            () -> new NotFoundException(String.format("No %s admin with id %s", type, adminId)));
  }

  private void logExecuted(DeletionAuditTargetType type, String adminId, Long tenantId) {
    this.deletionAuditService.recordAsCurrentActor(
        type, adminId, tenantId, DeletionAuditOutcome.EXECUTED);
  }
}

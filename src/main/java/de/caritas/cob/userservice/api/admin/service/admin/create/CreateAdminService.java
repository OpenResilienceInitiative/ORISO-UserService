package de.caritas.cob.userservice.api.admin.service.admin.create;

import static de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason.ROLE_NOT_FOUND;
import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.apache.commons.lang3.Validate.notNull;

import com.google.common.collect.Lists;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAdminDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope.Target;
import de.caritas.cob.userservice.api.admin.service.consultant.validation.UserAccountInputValidator;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.IdentityAccountRemover;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityPasswordUpdater;
import de.caritas.cob.userservice.api.port.out.identity.CreatedIdentity;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole;
import de.caritas.cob.userservice.api.service.accountinvite.ExistingAccountSetupIssuer;
import de.caritas.cob.userservice.api.service.contactperson.ContactEmail;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import jakarta.ws.rs.NotFoundException;
import java.util.ArrayList;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class CreateAdminService {

  @Value("${multitenancy.enabled}")
  private boolean multiTenancyEnabled;

  @Value("${feature.multitenancy.with.single.domain.enabled}")
  private boolean multitenancyWithSingleDomain;

  private final @NonNull IdentityClient identityClient;
  private final @NonNull IdentityPasswordUpdater identityPasswordUpdater;
  private final @NonNull IdentityAccountRemover identityAccountRemover;
  private final @NonNull UserAccountInputValidator userAccountInputValidator;
  private final @NonNull UserHelper userHelper;
  private final @NonNull AdminRepository adminRepository;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final de.caritas.cob.userservice.api.service.AccountInactivityEnrollmentService
      inactivityEnrollment;
  private final @NonNull AdminScope adminScope;
  private final @NonNull ExistingAccountSetupIssuer accountSetupIssuer;
  private final @NonNull ConsultantService consultantService;

  public Admin createNewAgencyAdmin(CreateAdminDTO createAdminDTO) {
    setTenantId(createAdminDTO);
    return createNewAdmin(createAdminDTO, Admin.AdminType.AGENCY, true);
  }

  /**
   * Server-side flows only (public invite onboarding): there is no caller, so the tenant comes from
   * the invite, never from the request.
   */
  public Admin createNewAgencyAdminInTenant(CreateAdminDTO createAdminDTO) {
    notNull(createAdminDTO.getTenantId());
    // The invited administrator chose this credential; only direct creations use a temporary one.
    return createNewAdmin(createAdminDTO, Admin.AdminType.AGENCY, false);
  }

  public Admin createNewTenantAdmin(CreateAdminDTO createAdminDTO) {
    return createNewAdmin(createAdminDTO, Admin.AdminType.TENANT, true);
  }

  /** The invited person chose this password themselves during redemption. */
  public Admin createNewTenantAdminFromInvite(CreateAdminDTO createAdminDTO) {
    return createNewAdmin(createAdminDTO, Admin.AdminType.TENANT, false);
  }

  /**
   * Founding admin of a new Träger: the reserved tenant does not exist yet, so its inactivity
   * policy cannot be read. The caller completes it with {@link #enrollReservedTenantAdmin} once
   * TenantService created the tenant.
   */
  public Admin createNewTenantAdminForReservedTenant(CreateAdminDTO createAdminDTO) {
    return createNewAdmin(createAdminDTO, Admin.AdminType.TENANT, false, false);
  }

  /** Runs in the caller's transaction, so a failure rolls back with the rest of the onboarding. */
  public void enrollReservedTenantAdmin(Admin admin) {
    inactivityEnrollment.enroll(
        admin.getId(),
        admin.getTenantId(),
        de.caritas.cob.userservice.api.service.AccountInactivityEnrollmentService.Group.OTHER);
  }

  /**
   * Read-only platform statistics account (ORISO-UserService#1666). Always on the platform tenant
   * 0, whatever the request says, and with a random permanent password nobody sees: the person sets
   * their own through the admin "set password" mail. No setup invitation exists for this type.
   */
  public Admin createNewStatisticsReader(CreateAdminDTO createAdminDTO) {
    createAdminDTO.setTenantId(TenantContext.TECHNICAL_TENANT_ID.intValue());
    createAdminDTO.setPassword(null);
    return createNewAdmin(createAdminDTO, Admin.AdminType.STATISTICS, false);
  }

  List<UserRole> getDefaultRoles(Admin.AdminType adminType) {
    if (Admin.AdminType.STATISTICS.equals(adminType)) {
      return Lists.newArrayList(UserRole.STATISTICS_READER);
    }
    if (Admin.AdminType.AGENCY.equals(adminType)) {
      return Lists.newArrayList(UserRole.RESTRICTED_AGENCY_ADMIN, UserRole.USER_ADMIN);
    }
    if (Admin.AdminType.TENANT.equals(adminType)) {
      return getUserRolesForTenantAdmin();
    }
    return Lists.newArrayList();
  }

  private void setTenantId(CreateAdminDTO createAdminDTO) {
    if (multiTenancyEnabled) {
      setTenantIdForMultiTenancy(createAdminDTO);
    } else {
      createAdminDTO.setTenantId(null);
    }
  }

  private void setTenantIdForMultiTenancy(CreateAdminDTO createAdminDTO) {
    if (authenticatedUser.isTenantSuperAdmin()) {
      notNull(createAdminDTO.getTenantId());
      adminScope.assertMay(Target.tenant(createAdminDTO.getTenantId().longValue()));
    } else {
      Long ownTenant = adminScope.current().tenantId();
      createAdminDTO.setTenantId(
          (ownTenant == null ? TenantContext.TECHNICAL_TENANT_ID : ownTenant).intValue());
    }
  }

  private ArrayList<UserRole> getUserRolesForTenantAdmin() {
    if (multitenancyWithSingleDomain) {
      return Lists.newArrayList(UserRole.USER_ADMIN, UserRole.AGENCY_ADMIN, UserRole.TENANT_ADMIN);
    } else {
      return Lists.newArrayList(
          UserRole.USER_ADMIN, UserRole.AGENCY_ADMIN, UserRole.TENANT_ADMIN, UserRole.TOPIC_ADMIN);
    }
  }

  private Admin createNewAdmin(
      final CreateAdminDTO createAdminDTO, Admin.AdminType adminType, boolean temporaryPassword) {
    return createNewAdmin(createAdminDTO, adminType, temporaryPassword, true);
  }

  private Admin createNewAdmin(
      final CreateAdminDTO createAdminDTO,
      Admin.AdminType adminType,
      boolean temporaryPassword,
      boolean tenantExists) {
    var inactivityPolicy =
        tenantExists
            ? inactivityEnrollment.capture(
                createAdminDTO.getTenantId() == null
                    ? null
                    : createAdminDTO.getTenantId().longValue(),
                de.caritas.cob.userservice.api.service.AccountInactivityEnrollmentService.Group
                    .OTHER)
            : null;
    final String keycloakUserId = createUser(createAdminDTO);
    final String password =
        StringUtils.isNotBlank(createAdminDTO.getPassword())
            ? createAdminDTO.getPassword()
            : userHelper.getRandomPassword();
    Admin saved = null;
    try {
      if (temporaryPassword) {
        identityPasswordUpdater.updateTemporaryPassword(keycloakUserId, password);
      } else {
        identityPasswordUpdater.updatePassword(keycloakUserId, password);
      }
      getDefaultRoles(adminType).forEach(role -> identityClient.updateRole(keycloakUserId, role));
      var admin = buildAdmin(createAdminDTO, adminType, keycloakUserId);
      saved = adminRepository.saveAndFlush(admin);
      if (inactivityPolicy != null) {
        inactivityEnrollment.enroll(keycloakUserId, admin.getTenantId(), inactivityPolicy);
      }
    } catch (CustomValidationHttpStatusException e) {
      rollbackProvisioning(saved, keycloakUserId, inactivityPolicy);
      throw e;
    } catch (NotFoundException e) {
      // A required Keycloak realm role (e.g. restricted-agency-admin or user-admin) is missing.
      // Surface a specific, machine-readable reason so the admin panel can show a clear message
      // instead of a generic 500, while still rolling back the partially created user.
      rollbackProvisioning(saved, keycloakUserId, inactivityPolicy);
      throw new CustomValidationHttpStatusException(ROLE_NOT_FOUND, HttpStatus.NOT_FOUND);
    } catch (RuntimeException e) {
      rollbackProvisioning(saved, keycloakUserId, inactivityPolicy);
      throw new InternalServerErrorException(
          String.format("Could not complete admin provisioning for type %s", adminType), e);
    }
    // The identity and admin row exist before the setup link is issued. A mail failure is reported
    // to the caller and operator; it must never roll back only the Keycloak half of that account.
    if (temporaryPassword && adminType != Admin.AdminType.STATISTICS) {
      accountSetupIssuer.issueAfterCreation(
          adminType == Admin.AdminType.TENANT
              ? AccountInviteTargetRole.TENANT_ADMIN
              : AccountInviteTargetRole.AGENCY_ADMIN,
          keycloakUserId,
          password);
    }
    return saved;
  }

  private void rollbackProvisioning(
      Admin saved,
      String keycloakUserId,
      de.caritas.cob.userservice.api.service.AccountInactivityEnrollmentService.Policy policy) {
    compensate(
        "admin row",
        () -> {
          if (saved != null) adminRepository.deleteById(saved.getId());
        });
    compensate(
        "inactivity lifecycle",
        () -> {
          if (policy != null)
            inactivityEnrollment.discardUncompletedCreation(keycloakUserId, policy);
        });
    compensate("identity account", () -> identityAccountRemover.rollbackUser(keycloakUserId));
  }

  private void compensate(String resource, Runnable action) {
    try {
      action.run();
    } catch (RuntimeException failure) {
      org.apache.commons.logging.LogFactory.getLog(getClass())
          .warn(
              "Admin provisioning compensation failed for "
                  + resource
                  + ": "
                  + failure.getClass().getSimpleName());
    }
  }

  private String createUser(final CreateAdminDTO createAgencyAdminDTO) {
    final UserDTO userDto = buildValidatedUserDTO(createAgencyAdminDTO);
    // The deleted counsellor's login may be gone while their chat account is not erased yet; an
    // admin with this name would get that chat account in a support chat or as a counsellor.
    if (consultantService.isUsernameHeldByDeletedConsultant(userDto.getUsername())) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.USERNAME_IN_DELETION, HttpStatus.CONFLICT);
    }

    final CreatedIdentity response =
        identityClient.createUser(
            userDto, createAgencyAdminDTO.getFirstname(), createAgencyAdminDTO.getLastname());

    return CreatedIdentity.requireUserId(response);
  }

  private UserDTO buildValidatedUserDTO(final CreateAdminDTO createAdminDTO) {
    UserDTO userDto = new UserDTO();
    userDto.setUsername(new UsernameTranscoder().encodeUsername(createAdminDTO.getUsername()));
    userDto.setEmail(createAdminDTO.getEmail());

    Integer tenantId = createAdminDTO.getTenantId();
    userDto.setTenantId(tenantId == null ? null : Long.valueOf(tenantId));

    this.userAccountInputValidator.validateUserDTO(userDto);
    return userDto;
  }

  private Admin buildAdmin(
      final CreateAdminDTO createAgencyAdminDTO,
      Admin.AdminType adminType,
      final String keycloakUserId) {
    final Integer tenantId = createAgencyAdminDTO.getTenantId();
    return Admin.builder()
        .id(keycloakUserId)
        .type(adminType)
        .tenantId(tenantId == null ? null : Long.valueOf(tenantId))
        .username(createAgencyAdminDTO.getUsername())
        .firstName(createAgencyAdminDTO.getFirstname())
        .lastName(createAgencyAdminDTO.getLastname())
        .email(createAgencyAdminDTO.getEmail())
        .contactEmail(ContactEmail.normalize(createAgencyAdminDTO.getContactEmail()))
        .createDate(nowInUtc())
        .updateDate(nowInUtc())
        .build();
  }
}

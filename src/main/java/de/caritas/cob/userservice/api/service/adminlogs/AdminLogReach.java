package de.caritas.cob.userservice.api.service.adminlogs;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The reach an admin log reads with. {@link AdminScope} reads every non-agency admin as platform
 * when multitenancy is switched off; a log keeps a Träger admin whose token names a Träger to that
 * Träger. Only the platform-admin roles on tenant 0, or a technical user, read as platform.
 */
@Component
@RequiredArgsConstructor
public class AdminLogReach {

  private final @NonNull AdminScope adminScope;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull TenantService tenantService;

  public AdminScope.Reach current() {
    AdminScope.Reach reach = adminScope.current();
    if (!(reach instanceof AdminScope.Platform) || isPlatformCaller()) {
      return reach;
    }
    Long tenantId = authenticatedUser.getTenantId();
    if (tenantId == null) {
      return reach;
    }
    if (tenantId <= 0) {
      // Tenant 0 is the platform's: without the platform roles it is nobody's Träger.
      throw new ForbiddenException("The log is not open to tenant 0 without platform roles");
    }
    return new AdminScope.Tenant(tenantId);
  }

  /** Rows without tenant count as Träger 1 only where multitenancy is switched on. */
  public boolean legacyRowsBelongToTenantOne() {
    return tenantService.isMultitenancyEnabled();
  }

  private boolean isPlatformCaller() {
    Set<String> roles = authenticatedUser.getRoles();
    Set<String> authorities = authenticatedUser.getGrantedAuthorities();
    return authenticatedUser.isPlatformAdmin()
        || (roles != null && roles.contains(UserRole.TECHNICAL.getValue()))
        || (authorities != null && authorities.contains(AuthorityValue.TECHNICAL_DEFAULT));
  }
}

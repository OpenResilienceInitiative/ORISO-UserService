package de.caritas.cob.userservice.api.service.adminlogs;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The reach an admin log reads with. {@link AdminScope} reads every non-agency admin as platform
 * when multitenancy is switched off; a log keeps a Träger admin whose token names a Träger to that
 * Träger. Only the platform-admin roles on tenant 0, or a technical user, read as platform.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminLogReach {

  private static final long DEFAULT_TENANT_ID = 1L;

  private final @NonNull AdminScope adminScope;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull TenantService tenantService;
  private final @NonNull NamedParameterJdbcTemplate namedParameterJdbcTemplate;
  private final @NonNull AgencyService agencyService;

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
      if (!tenantService.isMultitenancyEnabled()) {
        // A single-tenant install may issue tenant 0 to its own admins: they read Träger 1, the
        // install's default Träger, together with its rows without tenant. Never wider.
        return new AdminScope.Tenant(DEFAULT_TENANT_ID);
      }
      // Tenant 0 is the platform's: without the platform roles it is nobody's Träger.
      throw new ForbiddenException("The log is not open to tenant 0 without platform roles");
    }
    return new AdminScope.Tenant(tenantId);
  }

  /**
   * Which session rows without tenant a Träger reads.
   *
   * <p>With multitenancy on, such rows predate multitenancy and belong to Träger 1. With it off,
   * nothing sets the tenant during a request, so a row without tenant may belong to any Träger: it
   * belongs to the Träger of its Beratungsstelle (Träger 1 for a Beratungsstelle without Träger).
   * If the Beratungsstellen cannot be read, the Träger reads none of these rows.
   */
  public TenantlessRows tenantlessRowsOf(Long tenantId) {
    if (tenantId == null) {
      return TenantlessRows.NONE;
    }
    if (tenantService.isMultitenancyEnabled()) {
      return tenantId.longValue() == DEFAULT_TENANT_ID ? TenantlessRows.ALL : TenantlessRows.NONE;
    }
    List<Long> agencyIds =
        namedParameterJdbcTemplate.queryForList(
            "SELECT DISTINCT agency_id FROM session"
                + " WHERE tenant_id IS NULL AND agency_id IS NOT NULL",
            Map.of(),
            Long.class);
    if (agencyIds.isEmpty()) {
      return TenantlessRows.NONE;
    }
    try {
      Set<Long> own =
          agencyService.getAgenciesWithoutCaching(agencyIds).stream()
              .filter(Objects::nonNull)
              .filter(agency -> agency.getId() != null)
              .filter(
                  agency ->
                      tenantId.longValue()
                          == (agency.getTenantId() == null
                              ? DEFAULT_TENANT_ID
                              : agency.getTenantId()))
              .map(agency -> agency.getId())
              .collect(Collectors.toSet());
      return own.isEmpty() ? TenantlessRows.NONE : new TenantlessRows(false, own);
    } catch (RuntimeException agenciesUnreadable) {
      log.warn("Admin log: Beratungsstellen of rows without tenant unreadable; none shown");
      return TenantlessRows.NONE;
    }
  }

  /**
   * Session rows without tenant a Träger reads: all of them, or those at the given
   * Beratungsstellen.
   */
  public record TenantlessRows(boolean all, Set<Long> agencyIds) {
    public static final TenantlessRows ALL = new TenantlessRows(true, Set.of());
    public static final TenantlessRows NONE = new TenantlessRows(false, Set.of());

    public TenantlessRows {
      agencyIds = agencyIds == null ? Set.of() : Set.copyOf(agencyIds);
    }
  }

  private boolean isPlatformCaller() {
    Set<String> roles = authenticatedUser.getRoles();
    Set<String> authorities = authenticatedUser.getGrantedAuthorities();
    return authenticatedUser.isPlatformAdmin()
        || (roles != null && roles.contains(UserRole.TECHNICAL.getValue()))
        || (authorities != null && authorities.contains(AuthorityValue.TECHNICAL_DEFAULT));
  }
}

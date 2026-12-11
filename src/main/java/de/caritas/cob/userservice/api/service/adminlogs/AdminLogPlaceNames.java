package de.caritas.cob.userservice.api.service.adminlogs;

import com.google.common.collect.Lists;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Träger and Beratungsstelle names for one page of log rows: one AgencyService call per hundred
 * agencies and one TenantService call, never one per row.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AdminLogPlaceNames {

  private static final int AGENCY_BATCH = 100;

  /** Rows written before multitenancy carry no tenant; the tenant filter counts them as 1. */
  static final Long LEGACY_TENANT_ID = 1L;

  private final @NonNull AgencyService agencyService;
  private final @NonNull TenantService tenantService;

  /**
   * @param legacyTenantId the Träger a row without tenant belongs to: 1 on multi-tenant deployments
   *     (rows written before multitenancy), {@code null} otherwise
   */
  public record Names(Map<Long, String> tenants, Map<Long, String> agencies, Long legacyTenantId) {
    public Names {
      tenants = Map.copyOf(tenants);
      agencies = Map.copyOf(agencies);
    }

    public Names(Map<Long, String> tenants, Map<Long, String> agencies) {
      this(tenants, agencies, null);
    }

    /** The Träger a row is shown under; matches what the tenant filter attributes it to. */
    public Long tenantIdOf(Long tenantId) {
      return tenantId == null ? legacyTenantId : tenantId;
    }

    public String tenantName(Long tenantId) {
      return tenantId == null ? null : tenants.get(tenantId);
    }

    public String agencyName(Long agencyId) {
      return agencyId == null ? null : agencies.get(agencyId);
    }
  }

  /**
   * Names are cosmetic, the rows are the audit data: an unknown (e.g. deleted) agency or Träger, or
   * a failing AgencyService/TenantService, leaves the name empty and never fails the log.
   */
  public Names resolve(Collection<Long> tenantIds, Collection<Long> agencyIds) {
    Long legacyTenantId = tenantService.isMultitenancyEnabled() ? LEGACY_TENANT_ID : null;
    Set<Long> tenants =
        tenantIds == null
            ? Set.of()
            : tenantIds.stream()
                .map(id -> id == null ? legacyTenantId : id)
                .filter(Objects::nonNull)
                .collect(Collectors.toUnmodifiableSet());
    Set<Long> agencies = distinct(agencyIds);
    return new Names(tenantNames(tenants), agencyNames(agencies), legacyTenantId);
  }

  private Map<Long, String> agencyNames(Set<Long> agencies) {
    Map<Long, String> names = new HashMap<>();
    for (List<Long> batch : Lists.partition(List.copyOf(agencies), AGENCY_BATCH)) {
      try {
        List<AgencyDTO> found = agencyService.getAgenciesWithoutCaching(batch);
        if (found != null) {
          found.stream()
              .filter(agency -> agency != null && agency.getId() != null)
              .filter(agency -> agency.getName() != null && agencies.contains(agency.getId()))
              .forEach(agency -> names.put(agency.getId(), agency.getName()));
        }
      } catch (RuntimeException unavailable) {
        // One failed batch leaves only its own names empty.
        log.warn(
            "Admin log: agency names unavailable ({}); rows are shown without them",
            unavailable.getClass().getSimpleName());
      }
    }
    return names;
  }

  private Map<Long, String> tenantNames(Set<Long> tenants) {
    if (tenants.isEmpty()) {
      return Map.of();
    }
    Map<Long, String> names = new HashMap<>();
    try {
      var found = tenantService.getRestrictedTenantData(tenants);
      if (found != null) {
        found.stream()
            .filter(tenant -> tenant != null && tenant.getId() != null)
            .filter(tenant -> tenant.getName() != null && tenants.contains(tenant.getId()))
            .forEach(tenant -> names.put(tenant.getId(), tenant.getName()));
      }
    } catch (RuntimeException unavailable) {
      log.warn(
          "Admin log: Träger names unavailable ({}); rows are shown without them",
          unavailable.getClass().getSimpleName());
      return Map.of();
    }
    return names;
  }

  private static Set<Long> distinct(Collection<Long> ids) {
    return ids == null
        ? Set.of()
        : ids.stream().filter(Objects::nonNull).collect(Collectors.toUnmodifiableSet());
  }
}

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
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Träger and Beratungsstelle names for one page of log rows: one AgencyService call per hundred
 * agencies and one TenantService call, never one per row.
 */
@Component
@RequiredArgsConstructor
public class AdminLogPlaceNames {

  private static final int AGENCY_BATCH = 100;

  private final @NonNull AgencyService agencyService;
  private final @NonNull TenantService tenantService;

  public record Names(Map<Long, String> tenants, Map<Long, String> agencies) {
    public Names {
      tenants = Map.copyOf(tenants);
      agencies = Map.copyOf(agencies);
    }

    public String tenantName(Long tenantId) {
      return tenantId == null ? null : tenants.get(tenantId);
    }

    public String agencyName(Long agencyId) {
      return agencyId == null ? null : agencies.get(agencyId);
    }
  }

  /**
   * An unknown (e.g. deleted) agency or Träger simply has no name.
   *
   * @throws ResponseStatusException {@code 502} if AgencyService or TenantService fails
   */
  public Names resolve(Collection<Long> tenantIds, Collection<Long> agencyIds) {
    Set<Long> tenants = distinct(tenantIds);
    Set<Long> agencies = distinct(agencyIds);
    Map<Long, String> tenantNames = new HashMap<>();
    Map<Long, String> agencyNames = new HashMap<>();
    try {
      for (List<Long> batch : Lists.partition(List.copyOf(agencies), AGENCY_BATCH)) {
        List<AgencyDTO> found = agencyService.getAgenciesWithoutCaching(batch);
        if (found != null) {
          found.stream()
              .filter(agency -> agency != null && agency.getName() != null)
              .filter(agency -> agencies.contains(agency.getId()))
              .forEach(agency -> agencyNames.put(agency.getId(), agency.getName()));
        }
      }
      if (!tenants.isEmpty()) {
        var found = tenantService.getRestrictedTenantData(tenants);
        if (found != null) {
          found.stream()
              .filter(tenant -> tenant != null && tenant.getName() != null)
              .filter(tenant -> tenants.contains(tenant.getId()))
              .forEach(tenant -> tenantNames.put(tenant.getId(), tenant.getName()));
        }
      }
    } catch (RuntimeException unavailable) {
      throw new ResponseStatusException(
          HttpStatus.BAD_GATEWAY, "Log place names unavailable", unavailable);
    }
    return new Names(tenantNames, agencyNames);
  }

  private static Set<Long> distinct(Collection<Long> ids) {
    return ids == null
        ? Set.of()
        : ids.stream().filter(Objects::nonNull).collect(Collectors.toUnmodifiableSet());
  }
}

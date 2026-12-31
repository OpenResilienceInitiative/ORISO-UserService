package de.caritas.cob.userservice.api.admin.service.agency;

import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.apache.commons.collections4.ListUtils;
import org.springframework.stereotype.Component;

/**
 * Whose Beratungsstelle a centre is, as AgencyService has it, centres marked for deletion included.
 * It is a call to another service: ask before locking a row.
 */
@Component
@RequiredArgsConstructor
public class CentreTenants {

  /** AgencyService does not return the centre: it is gone, or hidden from the caller. */
  public static final Long UNKNOWN = -1L;

  /** The ids travel in the request path. */
  private static final int BATCH = 100;

  private final @NonNull AgencyService agencyService;

  /** The Träger of each centre; {@link #UNKNOWN} for one AgencyService does not return. */
  public Map<Long, Long> of(Collection<Long> centres) {
    var tenantByCentre = new HashMap<Long, Long>();
    centres.forEach(id -> tenantByCentre.put(id, UNKNOWN));
    for (var batch : ListUtils.partition(List.copyOf(tenantByCentre.keySet()), BATCH)) {
      agencyService.getAgenciesWithoutCaching(batch).stream()
          .filter(agency -> agency.getTenantId() != null)
          .forEach(agency -> tenantByCentre.put(agency.getId(), agency.getTenantId()));
    }
    return tenantByCentre;
  }
}

package de.caritas.cob.userservice.api.service.adminlogs;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import java.util.Set;

/**
 * Which log rows a caller reads once their {@link AdminScope.Reach} meets the requested Träger and
 * Beratungsstelle. A request only ever narrows the reach: a foreign Träger or agency reads nothing,
 * never someone else's rows.
 */
public sealed interface AdminLogScope {

  /** Nothing to read: answer an empty page without asking the database. */
  record Nothing() implements AdminLogScope {}

  /**
   * @param tenantId only rows of this Träger; {@code null} for every Träger (platform, or a
   *     single-tenant deployment)
   * @param agencyIds only rows of these agencies (never empty); {@code null} for every agency
   */
  record Rows(Long tenantId, Set<Long> agencyIds) implements AdminLogScope {
    public Rows {
      agencyIds = agencyIds == null ? null : Set.copyOf(agencyIds);
    }
  }

  static AdminLogScope narrow(
      AdminScope.Reach reach, Long requestedTenantId, Long requestedAgencyId) {
    Long ownTenantId = reach.tenantId();
    if (ownTenantId != null
        && requestedTenantId != null
        && !ownTenantId.equals(requestedTenantId)) {
      return new Nothing();
    }
    Long tenantId = ownTenantId != null ? ownTenantId : requestedTenantId;

    if (reach instanceof AdminScope.Agencies agencies) {
      // Fail closed: no assignment reads nothing, a foreign agency reads nothing.
      if (agencies.ids().isEmpty()
          || (requestedAgencyId != null && !agencies.ids().contains(requestedAgencyId))) {
        return new Nothing();
      }
      return new Rows(
          tenantId, requestedAgencyId != null ? Set.of(requestedAgencyId) : agencies.ids());
    }
    return new Rows(tenantId, requestedAgencyId != null ? Set.of(requestedAgencyId) : null);
  }
}

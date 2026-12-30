package de.caritas.cob.userservice.api.admin.service.agency;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.function.Supplier;

/**
 * Whose Beratungsstelle is being deleted, and so how far its deletion reaches.
 *
 * <p>An advice seeker of the Beratungsstelle may be registered with another Träger
 * (ORISO-Frontend#3066), so a deletion looks across all of them. That is safe only while
 * AgencyService confirms the owner: {@code AdminScope} also admits a Beratungsstelle AgencyService
 * does not return, and that one may be another Träger's. The deletion then stays in the caller's
 * Träger.
 *
 * @param tenantId the Träger of the Beratungsstelle, or the caller's while it is not confirmed;
 *     null without several Träger
 * @param confirmed whether AgencyService says that the Beratungsstelle belongs to {@code tenantId}
 */
public record CentreOwner(Long tenantId, boolean confirmed) {

  /** Runs {@code work} across all Träger for a confirmed owner, else in the caller's own. */
  <T> T withinReach(Supplier<T> work) {
    return confirmed ? TenantContext.supplyAcrossTenants(work) : work.get();
  }
}

package de.caritas.cob.userservice.api.tenant;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * ORISO-Frontend#3066: a conversation belongs to the Träger of its centre, not to the one its
 * advice seeker registered with. Work that creates or feeds such a conversation on behalf of the
 * advice seeker runs in the centre's Träger: the row, the counsellors asked and told about it, and
 * the mails all follow it. The caller must have checked that the conversation is the person's own.
 */
@Component
@RequiredArgsConstructor
public class ServingTenant {

  private final @NonNull TenantService tenantService;

  /**
   * Runs {@code work} in {@code servingTenant} and restores the caller's context. Unknown ({@code
   * null}), technical or equal to the caller's Träger, or without tenants at all: runs unchanged. A
   * paused Träger is refused, as it would be for its own advice seekers.
   */
  public <T> T supply(Long servingTenant, Supplier<T> work) {
    return other(servingTenant)
        .map(tenant -> TenantContext.supplyWith(tenant, work))
        .orElseGet(work);
  }

  /** {@code servingTenant} if it is another Träger than the caller's, checked to be operational. */
  Optional<TenantData> other(Long servingTenant) {
    var caller = TenantContext.getCurrentTenant();
    if (servingTenant == null
        || caller == null
        || TenantContext.TECHNICAL_TENANT_ID.equals(servingTenant)
        || TenantContext.TECHNICAL_TENANT_ID.equals(caller)
        || servingTenant.equals(caller)) {
      return Optional.empty();
    }
    tenantService.requireOperationalTenant(servingTenant);
    var subdomain = tenantService.getRestrictedTenantData(servingTenant).getSubdomain();
    return Optional.of(new TenantData(servingTenant, subdomain));
  }
}

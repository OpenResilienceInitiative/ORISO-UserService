package de.caritas.cob.userservice.api.service.statistics;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Honours the per-organisation statistics switch ({@code featureStatisticsEnabled} of the tenant
 * settings) where statistics data is collected. Counting is an opt-in of the organisation: only an
 * explicit {@code true} allows it, so an unset switch, an unknown tenant or an unreachable
 * TenantService all mean "do not count".
 *
 * <p>The gate is asked once per counted message on the notification worker, so the answer per
 * tenant is remembered for a minute (the same short-lived pattern as {@code
 * InternalGroupChatRecipientScopeResolver}); a switch-off therefore takes effect within a minute. A
 * failed lookup is remembered as "off" for half a minute only: it is never remembered as "on", and
 * a hanging TenantService is asked about once per period instead of once per message. The regular
 * tenant cache lives 24 hours and is not used, because it would keep counting that long.
 *
 * <p>A caller that cannot afford to treat "unknown" as "off", because it marks its data as handled
 * for good, asks {@link #switchOfTenant} instead, which keeps the failure apart (UserService#1880).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StatisticsFeatureGate {

  private static final Duration REMEMBERED_FOR = Duration.ofMinutes(1);
  private static final Duration FAILURE_REMEMBERED_FOR = Duration.ofSeconds(30);

  /** Map key of the single configured tenant, which has no tenant id. */
  private static final long SINGLE_TENANCY_KEY = -1L;

  private final @NonNull TenantService tenantService;
  private final @NonNull Clock clock;
  private final ConcurrentHashMap<Long, Remembered> remembered = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Object> reading = new ConcurrentHashMap<>();

  @Value("${multitenancy.enabled:true}")
  private boolean multitenancy;

  /**
   * @param tenantId the tenant of the data being collected; {@code null} means single tenancy
   * @return {@code true} only for an explicit opt-in; an unreachable TenantService counts as off
   */
  public boolean isEnabledForTenant(Long tenantId) {
    return switchOfTenant(tenantId).orElse(false);
  }

  /**
   * Like {@link #isEnabledForTenant}, but tells an unknown answer apart from an explicit "off".
   *
   * @param tenantId the tenant of the data being collected; {@code null} means single tenancy
   * @return the switch, or empty when the TenantService could not answer (transport error, 5xx,
   *     401/403/408/429; also while that failure is remembered), so the caller can try again later
   *     instead of treating it as "off"; a definite 4xx answer such as 404 is "off"
   */
  public Optional<Boolean> switchOfTenant(Long tenantId) {
    if (TenantContext.TECHNICAL_TENANT_ID.equals(tenantId) || tenantId == null && multitenancy) {
      return Optional.of(false);
    }
    long key = tenantId == null ? SINGLE_TENANCY_KEY : tenantId;
    var known = freshAnswer(key);
    if (known != null) {
      return known.enabled();
    }
    // One lookup per tenant at a time: the others wait for it and use its answer.
    synchronized (reading.computeIfAbsent(key, id -> new Object())) {
      known = freshAnswer(key);
      if (known != null) {
        return known.enabled();
      }
      Optional<Boolean> enabled;
      Duration keptFor = REMEMBERED_FOR;
      try {
        enabled = Optional.of(lookup(tenantId));
      } catch (RuntimeException e) {
        if (isDefiniteRefusal(e)) {
          // The TenantService answered, for example 404 for a deleted tenant: that is a "no".
          log.info(
              "TenantService refused the statistics switch of tenant {} ({}); not counting",
              tenantId,
              ((HttpClientErrorException) e).getStatusCode().value());
          enabled = Optional.of(false);
        } else {
          log.warn(
              "Could not read the statistics switch of tenant {}; not counting for now, asking"
                  + " again in {} s. Cause: {}",
              tenantId,
              FAILURE_REMEMBERED_FOR.toSeconds(),
              e.getClass().getSimpleName());
          enabled = Optional.empty();
          keptFor = FAILURE_REMEMBERED_FOR;
        }
      }
      remembered.put(key, new Remembered(enabled, Instant.now(clock).plus(keptFor)));
      return enabled;
    }
  }

  /**
   * A 4xx answer is the TenantService's definite answer about the tenant (unknown, deleted, bad
   * request), so it means "off". Answers that may change by themselves are not: 401/403 (our own
   * credentials), 408 and 429. Those, 5xx and transport errors leave the switch unknown.
   */
  private static boolean isDefiniteRefusal(RuntimeException e) {
    if (!(e instanceof HttpClientErrorException clientError)) {
      return false;
    }
    int status = clientError.getStatusCode().value();
    return status != 401 && status != 403 && status != 408 && status != 429;
  }

  private boolean lookup(Long tenantId) {
    RestrictedTenantDTO tenant =
        tenantId != null
            ? tenantService.getRestrictedTenantDataFresh(tenantId)
            : tenantService.getSingleTenancyTenantDataFresh();
    if (tenant == null
        || tenant.getSettings() == null
        || tenantId != null && !tenantId.equals(tenant.getId())) {
      return false;
    }
    return Boolean.TRUE.equals(tenant.getSettings().getFeatureStatisticsEnabled());
  }

  private Remembered freshAnswer(long key) {
    var known = remembered.get(key);
    return known != null && Instant.now(clock).isBefore(known.until()) ? known : null;
  }

  /** An empty {@code enabled} is a remembered lookup failure. */
  private record Remembered(Optional<Boolean> enabled, Instant until) {}
}

package de.caritas.cob.userservice.api.admin.service.tenant;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import de.caritas.cob.userservice.api.port.out.IdentityTenantUpdater;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps the account of an advice seeker whose Träger is deleted while another Träger still counsels
 * them (ORISO-Frontend#3066). Only their conversations with the deleted Träger go; the account and
 * everything at the other Träger stay, so the account has to be registered there from now on.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdviceSeekerTenantMove {

  private final @NonNull UserRepository userRepository;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull UserAgencyRepository userAgencyRepository;
  private final @NonNull AgencyService agencyService;
  private final @NonNull IdentityTenantUpdater identityTenantUpdater;
  private final @NonNull PlatformTransactionManager transactionManager;
  private final @NonNull Clock clock;

  /**
   * Moves the account to the Träger of the advice seeker's newest remaining conversation elsewhere,
   * or of a centre elsewhere they belong to, and marks their conversations with {@code leaving} for
   * deletion.
   *
   * @return whether the account stays; false when nobody else counsels them, so it goes with the
   *     Träger, and nothing was changed
   */
  public boolean moveAwayFrom(String userId, long leaving) {
    return TenantContext.supplyAcrossTenants(() -> move(userId, leaving));
  }

  private boolean move(String userId, long leaving) {
    // Asked before the row is locked: it is a call to another service.
    var byMembership = tenantOfAMembershipElsewhere(userId, leaving);
    var identitySwitched = new AtomicBoolean();
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    try {
      return Boolean.TRUE.equals(
          transaction.execute(
              status -> {
                var user = userRepository.findByUserIdForUpdate(userId).orElse(null);
                if (user == null || user.getDeleteDate() != null) {
                  return false;
                }
                if (!Objects.equals(user.getTenantId(), leaving)) {
                  // Another run moved them after the list was read.
                  return true;
                }
                var target =
                    sessionRepository
                        .findTenantsCounsellingElsewhere(userId, leaving, Limit.of(1))
                        .stream()
                        .findFirst()
                        .or(() -> byMembership);
                if (target.isEmpty()) {
                  return false;
                }
                register(user, leaving, target.get(), identitySwitched);
                return true;
              }));
    } catch (RuntimeException failure) {
      if (identitySwitched.get()) {
        restoreIdentityTenant(userId, leaving);
      }
      throw failure;
    }
  }

  private void register(User user, long leaving, long target, AtomicBoolean identitySwitched) {
    int marked =
        sessionRepository.markSessionsOfUserInTenantForDeletion(
            user.getUserId(), leaving, LocalDateTime.now(clock));
    user.setTenantId(target);
    userRepository.save(user);
    // Set first: the identity provider may apply the change and still fail on the way back.
    identitySwitched.set(true);
    identityTenantUpdater.updateTenant(user.getUserId(), target);
    log.info(
        "Advice seeker {} is registered with Träger {} now, {} is deleted; {} sessions marked",
        user.getUserId(),
        target,
        leaving,
        marked);
  }

  /** Someone can belong to a centre without a conversation there, e.g. for its group chats. */
  private Optional<Long> tenantOfAMembershipElsewhere(String userId, long leaving) {
    var agencyIds =
        userAgencyRepository.findByUserUserIdIn(List.of(userId)).stream()
            .map(UserAgency::getAgencyId)
            .distinct()
            .toList();
    if (agencyIds.isEmpty()) {
      return Optional.empty();
    }
    return agencyService.getAgenciesWithoutCaching(agencyIds).stream()
        .map(AgencyDTO::getTenantId)
        .filter(tenant -> tenant != null && tenant > 0 && tenant != leaving)
        .min(Long::compare);
  }

  private void restoreIdentityTenant(String userId, long leaving) {
    try {
      identityTenantUpdater.updateTenant(userId, leaving);
    } catch (RuntimeException failure) {
      // The next run of the deletion moves the account again and brings both together.
      log.error(
          "Move of advice seeker {} was rolled back but the identity provider keeps the new Träger"
              + " ({})",
          userId,
          failure.getClass().getSimpleName());
    }
  }
}

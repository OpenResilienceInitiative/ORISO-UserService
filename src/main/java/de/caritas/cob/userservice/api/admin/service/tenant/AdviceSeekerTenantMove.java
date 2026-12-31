package de.caritas.cob.userservice.api.admin.service.tenant;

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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * them or has them in a group chat (ORISO-Frontend#3066). Only their conversations with the deleted
 * Träger go; the account and everything at the other Träger stay, so the account has to be
 * registered there from now on.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdviceSeekerTenantMove {

  private static final Long NO_TENANT = -1L;

  private final @NonNull UserRepository userRepository;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull UserAgencyRepository userAgencyRepository;
  private final @NonNull AgencyService agencyService;
  private final @NonNull IdentityTenantUpdater identityTenantUpdater;
  private final @NonNull PlatformTransactionManager transactionManager;
  private final @NonNull Clock clock;

  /**
   * Moves the account to the Träger of the advice seeker's newest remaining conversation elsewhere,
   * or of a centre elsewhere they belong to, or of a group chat elsewhere, and marks their
   * conversations with {@code leaving} for deletion.
   *
   * @return whether the account stays; false when they have nothing elsewhere, so it goes with the
   *     Träger, and nothing was changed
   */
  public boolean moveAwayFrom(String userId, long leaving) {
    return TenantContext.supplyAcrossTenants(() -> move(userId, leaving));
  }

  /**
   * Advice seekers registered elsewhere who still have a conversation with {@code leaving}. Found
   * by the conversation's own Träger, so it does not matter whether its centre is marked already.
   */
  public List<String> findRegisteredElsewhereWithSessionsAt(long leaving) {
    return TenantContext.supplyAcrossTenants(
        () -> sessionRepository.findUserIdsRegisteredElsewhereWithSessionsInTenant(leaving));
  }

  /** Marks the advice seeker's conversations with {@code leaving}; the account stays as it is. */
  public void markSessionsAt(String userId, long leaving) {
    TenantContext.supplyAcrossTenants(
        () ->
            sessionRepository.markSessionsOfUserInTenantForDeletion(
                userId, leaving, LocalDateTime.now(clock)));
  }

  private boolean move(String userId, long leaving) {
    // Asked before the row is locked: it is a call to another service.
    var tenantByCentre = tenantsOfCentresOf(userId);
    var identitySwitched = new AtomicBoolean();
    try {
      return Boolean.TRUE.equals(
          newTransaction()
              .execute(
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
                            .or(() -> tenantOfAMembershipElsewhere(userId, leaving, tenantByCentre))
                            .or(() -> tenantOfAGroupElsewhere(userId, leaving));
                    if (target.isEmpty()) {
                      return false;
                    }
                    register(user, leaving, target.get(), identitySwitched);
                    return true;
                  }));
    } catch (RuntimeException failure) {
      if (identitySwitched.get()) {
        alignIdentityTenant(userId);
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

  /** The Träger of every centre the person belongs to; -1 for a centre that no longer exists. */
  private Map<Long, Long> tenantsOfCentresOf(String userId) {
    var agencyIds = centresOf(userId);
    var tenantByCentre = new HashMap<Long, Long>();
    agencyIds.forEach(id -> tenantByCentre.put(id, NO_TENANT));
    if (!agencyIds.isEmpty()) {
      agencyService.getAgenciesWithoutCaching(agencyIds).stream()
          .filter(agency -> agency.getTenantId() != null)
          .forEach(agency -> tenantByCentre.put(agency.getId(), agency.getTenantId()));
    }
    return tenantByCentre;
  }

  /**
   * Someone can belong to a centre without a conversation there, e.g. for its group chats. The
   * memberships are read again under the row lock: a centre deleted meanwhile has taken its own.
   */
  private Optional<Long> tenantOfAMembershipElsewhere(
      String userId, long leaving, Map<Long, Long> tenantByCentre) {
    var agencyIds = centresOf(userId);
    if (!tenantByCentre.keySet().containsAll(agencyIds)) {
      throw new IllegalStateException(
          "Advice seeker joined a centre during the move; deleting the Träger again decides");
    }
    return agencyIds.stream()
        .map(tenantByCentre::get)
        .filter(tenant -> tenant > 0 && tenant != leaving)
        .min(Long::compare);
  }

  /**
   * Joining a self-help group by its invite link leaves only the participation: no conversation and
   * no membership in a centre.
   */
  private Optional<Long> tenantOfAGroupElsewhere(String userId, long leaving) {
    return userRepository.findTenantsOfGroupChatsElsewhere(userId, leaving, Limit.of(1)).stream()
        .findFirst();
  }

  private List<Long> centresOf(String userId) {
    return userAgencyRepository.findByUserUserIdIn(List.of(userId)).stream()
        .map(UserAgency::getAgencyId)
        .distinct()
        .toList();
  }

  /**
   * Sets the identity provider back to what the database says, under the row lock again: another
   * run may have moved the account after the rollback released it, and then its result stands.
   */
  private void alignIdentityTenant(String userId) {
    try {
      newTransaction()
          .executeWithoutResult(
              status ->
                  userRepository
                      .findByUserIdForUpdate(userId)
                      .map(User::getTenantId)
                      .ifPresent(tenant -> identityTenantUpdater.updateTenant(userId, tenant)));
    } catch (RuntimeException failure) {
      // Deleting the Träger again moves the account again and brings both together.
      log.error(
          "Move of advice seeker {} was rolled back but the identity provider keeps the new Träger"
              + " ({})",
          userId,
          failure.getClass().getSimpleName());
    }
  }

  private TransactionTemplate newTransaction() {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return transaction;
  }
}

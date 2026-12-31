package de.caritas.cob.userservice.api.admin.service.agency;

import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.LocalDateTime;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Decides, for one advice seeker of a Beratungsstelle being deleted (ORISO-Admin#1524), whether
 * they keep their account, and takes their sessions and membership there if they do.
 *
 * <p>The decision and the removal happen in one transaction under the advice seeker's row lock. Two
 * Beratungsstellen deleted at the same time therefore decide one after the other: the second sees
 * what the first took and finds the advice seeker only there. Nothing is taken from an advice
 * seeker who belongs only here; their account is marked instead, and until that succeeds their link
 * here is what lets the next call find them again.
 */
@Component
@RequiredArgsConstructor
public class AgencyAdviceSeekerUnlinker {

  /** Accounts without a Träger belong to the first one. */
  private static final Long LEGACY_TENANT = 1L;

  /** What happened to the advice seeker. */
  public sealed interface Outcome {}

  /** Marked for deletion or gone since they were listed: nothing to do. */
  public record Gone() implements Outcome {}

  /** They belong only here: their account is to be marked; nothing was taken. */
  public record OnlyHere() implements Outcome {}

  /** They belong elsewhere too: their sessions here are marked, their membership here removed. */
  public record Kept(int markedSessions) implements Outcome {}

  private final @NonNull UserRepository userRepository;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull UserAgencyRepository userAgencyRepository;
  private final @NonNull PlatformTransactionManager transactionManager;

  /**
   * An advice seeker may counsel with several Träger (ORISO-Frontend#3066). So whether they belong
   * elsewhere too is always asked across all of them, and an account registered with another Träger
   * than the Beratungsstelle's is never {@link OnlyHere}: it does not go with this one. What is
   * taken from them stays within the owner's reach.
   */
  public Outcome unlink(String userId, Long agencyId, CentreOwner owner, LocalDateTime now) {
    return owner.withinReach(() -> unlinkWithinReach(userId, agencyId, owner, now));
  }

  private Outcome unlinkWithinReach(
      String userId, Long agencyId, CentreOwner owner, LocalDateTime now) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return transaction.execute(
        status -> {
          var user = userRepository.findByUserIdForUpdate(userId);
          if (user.isEmpty() || user.get().getDeleteDate() != null) {
            return new Gone();
          }
          boolean counselledHereByAnother = isCounselledHereByAnother(userId, agencyId, owner);
          if (!isForeign(user.get(), owner.tenantId())
              && !counselledHereByAnother
              && !isLinkedOutside(userId, agencyId)
              && !isInAGroupOfAnother(userId, owner.tenantId())) {
            return new OnlyHere();
          }
          int marked =
              sessionRepository.markSessionsOfUserInAgencyForDeletion(userId, agencyId, now);
          if (!counselledHereByAnother) {
            userAgencyRepository.deleteMembershipsOfUserInAgency(userId, agencyId);
          }
          return new Kept(marked);
        });
  }

  private boolean isLinkedOutside(String userId, Long agencyId) {
    return TenantContext.supplyAcrossTenants(
        () ->
            sessionRepository.hasActiveSessionOutsideAgency(userId, agencyId)
                || userAgencyRepository.hasMembershipOutsideAgency(userId, agencyId));
  }

  /** A group chat of another Träger keeps the account; it needs no centre or conversation there. */
  private boolean isInAGroupOfAnother(String userId, Long centreTenant) {
    return centreTenant != null
        && TenantContext.supplyAcrossTenants(
            () ->
                !userRepository
                    .findTenantsOfGroupChatsElsewhere(userId, centreTenant, Limit.of(1))
                    .isEmpty());
  }

  /**
   * An unconfirmed Beratungsstelle that counsels the advice seeker for another Träger is that
   * Träger's: neither the account nor the membership goes with it.
   */
  private boolean isCounselledHereByAnother(String userId, Long agencyId, CentreOwner owner) {
    var onlyTenant = owner.onlyTenant();
    return onlyTenant != null
        && TenantContext.supplyAcrossTenants(
            () ->
                sessionRepository.hasActiveSessionInAgencyOfAnotherTenant(
                    userId, agencyId, onlyTenant));
  }

  private static boolean isForeign(User user, Long centreTenant) {
    var registeredWith = user.getTenantId() == null ? LEGACY_TENANT : user.getTenantId();
    return centreTenant != null && !centreTenant.equals(registeredWith);
  }
}

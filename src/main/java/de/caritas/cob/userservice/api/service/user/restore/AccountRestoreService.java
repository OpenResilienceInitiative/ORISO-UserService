package de.caritas.cob.userservice.api.service.user.restore;

import de.caritas.cob.userservice.api.admin.service.IdentityReactivationOperation;
import de.caritas.cob.userservice.api.admin.service.IdentityReactivationRepairWriter;
import de.caritas.cob.userservice.api.admin.service.IdentityReactivationSagaStore;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication.SecondFactorCheck;
import de.caritas.cob.userservice.api.port.out.IdentityDeactivator;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

/**
 * ORISO-Frontend#3064: an advice seeker takes back the deletion of their own account while the
 * counsellor can still read the chats.
 *
 * <p>Deleting the account switched its login off, so the advice seeker cannot log in to ask for
 * this. The request therefore carries user name and password, and the password is checked the only
 * way the identity provider allows: the login is switched on, checked like a login, and switched
 * off again unless the check passed. While that runs the account is claimed like an admin
 * reactivation, so a crash in between is put right by the same repair run
 * (IdentityReactivationRepairService): it switches the login off again.
 *
 * <p>Not undone: enquiries no counsellor had taken were closed when the account was deleted and
 * stay closed. A chat the advice seeker had deleted on its own keeps its own date.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccountRestoreService {

  private final @NonNull AccountRestoreAttemptLimiter attemptLimiter;
  private final @NonNull IdentityReactivationSagaStore sagaStore;
  private final @NonNull IdentityReactivationRepairWriter repairWriter;
  private final @NonNull IdentityDeactivator identityDeactivator;
  private final @NonNull IdentityAuthentication identityAuthentication;
  private final @NonNull LiveChatAccountClaimRepository liveChatClaims;

  public AccountRestoreOutcome restore(String username, String password, String otp) {
    // Public requests have no tenant. Scope the lookup and its saga to the same context.
    return TenantContext.supplyAcrossTenants(() -> restoreAcrossTenants(username, password, otp));
  }

  private AccountRestoreOutcome restoreAcrossTenants(String username, String password, String otp) {
    if (!attemptLimiter.tryAcquire(username)) {
      return AccountRestoreOutcome.TOO_MANY_ATTEMPTS;
    }
    var operation =
        sagaStore
            .beginSelfRestore(username, LocalDateTime.now(ZoneOffset.UTC), this::isOrdinaryAccount)
            .orElse(null);
    if (operation == null) {
      return AccountRestoreOutcome.REJECTED;
    }

    AccountRestoreOutcome outcome;
    try {
      identityDeactivator.activateUser(operation.userId());
      outcome = checkCredentials(operation.username(), password, otp);
      if (outcome == AccountRestoreOutcome.RESTORED) {
        sagaStore.commitSelfRestore(operation);
      }
    } catch (RuntimeException failure) {
      switchLoginOffAgain(operation, failure);
      throw failure;
    }
    if (outcome != AccountRestoreOutcome.RESTORED) {
      switchLoginOffAgain(operation, new IllegalStateException("Account restore was refused"));
      return outcome;
    }
    try {
      attemptLimiter.reset(username);
    } catch (RuntimeException failure) {
      log.warn("Account restored but the attempt counter could not be cleared; it will expire");
    }
    log.info("Advice seeker {} took back the deletion of their account", operation.userId());
    return outcome;
  }

  /** A live-chat guest account goes with the live-chat clean-up and is never brought back. */
  private boolean isOrdinaryAccount(User user) {
    return !user.isTemporaryAccount() && !liveChatClaims.existsById(user.getUserId());
  }

  private AccountRestoreOutcome checkCredentials(String username, String password, String otp) {
    SecondFactorCheck check =
        identityAuthentication.verifyPasswordAndSecondFactor(username, password, otp);
    return switch (check) {
      case VERIFIED -> AccountRestoreOutcome.RESTORED;
      case CODE_SENT -> AccountRestoreOutcome.SECOND_FACTOR_REQUIRED;
      case TOO_MANY_ATTEMPTS -> AccountRestoreOutcome.TOO_MANY_ATTEMPTS;
      case REJECTED ->
          // No code given: tell a missing app code from a wrong password, so the advice seeker
          // is asked for the code. A wrong code stays an ordinary refusal.
          StringUtils.isBlank(otp)
                  && identityAuthentication.verifyPasswordIgnoringSecondFactor(username, password)
              ? AccountRestoreOutcome.SECOND_FACTOR_REQUIRED
              : AccountRestoreOutcome.REJECTED;
    };
  }

  /**
   * Switches the login off and gives the claim back. If the identity provider cannot be reached,
   * the claim stays as a repair order and the repair run retries it.
   */
  private void switchLoginOffAgain(
      IdentityReactivationOperation operation, RuntimeException reason) {
    try {
      repairWriter.compensate(operation, reason);
    } catch (RuntimeException compensationFailure) {
      log.error(
          "Could not switch the login of {} off again after a refused account restore; "
              + "the repair run retries it",
          operation.userId(),
          compensationFailure);
      if (reason != compensationFailure) {
        reason.addSuppressed(compensationFailure);
      }
    }
  }
}

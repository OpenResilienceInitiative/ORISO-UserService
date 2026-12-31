package de.caritas.cob.userservice.api.service.user;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.NotificationsSettingsDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.helper.json.JsonSerializationUtils;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.port.out.IdentityDeactivator;
import de.caritas.cob.userservice.api.port.out.IdentityEmailAddressUpdater;
import de.caritas.cob.userservice.api.service.AskerEmailCollectionPolicy;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.notification.AskerNotificationChannelPolicy;
import de.caritas.cob.userservice.api.service.notification.SupervisorAddedEmailNotificationService;
import de.caritas.cob.userservice.api.service.session.DeletionNoticeService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionLifecycleService;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

/** Service class to provide methods to access and modify the currently validated user account. */
@Service
@RequiredArgsConstructor
@Slf4j
public class UserAccountService {
  private final @NonNull de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService
      liveChatClaims;

  private final @NonNull UserService userService;
  private final @NonNull AskerEmailCollectionPolicy emailCollectionPolicy;
  private final @NonNull ConsultantService consultantService;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull IdentityClient identityClient;
  private final @NonNull IdentityEmailAddressUpdater identityEmailAddressUpdater;
  private final @NonNull IdentityDeactivator identityDeactivator;
  private final @NonNull UserHelper userHelper;

  private final @NonNull IdentityClientConfig identityClientConfig;

  private final @NonNull SupervisorAddedEmailNotificationService
      supervisorAddedEmailNotificationService;
  private final @NonNull DeletionLifecycleService deletionLifecycleService;
  private final @NonNull DeletionNoticeService deletionNoticeService;
  private final @NonNull de.caritas.cob.userservice.api.workflow.delete.service.AskerEnquiryCloser
      askerEnquiryCloser;

  public Optional<User> findUserByEmail(String email) {
    return this.userService.findUserByEmail(email);
  }

  public Optional<Consultant> findConsultantByEmail(String email) {
    return this.consultantService.findConsultantByEmail(email);
  }

  /** Tries to retrieve the active user of the current {@link AuthenticatedUser}. */
  public User retrieveValidatedUser() {
    String userId = this.authenticatedUser.getUserId();
    Optional<User> active = this.userService.getUser(userId);
    if (active.isPresent()) {
      return active.get();
    }
    if (this.userService.findDeletedById(userId).isPresent()) {
      throw new ForbiddenException(
          String.format("User with id %s is flagged for deletion and cannot log in", userId));
    }
    throw new InternalServerErrorException(String.format("User with id %s not found", userId));
  }

  /**
   * Tries to retrieve the consultant of the current {@link AuthenticatedUser} and throws an 500 -
   * Server Error if {@link Consultant} is not present.
   *
   * @return the validated {@link Consultant}
   */
  public Consultant retrieveValidatedConsultant() {
    return retrieveValidatedConsultantById(this.authenticatedUser.getUserId());
  }

  /**
   * Tries to retrieve the consultant by given id and throws an 500 - Server Error if {@link
   * Consultant} is not present.
   *
   * @param consultantId the id to search for
   * @return the validated {@link Consultant}
   */
  public Consultant retrieveValidatedConsultantById(String consultantId) {
    Optional<Consultant> active = this.consultantService.getConsultant(consultantId);
    if (active.isPresent()) {
      return active.get();
    }
    // Check whether the consultant exists but has been soft-deleted / flagged for deletion.
    // In that case we must not leak a 500; a 403 is the appropriate response.
    boolean softDeleted =
        this.consultantService.findConsultantIncludingDeleted(consultantId).isPresent();
    if (softDeleted) {
      throw new ForbiddenException(
          String.format(
              "Consultant with id %s is flagged for deletion and cannot log in", consultantId));
    }
    throw new InternalServerErrorException(
        String.format("Consultant with id %s not found", consultantId));
  }

  /**
   * Tries to retrieve the team consultant of the current {@link AuthenticatedUser} and throws an
   * 403 - Forbidden Error if {@link Consultant} is not a team consultant.
   *
   * @return the validated {@link Consultant}
   */
  public Consultant retrieveValidatedTeamConsultant() {
    Consultant consultant = retrieveValidatedConsultant();
    if (consultant.isTeamConsultant()) {
      return consultant;
    }
    throw new ForbiddenException(
        String.format(
            "Consultant with id %s is no team consultant and therefore not allowed to get team "
                + "sessions.",
            authenticatedUser.getUserId()));
  }

  /**
   * Updates the email address of the current authenticated user in Keycloak and the ORISO data
   * stores.
   *
   * @param optionalEmail the new email address, potentially empty
   */
  public void changeUserAccountEmailAddress(Optional<String> optionalEmail) {
    ensureCurrentAccountIsWritable();
    if (optionalEmail.isPresent() && authenticatedUser.isAnonymous()) {
      throw new ForbiddenException("Anonymous live-chat accounts cannot add an email address");
    }
    var userId = authenticatedUser.getUserId();
    var email = optionalEmail.orElseGet(() -> userHelper.getDummyEmail(userId));
    Optional<Consultant> consultantOpt = consultantService.getConsultant(userId);
    Optional<User> userOpt = userService.getUser(userId);
    if (optionalEmail.isPresent()
        && userOpt.isPresent()
        && !AskerEmailCollectionPolicy.sameAddress(userOpt.get().getEmail(), optionalEmail.get())) {
      emailCollectionPolicy.requireForAccount(userOpt.get());
    }
    LanguageCode notificationLanguage =
        userOpt
            .map(User::getLanguageCode)
            .orElseGet(() -> consultantOpt.map(Consultant::getLanguageCode).orElse(null));
    if (optionalEmail.isPresent()) {
      try {
        OrisoEmailRenderer.Tone.of(notificationLanguage);
      } catch (IllegalArgumentException unsupportedLanguage) {
        log.warn(
            "Email-change language is missing or unsupported; using the German product default");
        notificationLanguage = LanguageCode.de;
      }
    }
    LanguageCode validatedNotificationLanguage = notificationLanguage;

    optionalEmail.ifPresentOrElse(
        identityEmailAddressUpdater::updateCurrentUserEmail,
        identityEmailAddressUpdater::deleteCurrentUserEmail);
    consultantOpt.ifPresent(consultant -> updateConsultantEmail(consultant, email));
    userOpt.ifPresent(user -> updateUserEmail(user, email));

    optionalEmail.ifPresent(
        updatedEmail -> {
          Long tenantId =
              userOpt
                  .map(User::getTenantId)
                  .orElse(consultantOpt.map(Consultant::getTenantId).orElse(null));
          String username =
              userOpt
                  .map(User::getUsername)
                  .orElse(consultantOpt.map(Consultant::getUsername).orElse(userId));
          supervisorAddedEmailNotificationService.notifyEmailAddressChanged(
              username,
              updatedEmail,
              tenantId,
              TenantContext.getCurrentTenantData(),
              authenticatedUser.getAccessToken(),
              validatedNotificationLanguage);
        });
  }

  private void updateConsultantEmail(Consultant consultant, String email) {
    consultant.setEmail(email);
    this.consultantService.saveConsultant(consultant);
  }

  void updateUserEmail(User user, String email) {
    setInitialEmailNotificationsSettingsForNewEmailAddress(user, email);
    user.setEmail(email);
    this.userService.saveUser(user);
  }

  private void setInitialEmailNotificationsSettingsForNewEmailAddress(User user, String email) {
    if (isBlankOrInitialDummyEmail(user) && email != null) {
      user.setNotificationsEnabled(true);
      user.setNotificationsSettings(
          JsonSerializationUtils.serializeToJsonString(activeNotificationsForAdviceSeeker()));
    }
  }

  private boolean isBlankOrInitialDummyEmail(User user) {
    return StringUtils.isBlank(user.getEmail()) || hasInitiallySetDummyEmail(user);
  }

  private boolean hasInitiallySetDummyEmail(User user) {
    return identityClientConfig.getEmailDummySuffix() != null
        && user.getEmail().endsWith(identityClientConfig.getEmailDummySuffix());
  }

  private NotificationsSettingsDTO activeNotificationsForAdviceSeeker() {
    NotificationsSettingsDTO notificationsSettingsDTO = new NotificationsSettingsDTO();
    notificationsSettingsDTO.setReassignmentNotificationEnabled(true);
    notificationsSettingsDTO.setAppointmentNotificationEnabled(true);
    notificationsSettingsDTO.setNewChatMessageNotificationEnabled(true);
    return notificationsSettingsDTO;
  }

  /**
   * Flags the account of the currently authenticated user for deletion and then deactivates their
   * Keycloak account. In this order a failure never leaves a login that is switched off and never
   * deleted: an unsaved flag changes nothing, and a login that stays on goes with the account.
   */
  public void deactivateAndFlagUserAccountForDeletion() {
    User user = retrieveValidatedUser();
    liveChatClaims.claimIntentionalDeletion(user.getUserId());
    deletionLifecycleService.beginUserDeletion(user, user.getUserId());
    userService.saveUser(user);
    deactivateLoginOfFlaggedUser(user);
    askerEnquiryCloser.closeOpenEnquiries(user);
    deletionNoticeService.accountDeletionScheduled(user);
  }

  private void deactivateLoginOfFlaggedUser(User user) {
    try {
      this.identityDeactivator.deactivateUser(user.getUserId());
    } catch (RuntimeException exception) {
      // The deletion is stored and will remove the login; the request cannot be repeated.
      log.error(
          "Could not switch off the login of {}, whose account is flagged for deletion",
          user.getUserId(),
          exception);
    }
  }

  /**
   * Updates or sets the mobile client token of the current authenticated user in database.
   *
   * @param mobileToken the new mobile device identifier token
   */
  @org.springframework.transaction.annotation.Transactional
  public void updateUserMobileToken(String mobileToken) {
    ensureCurrentAccountIsWritable();
    if (mobileToken != null && !mobileToken.isBlank()) ensurePushRegistrationAllowed();
    // #1662: write to the row read under the lock "Konto behalten" takes. User has no version
    // column; a copy read before a concurrent keep would merge temporary_account back.
    this.userService
        .getUserForUpdate(this.authenticatedUser.getUserId())
        .ifPresent(user -> updateMobileToken(user, mobileToken));
  }

  private void updateMobileToken(User user, String mobileToken) {
    user.setMobileToken(mobileToken);
    this.userService.saveUser(user);
  }

  /**
   * Adds a mobile client token of the current authenticated user in database.
   *
   * @param mobileToken the mobile device identifier token to be added
   */
  public void addMobileAppToken(String mobileToken) {
    ensureCurrentAccountIsWritable();
    ensurePushRegistrationAllowed();
    this.userService.addMobileAppToken(this.authenticatedUser.getUserId(), mobileToken);
    this.consultantService.addMobileAppToken(this.authenticatedUser.getUserId(), mobileToken);
  }

  /** #1662: a temporary account cannot register a device or browser for push notifications. */
  private void ensurePushRegistrationAllowed() {
    this.userService
        .getUser(this.authenticatedUser.getUserId())
        .ifPresent(AskerNotificationChannelPolicy::requireNotificationOptInAllowed);
  }

  private void ensureCurrentAccountIsWritable() {
    String userId = this.authenticatedUser.getUserId();
    // getUser filters deleteDate IS NULL, so on its own it can never return an account in a
    // deletion lifecycle state — every branch of assertWritable(User) below would be unreachable.
    // The soft-deleted account is exactly the one the safeguard exists to freeze, so fall back to
    // the lookup that includes it.
    this.userService
        .getUser(userId)
        .or(() -> this.userService.findDeletedById(userId))
        .ifPresent(this::assertWritable);
    // Same reasoning as for the user above: getConsultant filters deleteDate IS NULL, so the
    // consultant in the safeguard window is only found by the lookup that includes deleted ones.
    this.consultantService
        .getConsultant(userId)
        .or(() -> this.consultantService.findConsultantIncludingDeleted(userId))
        .ifPresent(this::assertWritable);
  }

  private void assertWritable(User user) {
    if (user.getDeleteDate() != null && isFrozen(user.getDeletionLifecycleState())) {
      throw new ForbiddenException("Account is in read-only safeguard mode.");
    }
  }

  // The same frozen states as for an asker: a consultant claimed by the nightly purge
  // (HARD_DELETE_IN_PROGRESS, then HARD_DELETE_PARTIAL_FAILURE on a failed run) must not write
  // either.
  private void assertWritable(Consultant consultant) {
    if (consultant.getDeleteDate() != null && isFrozen(consultant.getDeletionLifecycleState())) {
      throw new ForbiddenException("Account is in read-only safeguard mode.");
    }
  }

  private static boolean isFrozen(DeletionLifecycleState state) {
    return state == DeletionLifecycleState.READ_ONLY_SAFEGUARD
        || state == DeletionLifecycleState.REACTIVATION_IN_PROGRESS
        || state == DeletionLifecycleState.REACTIVATION_REPAIR_REQUIRED
        || state == DeletionLifecycleState.HARD_DELETE_IN_PROGRESS
        || state == DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE;
  }
}

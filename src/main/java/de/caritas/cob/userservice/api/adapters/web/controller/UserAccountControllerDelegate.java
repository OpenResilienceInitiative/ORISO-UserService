package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.AbsenceDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.DeleteUserAccountDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MasterKeyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MobileTokenDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.PasswordDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.PatchUserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDataResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.ConsultantDtoMapper;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.admin.service.consultant.update.ConsultantUpdateService;
import de.caritas.cob.userservice.api.config.VideoChatConfig;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.facade.userdata.AgencyAdminDataProvider;
import de.caritas.cob.userservice.api.facade.userdata.AskerDataProvider;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataFacade;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataProvider;
import de.caritas.cob.userservice.api.facade.userdata.KeycloakUserDataProvider;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.PasswordPolicy;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.identity.IdentityOtpCredential;
import de.caritas.cob.userservice.api.identity.IdentityOtpType;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.port.in.IdentityManaging;
import de.caritas.cob.userservice.api.port.in.IdentityPolicy;
import de.caritas.cob.userservice.api.port.in.Messaging;
import de.caritas.cob.userservice.api.service.AskerEmailCollectionPolicy;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.DecryptionService;
import de.caritas.cob.userservice.api.service.LogService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import jakarta.ws.rs.InternalServerErrorException;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@RequiredArgsConstructor
class UserAccountControllerDelegate {

  private final @NonNull UserAccountService userAccountProvider;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull DecryptionService decryptionService;
  private final @NonNull ConsultantDataFacade consultantDataFacade;
  private final @NonNull IdentityPolicy identityPolicy;
  private final @NonNull IdentityManaging identityManager;
  private final @NonNull AccountManaging accountManager;
  private final @NonNull Messaging messenger;
  private final @NonNull ConsultantDtoMapper consultantDtoMapper;
  private final @NonNull UserDtoMapper userDtoMapper;
  private final @NonNull ConsultantService consultantService;
  private final @NonNull ConsultantUpdateService consultantUpdateService;
  private final @NonNull ConsultantDataProvider consultantDataProvider;
  private final @NonNull AskerDataProvider askerDataProvider;
  private final @NonNull VideoChatConfig videoChatConfig;
  private final @NonNull KeycloakUserDataProvider keycloakUserDataProvider;
  private final @NonNull AgencyAdminDataProvider agencyAdminDataProvider;
  private final @NonNull UsernameTranscoder usernameTranscoder;
  private final @NonNull AskerEmailCollectionPolicy emailCollectionPolicy;

  ResponseEntity<Void> updateAbsence(AbsenceDTO absence) {
    var consultant = userAccountProvider.retrieveValidatedConsultant();
    this.consultantDataFacade.updateConsultantAbsent(consultant, absence);

    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<UserDataResponseDTO> getUserData() {
    UserDataResponseDTO partialUserData;
    if (authenticatedUser.isConsultant()) {
      var consultant = userAccountProvider.retrieveValidatedConsultant();
      partialUserData = consultantDataProvider.retrieveData(consultant);
      enrichConsultantDisplayName(partialUserData);
      enrichConsultantAvailability(partialUserData);
    } else if (authenticatedUser.isStatisticsReader()) {
      // Read-only statistics account (#1666): Keycloak profile only; 2FA is mandatory.
      partialUserData = keycloakUserDataProvider.retrieveAuthenticatedUserData();
      partialUserData.setEncourage2fa(true);
    } else if (isTenantAdmin() || isAgencyAdmin()) {
      // A Beratungsstellen-Admin needs their assigned agencies so the Admin UI can land them on
      // their own agency. The tenant-admin branch stays Keycloak-only.
      partialUserData =
          isTenantAdmin()
              ? keycloakUserDataProvider.retrieveAuthenticatedUserData()
              : agencyAdminDataProvider.retrieveData();
      // Only ask a platform admin to set 2FA up when the OTP role policy would actually
      // let them finish. Encouraging it unconditionally deadlocks the admin UI: the
      // client gates on isToEncourage && !isActive, but isActive can never become true
      // while the policy denies OTP (the credential is never read), and every setup
      // endpoint rejects the attempt with 409. See assertTwoFactorAuthAllowed in
      // UserTwoFactorAuthControllerDelegate.
      if (authenticatedUser.isPlatformAdmin() && isOtpAllowed()) {
        partialUserData.setEncourage2fa(true);
      }
    } else {
      var user = userAccountProvider.retrieveValidatedUser();
      refuseDeletedTemporaryAccount(user);
      partialUserData = askerDataProvider.retrieveData(user);
      partialUserData.setIsAskerEmailCollectionAllowed(
          !authenticatedUser.isAnonymous() && emailCollectionPolicy.capabilityForAccount(user));
    }
    var otpInfoDTO = retrieveOtpCredentialIfAllowed();

    var fullUserData =
        userDtoMapper.userDataOf(
            partialUserData,
            otpInfoDTO,
            videoChatConfig.getE2eEncryptionEnabled(),
            identityPolicy.isConsultantDisplayNameAllowed());

    return new ResponseEntity<>(fullUserData, HttpStatus.OK);
  }

  private void enrichConsultantDisplayName(UserDataResponseDTO userData) {
    try {
      accountManager
          .findConsultant(authenticatedUser.getUserId())
          .ifPresent(
              consultantMap -> userData.setDisplayName(userDtoMapper.displayNameOf(consultantMap)));
    } catch (Exception ex) {
      log.warn(
          "Could not enrich display name for consultant {}; returning user data without display name",
          authenticatedUser.getUserId(),
          ex);
    }
  }

  private void enrichConsultantAvailability(UserDataResponseDTO userData) {
    try {
      userData.setAvailable(messenger.getAvailability(authenticatedUser.getUserId()));
    } catch (Exception ex) {
      log.warn(
          "Could not enrich availability for consultant {}; returning user data without availability",
          authenticatedUser.getUserId(),
          ex);
    }
  }

  /**
   * A guest account is deleted some time after its conversation (ADR-029): the Keycloak user goes,
   * the row stays as a tombstone. A browser that is still open keeps a token until it runs out, and
   * the OTP lookup below then failed on the missing Keycloak user with a 503 (Dev, 25 Nov 2026).
   * The account is gone, so the answer is "not signed in", with the reason.
   */
  private void refuseDeletedTemporaryAccount(de.caritas.cob.userservice.api.model.User user) {
    var snapshot = user.getTemporaryAccountSnapshot();
    if (snapshot != null && snapshot.getDeletionStartedAt() != null) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.TEMPORARY_ACCOUNT_DELETED, HttpStatus.UNAUTHORIZED);
    }
  }

  private boolean isOtpAllowed() {
    return identityPolicy.isTwoFactorAuthenticationAllowed(authenticatedUser.getRoles());
  }

  private IdentityOtpCredential retrieveOtpCredentialIfAllowed() {
    if (!isOtpAllowed()) {
      return null;
    }
    try {
      return identityManager.getOtpCredential(
          usernameTranscoder.encodeUsername(authenticatedUser.getUsername()));
    } catch (RuntimeException ex) {
      log.warn(
          "Could not retrieve OTP credential for authenticated user {}",
          authenticatedUser.getUserId(),
          ex);
      // A failed identity lookup says nothing about whether the user already has a credential.
      // Returning an empty credential would incorrectly start a new 2FA setup.
      throw new ServiceUnavailableException("OTP credential lookup unavailable");
    }
  }

  /**
   * The e-mail factor sends its login codes to the account's e-mail address, so changing or
   * removing that address would move or cut off the factor without its code (ORISO-Admin#940). The
   * factor is removed first with DELETE /users/2fa. A failed lookup answers 503 and changes
   * nothing.
   */
  private void assertNoActiveEmailSecondFactor() {
    var credential = retrieveOtpCredentialIfAllowed();
    if (credential != null
        && Boolean.TRUE.equals(credential.setup())
        && credential.type() == IdentityOtpType.EMAIL) {
      throw new ConflictException(
          "The e-mail second factor is active",
          HttpStatusExceptionReason.EMAIL_SECOND_FACTOR_ACTIVE);
    }
  }

  private boolean isAgencyAdmin() {
    return authenticatedUser.isAgencySuperAdmin() || authenticatedUser.isRestrictedAgencyAdmin();
  }

  private boolean isTenantAdmin() {
    return authenticatedUser.isSingleTenantAdmin() || authenticatedUser.isTenantSuperAdmin();
  }

  ResponseEntity<Void> patchUser(PatchUserDTO patchUserDTO) {
    validateMagicLinkTogglePrerequisites(patchUserDTO);

    var userId = authenticatedUser.getUserId();
    var patchMap =
        userDtoMapper
            .mapOf(patchUserDTO, authenticatedUser)
            .orElseThrow(
                () -> new BadRequestException("Invalid payload: at least one property expected"));

    Optional<Map<String, Object>> patchResponse = accountManager.patchUser(patchMap);
    if (patchResponse.isEmpty()) {
      throw new NotFoundException(
          "User with id %s not found in user or consultant repository", userId);
    }

    userDtoMapper
        .preferredLanguageOf(patchUserDTO)
        .ifPresent(lang -> identityManager.changeLanguage(userId, lang));

    userDtoMapper
        .availableOf(patchUserDTO)
        .filter(available -> authenticatedUser.isConsultant())
        .ifPresent(available -> messenger.setAvailability(userId, available));

    return ResponseEntity.noContent().build();
  }

  private void validateMagicLinkTogglePrerequisites(PatchUserDTO patchUserDTO) {
    if (!Boolean.TRUE.equals(patchUserDTO.getMagicLinkLoginEnabled())) {
      return;
    }

    String email = null;
    if (authenticatedUser.isConsultant()) {
      email = userAccountProvider.retrieveValidatedConsultant().getEmail();
    } else if (authenticatedUser.isAdviceSeeker()) {
      email = userAccountProvider.retrieveValidatedUser().getEmail();
    }

    boolean hasRealEmail = identityPolicy.isProfileEmailUsableForMagicLink(email);
    if (!hasRealEmail) {
      throw new BadRequestException(
          "Magic link login can only be enabled when a profile email is set.");
    }
  }

  ResponseEntity<Void> updateConsultantData(UpdateConsultantDTO updateConsultantDTO) {
    var consultantId = authenticatedUser.getUserId();
    var consultant =
        consultantService
            .getConsultant(consultantId)
            .orElseThrow(
                () -> new NotFoundException("Consultant with id %s not found", consultantId));

    var updateAdminConsultantDTO =
        consultantDtoMapper.updateAdminConsultantOf(updateConsultantDTO, consultant);
    // Self-service: a requested public slug waits for admin approval instead of going live.
    consultantUpdateService.updateConsultant(consultantId, updateAdminConsultantDTO, false);

    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> updatePassword(PasswordDTO passwordDTO) {
    if (!PasswordPolicy.isLongEnough(passwordDTO.getNewPassword())) {
      throw new BadRequestException(
          "The new password must be at least " + PasswordPolicy.MIN_LENGTH + " characters long");
    }
    // Re-submitting the current password changes nothing, yet it would clear the account-setup
    // requirement and leave the account on the password its administrator still knows.
    if (passwordDTO.getNewPassword() != null
        && passwordDTO.getNewPassword().equals(passwordDTO.getOldPassword())) {
      throw new ConflictException("The new password must differ from the current one");
    }

    var username = authenticatedUser.getUsername();
    var encodedUsername = usernameTranscoder.encodeUsername(username);
    if (!identityManager.validatePasswordIgnoring2fa(
        encodedUsername, passwordDTO.getOldPassword())) {
      var message = String.format("Could not log in user %s into Keycloak", username);
      throw new BadRequestException(message);
    }

    var userId = authenticatedUser.getUserId();
    if (!identityManager.changePassword(userId, passwordDTO.getNewPassword())) {
      var message = String.format("Could not update password of user %s", userId);
      throw new InternalServerErrorException(message);
    }
    clearPasswordChangeRequirement(userId);

    return new ResponseEntity<>(HttpStatus.OK);
  }

  /**
   * Opens the account-setup gate once the counsellor's password is their own. Only reached after a
   * successful change, so a failed attempt leaves the requirement standing. Accounts without a
   * consultant row have nothing to clear, which is not an error.
   */
  private void clearPasswordChangeRequirement(String userId) {
    consultantService
        .getConsultant(userId)
        .filter(consultant -> Boolean.TRUE.equals(consultant.getPasswordChangeRequired()))
        .ifPresent(
            consultant -> {
              consultant.setPasswordChangeRequired(false);
              consultantService.saveConsultant(consultant);
            });
  }

  ResponseEntity<Void> updateKey(MasterKeyDTO masterKey) {
    if (!decryptionService.getMasterKey().equals(masterKey.getMasterKey())) {
      decryptionService.updateMasterKey(masterKey.getMasterKey());
      LogService.logInfo("MasterKey updated");
      return new ResponseEntity<>(HttpStatus.OK);
    }

    return new ResponseEntity<>(HttpStatus.CONFLICT);
  }

  ResponseEntity<Void> updateEmailAddress(String emailAddress) {
    assertNoActiveEmailSecondFactor();
    var lowerCaseEmail = Optional.of(emailAddress.toLowerCase(Locale.ROOT));
    userAccountProvider.changeUserAccountEmailAddress(lowerCaseEmail);

    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> deleteEmailAddress() {
    assertNoActiveEmailSecondFactor();
    userAccountProvider.changeUserAccountEmailAddress(Optional.empty());

    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> deactivateAndFlagUserAccountForDeletion(
      DeleteUserAccountDTO deleteUserAccountDTO) {
    var username = authenticatedUser.getUsername();
    var password = deleteUserAccountDTO.getPassword();
    var passwordValid = identityManager.validatePasswordIgnoring2fa(username, password);
    if (!passwordValid) {
      var encodedUsername = usernameTranscoder.encodeUsername(username);
      passwordValid =
          !encodedUsername.equals(username)
              && identityManager.validatePasswordIgnoring2fa(encodedUsername, password);
    }
    if (!passwordValid) {
      var message = String.format("Could not log in user %s into Keycloak", username);
      throw new BadRequestException(message);
    }

    userAccountProvider.deactivateAndFlagUserAccountForDeletion();

    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> updateMobileToken(MobileTokenDTO mobileTokenDTO) {
    this.userAccountProvider.updateUserMobileToken(mobileTokenDTO.getToken());
    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> addMobileAppToken(MobileTokenDTO mobileTokenDTO) {
    this.userAccountProvider.addMobileAppToken(mobileTokenDTO.getToken());
    return new ResponseEntity<>(HttpStatus.OK);
  }
}

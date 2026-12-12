package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.DeleteTwoFactorAuthDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.EmailDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.OneTimePasswordDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.identity.IdentityOtpType;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.port.in.IdentityManaging;
import de.caritas.cob.userservice.api.port.in.IdentityPolicy;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteService;
import java.util.Locale;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class UserTwoFactorAuthControllerDelegate {

  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull IdentityPolicy identityPolicy;
  private final @NonNull IdentityManaging identityManager;
  private final @NonNull AccountManaging accountManager;
  private final @NonNull AccountInviteService accountInviteService;
  private final @NonNull UserDtoMapper userDtoMapper;
  private final @NonNull UsernameTranscoder usernameTranscoder;

  ResponseEntity<Void> startTwoFactorAuthByEmailSetup(EmailDTO emailDTO) {
    assertTwoFactorAuthAllowed();

    var username = usernameTranscoder.encodeUsername(authenticatedUser.getUsername());
    assertNoActiveSecondFactor(username);
    var email = emailDTO.getEmail().toLowerCase(Locale.ROOT);

    if (!identityManager.isEmailAvailableOrOwn(username, email)) {
      return new ResponseEntity<>(HttpStatus.PRECONDITION_FAILED);
    }

    var verificationStart = identityManager.setUpOneTimePassword(username, email);
    if (!verificationStart.started()) {
      throw new InternalServerErrorException(verificationStart.failureMessage());
    }

    return ResponseEntity.noContent().build();
  }

  ResponseEntity<Void> finishTwoFactorAuthByEmailSetup(String tan) {
    assertTwoFactorAuthAllowed();

    var username = usernameTranscoder.encodeUsername(authenticatedUser.getUsername());
    // The identity provider would swap an active app factor for the new e-mail one. An active
    // e-mail factor it refuses itself (412).
    var credential = identityManager.getOtpCredential(username);
    if (Boolean.TRUE.equals(credential.setup()) && credential.type() == IdentityOtpType.APP) {
      throw secondFactorAlreadyActive();
    }
    var validationResult = identityManager.validateOneTimePassword(username, tan);

    if (validationResult.created()) {
      var patchMap = userDtoMapper.mapOf(validationResult.email(), authenticatedUser);
      accountManager.patchUser(patchMap);
      accountInviteService.markTwoFactorActive(authenticatedUser.getUserId());
      return ResponseEntity.noContent().build();
    }
    if (validationResult.attemptsLeft()) {
      return ResponseEntity.badRequest().build();
    }
    if (validationResult.createdBefore()) {
      return ResponseEntity.status(HttpStatus.PRECONDITION_FAILED).build();
    }

    return new ResponseEntity<>(HttpStatus.TOO_MANY_REQUESTS);
  }

  ResponseEntity<Void> activateTwoFactorAuthByApp(OneTimePasswordDTO oneTimePasswordDTO) {
    assertTwoFactorAuthAllowed();

    var username = usernameTranscoder.encodeUsername(authenticatedUser.getUsername());
    assertNoActiveSecondFactor(username);
    var isValid =
        identityManager.setUpOneTimePassword(
            username, oneTimePasswordDTO.getOtp(), oneTimePasswordDTO.getSecret());

    if (isValid) {
      accountInviteService.markTwoFactorActive(authenticatedUser.getUserId());
      return ResponseEntity.ok().build();
    }
    return ResponseEntity.badRequest().build();
  }

  /**
   * Removes the second factor only after password and a code of that factor are proven, so a
   * borrowed session alone cannot switch it off (ORISO-Admin#940).
   */
  ResponseEntity<Void> deactivateTwoFactorAuthByApp(DeleteTwoFactorAuthDTO request) {
    var username = usernameTranscoder.encodeUsername(authenticatedUser.getUsername());
    var check =
        identityManager.validatePasswordAndSecondFactor(
            username, request.getPassword(), request.getOtp());

    return switch (check) {
      case VERIFIED -> {
        identityManager.deleteOneTimePassword(username);
        accountInviteService.markTwoFactorPendingSetup(authenticatedUser.getUserId());
        yield ResponseEntity.ok().build();
      }
      case CODE_SENT -> ResponseEntity.accepted().build();
      case TOO_MANY_ATTEMPTS -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
      case REJECTED -> ResponseEntity.badRequest().build();
    };
  }

  /** Replacing an active factor goes through {@link #deactivateTwoFactorAuthByApp}. */
  private void assertNoActiveSecondFactor(String username) {
    if (Boolean.TRUE.equals(identityManager.getOtpCredential(username).setup())) {
      throw secondFactorAlreadyActive();
    }
  }

  private static ConflictException secondFactorAlreadyActive() {
    return new ConflictException(
        "A second factor is already active",
        HttpStatusExceptionReason.SECOND_FACTOR_ALREADY_ACTIVE);
  }

  /**
   * The OTP role policy must gate every 2FA setup path — app and email alike — so a role with 2FA
   * disabled cannot sidestep the policy by choosing the email flow.
   */
  private void assertTwoFactorAuthAllowed() {
    if (!identityPolicy.isTwoFactorAuthenticationAllowed(authenticatedUser.getRoles())) {
      throw new ConflictException("2FA is disabled for user role");
    }
  }
}

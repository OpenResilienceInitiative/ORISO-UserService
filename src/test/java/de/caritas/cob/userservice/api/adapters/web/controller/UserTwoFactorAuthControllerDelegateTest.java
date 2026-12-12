package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.DeleteTwoFactorAuthDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.EmailDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.OneTimePasswordDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.identity.IdentityEmailVerification;
import de.caritas.cob.userservice.api.identity.IdentityEmailVerificationStart;
import de.caritas.cob.userservice.api.identity.IdentityOtpCredential;
import de.caritas.cob.userservice.api.identity.IdentityOtpType;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.port.in.IdentityManaging;
import de.caritas.cob.userservice.api.port.in.IdentityPolicy;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication.SecondFactorCheck;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteService;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class UserTwoFactorAuthControllerDelegateTest {

  private static final String USERNAME = "plain-user";
  private static final String ENCODED_USERNAME = "encoded-user";
  private static final String OTP = "123456";
  private static final String SECRET = "12345678901234567890123456789012";
  private static final String PASSWORD = "not-a-real-password";

  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private IdentityPolicy identityPolicy;
  @Mock private IdentityManaging identityManager;
  @Mock private AccountManaging accountManager;
  @Mock private AccountInviteService accountInviteService;
  @Mock private UserDtoMapper userDtoMapper;
  @Mock private UsernameTranscoder usernameTranscoder;

  @InjectMocks private UserTwoFactorAuthControllerDelegate delegate;

  @Test
  void startTwoFactorAuthByEmailSetupShouldCreateOtpForNormalizedEmail() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenNoActiveSecondFactor();
    when(identityManager.isEmailAvailableOrOwn(ENCODED_USERNAME, "person@example.org"))
        .thenReturn(true);
    when(identityManager.setUpOneTimePassword(ENCODED_USERNAME, "person@example.org"))
        .thenReturn(IdentityEmailVerificationStart.success());

    var response = delegate.startTwoFactorAuthByEmailSetup(new EmailDTO("PERSON@EXAMPLE.ORG"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    verify(identityManager).setUpOneTimePassword(ENCODED_USERNAME, "person@example.org");
  }

  @Test
  void startTwoFactorAuthByEmailSetupShouldThrowProjectExceptionWhenOtpSetupFails() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenNoActiveSecondFactor();
    when(identityManager.isEmailAvailableOrOwn(ENCODED_USERNAME, "person@example.org"))
        .thenReturn(true);
    when(identityManager.setUpOneTimePassword(ENCODED_USERNAME, "person@example.org"))
        .thenReturn(IdentityEmailVerificationStart.failure("OTP setup failed"));

    assertThatThrownBy(
            () -> delegate.startTwoFactorAuthByEmailSetup(new EmailDTO("PERSON@EXAMPLE.ORG")))
        .isInstanceOf(InternalServerErrorException.class)
        .hasMessage("OTP setup failed");
  }

  @Test
  void startTwoFactorAuthByEmailSetupShouldReturnPreconditionFailedWhenEmailIsUnavailable() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenNoActiveSecondFactor();
    when(identityManager.isEmailAvailableOrOwn(ENCODED_USERNAME, "person@example.org"))
        .thenReturn(false);

    var response = delegate.startTwoFactorAuthByEmailSetup(new EmailDTO("PERSON@EXAMPLE.ORG"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
    verify(identityManager, never()).setUpOneTimePassword(ENCODED_USERNAME, "person@example.org");
  }

  @Test
  void finishTwoFactorAuthByEmailSetupShouldPatchUserWhenOtpWasCreated() {
    allowOtpForCurrentRoles();
    var patchMap = Map.<String, Object>of("email", "person@example.org");
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenNoActiveSecondFactor();
    when(identityManager.validateOneTimePassword(ENCODED_USERNAME, OTP))
        .thenReturn(new IdentityEmailVerification(true, false, false, "person@example.org"));
    when(userDtoMapper.mapOf("person@example.org", authenticatedUser)).thenReturn(patchMap);

    var response = delegate.finishTwoFactorAuthByEmailSetup(OTP);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    verify(accountManager).patchUser(patchMap);
    verify(accountInviteService).markTwoFactorActive(authenticatedUser.getUserId());
  }

  @Test
  void finishTwoFactorAuthByEmailSetupShouldReturnBadRequestWhenAttemptsRemain() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenNoActiveSecondFactor();
    when(identityManager.validateOneTimePassword(ENCODED_USERNAME, OTP))
        .thenReturn(new IdentityEmailVerification(false, false, true, null));

    var response = delegate.finishTwoFactorAuthByEmailSetup(OTP);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    verifyNoInteractions(accountManager);
  }

  @Test
  void finishTwoFactorAuthByEmailSetupShouldReturnPreconditionFailedWhenOtpAlreadyCreated() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenNoActiveSecondFactor();
    when(identityManager.validateOneTimePassword(ENCODED_USERNAME, OTP))
        .thenReturn(new IdentityEmailVerification(false, true, false, null));

    var response = delegate.finishTwoFactorAuthByEmailSetup(OTP);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
    verifyNoInteractions(accountManager);
  }

  @Test
  void finishTwoFactorAuthByEmailSetupShouldReturnTooManyRequestsWhenAttemptsAreExhausted() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenNoActiveSecondFactor();
    when(identityManager.validateOneTimePassword(ENCODED_USERNAME, OTP))
        .thenReturn(new IdentityEmailVerification(false, false, false, null));

    var response = delegate.finishTwoFactorAuthByEmailSetup(OTP);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    verifyNoInteractions(accountManager);
  }

  @Test
  void activateTwoFactorAuthByAppShouldRejectRoleWithoutOtpPolicy() {
    when(identityPolicy.isTwoFactorAuthenticationAllowed(anySet())).thenReturn(false);

    assertThatThrownBy(() -> delegate.activateTwoFactorAuthByApp(oneTimePassword()))
        .isInstanceOf(ConflictException.class)
        .hasMessage("2FA is disabled for user role");

    verifyNoInteractions(identityManager);
  }

  @Test
  void startTwoFactorAuthByEmailSetupShouldRejectRoleWithoutOtpPolicy() {
    when(identityPolicy.isTwoFactorAuthenticationAllowed(anySet())).thenReturn(false);

    assertThatThrownBy(
            () -> delegate.startTwoFactorAuthByEmailSetup(new EmailDTO("person@example.org")))
        .isInstanceOf(ConflictException.class)
        .hasMessage("2FA is disabled for user role");

    verifyNoInteractions(identityManager);
  }

  @Test
  void finishTwoFactorAuthByEmailSetupShouldRejectRoleWithoutOtpPolicy() {
    when(identityPolicy.isTwoFactorAuthenticationAllowed(anySet())).thenReturn(false);

    assertThatThrownBy(() -> delegate.finishTwoFactorAuthByEmailSetup(OTP))
        .isInstanceOf(ConflictException.class)
        .hasMessage("2FA is disabled for user role");

    verifyNoInteractions(identityManager);
  }

  @Test
  void activateTwoFactorAuthByAppShouldReturnOkWhenOtpIsAccepted() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(authenticatedUser.getUserId()).thenReturn("user-1");
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenNoActiveSecondFactor();
    when(identityManager.setUpOneTimePassword(ENCODED_USERNAME, OTP, SECRET)).thenReturn(true);

    var response = delegate.activateTwoFactorAuthByApp(oneTimePassword());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(accountInviteService).markTwoFactorActive("user-1");
  }

  @Test
  void activateTwoFactorAuthByAppShouldReturnBadRequestWhenOtpIsRejected() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenNoActiveSecondFactor();
    when(identityManager.setUpOneTimePassword(ENCODED_USERNAME, OTP, SECRET)).thenReturn(false);

    var response = delegate.activateTwoFactorAuthByApp(oneTimePassword());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    verifyNoInteractions(accountInviteService);
  }

  @Test
  void deactivateTwoFactorAuthByAppShouldDeleteOtpWhenPasswordAndCodeAreVerified() {
    when(authenticatedUser.getUserId()).thenReturn("user-1");
    givenSecondFactorCheck(SecondFactorCheck.VERIFIED);

    var response = delegate.deactivateTwoFactorAuthByApp(passwordAndCode());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(identityManager).deleteOneTimePassword(ENCODED_USERNAME);
    verify(accountInviteService).markTwoFactorPendingSetup("user-1");
  }

  @Test
  void deactivateTwoFactorAuthByAppShouldKeepOtpWhenPasswordOrCodeIsRejected() {
    givenSecondFactorCheck(SecondFactorCheck.REJECTED);

    var response = delegate.deactivateTwoFactorAuthByApp(passwordAndCode());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    verify(identityManager, never()).deleteOneTimePassword(ENCODED_USERNAME);
    verifyNoInteractions(accountInviteService);
  }

  @Test
  void deactivateTwoFactorAuthByAppShouldAnswerAcceptedAndKeepOtpWhenEmailCodeWasSent() {
    givenSecondFactorCheck(SecondFactorCheck.CODE_SENT);

    var response =
        delegate.deactivateTwoFactorAuthByApp(new DeleteTwoFactorAuthDTO(PASSWORD).otp(""));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    verify(identityManager).validatePasswordAndSecondFactor(ENCODED_USERNAME, PASSWORD, "");
    verify(identityManager, never()).deleteOneTimePassword(ENCODED_USERNAME);
    verifyNoInteractions(accountInviteService);
  }

  @Test
  void deactivateTwoFactorAuthByAppShouldAnswerTooManyRequestsAndKeepOtpWhenLockedOut() {
    givenSecondFactorCheck(SecondFactorCheck.TOO_MANY_ATTEMPTS);

    var response = delegate.deactivateTwoFactorAuthByApp(passwordAndCode());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    verify(identityManager, never()).deleteOneTimePassword(ENCODED_USERNAME);
    verifyNoInteractions(accountInviteService);
  }

  @Test
  void activateTwoFactorAuthByAppShouldRejectReplacingAnActiveSecondFactor() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenActiveSecondFactor(IdentityOtpType.EMAIL);

    assertThatThrownBy(() -> delegate.activateTwoFactorAuthByApp(oneTimePassword()))
        .isInstanceOf(ConflictException.class)
        .extracting(e -> ((ConflictException) e).getReason().orElseThrow())
        .isEqualTo(HttpStatusExceptionReason.SECOND_FACTOR_ALREADY_ACTIVE);

    verify(identityManager, never()).setUpOneTimePassword(ENCODED_USERNAME, OTP, SECRET);
    verifyNoInteractions(accountInviteService);
  }

  @Test
  void startTwoFactorAuthByEmailSetupShouldRejectReplacingAnActiveSecondFactor() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenActiveSecondFactor(IdentityOtpType.APP);

    assertThatThrownBy(
            () -> delegate.startTwoFactorAuthByEmailSetup(new EmailDTO("person@example.org")))
        .isInstanceOf(ConflictException.class)
        .extracting(e -> ((ConflictException) e).getReason().orElseThrow())
        .isEqualTo(HttpStatusExceptionReason.SECOND_FACTOR_ALREADY_ACTIVE);

    verify(identityManager, never()).setUpOneTimePassword(ENCODED_USERNAME, "person@example.org");
  }

  @Test
  void finishTwoFactorAuthByEmailSetupShouldRejectReplacingAnActiveAppFactor() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenActiveSecondFactor(IdentityOtpType.APP);

    assertThatThrownBy(() -> delegate.finishTwoFactorAuthByEmailSetup(OTP))
        .isInstanceOf(ConflictException.class)
        .extracting(e -> ((ConflictException) e).getReason().orElseThrow())
        .isEqualTo(HttpStatusExceptionReason.SECOND_FACTOR_ALREADY_ACTIVE);

    verify(identityManager, never()).validateOneTimePassword(ENCODED_USERNAME, OTP);
  }

  @Test
  void finishTwoFactorAuthByEmailSetupShouldLeaveAnActiveEmailFactorToTheIdentityProvider() {
    allowOtpForCurrentRoles();
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    givenActiveSecondFactor(IdentityOtpType.EMAIL);
    when(identityManager.validateOneTimePassword(ENCODED_USERNAME, OTP))
        .thenReturn(new IdentityEmailVerification(false, true, false, null));

    var response = delegate.finishTwoFactorAuthByEmailSetup(OTP);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_FAILED);
  }

  @Test
  void activateTwoFactorAuthByApp_consultantDisabled_throwsConflictException() {
    when(identityPolicy.isTwoFactorAuthenticationAllowed(anySet())).thenReturn(false);

    assertThatThrownBy(() -> delegate.activateTwoFactorAuthByApp(oneTimePassword()))
        .isInstanceOf(ConflictException.class)
        .hasMessage("2FA is disabled for user role");

    verifyNoInteractions(identityManager);
  }

  @Test
  void activateTwoFactorAuthByApp_singleTenantAdminDisabled_throwsConflictException() {
    when(identityPolicy.isTwoFactorAuthenticationAllowed(anySet())).thenReturn(false);

    assertThatThrownBy(() -> delegate.activateTwoFactorAuthByApp(oneTimePassword()))
        .isInstanceOf(ConflictException.class)
        .hasMessage("2FA is disabled for user role");

    verifyNoInteractions(identityManager);
  }

  @Test
  void activateTwoFactorAuthByApp_tenantSuperAdminDisabled_throwsConflictException() {
    when(identityPolicy.isTwoFactorAuthenticationAllowed(anySet())).thenReturn(false);

    assertThatThrownBy(() -> delegate.activateTwoFactorAuthByApp(oneTimePassword()))
        .isInstanceOf(ConflictException.class)
        .hasMessage("2FA is disabled for user role");

    verifyNoInteractions(identityManager);
  }

  private DeleteTwoFactorAuthDTO passwordAndCode() {
    return new DeleteTwoFactorAuthDTO(PASSWORD).otp(OTP);
  }

  private void givenSecondFactorCheck(SecondFactorCheck check) {
    when(authenticatedUser.getUsername()).thenReturn(USERNAME);
    when(usernameTranscoder.encodeUsername(USERNAME)).thenReturn(ENCODED_USERNAME);
    when(identityManager.validatePasswordAndSecondFactor(
            eq(ENCODED_USERNAME), eq(PASSWORD), anyString()))
        .thenReturn(check);
  }

  private void givenNoActiveSecondFactor() {
    when(identityManager.getOtpCredential(ENCODED_USERNAME))
        .thenReturn(IdentityOtpCredential.empty());
  }

  private void givenActiveSecondFactor(IdentityOtpType type) {
    when(identityManager.getOtpCredential(ENCODED_USERNAME))
        .thenReturn(new IdentityOtpCredential(true, null, null, type));
  }

  private OneTimePasswordDTO oneTimePassword() {
    return new OneTimePasswordDTO(SECRET, OTP);
  }

  private void allowOtpForCurrentRoles() {
    when(identityPolicy.isTwoFactorAuthenticationAllowed(anySet())).thenReturn(true);
  }
}

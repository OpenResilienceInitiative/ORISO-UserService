package de.caritas.cob.userservice.api.service.livechat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import org.junit.jupiter.api.Test;

class LiveChatAccountConversionServiceTest {
  private final LiveChatAccountClaimService claims = mock(LiveChatAccountClaimService.class);
  private final LiveChatAccountConversionExecutor executor =
      mock(LiveChatAccountConversionExecutor.class);
  private final AuthenticatedUser authenticated = mock(AuthenticatedUser.class);
  private final LiveChatAccountConversionSwitch conversionSwitch =
      mock(LiveChatAccountConversionSwitch.class);
  private final LiveChatAccountConversionService service =
      new LiveChatAccountConversionService(claims, executor, authenticated, conversionSwitch);

  private void stored(String state) {
    when(authenticated.getUserId()).thenReturn("guest-id");
    when(authenticated.getUsername()).thenReturn("guest-name");
    when(claims.status("guest-id"))
        .thenReturn(new LiveChatAccountClaimService.Status("guest-id", state, null, false));
  }

  @Test
  void commitsClaimBeforeTheExternalIdentityStep() {
    stored("ELIGIBLE");
    when(conversionSwitch.isOnFor("guest-id")).thenReturn(true);
    service.convert("guest-id", "intent", "chosen-password-123");
    var order = inOrder(claims, executor);
    order.verify(claims).claimConversion("guest-id", "intent", "chosen-password-123");
    order.verify(executor).execute("guest-id", "guest-name", "intent", "chosen-password-123");
  }

  @Test
  void changedAccountRefusesBeforeClaimOrIdentityAction() {
    when(authenticated.getUserId()).thenReturn("guest-b");
    assertThatThrownBy(() -> service.convert("guest-a", "intent", "chosen-password-123"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
    verifyNoInteractions(claims, executor);
  }

  @Test
  void changedToRegularAccountAlsoRefusesBeforeClaimOrIdentityAction() {
    when(authenticated.getUserId()).thenReturn("regular-user");
    assertThatThrownBy(() -> service.convert("guest-a", "intent", "chosen-password-123"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
    verifyNoInteractions(claims, executor);
  }

  @Test
  void mixedUserAndConsultantCannotClaimOrChangeCredentials() {
    when(authenticated.getUserId()).thenReturn("guest-id");
    when(authenticated.isConsultant()).thenReturn(true);
    assertThatThrownBy(() -> service.convert("guest-id", "intent", "chosen-password-123"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class);
    assertThat(service.status().state()).isEqualTo("NOT_ELIGIBLE");
    verifyNoInteractions(claims, executor);
  }

  @Test
  void mixedUserAndAdminCannotClaimOrChangeCredentials() {
    when(authenticated.getUserId()).thenReturn("guest-id");
    when(authenticated.isAgencySuperAdmin()).thenReturn(true);
    assertThatThrownBy(() -> service.convert("guest-id", "intent", "chosen-password-123"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class);
    assertThat(service.status().state()).isEqualTo("NOT_ELIGIBLE");
    verifyNoInteractions(claims, executor);
  }

  @Test
  void shortPasswordNeverClaimsOrCallsIdentity() {
    assertThatThrownBy(() -> service.convert("guest-id", "intent", "short"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException.class);
    verifyNoInteractions(claims, executor);
  }

  @Test
  void switchedOffRefusesANewConversionBeforeClaimOrIdentityAction() {
    for (var state : new String[] {"ELIGIBLE", "FINISH_PENDING", "ANONYMOUS_FINISHED"}) {
      stored(state);
      assertThatThrownBy(() -> service.convert("guest-id", "intent", "chosen-password-123"))
          .isInstanceOf(
              de.caritas.cob.userservice.api.exception.httpresponses
                  .CustomValidationHttpStatusException.class);
      assertThat(service.status().state()).isEqualTo("NOT_ELIGIBLE");
    }
    verify(claims, never()).claimConversion(any(), any(), any());
    verifyNoInteractions(executor);
  }

  @Test
  void switchedOffStillFinishesAStartedConversion() {
    stored("PROMOTION_PENDING");
    service.convert("guest-id", "intent", "chosen-password-123");
    verify(executor).execute("guest-id", "guest-name", "intent", "chosen-password-123");
    assertThat(service.status().state()).isEqualTo("PROMOTION_PENDING");
    verifyNoInteractions(conversionSwitch);
  }

  @Test
  void switchedOnOffersTheConversion() {
    stored("ELIGIBLE");
    when(conversionSwitch.isOnFor("guest-id")).thenReturn(true);
    assertThat(service.status().state()).isEqualTo("ELIGIBLE");
  }

  @Test
  void unreadableTenantSettingsOfferNothing() {
    stored("ELIGIBLE");
    when(conversionSwitch.isOnFor("guest-id"))
        .thenThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException(
                "down"));
    assertThat(service.status().state()).isEqualTo("NOT_ELIGIBLE");
  }
}

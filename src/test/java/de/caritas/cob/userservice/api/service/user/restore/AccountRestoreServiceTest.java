package de.caritas.cob.userservice.api.service.user.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.IdentityReactivationOperation;
import de.caritas.cob.userservice.api.admin.service.IdentityReactivationRepairWriter;
import de.caritas.cob.userservice.api.admin.service.IdentityReactivationSagaStore;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication.SecondFactorCheck;
import de.caritas.cob.userservice.api.port.out.IdentityDeactivator;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimRepository;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AccountRestoreServiceTest {

  private static final String USERNAME = "anna";
  private static final String PASSWORD = "a-password-of-anna";
  private static final IdentityReactivationOperation OPERATION =
      new IdentityReactivationOperation("user-1", "operation-1", USERNAME, null, 2L);

  @InjectMocks private AccountRestoreService service;
  @Mock private AccountRestoreAttemptLimiter attemptLimiter;
  @Mock private IdentityReactivationSagaStore sagaStore;
  @Mock private IdentityReactivationRepairWriter repairWriter;
  @Mock private IdentityDeactivator identityDeactivator;
  @Mock private IdentityAuthentication identityAuthentication;
  @Mock private LiveChatAccountClaimRepository liveChatClaims;

  @Test
  void restoresTheAccountWhenThePasswordFits() {
    claimed();
    when(identityAuthentication.verifyPasswordAndSecondFactor(USERNAME, PASSWORD, null))
        .thenReturn(SecondFactorCheck.VERIFIED);

    assertThat(service.restore(USERNAME, PASSWORD, null)).isEqualTo(AccountRestoreOutcome.RESTORED);

    var order = inOrder(identityDeactivator, identityAuthentication, sagaStore);
    order.verify(identityDeactivator).activateUser("user-1");
    order.verify(identityAuthentication).verifyPasswordAndSecondFactor(USERNAME, PASSWORD, null);
    order.verify(sagaStore).commitSelfRestore(OPERATION);
    verify(attemptLimiter).reset(USERNAME);
    verifyNoInteractions(repairWriter);
  }

  @Test
  void counterCleanupCannotUndoASuccessfulRestore() {
    claimed();
    when(identityAuthentication.verifyPasswordAndSecondFactor(USERNAME, PASSWORD, null))
        .thenReturn(SecondFactorCheck.VERIFIED);
    doThrow(new IllegalStateException()).when(attemptLimiter).reset(USERNAME);
    assertThat(service.restore(USERNAME, PASSWORD, null)).isEqualTo(AccountRestoreOutcome.RESTORED);
    verify(sagaStore).commitSelfRestore(OPERATION);
    verifyNoInteractions(repairWriter);
  }

  @Test
  void switchesTheLoginOffAgainWhenThePasswordIsWrong() {
    claimed();
    when(identityAuthentication.verifyPasswordAndSecondFactor(USERNAME, "wrong", null))
        .thenReturn(SecondFactorCheck.REJECTED);
    when(identityAuthentication.verifyPasswordIgnoringSecondFactor(USERNAME, "wrong"))
        .thenReturn(false);

    assertThat(service.restore(USERNAME, "wrong", null)).isEqualTo(AccountRestoreOutcome.REJECTED);

    verify(repairWriter).compensate(eq(OPERATION), any());
    verify(sagaStore, never()).commitSelfRestore(any());
    verify(attemptLimiter, never()).reset(any());
  }

  @Test
  void asksForTheCodeWhenThePasswordFitsButTheAppCodeIsMissing() {
    claimed();
    when(identityAuthentication.verifyPasswordAndSecondFactor(USERNAME, PASSWORD, null))
        .thenReturn(SecondFactorCheck.REJECTED);
    when(identityAuthentication.verifyPasswordIgnoringSecondFactor(USERNAME, PASSWORD))
        .thenReturn(true);

    assertThat(service.restore(USERNAME, PASSWORD, null))
        .isEqualTo(AccountRestoreOutcome.SECOND_FACTOR_REQUIRED);

    verify(repairWriter).compensate(eq(OPERATION), any());
    verify(sagaStore, never()).commitSelfRestore(any());
  }

  @Test
  void asksForTheCodeWhenAnEmailCodeWasSent() {
    claimed();
    when(identityAuthentication.verifyPasswordAndSecondFactor(USERNAME, PASSWORD, null))
        .thenReturn(SecondFactorCheck.CODE_SENT);

    assertThat(service.restore(USERNAME, PASSWORD, null))
        .isEqualTo(AccountRestoreOutcome.SECOND_FACTOR_REQUIRED);

    verify(repairWriter).compensate(eq(OPERATION), any());
  }

  @Test
  void aWrongCodeIsAnOrdinaryRefusalAndIsNotCheckedWithoutTheCode() {
    claimed();
    when(identityAuthentication.verifyPasswordAndSecondFactor(USERNAME, PASSWORD, "000000"))
        .thenReturn(SecondFactorCheck.REJECTED);

    assertThat(service.restore(USERNAME, PASSWORD, "000000"))
        .isEqualTo(AccountRestoreOutcome.REJECTED);

    verify(identityAuthentication, never()).verifyPasswordIgnoringSecondFactor(any(), any());
    verify(repairWriter).compensate(eq(OPERATION), any());
  }

  @Test
  void passesOnTheIdentityProvidersOwnLimit() {
    claimed();
    when(identityAuthentication.verifyPasswordAndSecondFactor(USERNAME, PASSWORD, "000000"))
        .thenReturn(SecondFactorCheck.TOO_MANY_ATTEMPTS);

    assertThat(service.restore(USERNAME, PASSWORD, "000000"))
        .isEqualTo(AccountRestoreOutcome.TOO_MANY_ATTEMPTS);

    verify(repairWriter).compensate(eq(OPERATION), any());
  }

  @Test
  void refusesWithoutTouchingTheIdentityWhenNoAccountCanBeRestored() {
    when(attemptLimiter.tryAcquire(USERNAME)).thenReturn(true);
    when(sagaStore.beginSelfRestore(eq(USERNAME), any(), any())).thenReturn(Optional.empty());

    assertThat(service.restore(USERNAME, PASSWORD, null)).isEqualTo(AccountRestoreOutcome.REJECTED);

    verifyNoInteractions(identityDeactivator, identityAuthentication, repairWriter);
  }

  @Test
  void refusesBeforeLookingAtAnyAccountOnceTheTriesAreUsedUp() {
    when(attemptLimiter.tryAcquire(USERNAME)).thenReturn(false);

    assertThat(service.restore(USERNAME, PASSWORD, null))
        .isEqualTo(AccountRestoreOutcome.TOO_MANY_ATTEMPTS);

    verifyNoInteractions(sagaStore, identityDeactivator, identityAuthentication);
  }

  @Test
  void switchesTheLoginOffAgainWhenTheCheckItselfFails() {
    claimed();
    when(identityAuthentication.verifyPasswordAndSecondFactor(USERNAME, PASSWORD, null))
        .thenThrow(new IllegalStateException("identity provider down"));

    assertThrows(IllegalStateException.class, () -> service.restore(USERNAME, PASSWORD, null));

    verify(repairWriter).compensate(eq(OPERATION), any());
    verify(sagaStore, never()).commitSelfRestore(any());
  }

  @Test
  void switchesTheLoginOffAgainWhenEndingTheDeletionFails() {
    claimed();
    when(identityAuthentication.verifyPasswordAndSecondFactor(USERNAME, PASSWORD, null))
        .thenReturn(SecondFactorCheck.VERIFIED);
    doThrow(new IllegalStateException("database down"))
        .when(sagaStore)
        .commitSelfRestore(OPERATION);

    assertThrows(IllegalStateException.class, () -> service.restore(USERNAME, PASSWORD, null));

    verify(repairWriter).compensate(eq(OPERATION), any());
    verify(attemptLimiter, never()).reset(any());
  }

  @Test
  void neverRestoresALiveChatGuestAccount() {
    when(attemptLimiter.tryAcquire(USERNAME)).thenReturn(true);
    when(sagaStore.beginSelfRestore(eq(USERNAME), any(), any())).thenReturn(Optional.empty());
    service.restore(USERNAME, PASSWORD, null);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Predicate<User>> condition = ArgumentCaptor.forClass(Predicate.class);
    verify(sagaStore).beginSelfRestore(eq(USERNAME), any(), condition.capture());

    User guest = new User();
    guest.setUserId("guest-1");
    guest.setTemporaryAccount(true);
    User claimedGuest = new User();
    claimedGuest.setUserId("guest-2");
    when(liveChatClaims.existsById("guest-2")).thenReturn(true);
    User ordinary = new User();
    ordinary.setUserId("user-1");
    when(liveChatClaims.existsById("user-1")).thenReturn(false);

    assertThat(condition.getValue().test(guest)).isFalse();
    assertThat(condition.getValue().test(claimedGuest)).isFalse();
    assertThat(condition.getValue().test(ordinary)).isTrue();
  }

  private void claimed() {
    when(attemptLimiter.tryAcquire(USERNAME)).thenReturn(true);
    when(sagaStore.beginSelfRestore(eq(USERNAME), any(), any())).thenReturn(Optional.of(OPERATION));
  }
}
